package com.dfdyz.dpiano.client;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.EditPiano;
import com.dfdyz.dpiano.PianoProfile;
import com.dfdyz.dpiano.audio.DussekSynth.Tone;
import com.dfdyz.dpiano.audio.DussekSynth;
import com.dfdyz.dpiano.mixin.ApricityScreenAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.network.PacketDistributor;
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
    private static final Map<InstrumentEntity, PianoSound> PIANOS = new HashMap<>();
    public static boolean isDussek(ClavichordScreen screen) {
        return screen.receiver instanceof ToneReceiver;
    }

    // The concert UI only passes its variant to manual key presses. The MIDI player
    // and external devices use the receiver's own variant, reset by stopAllKeys().
    private static final class ToneReceiver extends ClavichordReceiver {
        private final UUID pianoId;
        private final PianoPreview preview = new PianoPreview();
        private volatile PianoProfile profile;
        private PianoProfile observed;
        private SettingsPanel panel;
        private long sendAfter;

        ToneReceiver(Instrument instrument, InstrumentEntity piano) {
            super(instrument, Minecraft.getInstance().player, piano.position());
            pianoId = piano.getUUID();
            profile = observed = piano.getData(DussekPiano.PROFILE);
        }

        void flush() {
            if (sendAfter == 0) return;
            sendAfter = 0;
            if (Minecraft.getInstance().getConnection() != null) PacketDistributor.sendToServer(new EditPiano(pianoId, profile));
        }

        void sync(InstrumentEntity piano) {
            var current = piano.getData(DussekPiano.PROFILE);
            if (current == observed) return;
            observed = current;
            if (sendAfter == 0 && !current.equals(profile)) {
                profile = current;
                if (panel != null) panel.restore(current);
            }
        }

        @Override public void playNote(int variant, int note, int velocity, int delay) {
            super.playNote(profile.tone().ordinal(), note, velocity, delay);
        }
    }

    public PianoClient(IEventBus bus) {
        bus.addListener(PianoClient::setup);
        NeoForge.EVENT_BUS.addListener(PianoPump::onPlay);
        NeoForge.EVENT_BUS.addListener(PianoClient::tick);
        NeoForge.EVENT_BUS.addListener(PianoClient::openInstrument);
        NeoForge.EVENT_BUS.addListener(PianoClient::bindTones);
        NeoForge.EVENT_BUS.addListener(PianoClient::renderPreview);
        NeoForge.EVENT_BUS.addListener((ScreenEvent.Closing event) -> {
            if (event.getScreen() instanceof ClavichordScreen screen && screen.receiver instanceof ToneReceiver receiver) {
                receiver.flush();
                receiver.panel = null;
                receiver.preview.detach();
            }
        });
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
    }

    static PianoSound soundFor(Entity source) {
        return PIANOS.get(source);
    }

    private static PianoProfile currentProfile(InstrumentEntity piano) {
        if (piano.getReceiver() instanceof ToneReceiver receiver) {
            receiver.sync(piano);
            return receiver.profile;
        }
        return piano.getData(DussekPiano.PROFILE);
    }

    private static PianoSound acquire(InstrumentEntity source) {
        if (!PIANOS.containsKey(source) && PIANOS.size() >= PianoStream.MAX_ENGINES) return null;
        var profile = currentProfile(source);
        var sound = PIANOS.computeIfAbsent(source, entity -> new PianoSound(entity, profile));
        sound.apply(profile);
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
        if (screen.receiver instanceof ToneReceiver) {
            ((ApricityScreenAccessor) screen).dussek$setTemplatePath("screens/ywzj_midi/dussek_piano.html");
        }
    }

    private static void renderPreview(ScreenEvent.Render.Post event) {
        if (event.getScreen() instanceof ClavichordScreen screen && screen.receiver instanceof ToneReceiver receiver
                && screen.getLinkedDocument() != null) {
            if (receiver.panel != null) receiver.panel.updateHelp();
            if (receiver.panel == null || !receiver.panel.visible) {
                receiver.preview.render(event.getGuiGraphics(), screen.getLinkedDocument().getViewport().renderScale(), event.getPartialTick());
            }
        }
    }

    private static void bindTones(ScreenEvent.Init.Post event) {
        if (!(event.getScreen() instanceof ClavichordScreen screen) || !(screen.receiver instanceof ToneReceiver receiver)) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || screen.getLinkedDocument() == null) return;
        if (!(mc.level.getEntity(screen.instrumentEntityId) instanceof InstrumentEntity source)) return;
        receiver.sync(source);
        var document = screen.getLinkedDocument();
        var select = document.getElementById("variant");
        if (select == null) return;
        PianoTheme.bind(document);
        receiver.preview.bind(document, source);
        // Option zero is the framework's placeholder, followed by raw (Grand A).
        var options = select.getOptions();
        for (Tone tone : Tone.values()) {
            int index = tone.ordinal() + 1;
            if (index < options.size()) options.get(index).setTextContent(tone.label);
        }
        if (receiver.panel != null && receiver.panel.document == document) return;
        receiver.panel = new SettingsPanel(document, receiver.profile, profile -> {
            receiver.profile = profile;
            // Coalesce slider drags. Closing the screen always sends the last edit immediately.
            receiver.sendAfter = System.nanoTime() + 150_000_000L;
            acquire(source);
        });
        acquire(source);
    }

    private static void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        long now = System.nanoTime();
        if (mc.screen instanceof ClavichordScreen screen && screen.receiver instanceof ToneReceiver receiver
                && receiver.sendAfter != 0 && now >= receiver.sendAfter) {
            receiver.flush();
        }
        PIANOS.values().removeIf(sound -> {
            sound.apply(currentProfile(sound.source));
            if (mc.screen instanceof ClavichordScreen screen && screen.instrumentEntityId == sound.source.getId()) {
                sound.lastInput = now;
                if (screen.receiver instanceof ToneReceiver receiver) {
                    PianoTheme.update(screen.getLinkedDocument(), sound);
                    if (receiver.panel != null) receiver.panel.tick(sound.stream);
                }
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
        if (!(mc.level.getEntity(note.instrumentEntityId) instanceof InstrumentEntity source)
                || !DussekPiano.GRAND_A.equals(source.getInstrumentId()) || source.isRemoved()
                || !PianoSound.inRange(source, mc.player)) return;
        var sound = acquire(source);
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
