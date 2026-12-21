package com.dfdyz.dpiano.client.conductor;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.client.command.ProfileCommands;
import com.dfdyz.dpiano.common.storage.ProfileFiles;
import com.dfdyz.dpiano.common.network.TrackEvent;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import net.neoforged.neoforge.network.PacketDistributor;
import java.util.UUID;
import java.io.IOException;
import java.nio.file.Files;
import net.minecraft.network.chat.Component;
import com.dfdyz.dpiano.client.audio.PianoSound;
import com.dfdyz.dpiano.client.audio.SurgeSync;
import com.dfdyz.dpiano.client.screen.SettingsPanel;
import com.dfdyz.dpiano.client.screen.TrackPianoScreen;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorScreen;
import com.dfdyz.dpiano.mixin.MidiReceiverAccessor;
import com.dfdyz.dpiano.registries.ModInstruments;
import com.sighs.apricityui.init.Element;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.resources.ResourceLocation;
import org.ywzj.midi.gui.screen.ConductorScreen;
import org.ywzj.midi.storage.ConductorConfig;
import org.ywzj.midi.instrument.Instrument;
import org.ywzj.midi.instrument.player.ConductorMidiPlayer;

public final class ConductorTracks {
    private static final List<Voice> voices = new ArrayList<>();
    private final ConductorScreen screen;
    private final ConductorMidiPlayer player;
    private final List<Instrument> instruments;
    private final Element select;
    private final Element button;
    private final Element files;
    private final Element upload;
    private final Element export;
    private List<Path> profiles = List.of();
    private boolean filesOpen;
    private Path song;
    private int index;

    private static final class Voice {
        final PianoSound sound;
        final ConductorMidiPlayer owner;
        final int index;
        final TrackSettings settings;
        Screen editor;
        boolean playing;
        long release;
        TrackEvent route;
        TrackReceiver receiver;
        long heartbeat;

        void endRelay() {
            if (route != null && Minecraft.getInstance().getConnection() != null) {
                PacketDistributor.sendToServer(route.event(TrackEvent.CLOSE, 0, 0, 0, 0));
            }
            route = null;
        }

        Voice(PianoSound sound, ConductorMidiPlayer owner, int index, TrackSettings settings) {
            this.sound = sound;
            this.owner = owner;
            this.index = index;
            this.settings = settings;
        }

        boolean finished() {
            if (sound.surge != null) sound.surge.sync.tick();
            else sound.apply(settings.piano);
            sound.update();
            if (editor != null && editor != Minecraft.getInstance().screen) {
                editor = null;
                settings.flush();
                if (sound.surge != null) sound.surge.captureTrack = true;
            }
            if (route != null && System.nanoTime() >= heartbeat) {
                PacketDistributor.sendToServer(route.event(TrackEvent.HEARTBEAT, 0, 0, 0, 0));
                heartbeat = System.nanoTime() + 4_000_000_000L;
            }
            if (sound.isStopped()) {
                endRelay();
                var mc = Minecraft.getInstance();
                if (sound.stream.failure != null && mc.player != null) {
                    mc.player.displayClientMessage(net.minecraft.network.chat.Component.literal(sound.stream.failure), true);
                }
                if (editor != null && mc.screen == editor) mc.tell(editor::onClose);
                return true;
            }
            if (playing && !owner.isPlaybackActive()) {
                endRelay();
                playing = false;
                release = System.nanoTime() + 1_500_000_000L;
            }
            if (playing || editor != null || sound.surge != null && sound.surge.captureTrack) return false;
            if (System.nanoTime() < release) return false;
            sound.stream.close();
            return true;
        }
    }

