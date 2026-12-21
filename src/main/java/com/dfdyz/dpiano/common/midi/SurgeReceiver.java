package com.dfdyz.dpiano.common.midi;

import com.dfdyz.dpiano.common.network.SurgeControl;
import com.dfdyz.dpiano.registries.ModInstruments;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import javax.sound.midi.MidiMessage;
import javax.sound.midi.ShortMessage;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.ywzj.midi.audio.NotePlayer;
import org.ywzj.midi.entity.InstrumentEntity;
import org.ywzj.midi.instrument.Instrument;
import org.ywzj.midi.instrument.receiver.ClavichordReceiver;

public class SurgeReceiver extends ClavichordReceiver {
    private int entityId = -1;
    private IntSupplier performers = () -> 1;
    private int pedals;
    private boolean playing;

    public SurgeReceiver(Instrument instrument, LivingEntity player, Vec3 pos) { super(instrument, player, pos); }

    @Override public void setInstrumentEntityId(int id) {
        super.setInstrumentEntityId(id);
        entityId = id;
    }

    @Override public void setPerformerCountSupplier(IntSupplier count) { performers = count; }

    @Override public Set<Integer> getPlayedNotes() {
        Set<Integer> result = new HashSet<>();
        for (int key : playedKeys.keySet()) result.add(key & 127);
        return result;
    }

    @Override public synchronized void playNote(int channel, int key, int velocity, int delay) {
        if (key < 0 || key > 127) return;
        int slot = (channel & 15) * 128 + key;
        super.stopNote(slot);
        if (velocity <= 0) return;
        var id = UUID.randomUUID();
        NotePlayer.playNote(id, pos, instrument, channel & 15, key, velocity, delay, player, performers.getAsInt(), key, entityId);
        playedKeys.put(slot, id);
    }

    // The concert UI schedules a key-up after 800 ms (10 s with its pedal).
    // A previous strike must never cut off a newer note at the same pitch.
    public synchronized Runnable releaseCurrent(int key) {
        UUID owner = playedKeys.get(key);
        return () -> {
            if (owner != null && playedKeys.remove(key, owner)) NotePlayer.stopNote(owner, player);
        };
    }

    private void dispatch(Consumer<InstrumentEntity> action) {
        var level = player.level();
        Runnable run = () -> {
            if (level.getEntity(entityId) instanceof InstrumentEntity source && ModInstruments.SURGE.equals(source.getInstrumentId())) {
                action.accept(source);
            }
        };
        if (level.isClientSide) Minecraft.getInstance().execute(run);
        else if (level.getServer() != null) level.getServer().execute(run);
    }

    public synchronized void transport(double bpm, double ppq) {
        playing = true;
        dispatch(source -> SurgeControl.transport(source, bpm, ppq, true));
    }

    @Override public synchronized void send(MidiMessage message, long timestamp, int delay) {
        if (!(message instanceof ShortMessage midi) || midi.getStatus() >= 0xf0) return;
        int channel = midi.getChannel();
        int key = midi.getData1();
        int value = midi.getData2();
        int status = midi.getStatus();
        switch (midi.getCommand()) {
            case 0x80 -> stopNote(channel * 128 + key);
            case 0x90 -> playNote(channel, key, value, delay);
            default -> {
                if (midi.getCommand() == 0xb0 && key == 64) {
                    if (value >= 64) pedals |= 1 << channel;
                    else pedals &= ~(1 << channel);
                }
                dispatch(source -> SurgeControl.send(source, status, key, value, delay));
            }
        }
    }

    @Override public synchronized void releaseSoundingNotes() {
        super.releaseSoundingNotes();
        for (int channel = 0; channel < 16; channel++) {
            if ((pedals & (1 << channel)) == 0) continue;
            int status = 0xb0 | channel;
            dispatch(source -> SurgeControl.send(source, status, 64, 0, 50));
        }
        pedals = 0;
    }

    @Override public synchronized void stopAllKeys() {
        super.stopAllKeys();
        if (playing) dispatch(source -> SurgeControl.transport(source, 120, 0, false));
        playing = false;
    }
}
