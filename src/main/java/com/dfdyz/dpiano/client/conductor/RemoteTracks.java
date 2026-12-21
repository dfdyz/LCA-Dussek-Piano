package com.dfdyz.dpiano.client.conductor;

import com.dfdyz.dpiano.client.audio.PianoSound;
import com.dfdyz.dpiano.client.audio.PianoStream;
import com.dfdyz.dpiano.client.audio.SurgeSync;
import com.dfdyz.dpiano.common.network.TrackEvent;
import com.dfdyz.dpiano.registries.ModInstruments;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.LivingEntity;
import org.ywzj.midi.all.AllInstruments;
import org.ywzj.midi.entity.InstrumentEntity;

public final class RemoteTracks {
    private static final Map<UUID, RemoteTracks> ACTIVE = new HashMap<>();
    private final TrackReceiver receiver;
    private final TrackSettings settings;
    private long expires;
    private boolean releasing;

    private RemoteTracks(TrackReceiver receiver, TrackSettings settings) {
        this.receiver = receiver;
        this.settings = settings;
    }

    public static void receive(TrackEvent event) throws IOException {
        var level = Minecraft.getInstance().level;
        if (level == null) return;
        if (event.status() == TrackEvent.OPEN) {
            var active = ACTIVE.get(event.voice());
            if (active != null && !active.releasing) {
                active.settings.refresh(event);
                return;
            }
            if (active != null) ACTIVE.remove(event.voice()).close();
            if (ACTIVE.size() >= PianoStream.MAX_ENGINES
                    || !(level.getEntity(event.a()) instanceof LivingEntity performer)) return;
            var settings = new TrackSettings(event);
            var source = level.getEntity(event.b()) instanceof InstrumentEntity entity ? entity : performer;
            var instrument = AllInstruments.fromId(event.surge() ? ModInstruments.SURGE : ModInstruments.GRAND_A);
            var sound = new PianoSound(source, settings.piano, event.surge() ? new SurgeSync(settings) : null);
            var receiver = new TrackReceiver(instrument, performer, sound, event.b(), event.count(), null);
            ACTIVE.put(event.voice(), new RemoteTracks(receiver, settings));
        }
        var voice = ACTIVE.get(event.voice());
        if (voice == null || voice.releasing) return;
        voice.expires = System.nanoTime() + 12_000_000_000L;
        switch (event.status()) {
            case TrackEvent.CLOSE -> {
                voice.receiver.stopAllKeys();
                voice.releasing = true;
                voice.expires = System.nanoTime() + 1_500_000_000L;
            }
            case TrackEvent.CLOCK -> voice.receiver.transport(event.bpm(), event.ppq());
            case TrackEvent.RELEASE -> voice.receiver.releaseSoundingNotes();
            case TrackEvent.OPEN, TrackEvent.HEARTBEAT -> { }
            default -> voice.receiver.midi(event.status(), event.a(), event.b(), 50);
        }
    }

    public static PianoSound soundFor(UUID id) {
        var voice = ACTIVE.get(id);
        return voice == null ? null : voice.receiver.sound;
    }

    static void tick() {
        long latency = 0;
        for (var voice : ACTIVE.values()) {
            if (!voice.releasing) latency = Math.max(latency, voice.receiver.sound.stream.queueLatency());
        }
        long target = latency;
        ACTIVE.values().removeIf(voice -> {
            voice.receiver.targetLatency = target;
            var sound = voice.receiver.sound;
            if (sound.surge == null) sound.apply(voice.settings.piano);
            else sound.surge.sync.tick();
            sound.update();
            if (!voice.receiver.sound.isStopped() && System.nanoTime() < voice.expires) return false;
            voice.close();
            return true;
        });
    }

    private void close() {
        receiver.stopAllKeys();
        receiver.sound.stream.close();
    }

    static void clear() {
        ACTIVE.values().forEach(RemoteTracks::close);
        ACTIVE.clear();
    }
}
