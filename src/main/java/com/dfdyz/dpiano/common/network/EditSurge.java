package com.dfdyz.dpiano.common.network;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.component.SurgeEdit;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import com.dfdyz.dpiano.registries.ModAttachments;
import com.dfdyz.dpiano.registries.ModInstruments;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.ywzj.midi.entity.InstrumentEntity;

/** Only the server can commit a revision. The base token also distinguishes concurrent revisions. */
public record EditSurge(UUID entity, long revision, UUID base, UUID next, String patch, String hash,
                        float volume, int polyphony, List<SurgeEdit> changes) implements CustomPacketPayload {
    public static final int MAX_CHANGES = 64;
    public static final int MAX_BYTES = 24 * 1024;
    private static final Type<EditSurge> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(DussekPiano.MODID, "edit_surge"));
    private static final Map<Player, Budget> BUDGETS = new WeakHashMap<>();

    public EditSurge {
        changes = List.copyOf(changes);
        if (changes.size() > MAX_CHANGES || changes.stream().mapToInt(SurgeEdit::maxEncodedBytes).sum() > MAX_BYTES
                || !Float.isFinite(volume) || volume < 0 || volume > 1 || polyphony < 2 || polyphony > 64) {
            throw new IllegalArgumentException("Invalid Surge transaction");
        }
    }

    @Override public Type<EditSurge> type() { return TYPE; }

    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar("1");
        registrar.playToServer(TYPE, StreamCodec.ofMember(EditSurge::write, EditSurge::read), EditSurge::apply);
        registrar.playToClient(Correction.TYPE, StreamCodec.ofMember(Correction::write, Correction::read), Correction::apply);
        registrar.playToServer(Resync.TYPE, UUIDUtil.STREAM_CODEC.map(Resync::new, Resync::entity), Resync::apply);
        SurgeWaveTransfer.register(event);
    }

    private void write(FriendlyByteBuf buf) {
        buf.writeUUID(entity);
        buf.writeVarLong(revision);
        buf.writeUUID(base);
        buf.writeUUID(next);
        buf.writeUtf(patch, 256);
        buf.writeUtf(hash, 64);
        buf.writeFloat(volume);
        buf.writeVarInt(polyphony);
        SurgeProfile.writeEdits(buf, changes);
    }

    private static EditSurge read(FriendlyByteBuf buf) {
        return new EditSurge(buf.readUUID(), buf.readVarLong(), buf.readUUID(), buf.readUUID(),
                buf.readUtf(256), buf.readUtf(64), buf.readFloat(), buf.readVarInt(), SurgeProfile.readEdits(buf));
    }

    public static boolean canEdit(Player player, InstrumentEntity instrument) {
        return player.isAlive() && !player.isSpectator() && instrument.isAlive()
                && player.canInteractWithEntity(instrument, 3.0) && player.mayBuild()
                && player.level().mayInteract(player, instrument.blockPosition());
    }

    private void apply(IPayloadContext context) {
        Player player = context.player();
        if (!(player.level() instanceof ServerLevel level) || !(level.getEntity(entity) instanceof InstrumentEntity instrument)
                || !ModInstruments.SURGE.equals(instrument.getInstrumentId()) || !player.canInteractWithEntity(instrument, 3.0)) return;
        Budget budget = BUDGETS.computeIfAbsent(player, ignored -> new Budget());
        var current = instrument.getData(ModAttachments.SURGE_PROFILE);
        if (budget.accept(player.tickCount) && canEdit(player, instrument) && current.revision() == revision
                && current.token().equals(base) && !base.equals(next)) {
            try {
                var updated = current.update(next, patch, volume, polyphony, changes);
                if (updated.contentHash().equals(hash) && SurgeWaveTransfer.commit(level, player, entity, changes)) {
                    instrument.setData(ModAttachments.SURGE_PROFILE, updated);
                    return;
                }
            } catch (IllegalArgumentException invalid) {
                // Reject the entire transaction and return the authoritative state below.
            }
        }
        if (budget.lastCorrection != player.tickCount) {
            budget.lastCorrection = player.tickCount;
            context.reply(new Correction(instrument.getId(), entity, current));
        }
    }

    private static final class Budget {
        int tick;
        int tokens = 4;
        int lastCorrection = -1;

        boolean accept(int now) {
            tokens = Math.min(4, tokens + now - tick);
            tick = now;
            if (tokens <= 0) return false;
            tokens--;
            return true;
        }
    }

    public record Resync(UUID entity) implements CustomPacketPayload {
        private static final Type<Resync> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(DussekPiano.MODID, "surge_resync"));

        @Override public Type<Resync> type() { return TYPE; }

        private void apply(IPayloadContext context) {
            Player player = context.player();
            if (!(player.level() instanceof ServerLevel level) || !(level.getEntity(entity) instanceof InstrumentEntity instrument)
                    || !ModInstruments.SURGE.equals(instrument.getInstrumentId())
                    || !level.getChunkSource().chunkMap.getPlayersWatching(instrument).contains(player)) return;
            if (BUDGETS.computeIfAbsent(player, ignored -> new Budget()).accept(player.tickCount)) {
                context.reply(new Correction(instrument.getId(), entity, instrument.getData(ModAttachments.SURGE_PROFILE)));
            }
        }
    }

    private record Correction(int id, UUID entity, SurgeProfile profile) implements CustomPacketPayload {
        private static final Type<Correction> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(DussekPiano.MODID, "surge_correction"));

        @Override public Type<Correction> type() { return TYPE; }

        private void write(FriendlyByteBuf buf) {
            buf.writeVarInt(id);
            buf.writeUUID(entity);
            SurgeProfile.STREAM.encode(buf, profile);
        }

        private static Correction read(FriendlyByteBuf buf) {
            return new Correction(buf.readVarInt(), buf.readUUID(), SurgeProfile.STREAM.decode(buf));
        }

        private void apply(IPayloadContext context) {
            if (context.player().level().getEntity(id) instanceof InstrumentEntity instrument
                    && instrument.getUUID().equals(entity) && ModInstruments.SURGE.equals(instrument.getInstrumentId())
                    && instrument.getData(ModAttachments.SURGE_PROFILE).revision() <= profile.revision()) {
                instrument.setData(ModAttachments.SURGE_PROFILE, profile);
            }
        }
    }
}
