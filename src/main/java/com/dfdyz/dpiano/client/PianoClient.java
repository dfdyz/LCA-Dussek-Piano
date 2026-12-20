package com.dfdyz.dpiano.client;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.audio.DussekSynth;
import com.dfdyz.dpiano.audio.DussekSynth.Tone;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import org.lwjgl.glfw.GLFW;
import org.ywzj.midi.all.AllInstruments;
import org.ywzj.midi.entity.InstrumentEntity;
import org.ywzj.midi.gui.screen.ClavichordScreen;
import org.ywzj.midi.instrument.Instrument;
import org.ywzj.midi.instrument.receiver.ClavichordReceiver;
import org.ywzj.midi.network.message.CPlayNote;
import org.ywzj.midi.util.MidiUtils;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Mod(value = DussekPiano.MODID, dist = Dist.CLIENT)
public class PianoClient {
    private static final KeyMapping OPEN = new KeyMapping("key.dussek_piano.open", GLFW.GLFW_KEY_F8, "key.categories.misc");
    private static final Map<Entity, PianoSound> PIANOS = new HashMap<>();
    private static PersonalScreen personal;

    // Only the F8 receiver follows the performer. Keep the registered instrument stationary.
    private static final class PersonalScreen extends ClavichordScreen {
        PersonalScreen(Instrument instrument) {
            super(new Instrument(instrument.getData()) {
                @Override public Boolean isPortable() { return true; }
            }, Minecraft.getInstance().player.blockPosition(), instrument.getData().getName());
            receiver = new ToneReceiver(this.instrument, Minecraft.getInstance().player);
        }

        void dispose() {
            midiPlayer.stopPlay();
            closeMidiReceiver();
        }
    }

    // The concert UI only passes its variant to manual key presses. The MIDI player
    // and external devices use the receiver's own variant, reset by stopAllKeys().
    private static final class ToneReceiver extends ClavichordReceiver {
        private volatile Tone selected = Tone.GRAND_A;

        ToneReceiver(Instrument instrument, Entity source) {
            super(instrument, Minecraft.getInstance().player, source.position());
        }

        @Override public void playNote(int variant, int note, int velocity, int delay) {
            super.playNote(selected.ordinal(), note, velocity, delay);
        }
    }

