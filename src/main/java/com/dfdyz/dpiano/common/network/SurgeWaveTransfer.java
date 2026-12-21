package com.dfdyz.dpiano.common.network;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.config.UploadPolicy;
import com.dfdyz.dpiano.common.component.SurgeEdit;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import com.dfdyz.dpiano.registries.ModAttachments;
import com.dfdyz.dpiano.registries.ModComponents;
import com.dfdyz.dpiano.registries.ModInstruments;
import com.dfdyz.dpiano.registries.ModItems;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.ywzj.midi.entity.InstrumentEntity;

/** Ordered Minecraft packets allow one in-progress upload per player. An empty packet requests a download. */
public record SurgeWaveTransfer(UUID entity, String key, int total, int offset, byte[] bytes) implements CustomPacketPayload {
    private static final Type<SurgeWaveTransfer> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(DussekPiano.MODID, "surge_wave"));
    private static final UUID TRACK = new UUID(0, 0);
    private static final int CHUNK = 24 * 1024;
    // Logical sides can share one JVM and assign the same numeric entity ID to both players.
    private static final Map<Player, Session> CLIENT = new WeakHashMap<>();
    private static final Map<Player, Session> SERVER = new WeakHashMap<>();

    private static Session session(Player player) {
        var sessions = player instanceof ServerPlayer ? SERVER : CLIENT;
        return sessions.computeIfAbsent(player, ignored -> new Session());
    }

    public static void expire(PlayerTickEvent.Post event) {
        Player player = event.getEntity();
        if (player.tickCount % 20 != 0) return;
        var sessions = player instanceof ServerPlayer ? SERVER : CLIENT;
        Session session = sessions.get(player);
        if (session == null) return;
        if (player.tickCount - session.started > 600) session.data = null;
        if (session.card != null && player.tickCount - session.card.started > 600) session.card = null;
        session.grants.values().removeIf(expiry -> expiry < player.tickCount);
        if (session.grants.isEmpty() && session.data == null && session.card == null && player.tickCount - session.window > 100) sessions.remove(player);
    }

    @Override public Type<SurgeWaveTransfer> type() { return TYPE; }

    public static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("1").playBidirectional(TYPE, StreamCodec.ofMember(SurgeWaveTransfer::write, SurgeWaveTransfer::read),
                SurgeWaveTransfer::receive);
    }

    private void write(FriendlyByteBuf buf) {
        buf.writeUUID(entity);
        buf.writeUtf(key, 64);
        buf.writeVarInt(total);
        buf.writeVarInt(offset);
        buf.writeByteArray(bytes);
    }

    private static SurgeWaveTransfer read(FriendlyByteBuf buf) {
        return new SurgeWaveTransfer(buf.readUUID(), buf.readUtf(64), buf.readVarInt(), buf.readVarInt(), buf.readByteArray(CHUNK));
    }

    static void allowTrack(ServerPlayer player, SurgeProfile patch) {
        var hashes = patch.waveHashes();
        if (hashes.isEmpty()) return;
        var session = session(player);
        session.grants.entrySet().removeIf(entry -> player.tickCount > entry.getValue());
        if (session.grants.size() < 128) {
            for (String hash : hashes) session.grants.put(hash, player.tickCount + 200);
        }
    }

    public static void requestTrack(SurgeProfile patch) {
        for (String hash : patch.waveHashes()) {
            if (!SurgeWaveCache.contains(hash)) {
                PacketDistributor.sendToServer(new SurgeWaveTransfer(TRACK, hash, 0, 0, new byte[0]));
            }
        }
    }

    public static void uploadTrack(String hash) throws IOException {
        send(TRACK, hash, SurgeWaveCache.fromCardCache(hash), PacketDistributor::sendToServer);
    }

    public static void request(InstrumentEntity source, String key) {
        PacketDistributor.sendToServer(new SurgeWaveTransfer(source.getUUID(), key, 0, 0, new byte[0]));
    }

    public static void upload(InstrumentEntity source, String key, byte[] data) {
        send(source.getUUID(), key, data, PacketDistributor::sendToServer);
    }

    private static void send(UUID entity, String key, byte[] data, Consumer<SurgeWaveTransfer> send) {
        for (int start = 0; start < data.length; start += CHUNK) {
            byte[] bytes = Arrays.copyOfRange(data, start, Math.min(data.length, start + CHUNK));
            send.accept(new SurgeWaveTransfer(entity, key, data.length, start, bytes));
        }
    }

    private static Path directory(ServerLevel level) {
        return level.getServer().getWorldPath(LevelResource.ROOT).resolve("data/dussek_piano/surge");
    }

    static boolean available(ServerLevel level, SurgeProfile profile) {
        return profile.waveHashes().stream().allMatch(key -> exists(directory(level).resolve(key)));
    }

    private static boolean exists(Path file) {
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
    }

    private record Card(UUID source, UUID profile, UUID previous, int started) {
        SurgeProfile held(Player player, UUID entity) {
            if (!source.equals(entity) || player.tickCount - started > 600
                    || !player.getMainHandItem().is(ModItems.TUNING_TOOL.get())
                    || !player.getOffhandItem().is(ModItems.PARAMETER_CARD.get())) return null;
            var data = player.getOffhandItem().get(ModComponents.SURGE_CARD.get());
            return data != null && profile.equals(data.token()) ? data : null;
        }
    }

    public static void authorizeCard(Player player, InstrumentEntity source) {
        var card = player.getOffhandItem().get(ModComponents.SURGE_CARD.get());
        if (card == null) return;
        var session = session(player);
        session.card = new Card(source.getUUID(), card.token(), source.getData(ModAttachments.SURGE_PROFILE).token(), player.tickCount);
    }

    public static boolean restoreCard(ServerPlayer player, InstrumentEntity source, SurgeProfile current, SurgeProfile card) {
        var session = session(player);
        session.card = new Card(source.getUUID(), card.token(), current.token(), player.tickCount);
        for (String key : card.waveHashes()) {
            if (exists(directory(player.serverLevel()).resolve(key))) continue;
            session.requested = key;
            PacketDistributor.sendToPlayer(player, new SurgeWaveTransfer(source.getUUID(), key, 0, 0, new byte[0]));
            return false;
        }
        session.card = null;
        session.requested = null;
        source.setData(ModAttachments.SURGE_PROFILE, card.replacing(current));
        return true;
    }

    private void returnCardWave(IPayloadContext context, Session session) {
        var player = context.player();
        var permit = session.card;
        var card = permit == null ? null : permit.held(player, entity);
        if (card == null || !card.waveHashes().contains(key) || !session.allow(player.tickCount, true)) return;
        CompletableFuture.supplyAsync(() -> {
            try {
                return SurgeWaveCache.fromCardCache(key);
            } catch (IOException missing) {
                return null;
            }
        }).thenAccept(data -> context.enqueueWork(() -> {
            if (permit != session.card || permit.held(player, entity) == null || player.isRemoved()) return;
            if (data == null) player.displayClientMessage(Component.translatable("message.dussek_piano.missing_wave"), true);
            else send(entity, key, data, context::reply);
        }));
    }

    private void receive(IPayloadContext context) {
        if (!key.matches("[0-9a-f]{64}") || total < 0 || total > SurgeWaveCache.MAX_BYTES || offset < 0 || offset > total) return;
        if (offset % CHUNK != 0 || bytes.length != Math.min(total - offset, CHUNK)) return;
        if (total != 0 && (total < 132 || total % 4 != 0 || offset == total)) return;
        Player player = context.player();
        Session session = session(player);
        try {
            if (player instanceof ServerPlayer sender) {
                receiveOnServer(sender, session, context);
            } else if (total == 0) {
                returnCardWave(context, session);
            } else {
                session.append(this, player.tickCount, true);
            }
        } catch (IOException error) {
            DussekPiano.LOGGER.warn("Invalid Surge wavetable transfer: {}", error.getMessage());
        }
    }

    private void receiveOnServer(ServerPlayer player, Session session, IPayloadContext context) throws IOException {
        ServerLevel level = player.serverLevel();
        if (TRACK.equals(entity)) {
            if (total == 0) {
                if (session.grants.getOrDefault(key, -1) < player.tickCount || !session.allow(player.tickCount, true)) return;
                send(TRACK, key, SurgeWaveCache.read(directory(level), key), context::reply);
            } else if (UploadPolicy.allows(player) && player.isAlive() && !player.isSpectator()) {
                if (offset == 0 && !session.allow(player.tickCount, false)) return;
                session.append(this, player.tickCount, false);
                if (session.data != null && session.received == total) commit(level, player, TRACK, key);
            }
            return;
        }
        if (!(level.getEntity(entity) instanceof InstrumentEntity source) || !ModInstruments.SURGE.equals(source.getInstrumentId())) return;
        if (total == 0) {
            if (!session.allow(player.tickCount, true) || !level.getChunkSource().chunkMap.getPlayersWatching(source).contains(player)
                    || !source.getData(ModAttachments.SURGE_PROFILE).waveHashes().contains(key)) return;
            send(entity, key, SurgeWaveCache.read(directory(level), key), context::reply);
            return;
        }
        if (!UploadPolicy.allows(player)) {
            if (offset == 0) player.displayClientMessage(Component.translatable("message.dussek_piano.upload_denied"), true);
            return;
        }
        if (!EditSurge.canEdit(player, source) || (offset == 0 && !session.allow(player.tickCount, false))) return;
        session.append(this, player.tickCount, false);
        if (session.card == null || !key.equals(session.requested) || session.data == null || session.received != total) return;
        var card = session.card.held(player, entity);
        var current = source.getData(ModAttachments.SURGE_PROFILE);
        if (card == null || !card.waveHashes().contains(key) || !current.token().equals(session.card.previous)) return;
        if (!commit(level, player, entity, key)) {
            player.displayClientMessage(Component.translatable("message.dussek_piano.missing_wave"), true);
        } else if (restoreCard(player, source, current, card)) {
            player.displayClientMessage(Component.translatable("message.dussek_piano.applied"), true);
        }
    }

    private static final class Session {
        final Map<String, Integer> grants = new java.util.HashMap<>();
        int window, downloads, uploads;
        int started, received;
        UUID entity;
        String key;
        byte[] data;
        Card card;
        String requested;

        boolean allow(int now, boolean download) {
            if (now - window >= 100) {
                window = now;
                downloads = uploads = 0;
            }
            return download ? ++downloads <= 24 : ++uploads <= 8;
        }

        void append(SurgeWaveTransfer part, int now, boolean client) throws IOException {
            if (part.offset == 0) {
                data = new byte[part.total];
                entity = part.entity;
                key = part.key;
                started = now;
                received = 0;
            }
            if (data == null || part.offset != received || part.total != data.length || now - started > 600
                    || !entity.equals(part.entity) || !key.equals(part.key)) {
                data = null;
                return;
            }
            System.arraycopy(part.bytes, 0, data, received, part.bytes.length);
            received += part.bytes.length;
            if (received == data.length) {
                byte[] complete = data;
                data = null;
                SurgeWaveCache.verify(key, complete, client);
                if (!client) data = complete;
            }
        }
    }

    // An upload is staged in memory until its matching versioned edit arrives.
    public static boolean commit(ServerLevel level, Player player, UUID entity, List<SurgeEdit> changes) {
        String hash = null;
        for (SurgeEdit edit : changes) {
            if (edit.kind() != SurgeEdit.Kind.PCM_WAVETABLE) continue;
            if (hash != null) return false;
            hash = edit.text();
        }
        return hash == null || commit(level, player, entity, hash);
    }

    private static boolean commit(ServerLevel level, Player player, UUID entity, String key) {
        if (!(player instanceof ServerPlayer sender) || !UploadPolicy.allows(sender)) return false;
        Session session = SERVER.get(player);
        if (session == null || session.data == null || session.received != session.data.length
                || !entity.equals(session.entity) || !key.equals(session.key) || player.tickCount - session.started > 600) return false;
        byte[] data = session.data;
        session.data = null;
        try {
            SurgeWaveCache.save(directory(level), key, data);
            return true;
        } catch (IOException error) {
            DussekPiano.LOGGER.warn("Cannot cache Surge wave {}", key, error);
            return false;
        }
    }
}
