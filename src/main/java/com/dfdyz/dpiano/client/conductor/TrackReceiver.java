package com.dfdyz.dpiano.client.conductor;

import com.dfdyz.dpiano.client.audio.PianoSound;
import com.dfdyz.dpiano.client.audio.SurgeSession;
import com.dfdyz.dpiano.common.midi.SurgeReceiver;
import java.util.HashMap;
import java.util.UUID;
import javax.sound.midi.MidiMessage;
import javax.sound.midi.ShortMessage;
import net.minecraft.world.entity.LivingEntity;
import com.dfdyz.dpiano.common.network.TrackEvent;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.network.PacketDistributor;
import org.ywzj.midi.client.ClientPerformance;
import org.ywzj.midi.instrument.Instrument;
import org.ywzj.midi.network.message.CPlayNote;

/** Dispatch from the concert playback clock, without a render-thread round trip. */
final class TrackReceiver extends SurgeReceiver {
    private record Strike(int id, long delay) {}
    private final HashMap<Integer, Strike> strikes = new HashMap<>();
    private final int entity;
    private final int performers;
    final PianoSound sound;
    private final TrackEvent relay;
    // Published once per client tick so all parts target the slowest active queue.
    volatile long targetLatency;
    private int sequence;
    private long lastTime;

    TrackReceiver(Instrument instrument, LivingEntity performer, PianoSound sound, int entity, int performers, TrackEvent relay) {
        super(instrument, performer, sound.source.position());
        this.sound = sound;
        sound.setPerformerCount(performers);
        this.entity = entity;
        this.performers = performers;
        this.relay = relay;
        setInstrumentEntityId(entity);
    }

    @Override public synchronized void transport(double bpm, double ppq) {
        if (relay != null) PacketDistributor.sendToServer(relay.event(TrackEvent.CLOCK, 0, 0, bpm, ppq));
        if (sound.surge != null) sound.surge.transport = new SurgeSession.Transport(bpm, ppq, true, System.nanoTime());
    }

    @Override public synchronized void send(MidiMessage message, long tick, int delay) {
        if (!(message instanceof ShortMessage midi) || midi.getStatus() >= 0xf0 || midi.getCommand() == 0xc0) return;
        if (relay != null) PacketDistributor.sendToServer(relay.event(midi.getStatus(), midi.getData1(), midi.getData2(), 0, 0));
        midi(midi.getStatus(), midi.getData1(), midi.getData2(), delay);
    }

    void midi(int status, int key, int value, int delay) {
        int command = status & 0xf0;
        int channel = sound.surge == null ? 0 : status & 15;
        int slot = channel * 128 + key;
        long now = System.nanoTime();
        long target = Math.max(targetLatency, delay * 1_000_000L);
        long wait = Math.max(0, target - sound.stream.queueLatency());
        if (command == 0x80 || command == 0x90 && value == 0) {
            release(slot, now);
        } else if (command == 0x90) {
            if (sound.surge == null && (key < 21 || key > 108)) return;
            release(slot, now);
            var uuid = UUID.randomUUID();
            playedKeys.put(slot, uuid);
            strikes.put(slot, new Strike(++sequence, wait));
            enqueue(now + wait, 0x90 | channel, key, value, sequence);
            Minecraft.getInstance().execute(() -> {
                var packet = new CPlayNote(pos, instrument.getInstrumentId(), channel, key, value, (int) (wait / 1_000_000L), uuid);
                packet.key = key;
                packet.instrumentEntityId = entity;
                packet.performerId = player.getId();
                packet.performerCount = performers;
                if (!player.isRemoved()) ClientPerformance.press(packet, instrument);
            });
        } else {
            enqueue(now + wait, command | channel, key, value, -1);
        }
    }

    private void enqueue(long time, int status, int key, int value, int id) {
        // Queue measurements can move between two adjacent events. Preserve MIDI order.
        lastTime = Math.max(lastTime, time);
        sound.stream.enqueue(lastTime, status, key, value, id);
    }

    private void release(int slot, long now) {
        var strike = strikes.remove(slot);
        if (strike == null) return;
        enqueue(now + strike.delay, 0x80 | (slot >> 7), slot & 127, 0, strike.id);
        var uuid = playedKeys.remove(slot);
        Minecraft.getInstance().execute(() -> ClientPerformance.release(uuid));
    }

    @Override public synchronized void releaseSoundingNotes() {
        if (relay != null && Minecraft.getInstance().getConnection() != null) {
            PacketDistributor.sendToServer(relay.event(TrackEvent.RELEASE, 0, 0, 0, 0));
        }
        long now = System.nanoTime();
        for (int slot : playedKeys.keySet()) release(slot, now);
        for (int i = 0; i < (sound.surge == null ? 1 : 16); i++) enqueue(now, 0xb0 | i, 64, 0, -1);
    }

    @Override public synchronized void stopAllKeys() {
        releaseSoundingNotes();
        if (sound.surge != null) sound.surge.transport = new SurgeSession.Transport(120, 0, false, System.nanoTime());
    }
}
