package com.dfdyz.dpiano.common.network;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.client.conductor.TrackSettings;
import com.dfdyz.dpiano.common.component.PianoProfile;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import com.dfdyz.dpiano.common.config.UploadPolicy;
import com.dfdyz.dpiano.common.storage.ProfileFiles;
import com.dfdyz.dpiano.registries.ModAttachments;
import com.dfdyz.dpiano.registries.ModInstruments;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.ywzj.midi.entity.InstrumentEntity;

/** A track key is scoped to the authenticated player on the server. Only a live entity can be targeted directly. */
public record ProfileTransfer(UUID key, boolean track, boolean surge, boolean writable, byte[] bytes) implements CustomPacketPayload {
    private static final Type<ProfileTransfer> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(DussekPiano.MODID, "profile_file"));
    private static final Map<ServerPlayer, Budget> BUDGETS = new WeakHashMap<>();

    public ProfileTransfer(UUID key, boolean track, boolean surge, byte[] bytes) {
        this(key, track, surge, false, bytes);
    }

    private static final class Budget {
        int start;
        int reads;
        int writes;

        boolean accept(int now, boolean reading) {
            if (now - start >= 100) {
                start = now;
                reads = writes = 0;
            }
            return reading ? ++reads <= 256 : ++writes <= 32;
        }
    }

    public static UUID trackId(UUID owner, UUID key, boolean surge) {
        return UUID.nameUUIDFromBytes((owner + "/" + key + "/" + surge).getBytes(StandardCharsets.UTF_8));
    }

    @Override public Type<ProfileTransfer> type() { return TYPE; }

    public static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("1").playBidirectional(TYPE, StreamCodec.ofMember(ProfileTransfer::write, ProfileTransfer::read),
                ProfileTransfer::receive);
    }

    private void write(FriendlyByteBuf buf) {
        buf.writeUUID(key);
        buf.writeBoolean(track);
        buf.writeBoolean(surge);
        buf.writeBoolean(writable);
        buf.writeByteArray(bytes);
    }

    private static ProfileTransfer read(FriendlyByteBuf buf) {
        return new ProfileTransfer(buf.readUUID(), buf.readBoolean(), buf.readBoolean(), buf.readBoolean(), buf.readByteArray(ProfileFiles.LIMIT));
    }

    private void receive(IPayloadContext context) {
        try {
            if (context.player() instanceof ServerPlayer player) handleServer(player, context);
            else if (track) TrackSettings.receive(this);
        } catch (IOException | IllegalArgumentException failure) {
            if (track && bytes.length == 0 && context.player() instanceof ServerPlayer) {
                context.reply(new ProfileTransfer(key, true, surge, false, new byte[0]));
            }
            DussekPiano.LOGGER.warn("Invalid instrument profile {}", key, failure);
            context.player().displayClientMessage(Component.translatable("message.dussek_piano.profile_error"), true);
        }
    }

    private void handleServer(ServerPlayer player, IPayloadContext context) throws IOException {
        boolean reading = bytes.length == 0;
        if (!BUDGETS.computeIfAbsent(player, ignored -> new Budget()).accept(player.tickCount, reading)) {
            if (reading && track) context.reply(new ProfileTransfer(key, true, surge, false, new byte[0]));
            player.displayClientMessage(Component.translatable("message.dussek_piano.profile_error"), true);
            return;
        }
        var level = player.serverLevel();
        if (reading && !track) return;
        if (!reading && (!UploadPolicy.allows(player) || !player.isAlive() || player.isSpectator())) {
            player.displayClientMessage(Component.translatable("message.dussek_piano.upload_denied"), true);
            return;
        }
        if (track) {
            UUID id = trackId(player.getUUID(), key, surge);
            var file = ProfileFiles.path(ProfileFiles.root(level.getServer()), id, surge);
            if (reading) {
                var profile = Files.exists(file) ? ProfileFiles.read(file, surge) : null;
                if (profile instanceof SurgeProfile patch) SurgeWaveTransfer.allowTrack(player, patch);
                byte[] data = profile == null ? new byte[0] : ProfileFiles.encode(profile);
                context.reply(new ProfileTransfer(key, true, surge, UploadPolicy.allows(player), data));
            } else {
                var profile = ProfileFiles.decode(bytes, surge);
                if (profile instanceof SurgeProfile patch && !SurgeWaveTransfer.available(level, patch)) {
                    player.displayClientMessage(Component.translatable("message.dussek_piano.missing_wave"), true);
                    return;
                }
                ProfileFiles.write(file, ProfileFiles.encode(profile));
                TrackEvent.refresh(player, id, profile);
            }
            return;
        }
        if (!(level.getEntity(key) instanceof InstrumentEntity entity) || !EditSurge.canEdit(player, entity)
                || !(surge ? ModInstruments.SURGE : ModInstruments.GRAND_A).equals(entity.getInstrumentId())) {
            player.displayClientMessage(Component.translatable("message.dussek_piano.upload_denied"), true);
            return;
        }
        var profile = ProfileFiles.decode(bytes, surge);
        if (profile instanceof SurgeProfile patch) {
            if (!SurgeWaveTransfer.available(level, patch)) {
                player.displayClientMessage(Component.translatable("message.dussek_piano.missing_wave"), true);
                return;
            }
            entity.setData(ModAttachments.SURGE_PROFILE, patch.replacing(entity.getData(ModAttachments.SURGE_PROFILE)));
        } else entity.setData(ModAttachments.PROFILE, (PianoProfile) profile);
        player.displayClientMessage(Component.translatable("message.dussek_piano.applied"), true);
    }
}
