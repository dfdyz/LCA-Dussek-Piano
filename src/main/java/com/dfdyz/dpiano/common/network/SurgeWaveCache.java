package com.dfdyz.dpiano.common.network;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.neoforged.fml.loading.FMLPaths;
import org.ywzj.midi.entity.InstrumentEntity;

/** A shared table is a little-endian frame size followed by mono float32 samples. */
public final class SurgeWaveCache {
    static final int MAX_BYTES = 4 + 2048 * 256 * Float.BYTES;
    private static final int MAX_FILES = 256;
    private static final int CACHE_LIMIT = 64 * 1024 * 1024;
    private static final LinkedHashMap<String, Wave> CACHE = new LinkedHashMap<>(16, 0.75f, true);
    private static final Map<String, Long> REQUESTS = new HashMap<>();
    private static int cachedBytes;

    private SurgeWaveCache() {}

    public record Wave(int size, float[] samples) {
        byte[] encode() {
            ByteBuffer data = ByteBuffer.allocate(4 + samples.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
            data.putInt(size);
            data.asFloatBuffer().put(samples);
            return data.array();
        }
    }

    private static void validate(int size, float[] samples) throws IOException {
        if (size < 32 || size > 2048 || Integer.bitCount(size) != 1 || samples.length == 0
                || samples.length % size != 0 || samples.length / size > 256) {
            throw new IOException("Invalid Surge PCM dimensions");
        }
        for (float sample : samples) {
            if (!Float.isFinite(sample) || Math.abs(sample) > 1) throw new IOException("Invalid Surge PCM sample");
        }
    }

    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static String put(int size, float[] samples) throws IOException {
        validate(size, samples);
        Wave wave = new Wave(size, samples.clone());
        byte[] data = wave.encode();
        String key = hash(data);
        remember(key, wave);
        persist(key, data);
        return key;
    }

    static void verify(String key, byte[] bytes, boolean cache) throws IOException {
        Wave wave = decode(key, bytes);
        if (cache) {
            remember(key, wave);
            persist(key, bytes);
        }
    }

    private static Wave decode(String key, byte[] bytes) throws IOException {
        if (bytes.length < 4 || bytes.length > MAX_BYTES || bytes.length % 4 != 0 || !hash(bytes).equals(key)) {
            throw new IOException("Invalid Surge PCM length or hash");
        }
        var data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int size = data.getInt();
        float[] samples = new float[data.remaining() / 4];
        data.asFloatBuffer().get(samples);
        validate(size, samples);
        return new Wave(size, samples);
    }

    private static Path localDirectory() {
        return FMLPaths.CONFIGDIR.get().resolve("dpiano/surge/waves");
    }

    private static void persist(String key, byte[] data) {
        CompletableFuture.runAsync(() -> {
            try {
                save(localDirectory(), key, data);
            } catch (IOException failure) {
                DussekPiano.LOGGER.warn("Cannot cache Surge PCM {}", key, failure);
            }
        });
    }

    static void save(Path dir, String key, byte[] data) throws IOException {
        Files.createDirectories(dir);
        Path target = dir.resolve(key);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            try (var files = Files.list(dir)) {
                if (files.limit(MAX_FILES).count() >= MAX_FILES) throw new IOException("Surge wave cache full");
            }
        }
        Path temp = Files.createTempFile(dir, "wave", ".tmp");
        try {
            Files.write(temp, data);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static byte[] fromCardCache(String key) throws IOException {
        synchronized (SurgeWaveCache.class) {
            Wave cached = CACHE.get(key);
            if (cached != null) return cached.encode();
        }
        return read(localDirectory(), key);
    }

    static byte[] read(Path dir, String key) throws IOException {
        byte[] data;
        try (var in = Files.newInputStream(dir.resolve(key), LinkOption.NOFOLLOW_LINKS)) {
            data = in.readNBytes(MAX_BYTES + 1);
        }
        verify(key, data, false);
        return data;
    }

    private static synchronized void remember(String key, Wave wave) {
        REQUESTS.remove(key);
        if (CACHE.putIfAbsent(key, wave) == null) cachedBytes += wave.samples.length * Float.BYTES;
        while (cachedBytes > CACHE_LIMIT) cachedBytes -= CACHE.pollFirstEntry().getValue().samples.length * Float.BYTES;
        SurgeWaveCache.class.notifyAll();
    }

    static synchronized boolean contains(String key) { return CACHE.containsKey(key); }

    public static synchronized Wave wave(String key) {
        Wave wave = CACHE.get(key);
        if (wave == null) throw new IllegalStateException("Missing Surge PCM " + key);
        return wave;
    }

    public static void upload(InstrumentEntity entity, String key) {
        SurgeWaveTransfer.upload(entity, key, wave(key).encode());
    }

    /** Called on the client thread, before publishing a profile to its worker. */
    public static synchronized boolean request(InstrumentEntity entity, SurgeProfile profile) {
        boolean ready = true;
        long now = System.nanoTime();
        for (String key : profile.waveHashes()) {
            if (CACHE.get(key) != null) continue;
            ready = false;
            Long previous = REQUESTS.get(key);
            if (previous != null && now - previous < TimeUnit.SECONDS.toNanos(3)) continue;
            REQUESTS.values().removeIf(start -> now - start >= TimeUnit.SECONDS.toNanos(3));
            REQUESTS.put(key, now);
            SurgeWaveTransfer.request(entity, key);
        }
        return ready;
    }

    /** Initial engine creation runs off the client thread. Later updates are gated by request(). */
    public static synchronized void await(SurgeProfile profile) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        for (String key : profile.waveHashes()) {
            if (!CACHE.containsKey(key) && Files.isRegularFile(localDirectory().resolve(key), LinkOption.NOFOLLOW_LINKS)) {
                try {
                    try (var input = Files.newInputStream(localDirectory().resolve(key), LinkOption.NOFOLLOW_LINKS)) {
                        remember(key, decode(key, input.readNBytes(MAX_BYTES + 1)));
                    }
                } catch (IOException failure) {
                    DussekPiano.LOGGER.warn("Cannot restore cached Surge PCM {}", key, failure);
                }
            }
            while (CACHE.get(key) == null) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new IOException("Missing Surge PCM " + key);
                TimeUnit.NANOSECONDS.timedWait(SurgeWaveCache.class, remaining);
            }
        }
    }
}
