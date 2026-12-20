package com.dfdyz.dpiano.client;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.audio.DussekSynth.Tone;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.Sound;
import net.minecraft.client.resources.sounds.TickableSoundInstance;
import net.minecraft.client.sounds.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.valueproviders.ConstantFloat;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.ywzj.midi.all.AllConfigs;
import org.ywzj.midi.audio.sound.MidiSound;
import org.ywzj.midi.entity.InstrumentEntity;
import java.util.concurrent.CompletableFuture;
import java.util.HashMap;
import java.util.UUID;

final class PianoSound implements TickableSoundInstance {
    private static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath(DussekPiano.MODID, "grand_a");
    private static final Sound SOUND = new Sound(ID, ConstantFloat.of(1), ConstantFloat.of(1), 1,
            Sound.Type.FILE, true, false, 16);
    private static final WeighedSoundEvents EVENTS = new WeighedSoundEvents(ID, null);
    static { EVENTS.addSound(SOUND); }

    final Entity source;
    record Note(UUID id, long delay, float volume) {}
    final HashMap<Integer, Note> notes = new HashMap<>();
    final PianoStream stream;
    private final boolean local;
    private boolean started;
    long lastInput = System.nanoTime();
    private float volume = 1;
    private Vec3 position = Vec3.ZERO;

    PianoSound(Entity source, boolean local, Tone tone) {
        this.source = source;
        this.local = local;
        stream = new PianoStream(local, tone, lidOpen());
    }

    private boolean lidOpen() {
        return !(source instanceof InstrumentEntity piano) || piano.isSwitchableOn();
    }

    static boolean inRange(Entity source, Entity listener) {
        double range = SOUND.getAttenuationDistance() * AllConfigs.common.soundDistanceMultiplier.get();
        return source.distanceToSqr(listener) < range * range;
    }

    void updateVolume() {
        // One PCM stream carries the whole chord. Keep the last gain during release.
        if (notes.isEmpty()) return;
        float peak = 0;
        for (Note note : notes.values()) peak = Math.max(peak, note.volume());
        volume = peak;
    }

    void update() {
        var mc = Minecraft.getInstance();
        if (source.isRemoved() || source.level() != mc.level || mc.player == null
                || !inRange(source, mc.player)) stream.close();
        stream.lidOpen = lidOpen();
        if (isStopped() || !stream.ready) return;
        if (!started) {
            tick();
            mc.getSoundManager().play(this);
            started = true;
        }
        if (!mc.getSoundManager().isActive(this)) stream.close();
    }

    @Override public CompletableFuture<AudioStream> getStream(SoundBufferLibrary buffers, Sound sound, boolean looping) {
        return CompletableFuture.completedFuture(stream);
    }
    @Override public ResourceLocation getLocation() { return ID; }
    @Override public WeighedSoundEvents resolve(SoundManager manager) { return EVENTS; }
    @Override public Sound getSound() { return SOUND; }
    @Override public SoundSource getSource() { return SoundSource.BLOCKS; }
    @Override public boolean isLooping() { return false; }
    @Override public boolean isRelative() { return local; }
    @Override public int getDelay() { return 0; }
    @Override public float getVolume() { return volume; }
    @Override public float getPitch() { return 1; }
    @Override public double getX() { return position.x; }
    @Override public double getY() { return position.y; }
    @Override public double getZ() { return position.z; }
    @Override public Attenuation getAttenuation() { return local ? Attenuation.NONE : Attenuation.LINEAR; }
    @Override public boolean isStopped() { return stream.closed; }
    @Override public void tick() {
        if (!local) {
            position = MidiSound.calRelativePos(source.position(), 1.0 / AllConfigs.common.soundDistanceMultiplier.get());
        }
    }
}
