package com.dfdyz.dpiano.client.audio;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorController;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorScreen.Preset;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import com.dfdyz.dpiano.common.network.SurgeWaveCache;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import net.neoforged.fml.loading.FMLPaths;
import org.ywzj.midi.network.message.CPlayNote;

public final class SurgeSession implements PianoSynth {
    private static final java.util.concurrent.ExecutorService LOADERS = Executors.newFixedThreadPool(2,
            Thread.ofPlatform().daemon().name("Surge patch loader ", 0).factory());
    private static SurgeResources resources;
    private static synchronized SurgeResources resources() throws IOException {
        if (resources == null) resources = SurgeResources.prepare(FMLPaths.CONFIGDIR.get());
        return resources;
    }

    private record Note(int id, int channel, int key, long delay) {}
    public record Transport(double bpm, double ppq, boolean playing, long time) {}
    private final LinkedHashMap<UUID, Note> notes = new LinkedHashMap<>();
    private final HashMap<Integer, Integer> preview = new HashMap<>();
    private int nextId = 1 << 24;
    public final SurgeSync sync;
    public final SurgeEditorController controller;
    public PianoStream stream;
    public boolean stereo;
    public volatile Transport transport;
    private Transport clock;
    private SurgeSynth synth;
    private SurgeSynth fading;
    private SurgeProfile applied;
    private SurgeProfile requested;
    private long retryAfter;
    private CompletableFuture<SurgeSynth> loading;
    private boolean wasLocal;
    public volatile boolean captureTrack;
    // Worker-side keys reflect events already rendered, excluding future delayed notes.
    private record Voice(int status, int key, int velocity) {}
    private final LinkedHashMap<Integer, Voice> keys = new LinkedHashMap<>();

    public SurgeSession(SurgeSync sync) {
        this.sync = sync;
        controller = new SurgeEditorController(sync::loadPatch, sync::setParameter, sync::flush,
                sync::edit, this::audition, enabled -> stereo = enabled);
        controller.setNoteIdResolver(key -> preview.getOrDefault(key, -1));
    }

    public void press(CPlayNote message, long time, long delay) {
        if (notes.containsKey(message.uuid)) return;
        if (notes.size() >= 16 * 128) stop(notes.firstEntry().getKey(), time);
        var note = new Note(++nextId, message.variantId & 15, message.note, delay);
        notes.put(message.uuid, note);
        stream.enqueue(time + delay, 0x90 | note.channel, note.key, Math.min(127, message.velocity), note.id);
    }

    public boolean stop(UUID uuid, long time) {
        var note = notes.remove(uuid);
        if (note == null) return false;
        stream.enqueue(time + note.delay, 0x80 | note.channel, note.key, 0, note.id);
        return true;
    }

    private void audition(int key, boolean down) {
        Integer old = preview.remove(key);
        long now = System.nanoTime();
        if (old != null) stream.enqueue(now, 0x80, key, 0, old);
        if (down) {
            preview.put(key, ++nextId);
            stream.enqueue(now, 0x90, key, controller.velocity(), nextId);
        }
    }

    public void clearKeys() {
        notes.clear();
        preview.clear();
    }

    public boolean held() { return !notes.isEmpty() || controller.active(); }

    private static SurgeSynth prepare(SurgeProfile profile) throws Exception {
        SurgeWaveCache.await(profile);
        var bundle = resources();
        var file = bundle.dataPath().resolve("patches_factory").resolve(profile.patchId());
        var digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
        if (!profile.contentHash().equals(HexFormat.of().formatHex(digest))) throw new IOException("Surge FXP hash mismatch: " + file);
        var engine = bundle.open();
        try {
            if (!engine.loadPatch(file)) throw new IOException("Failed to load " + file);
            for (var edit : profile.edits()) SurgePatches.apply(engine, edit);
            engine.setPolyphony(profile.polyphony());
            return engine;
        } catch (Throwable error) {
            engine.close();
            throw error;
        }
    }

    public SurgeSession open() throws Exception {
        controller.setPresets(SurgeProfile.factoryIds().stream().map(id -> new Preset(id, id.substring(0, id.length() - 4))).toList());
        applied = sync.profile();
        String warning = null;
        try {
            synth = prepare(applied);
        } catch (IOException | RuntimeException failure) {
            if (applied == SurgeProfile.DEFAULT) throw failure;
            DussekPiano.LOGGER.warn("Cannot open {}, using default patch", applied.patchId(), failure);
            warning = failure.toString();
            requested = applied;
            retryAfter = System.nanoTime() + 5_000_000_000L;
            applied = SurgeProfile.DEFAULT;
            synth = prepare(applied);
        }
        try {
            controller.reset(synth, applied.patchId(), applied.edits());
            if (sync.track != null && sync.track.raw != null) controller.restoreLocal(synth, sync.track.raw);
            if (warning != null) controller.error(warning);
            return this;
        } catch (Throwable failure) {
            close();
            throw failure;
        }
    }

