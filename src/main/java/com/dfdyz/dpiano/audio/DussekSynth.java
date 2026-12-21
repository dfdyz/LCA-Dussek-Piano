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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class DussekSynth implements PianoSynth {
    public static final int KEY_COUNT = 88;
    // Length, damper engagement (-1 if absent), strike age in seconds, speed, 32 partials.
    public static final int KEY_STRIDE = 4 + 32;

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
    private final long cache;
    private final ExecutorService builders = Executors.newFixedThreadPool(2,
            Thread.ofPlatform().daemon().name("Dussek tuning ", 0).factory());
    private PianoSettings settings;
    private PianoSettings.Tuning tuning;
    private Build active;
    private Build wanted;
    private Job preview;
    private Job refinement;
    private boolean provisional;
    private long refineAfter;
    private int lastFrame = -1;

    public DussekSynth() throws IOException {
        this(Tone.GRAND_A);
    }

    public DussekSynth(Tone tone) throws IOException {
        this(tone, true);
    }

    public DussekSynth(Tone tone, boolean lidOpen) throws IOException {
        this(tone, lidOpen, PianoSettings.DEFAULT);
    }

    public DussekSynth(Tone tone, boolean lidOpen, PianoSettings initial) throws IOException {
        tuning = initial.tuning();
        active = wanted = new Build(lidOpen, tuning);
        cache = loadGrand(instrumentPath().resolve(tone.folder).toString());
        if (cache == 0) throw new IOException("Cannot load " + tone);
        try {
            handle = build(active, false);
            apply(initial);
        } catch (Throwable failure) {
            destroy(handle);
            freeGrand(cache);
            throw failure;
        }
    }

    // Only structural parameters belong in the build key. Wear controls update live.
    private record Build(boolean open, double hardness, String regulation, String felt) {
        Build(boolean open, PianoSettings.Tuning tuning) {
            this(open, tuning.hardness(), tuning.tuningText(), tuning.feltText());
        }
    }

    private record Job(Build target, CompletableFuture<Long> result) {
        void discard() {
            if (!result.isCompletedExceptionally()) destroy(result.join());
        }
    }

    private long build(Build target, boolean quick) throws IOException {
        long next = create(cache, target.open, target.hardness, target.regulation, quick, target.felt);
        if (next == 0) throw new IOException("Cannot build Dussek engine");
        return next;
    }

    private Job submit(Build target, boolean quick) {
        return new Job(target, CompletableFuture.supplyAsync(() -> {
            try {
                return build(target, quick);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }, builders));
    }

    private void apply(PianoSettings value) {
        controls(handle, value.volume(), value.room(), value.dynamics(), value.variation(), value.restrike(),
                value.curveText(), value.tuning().wearText());
        settings = value;
    }

    public boolean updateLid(boolean open) throws IOException {
        return update(open, settings);
    }

    private void finish(Job job) throws IOException {
        if (!job.target.equals(wanted)) {
            job.discard();
            return;
        }
        long next = job.result.join();
        try {
            boolean temporary = provisional(next);
            if (temporary && active.equals(wanted) && !provisional) return;
            if (!adopt(next, handle)) throw new IOException("Dussek tuning handover failed");
            long previous = handle;
            handle = next;
            next = previous;
            active = job.target;
            provisional = temporary;
            apply(settings);
        } finally {
            destroy(next);
        }
    }

    // Poll between render blocks. Keep a preview slot available during a slow measurement.
    public boolean update(boolean open, PianoSettings requested) throws IOException {
        checkOwner();
        if (open != wanted.open || requested.tuning() != settings.tuning()) {
            Build target = new Build(open, requested.tuning());
            if (!target.equals(wanted)) {
                wanted = target;
                refineAfter = System.nanoTime() + 180_000_000L;
            }
        }
        if (requested != settings) apply(requested);
        if (preview != null && preview.result.isDone()) {
            Job done = preview;
            preview = null;
            finish(done);
        }
        if (refinement != null && refinement.result.isDone()) {
            Job done = refinement;
            refinement = null;
            finish(done);
        }
        if (!active.equals(wanted)) {
            if (preview == null) preview = submit(wanted, true);
        } else {
            tuning = requested.tuning();
            if (provisional && refinement == null && System.nanoTime() - refineAfter >= 0) {
                refinement = submit(wanted, false);
            }
        }
        return active.open;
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

    public void readStrings(float[] frame) {
        checkOwner();
        if (frame.length != KEY_COUNT * KEY_STRIDE) throw new IllegalArgumentException("Invalid string frame");
        snapshot(handle, frame);
    }

    @Override public void close() {
        if (handle == 0) return;
        checkOwner();
        destroy(handle);
        handle = 0;
        // Wait on the synthesis worker before returning its channel permit. Both jobs borrow cache.
        builders.close();
        if (preview != null) preview.discard();
        if (refinement != null) refinement.discard();
        freeGrand(cache);
    }

    public PianoSettings.Tuning tuning() { return tuning; }

    public float[] originalFelt() {
        checkOwner();
        float[] values = new float[4 * KEY_COUNT];
        original(handle, values);
        return values;
    }

    private static native void original(long handle, float[] values);
    public static native void plot(String points, float[] output);
    private static native void controls(long handle, double volume, double room, double dynamics, int variation, boolean restrike, String points, String wear);
    private static native long loadGrand(String dir) throws IOException;
    private static native void freeGrand(long cache);
    private static native boolean provisional(long handle);
    private static native long create(long cache, boolean lidOpen, double hardness, String tuning, boolean quick, String felt) throws IOException;
    private static native boolean adopt(long next, long old);
    private static native void snapshot(long handle, float[] frame);
    private static native void process(long handle, ByteBuffer events, int count, ByteBuffer pcm, int frames);
    private static native void destroy(long handle);
}
