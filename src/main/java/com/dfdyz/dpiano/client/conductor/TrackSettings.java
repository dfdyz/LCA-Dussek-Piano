package com.dfdyz.dpiano.client.conductor;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.component.PianoProfile;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import com.dfdyz.dpiano.common.network.ProfileTransfer;
import com.dfdyz.dpiano.common.network.SurgeWaveTransfer;
import com.dfdyz.dpiano.common.network.TrackEvent;
import java.util.Set;
import com.dfdyz.dpiano.common.storage.ProfileFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.network.PacketDistributor;

/** The playback receiver and nearby keyboard are transient. A part owns its settings. */
public final class TrackSettings {
    private static final Map<UUID, TrackSettings> TRACKS = new HashMap<>();
    private static final int MAX_RAW = 16 << 20;
    final UUID key;
    final UUID id;
    final boolean synth;
    private final Path local;
    private final Path snapshot;
    private Set<String> storedWaves = Set.of();
    private boolean writable;
    private boolean dirty;
    private final ArrayDeque<Runnable> onReady = new ArrayDeque<>();
    private boolean missing;
    boolean ready;
    public PianoProfile piano = PianoProfile.DEFAULT;
    public volatile SurgeProfile surge = SurgeProfile.DEFAULT;
    public volatile byte[] raw;

    public static UUID key(Path song, int index, String name, boolean surge) {
        String identity = song.getFileName() + "\n" + index + "\n" + surge + "\n" + name;
        return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
    }

    static TrackSettings get(Path song, int index, String name, boolean surge) {
        UUID key = key(song, index, name, surge);
        var settings = TRACKS.get(key);
        if (settings == null) {
            settings = new TrackSettings(key, name, surge);
            TRACKS.put(key, settings);
            PacketDistributor.sendToServer(new ProfileTransfer(key, true, surge, new byte[0]));
        }
        return settings;
    }

    TrackSettings(TrackEvent event) throws IOException {
        key = id = event.key();
        synth = event.surge();
        local = snapshot = null;
        refresh(event);
        ready = true;
    }

    private TrackSettings(UUID key, String name, boolean synth) {
        this.key = key;
        this.synth = synth;
        var mc = Minecraft.getInstance();
        id = ProfileTransfer.trackId(mc.player.getUUID(), key, synth);
        var server = mc.getSingleplayerServer();
        String address = mc.getCurrentServer() == null ? "local" : mc.getCurrentServer().ip;
        Path root = server == null ? FMLPaths.CONFIGDIR.get().resolve("lca_daw/local")
                .resolve(UUID.nameUUIDFromBytes(address.getBytes(StandardCharsets.UTF_8)).toString()) : ProfileFiles.root(server);
        local = ProfileFiles.path(root, id, synth);
        snapshot = root.resolve("surge_local").resolve(id.toString());
        if (synth && name != null) {
            var matches = SurgeProfile.factoryIds().stream().filter(path ->
                    path.substring(path.lastIndexOf('/') + 1).equalsIgnoreCase(name.strip() + ".fxp")).limit(2).toList();
            if (matches.size() == 1) surge = surge.update(UUID.randomUUID(), matches.getFirst(),
                    surge.volume(), surge.polyphony(), List.of());
        }
    }

    public static void receive(ProfileTransfer reply) throws IOException {
        var settings = TRACKS.get(reply.key());
        if (settings == null || settings.synth != reply.surge() || settings.ready) return;
        settings.writable = reply.writable();
        settings.missing = reply.bytes().length == 0;
        try {
            if (!settings.writable && Minecraft.getInstance().getSingleplayerServer() == null && Files.isRegularFile(settings.local)) {
                settings.set(ProfileFiles.read(settings.local, settings.synth));
            } else if (reply.bytes().length > 0) {
                settings.set(ProfileFiles.decode(reply.bytes(), settings.synth));
                if (settings.synth) {
                    settings.storedWaves = settings.surge.waveHashes();
                    SurgeWaveTransfer.requestTrack(settings.surge);
                }
            }
            if (settings.synth && Files.isRegularFile(settings.snapshot) && Files.size(settings.snapshot) <= MAX_RAW) {
                settings.raw = Files.readAllBytes(settings.snapshot);
            }
        } finally {
            settings.ready = true;
            while (!settings.onReady.isEmpty()) settings.onReady.remove().run();
        }
    }

    void refresh(TrackEvent event) throws IOException {
        if (!id.equals(event.key()) || synth != event.surge()) return;
        set(ProfileFiles.decode(event.profile(), synth));
        if (synth) SurgeWaveTransfer.requestTrack(surge);
    }

    void whenReady(Runnable action) {
        if (ready) action.run();
        else onReady.add(action);
    }

    void persistDefault() {
        if (writable && missing) save();
    }

    private void set(Object value) {
        if (synth) surge = (SurgeProfile) value;
        else piano = (PianoProfile) value;
    }

    byte[] encode() { return ProfileFiles.encode(synth ? surge : piano); }

    void upload(Path file) throws IOException {
        if (!writable) {
            Minecraft.getInstance().player.displayClientMessage(Component.translatable("message.dussek_piano.upload_denied"), true);
            return;
        }
        set(ProfileFiles.read(file, synth));
        raw = null;
        save();
    }

    public void save() {
        if (!ready) return;
        try {
            if (synth && raw == null) Files.deleteIfExists(snapshot);
            if (writable) {
                var waves = synth ? surge.waveHashes() : Set.<String>of();
                for (String hash : waves) {
                    if (!storedWaves.contains(hash)) SurgeWaveTransfer.uploadTrack(hash);
                }
                PacketDistributor.sendToServer(new ProfileTransfer(key, true, synth, encode()));
                storedWaves = waves;
            } else if (Minecraft.getInstance().getSingleplayerServer() == null) ProfileFiles.write(local, encode());
            missing = false;
            dirty = false;
        } catch (IOException | RuntimeException error) {
            DussekPiano.LOGGER.warn("Cannot save track {}", id, error);
            Minecraft.getInstance().player.displayClientMessage(Component.translatable("message.dussek_piano.profile_error"), true);
        }
    }

    public void saveRaw(byte[] data) {
        if (data.length > MAX_RAW) throw new IllegalArgumentException("Patch too large");
        raw = data;
        Minecraft.getInstance().tell(() -> {
            if (raw != data || TRACKS.get(key) != this) return;
            try {
                ProfileFiles.write(snapshot, data);
            } catch (IOException error) {
                DussekPiano.LOGGER.warn("Cannot save local patch {}", id, error);
            }
        });
    }

    public void changed() { dirty = true; }
    public void flush() { if (dirty) save(); }
    static void clear() { TRACKS.clear(); }
}