    public PianoClient(IEventBus bus) {
        bus.addListener(PianoClient::setup);
        bus.addListener((RegisterKeyMappingsEvent event) -> event.register(OPEN));
        NeoForge.EVENT_BUS.addListener(PianoPump::onPlay);
        NeoForge.EVENT_BUS.addListener(PianoClient::tick);
        NeoForge.EVENT_BUS.addListener(PianoClient::openInstrument);
        NeoForge.EVENT_BUS.addListener(PianoClient::bindTones);
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut event) -> clear());
        NeoForge.EVENT_BUS.addListener((GameShuttingDownEvent event) -> clear());
        NeoForge.EVENT_BUS.addListener((LevelEvent.Unload event) -> {
            if (event.getLevel().isClientSide()) clear();
        });
    }

    private static void setup(FMLClientSetupEvent event) {
        long start = System.nanoTime();
        try {
            DussekSynth.initialize(FMLPaths.CONFIGDIR.get());
            try (var synth = new DussekSynth()) {
                synth.midi(0, 0x90, 60, 80);
                synth.render(DussekSynth.BLOCK);
                synth.midi(0, 0x80, 60, 64);
                synth.render(DussekSynth.BLOCK);
            }
        } catch (IOException | LinkageError error) {
            throw new IllegalStateException("Failed to load and warm up Dussek Grand A", error);
        }
        DussekPiano.LOGGER.info("Dussek Grand A warmed up and released in {} ms", (System.nanoTime() - start) / 1_000_000);
    }

    private static void clear() {
        PIANOS.values().forEach(sound -> sound.stream.close());
        PIANOS.clear();
        if (personal != null) personal.dispose();
        personal = null;
    }

    static PianoSound soundFor(Entity source) {
        return PIANOS.get(source);
    }

    private static PianoSound acquire(Entity source, Tone tone) {
        if (!PIANOS.containsKey(source) && PIANOS.size() >= PianoStream.MAX_ENGINES) return null;
        var sound = PIANOS.computeIfAbsent(source, entity -> new PianoSound(entity, entity == Minecraft.getInstance().player, tone));
        if (sound.stream.select(tone)) sound.notes.clear();
        return sound;
    }

    private static void openInstrument(ScreenEvent.Opening event) {
        var mc = Minecraft.getInstance();
        if (mc.level == null || !(event.getScreen() instanceof ClavichordScreen screen)) return;
        if (mc.level.getEntity(screen.instrumentEntityId) instanceof InstrumentEntity piano
                && DussekPiano.GRAND_A.equals(piano.getInstrumentId()) && !(screen.receiver instanceof ToneReceiver)) {
            screen.receiver = new ToneReceiver(AllInstruments.fromId(DussekPiano.GRAND_A), piano);
            piano.setReceiver(screen.receiver);
        }
    }

    private static void bindTones(ScreenEvent.Init.Post event) {
        if (!(event.getScreen() instanceof ClavichordScreen screen) || !(screen.receiver instanceof ToneReceiver receiver)) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || screen.getLinkedDocument() == null) return;
        Entity source = screen == personal ? mc.player : mc.level.getEntity(screen.instrumentEntityId);
        if (source == null) return;
        var select = screen.getLinkedDocument().getElementById("variant");
        if (select == null) return;
        // Option zero is the framework's placeholder, followed by raw (Grand A).
        var options = select.getOptions();
        for (Tone tone : Tone.values()) {
            int index = tone.ordinal() + 1;
            if (index < options.size()) options.get(index).setTextContent(tone.label);
        }
        acquire(source, receiver.selected);
        select.addEventListener("change", change -> {
            receiver.selected = Tone.fromVariant(select.getSelectedIndex() - 1);
            acquire(source, receiver.selected);
        });
    }

    private static void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        while (OPEN.consumeClick()) {
            if (mc.screen != null || mc.player == null) continue;
            var instrument = AllInstruments.fromId(DussekPiano.GRAND_A);
            if (instrument == null) continue;
            if (personal == null || personal.receiver.getPlayer() != mc.player) {
                if (personal != null) personal.dispose();
                personal = new PersonalScreen(instrument);
            }
            personal.pos = mc.player.position();
            mc.setScreen(personal);
        }
        long now = System.nanoTime();
        PIANOS.values().removeIf(sound -> {
            if (mc.screen instanceof ClavichordScreen screen && (screen == personal
                    ? sound.source == mc.player : screen.instrumentEntityId == sound.source.getId())) {
                sound.lastInput = now;
            }
            long timeout = sound.notes.isEmpty() ? 6_000_000_000L : 60_000_000_000L;
            if (now - sound.lastInput > timeout) sound.stream.close();
            sound.update();
            return sound.isStopped();
        });
    }

    public static void press(CPlayNote note) {
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || note.note < 21 || note.note > 108 || note.velocity <= 0) return;
        Entity source = mc.level.getEntity(note.instrumentEntityId >= 0 ? note.instrumentEntityId : note.performerId);
        if (source == null || source.isRemoved() || !PianoSound.inRange(source, mc.player)) return;
        var sound = acquire(source, Tone.fromVariant(note.variantId));
        if (sound == null) return;
        float volume = MidiUtils.velocityVolume(note.velocity) / Math.max(1, note.performerCount);
        sound.lastInput = System.nanoTime();
        long delay = Math.clamp(note.delay, 0, 1000) * 1_000_000L;
        // A retrigger replaces the previous owner of this key, including sustained notes.
        sound.notes.put(note.note, new PianoSound.Note(note.uuid, delay, volume));
        sound.updateVolume();
        sound.stream.enqueue(sound.lastInput + delay, 0x90, note.note, Math.min(127, note.velocity));
    }

    public static boolean stop(UUID id) {
        for (var sound : PIANOS.values()) {
            var notes = sound.notes.entrySet().iterator();
            while (notes.hasNext()) {
                var entry = notes.next();
                if (!entry.getValue().id().equals(id)) continue;
                sound.lastInput = System.nanoTime();
                sound.stream.enqueue(sound.lastInput + entry.getValue().delay(), 0x80, entry.getKey(), 0);
                notes.remove();
                sound.updateVolume();
                return true;
            }
        }
        return false;
    }
}