    public ConductorTracks(ConductorScreen screen, ConductorMidiPlayer player, List<Instrument> instruments, Runnable save) {
        this.screen = screen;
        this.player = player;
        this.instruments = instruments;
        var doc = screen.getLinkedDocument();
        for (String id : List.of("dp-track-settings", "dp-track-actions", "dp-track-files")) {
            var previous = doc.getElementById(id);
            if (previous != null) previous.remove();
        }
        select = doc.getElementById("instrument");
        button = doc.createElement("button");
        button.setAttribute("id", "dp-track-settings");
        button.setTextContent(SettingsPanel.tr("track_settings"));
        var editor = doc.getElementById("editor");
        var receivers = doc.querySelector(".receiver-panel");
        editor.insertBefore(button, receivers);
        var actions = doc.createElement("div");
        actions.setAttribute("id", "dp-track-actions");
        actions.setClassName("actions");
        export = doc.createElement("button");
        export.setAttribute("id", "dp-track-export");
        export.setTextContent(SettingsPanel.tr("export_profile"));
        export.addEventListener("click", e -> export());
        actions.appendChild(export);
        upload = doc.createElement("button");
        upload.setAttribute("id", "dp-track-upload");
        upload.setTextContent(SettingsPanel.tr("upload_profile"));
        upload.addEventListener("click", e -> listFiles());
        actions.appendChild(upload);
        editor.insertBefore(actions, receivers);
        files = editor.insertBefore(doc.createElement("select"), receivers);
        files.setAttribute("id", "dp-track-files");
        files.addEventListener("change", e -> {
            int choice = files.getSelectedIndex() - 1;
            if (choice < 0 || choice >= profiles.size() || !supported(selected())) return;
            var track = settings();
            var file = profiles.get(choice);
            save.run();
            track.whenReady(() -> {
                try {
                    track.upload(file);
                } catch (IOException failure) {
                    error(failure);
                }
            });
            showFiles(false);
        });
        select.addEventListener("change", event -> refresh());
        button.addEventListener("click", event -> Minecraft.getInstance().tell(() -> {
            if (Minecraft.getInstance().screen != screen || !supported(selected())) return;
            save.run();
            var settings = settings();
            settings.whenReady(() -> {
                if (Minecraft.getInstance().screen == screen && supported(selected()) && settings() == settings) edit(settings);
            });
        }));
    }

    private void error(IOException failure) {
        DussekPiano.LOGGER.warn("Track file operation failed", failure);
        Minecraft.getInstance().player.displayClientMessage(Component.translatable("message.dussek_piano.profile_error"), true);
    }

    private void export() {
        if (!supported(selected())) return;
        var track = settings();
        track.whenReady(() -> {
            var file = ProfileCommands.directory().resolve(track.id.toString());
            try {
                ProfileFiles.write(file, track.encode());
                Minecraft.getInstance().player.displayClientMessage(Component.translatable("message.dussek_piano.exported", file.toString()), false);
            } catch (IOException failure) {
                error(failure);
            }
        });
    }

    private void showFiles(boolean open) {
        filesOpen = open;
        files.setInlineStyleProperty("display", open ? "block" : "none");
    }

    private void listFiles() {
        if (!supported(selected())) return;
        if (filesOpen) {
            showFiles(false);
            return;
        }
        try {
            var directory = Files.createDirectories(ProfileCommands.directory());
            try (var entries = Files.list(directory)) {
                profiles = entries.filter(Files::isRegularFile).sorted().limit(256).toList();
            }
            files.replaceChildren();
            addOption(profiles.isEmpty() ? "config/lca_daw/profiles/" : SettingsPanel.tr("select_profile"));
            for (var file : profiles) addOption(file.getFileName().toString());
            files.setSelectedIndex(0);
            showFiles(true);
        } catch (IOException failure) {
            error(failure);
        }
    }

    private void addOption(String label) {
        var option = screen.getLinkedDocument().createElement("option");
        option.setAttribute("value", label);
        option.setTextContent(label);
        files.appendChild(option);
    }

    public void select(Path song, int index) {
        if (song != null && !song.equals(this.song)) {
            var config = ConductorConfig.get(song.getFileName().toString());
            if (config != null && config.getChannelUnits() != null) {
                var units = config.getChannelUnits();
                for (int i = 0; i < Math.min(units.size(), player.getChannels().size()); i++) {
                    var unit = units.get(i);
                    if (unit == null || unit.getPlayerNames().isEmpty()) continue;
                    var id = unit.getInstrumentIdAsResourceLocation();
                    if (supported(id)) TrackSettings.get(song, i, player.getChannels().get(i).instrumentName, ModInstruments.SURGE.equals(id));
                }
            }
        }
        this.song = song;
        this.index = index;
        refresh();
    }