    private void switchPatch(SurgeProfile target) {
        if (loading == null && (requested != target || System.nanoTime() >= retryAfter)) {
            requested = target;
            loading = CompletableFuture.supplyAsync(() -> {
                try {
                    var next = prepare(target);
                    try {
                        return next.detach();
                    } catch (Throwable failure) {
                        next.close();
                        throw failure;
                    }
                } catch (Exception e) {
                    throw new CompletionException(e);
                }
            }, LOADERS);
        }
    }

    public void update() {
        var target = sync.profile();
        boolean local = controller.local();
        if (wasLocal && !local) {
            applied = null;
            if (loading == null) requested = null;
        }
        wasLocal = local;
        try {
            if (loading != null && loading.isDone()) {
                var done = loading;
                loading = null;
                var next = done.join();
                if (local || target.changesSince(requested) == null) next.close();
                else {
                    try {
                        next.attach();
                    } catch (RuntimeException failure) {
                        next.close();
                        throw failure;
                    }
                    fading = synth;
                    synth = next;
                    applied = requested;
                    clock = null;
                    controller.reset(synth, applied.patchId(), applied.edits());
                }
                requested = null;
            }
            if (!local && applied != target) {
                var changes = target.changesSince(applied);
                if (changes == null || requested == target) switchPatch(target);
                else {
                    for (var change : changes) {
                        SurgePatches.apply(synth, change);
                        controller.updated(synth, change);
                    }
                    if (target.polyphony() != applied.polyphony()) synth.setPolyphony(target.polyphony());
                    applied = target;
                }
            }
            var position = transport;
            if (position != null && clock != position) {
                clock = position;
                synth.setTempo(position.playing ? position.bpm : target.tempo());
                double elapsed = position.playing ? (System.nanoTime() - position.time) / 60e9 * position.bpm : 0;
                synth.setTransport(position.ppq + elapsed, position.playing);
            }
        } catch (RuntimeException error) {
            controller.error(error.toString());
            // A partial batch may include non-idempotent FX moves. Rebuild from the base FXP.
            if (error instanceof CompletionException) retryAfter = System.nanoTime() + 5_000_000_000L;
            else applied = null;
            DussekPiano.LOGGER.warn("Surge edit failed for {}", target.patchId(), error);
        }
        controller.drain(synth);
        if (captureTrack && controller.idle()) {
            try {
                if (controller.local()) {
                    sync.track.saveRaw(synth.saveRaw());
                }
            } catch (RuntimeException failure) {
                DussekPiano.LOGGER.warn("Cannot snapshot track", failure);
            } finally {
                captureTrack = false;
            }
        }
        if (fading != null) {
            for (var entry : keys.entrySet()) {
                Voice voice = entry.getValue();
                synth.midi(0, voice.status, voice.key, voice.velocity, entry.getKey());
            }
        }
    }

    public float gain() { return applied == null ? 1 : applied.volume(); }
    @Override public void midi(int frame, int status, int key, int value) { synth.midi(frame, status, key, value); }
    public int eventCapacity() { return synth.eventCapacity(); }

    public void midi(int frame, int status, int key, int value, int id) {
        synth.midi(frame, status, key, value, id);
        switch (status & 0xf0) {
            case 0x90 -> {
                if (value == 0) keys.remove(id);
                else {
                    if (keys.size() >= SurgeSynth.MAX_POLYPHONY) keys.pollFirstEntry();
                    keys.put(id, new Voice(status, key, value));
                }
            }
            case 0x80 -> keys.remove(id);
            case 0xb0 -> {
                if (key == 120 || key == 123) keys.clear();
            }
        }
    }

    @Override public ByteBuffer render(int frames) {
        var output = synth.render(frames);
        if (fading != null) {
            var previous = fading.render(frames);
            for (int i = 0; i < frames * 2; i++) {
                float mix = (i / 2 + 1f) / frames;
                int offset = i * Float.BYTES;
                output.putFloat(offset, previous.getFloat() * (1 - mix) + output.getFloat(offset) * mix);
            }
            fading.close();
            fading = null;
        }
        return output;
    }

    @Override public void close() {
        if (loading != null) loading.thenAccept(SurgeSynth::close);
        if (fading != null) fading.close();
        if (synth != null) synth.close();
    }
}
