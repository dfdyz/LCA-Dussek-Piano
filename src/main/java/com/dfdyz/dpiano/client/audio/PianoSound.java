package com.dfdyz.dpiano.client.audio;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.component.PianoProfile;
import com.dfdyz.dpiano.registries.ModInstruments;
import java.util.HashMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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

public final class PianoSound {
    private static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath(DussekPiano.MODID, "grand_a");
    private static final Sound SOUND = new Sound(ID, ConstantFloat.of(1), ConstantFloat.of(1), 1,
            Sound.Type.FILE, true, false, 16);
    private static final WeighedSoundEvents EVENTS = new WeighedSoundEvents(ID, null);
    static { EVENTS.addSound(SOUND); }

    public final Entity source;
    public record Note(UUID id, long delay, float volume) {}
    public final HashMap<Integer, Note> notes = new HashMap<>();
    public final PianoStream stream;
    public final SurgeSession surge;
    private final boolean followLid;
    private Output output;
    public long lastInput = System.nanoTime();
    private float volume = 1;
    private Vec3 position = Vec3.ZERO;

    public PianoSound(InstrumentEntity source, PianoProfile profile) {
        this(source, profile, ModInstruments.SURGE.equals(source.getInstrumentId()) ? new SurgeSync(source) : null, true);
    }

    public PianoSound(Entity source, PianoProfile profile, SurgeSync sync) {
        this(source, profile, sync, false);
    }

    private PianoSound(Entity source, PianoProfile profile, SurgeSync sync, boolean followLid) {
        this.followLid = followLid;
        this.source = source;
        surge = sync == null ? null : new SurgeSession(sync);
        stream = new PianoStream(profile.tone(), lidOpen(), profile.settings(), surge);
        if (surge != null) surge.stream = stream;
    }

    public void apply(PianoProfile profile) {
        if (surge != null) return;
        stream.settings = profile.settings();
        if (stream.select(profile.tone())) notes.clear();
    }

    public static boolean inRange(Entity source, Entity listener) {
        double range = SOUND.getAttenuationDistance() * AllConfigs.common.soundDistanceMultiplier.get();
        return source.distanceToSqr(listener) < range * range;
    }

    public void setPerformerCount(int count) { volume = 1f / Math.max(1, count); }

    public void updateVolume() {
        // One PCM stream carries the whole chord. Keep the last gain during release.
        if (notes.isEmpty()) return;
        float peak = 0;
        for (Note note : notes.values()) peak = Math.max(peak, note.volume());
        volume = peak;
    }

    private boolean lidOpen() {
        return !followLid || !(source instanceof InstrumentEntity piano) || !ModInstruments.GRAND_A.equals(piano.getInstrumentId()) || piano.isSwitchableOn();
    }

    public void update() {
        var mc = Minecraft.getInstance();
        if (source.isRemoved() || source.level() != mc.level || mc.player == null
                || !inRange(source, mc.player)) stream.close();
        stream.lidOpen = lidOpen();
        if (isStopped() || !stream.ready) return;
        boolean stereo = surge != null && surge.stereo;
        if (output == null || output.stereo != stereo) {
            Output previous = output;
            output = new Output(stereo);
            if (previous != null) mc.getSoundManager().stop(previous);
            output.tick();
            mc.getSoundManager().play(output);
        }
        if (!mc.getSoundManager().isActive(output)) stream.close();
    }

    public boolean isStopped() { return stream.closed; }
    public boolean isActive() { return output != null && Minecraft.getInstance().getSoundManager().isActive(output); }
    public float getVolume() { return volume; }
    public Sound getSound() { return SOUND; }
    public double getX() { return position.x; }
    public double getY() { return position.y; }
    public double getZ() { return position.z; }

    public final class Output implements TickableSoundInstance {
        private final boolean stereo;
        private final AudioStream audio;

        Output(boolean stereo) {
            this.stereo = stereo;
            this.audio = stream.attach(stereo);
        }

        @Override public CompletableFuture<AudioStream> getStream(SoundBufferLibrary buffers, Sound sound, boolean looping) {
            return CompletableFuture.completedFuture(audio);
        }
        @Override public ResourceLocation getLocation() { return ID; }
        @Override public WeighedSoundEvents resolve(SoundManager manager) { return EVENTS; }
        @Override public Sound getSound() { return SOUND; }
        @Override public SoundSource getSource() { return SoundSource.BLOCKS; }
        @Override public boolean isLooping() { return false; }
        @Override public boolean isRelative() { return stereo; }
        @Override public int getDelay() { return 0; }
        @Override public float getVolume() { return volume; }
        @Override public float getPitch() { return 1; }
        @Override public double getX() { return position.x; }
        @Override public double getY() { return position.y; }
        @Override public double getZ() { return position.z; }
        @Override public Attenuation getAttenuation() { return stereo ? Attenuation.NONE : Attenuation.LINEAR; }
        @Override public boolean isStopped() { return stream.closed || output != this; }
        @Override public void tick() {
            position = stereo ? Vec3.ZERO : MidiSound.calRelativePos(source.position(), 1.0 / AllConfigs.common.soundDistanceMultiplier.get());
        }
    }
}
