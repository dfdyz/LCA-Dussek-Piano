package com.dfdyz.dpiano.common.network;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.client.conductor.RemoteTracks;
import com.dfdyz.dpiano.common.component.PianoProfile;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import com.dfdyz.dpiano.common.storage.ProfileFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.ywzj.midi.entity.InstrumentEntity;

/** YWZJ note packets have no part identity. Route concert events by playback voice instead. */
public record TrackEvent(UUID voice, int status, int a, int b, double bpm, double ppq,
                         UUID key, boolean surge, int preset, int count, byte[] profile) implements CustomPacketPayload {
    private static final Type<TrackEvent> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(DussekPiano.MODID, "track_event"));
    public static final int OPEN = 0, CLOSE = 1, CLOCK = 2, RELEASE = 3, HEARTBEAT = 4;
    private static final Map<ServerPlayer, Session> SESSIONS = new WeakHashMap<>();
    private static final byte[] EMPTY = new byte[0];

    public static TrackEvent open(UUID voice, int performer, int entity, UUID key, boolean surge, int preset, int count) {
        return new TrackEvent(voice, OPEN, performer, entity, 0, 0, key, surge, preset, count, EMPTY);
    }

    public TrackEvent event(int status, int a, int b, double bpm, double ppq) {
        return new TrackEvent(voice, status, a, b, bpm, ppq, null, false, 0, 0, EMPTY);
    }

    @Override public Type<TrackEvent> type() { return TYPE; }

    public static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("1").playBidirectional(TYPE, StreamCodec.ofMember(TrackEvent::write, TrackEvent::read), TrackEvent::receive);
    }

    private void write(FriendlyByteBuf buf) {
        buf.writeUUID(voice);
        buf.writeByte(status);
        if (status == OPEN) {
            buf.writeVarInt(a);
            buf.writeVarInt(b);
            buf.writeUUID(key);
            buf.writeBoolean(surge);
            buf.writeVarInt(preset);
            buf.writeVarInt(count);
            buf.writeByteArray(profile);
        } else if (status == CLOCK) {
            buf.writeDouble(bpm);
            buf.writeDouble(ppq);
        } else if (status >= 128) {
            buf.writeByte(a);
            buf.writeByte(b);
        }
    }

    private static TrackEvent read(FriendlyByteBuf buf) {
        UUID voice = buf.readUUID();
        int status = buf.readUnsignedByte();
        if (status == OPEN) return new TrackEvent(voice, status, buf.readVarInt(), buf.readVarInt(), 0, 0,
                buf.readUUID(), buf.readBoolean(), buf.readVarInt(), buf.readVarInt(), buf.readByteArray(ProfileFiles.LIMIT));
        int a = status >= 128 ? buf.readUnsignedByte() : 0;
        int b = status >= 128 ? buf.readUnsignedByte() : 0;
        double bpm = status == CLOCK ? buf.readDouble() : 0;
        double ppq = status == CLOCK ? buf.readDouble() : 0;
        return new TrackEvent(voice, status, a, b, bpm, ppq, null, false, 0, 0, EMPTY);
    }

    private static final class Session {
        final Map<UUID, Route> routes = new HashMap<>();
        int tick, events, opens;
    }

    private static final class Route {
        TrackEvent header;
        SurgeProfile patch;
        final Set<UUID> listeners = new HashSet<>();
        int lastTick;

        Route(TrackEvent header, Object profile) {
            this.header = header;
            patch = profile instanceof SurgeProfile surge ? surge : null;
        }
    }

    static void refresh(ServerPlayer player, UUID id, Object profile) {
        var session = SESSIONS.get(player);
        if (session == null) return;
        for (var route : session.routes.values()) {
            var old = route.header;
            if (!old.key.equals(id)) continue;
            route.header = new TrackEvent(old.voice, OPEN, old.a, old.b, 0, 0, id, old.surge,
                    old.preset, old.count, ProfileFiles.encode(profile));
            route.patch = profile instanceof SurgeProfile patch ? patch : null;
            for (var listener : player.serverLevel().players()) {
                if (!route.listeners.contains(listener.getUUID())) continue;
                if (route.patch != null) SurgeWaveTransfer.allowTrack(listener, route.patch);
                PacketDistributor.sendToPlayer(listener, route.header);
            }
        }
    }

    private void receive(IPayloadContext context) {
        try {
            if (context.player() instanceof ServerPlayer player) relay(player);
            else RemoteTracks.receive(this);
        } catch (IOException failure) {
            DussekPiano.LOGGER.warn("Cannot open conductor voice {}", voice, failure);
        }
    }

    private void relay(ServerPlayer player) throws IOException {
        var level = player.serverLevel();
        var session = SESSIONS.computeIfAbsent(player, ignored -> new Session());
        if (session.tick != player.tickCount) {
            session.tick = player.tickCount;
            session.events = 0;
            session.opens = 0;
            session.routes.values().removeIf(route -> session.tick - route.lastTick > 300);
        }
        if (++session.events > 1024 || !player.isAlive() || player.isSpectator()) return;
        if (status == OPEN) {
            if (profile.length != 0 || ++session.opens > 16 || session.routes.size() >= 16 || session.routes.containsKey(voice)) return;
            if (!(level.getEntity(a) instanceof LivingEntity performer) || player.distanceToSqr(performer) > 4096) return;
            if (b != -1 && (!(level.getEntity(b) instanceof InstrumentEntity entity) || performer.distanceToSqr(entity) >= 9)) return;
            var id = ProfileTransfer.trackId(player.getUUID(), key, surge);
            var file = ProfileFiles.path(ProfileFiles.root(level.getServer()), id, surge);
            Object data = PianoProfile.DEFAULT;
            if (Files.exists(file)) data = ProfileFiles.read(file, surge);
            else if (surge) {
                var ids = SurgeProfile.factoryIds();
                data = preset >= 0 && preset < ids.size() ? SurgeProfile.DEFAULT.update(UUID.randomUUID(),
                        ids.get(preset), 1, 16, List.of()) : SurgeProfile.DEFAULT;
            }
            var remote = UUID.randomUUID();
            session.routes.put(voice, new Route(new TrackEvent(remote, OPEN, a, b, 0, 0, id, surge, preset,
                    Math.clamp(count, 1, 64), ProfileFiles.encode(data)), data));
        } else if (status == CLOCK) {
            if (!Double.isFinite(bpm) || bpm < 20 || bpm > 400 || !Double.isFinite(ppq)) return;
        } else if (status > HEARTBEAT && (status < 128 || status >= 240 || (status & 240) == 192 || a > 127 || b > 127)) return;
        var route = session.routes.get(voice);
        if (route == null) return;
        route.lastTick = session.tick;
        if (status == CLOSE) session.routes.remove(voice);
        var header = route.header;
        var performer = level.getEntity(header.a);
        var origin = header.b == -1 ? performer : level.getEntity(header.b);
        double range = Math.min(64, 16 * org.ywzj.midi.all.AllConfigs.common.soundDistanceMultiplier.get());
        var message = header.event(status, a, b, bpm, ppq);
        for (var listener : level.players()) {
            if (listener == player) continue;
            if (performer == null || origin == null || listener.distanceToSqr(origin) >= range * range || status == CLOSE) {
                if (route.listeners.remove(listener.getUUID())) PacketDistributor.sendToPlayer(listener, header.event(CLOSE, 0, 0, 0, 0));
                continue;
            }
            if (route.listeners.add(listener.getUUID())) {
                if (route.patch != null) SurgeWaveTransfer.allowTrack(listener, route.patch);
                PacketDistributor.sendToPlayer(listener, header);
            }
            if (status != OPEN) PacketDistributor.sendToPlayer(listener, message);
        }
    }
}
