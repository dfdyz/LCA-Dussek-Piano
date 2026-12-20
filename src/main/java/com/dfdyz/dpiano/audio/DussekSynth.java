package com.dfdyz.dpiano.audio;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public final class DussekSynth implements PianoSynth {
    public enum Tone {
        GRAND_A("Grand A · Yamaha C5"),
        GRAND_B("Grand B · Steinway B (Iowa)"),
        GRAND_C("Grand C · Yamaha C3"),
        GRAND_D("Grand D · Steinway B (Ivy)"),
        GRAND_E("Grand E · Steinway B 1895");

        public final String label;
        private final String folder = name().toLowerCase(Locale.ROOT);

        Tone(String label) { this.label = label; }

        private static final Tone[] VARIANTS = values();

        public static Tone fromVariant(int id) {
            return id >= 0 && id < VARIANTS.length ? VARIANTS[id] : GRAND_A;
        }
    }

    private static Path instruments;
    private final Thread owner = Thread.currentThread();
    private final ByteBuffer events = buffer(MAX_EVENTS * 8);
    private final ByteBuffer pcm = buffer(BLOCK * 8);
    private long handle;
    private final String directory;
    private boolean lidOpen;
    private CompletableFuture<Long> replacement;
    private int lastFrame = -1;

    public DussekSynth() throws IOException {
        this(Tone.GRAND_A);
    }

    public DussekSynth(Tone tone) throws IOException {
        this(tone, true);
    }

    public DussekSynth(Tone tone, boolean lidOpen) throws IOException {
        directory = instrumentPath().resolve(tone.folder).toString();
        this.lidOpen = lidOpen;
        handle = create(directory, lidOpen);
        if (handle == 0) throw new IOException("Cannot create " + tone);
    }

    // Poll between render blocks. Only one build can be in flight per piano.
    public boolean updateLid(boolean open) throws IOException {
        checkOwner();
        if (replacement == null && open != lidOpen) {
            replacement = CompletableFuture.supplyAsync(() -> {
                try {
                    return create(directory, open);
                } catch (IOException e) {
                    throw new CompletionException(e);
                }
            }, task -> Thread.ofPlatform().daemon().name("Dussek lid").start(task));
        }
        if (replacement != null && replacement.isDone()) {
            var completed = replacement;
            replacement = null;
            long next = completed.join();
            try {
                if (open != lidOpen) {
                    if (!adopt(next, handle)) throw new IOException("Dussek lid handover failed");
                    long previous = handle;
                    handle = next;
                    next = previous;
                    lidOpen = open;
                }
            } finally {
                destroy(next);
            }
        }
        return lidOpen;
    }

    private static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    public static synchronized void initialize(Path configDir) throws IOException {
        if (instruments != null) return;
        Path root = configDir.resolve("dpiano").toAbsolutePath().normalize();
        Path nativeDir = Files.createDirectories(root.resolve("native"));
        String arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT).replace("amd64", "x86_64");
        String library = System.mapLibraryName("dussek_jni");
        for (Tone tone : Tone.values()) {
            Path grand = Files.createDirectories(root.resolve(tone.folder));
            extract(grand, tone.folder + "/", "instrument.json");
            extract(grand, tone.folder + "/", "data.bin");
        }
        extract(nativeDir, "native/" + arch + "/", library);
        System.load(nativeDir.resolve(library).toString());
        instruments = root;
    }

    private static synchronized Path instrumentPath() throws IOException {
        // Standalone Java callers have no NeoForge setup event.
        if (instruments == null) initialize(Path.of("config"));
        return instruments;
    }

    private static void extract(Path dir, String prefix, String name) throws IOException {
        // Read the mod's own artifact, independent of resource pack overrides.
        String resource = "/assets/dussek_piano/" + prefix + name;
        try (var in = DussekSynth.class.getResourceAsStream(resource)) {
            if (in == null) throw new IOException("Missing resource " + resource);
            // Finish writing before replacing the previous launch's file.
            Path staged = Files.createTempFile(dir, name, ".tmp");
            try {
                Files.copy(in, staged, StandardCopyOption.REPLACE_EXISTING);
                Files.move(staged, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(staged);
            }
        }
    }

    private void checkOwner() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("Wrong synth thread");
        if (handle == 0) throw new IllegalStateException("Closed synth");
    }

    @Override public void midi(int frame, int status, int data1, int data2) {
        checkOwner();
        if (frame < 0 || frame < lastFrame || frame >= BLOCK || !events.hasRemaining()
                || status < 128 || status > 255 || data1 < 0 || data1 > 127 || data2 < 0 || data2 > 127) {
            throw new IllegalArgumentException("Invalid MIDI event or block full");
        }
        events.putInt(frame).put((byte) status).put((byte) data1).put((byte) data2).put((byte) 0);
        lastFrame = frame;
    }

    @Override public ByteBuffer render(int frames) {
        checkOwner();
        if (frames <= lastFrame || frames < 1 || frames > BLOCK) throw new IllegalArgumentException("Invalid block size");
        process(handle, events, events.position() / 8, pcm, frames);
        events.clear();
        lastFrame = -1;
        return pcm.clear().order(ByteOrder.nativeOrder()).limit(frames * 8);
    }

    @Override public void close() {
        if (handle == 0) return;
        checkOwner();
        destroy(handle);
        handle = 0;
        if (replacement != null) {
            replacement.thenAccept(DussekSynth::destroy).join();
            replacement = null;
        }
    }

    private static native long create(String dir, boolean lidOpen) throws IOException;
    private static native boolean adopt(long next, long old);
    private static native void process(long handle, ByteBuffer events, int count, ByteBuffer pcm, int frames);
    private static native void destroy(long handle);
}