    private ResourceLocation selected() {
        int choice = select.getSelectedIndex() - 1;
        if (song == null || choice < 0 || choice >= instruments.size()) return null;
        return instruments.get(choice).getInstrumentId();
    }

    private static boolean supported(ResourceLocation id) {
        return ModInstruments.SURGE.equals(id) || ModInstruments.GRAND_A.equals(id);
    }

    private void refresh() {
        boolean show = supported(selected());
        button.getClassList().toggle("hidden", !show);
        button.setInlineStyleProperty("display", show ? "block" : "none");
        showFiles(false);
        export.getParentElement().setInlineStyleProperty("display", show ? "flex" : "none");
        if (show) settings();
    }

    private TrackSettings settings() {
        return TrackSettings.get(song, index, player.getChannels().get(index).instrumentName, ModInstruments.SURGE.equals(selected()));
    }

    private void edit(TrackSettings settings) {
        boolean surge = settings.synth;
        var mc = Minecraft.getInstance();
        var voice = voices.stream().filter(v -> v.owner == player && v.playing && v.settings == settings
                && (v.sound.surge != null) == surge).findFirst().orElse(null);
        if (voice == null) {
            var sound = new PianoSound(mc.player, settings.piano, surge ? new SurgeSync(settings) : null);
            voice = new Voice(sound, player, index, settings);
            voices.add(voice);
        }
        voice.editor = surge ? new SurgeEditorScreen(screen, voice.sound.surge.controller)
                : new TrackPianoScreen(screen, voice.settings, voice.sound);
        mc.setScreen(voice.editor);
    }

    public void prepare(Path midi) {
        // A quick restart can overlap the release tails of all eight channels.
        voices.removeIf(v -> {
            if (v.owner != player || v.editor != null || v.sound.surge != null && v.sound.surge.captureTrack) return false;
            v.endRelay();
            v.sound.stream.close();
            return true;
        });
        for (int i = 0; i < player.getChannels().size(); i++) {
            var channel = player.getChannels().get(i);
            for (var entry : channel.getReceivers().entrySet()) {
                var original = entry.getValue();
                var access = (MidiReceiverAccessor) original;
                var instrument = access.dpiano$instrument();
                var id = instrument.getInstrumentId();
                if (!supported(id)) continue;
                var settings = TrackSettings.get(midi, i, channel.instrumentName, ModInstruments.SURGE.equals(id));
                settings.whenReady(settings::persistDefault);
                var entity = original.getPlayer().level().getEntity(access.dpiano$entity());
                var origin = entity instanceof org.ywzj.midi.entity.InstrumentEntity ? entity : original.getPlayer();
                var sound = new PianoSound(origin, settings.piano,
                        ModInstruments.SURGE.equals(id) ? new SurgeSync(settings) : null);
                var voice = new Voice(sound, player, i, settings);
                voice.playing = true;
                voices.add(voice);
                int count = channel.getReceivers().size();
                int preset = settings.synth ? SurgeProfile.factoryIds().indexOf(settings.surge.patchId()) : -1;
                voice.route = TrackEvent.open(UUID.randomUUID(), original.getPlayer().getId(), access.dpiano$entity(),
                        settings.key, settings.synth, preset, count);
                PacketDistributor.sendToServer(voice.route);
                voice.heartbeat = System.nanoTime() + 4_000_000_000L;
                voice.receiver = new TrackReceiver(instrument, original.getPlayer(), sound, access.dpiano$entity(), count, voice.route);
                entry.setValue(voice.receiver);
            }
        }
    }

    public static PianoSound soundFor(int index) {
        return voices.stream().filter(v -> v.index == index).map(v -> v.sound).findFirst().orElse(null);
    }

    public static void tick() {
        RemoteTracks.tick();
        voices.removeIf(Voice::finished);
        for (var voice : voices) {
            if (!voice.playing) continue;
            long target = 0;
            for (var peer : voices) {
                if (peer.playing && peer.owner == voice.owner) target = Math.max(target, peer.sound.stream.queueLatency());
            }
            voice.receiver.targetLatency = target;
        }
    }
    public static void clear() {
        voices.forEach(v -> v.sound.stream.close());
        voices.clear();
        TrackSettings.clear();
        RemoteTracks.clear();
    }
}
