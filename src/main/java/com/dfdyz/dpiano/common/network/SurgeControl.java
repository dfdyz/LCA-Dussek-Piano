package com.dfdyz.dpiano.common.network;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.client.PianoClient;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import com.dfdyz.dpiano.registries.ModAttachments;
import com.dfdyz.dpiano.registries.ModInstruments;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.ywzj.midi.entity.InstrumentEntity;

/** YWZJ handles note identities. This channel only carries other MIDI messages and transport. */
public record SurgeControl(int id, UUID entity, int status, int data1, int data2, int delay,
                           double bpm, double ppq, boolean playing) implements CustomPacketPayload {
    private static final Type<SurgeControl> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(DussekPiano.MODID, "surge_control"));
    private static final Map<Player, Budget> BUDGETS = new WeakHashMap<>();
    private static final int TRANSPORT = 0;

    @Override public Type<SurgeControl> type() { return TYPE; }

    public static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("1").playBidirectional(TYPE, StreamCodec.ofMember(SurgeControl::write, SurgeControl::read), SurgeControl::receive);
    }

    public static void send(InstrumentEntity source, int status, int data1, int data2, int delay) {
        if (status < 0xa0 || status > 0xef) return;
        new SurgeControl(source.getId(), source.getUUID(), status, data1, data2, Math.clamp(delay, 0, 1000),
                0, 0, false).dispatch(source);
    }

    public static void transport(InstrumentEntity source, double bpm, double ppq, boolean playing) {
        new SurgeControl(source.getId(), source.getUUID(), TRANSPORT, 0, 0, 0, bpm, ppq, playing).dispatch(source);
    }

    private boolean valid() {
        if (status == TRANSPORT) return bpm >= 20 && bpm <= 400 && Double.isFinite(ppq);
        return status >= 0xa0 && status <= 0xef && data1 >= 0 && data1 <= 127 && data2 >= 0 && data2 <= 127
                && delay >= 0 && delay <= 1000;
    }

    private void dispatch(InstrumentEntity source) {
        if (!valid() || !ModInstruments.SURGE.equals(source.getInstrumentId())) return;
        if (source.level() instanceof ServerLevel level) {
            level.getServer().execute(() -> relay(level, source, null));
        } else {
            Client.send(source, this);
        }
    }

    private void write(FriendlyByteBuf buf) {
        buf.writeVarInt(id);
        buf.writeUUID(entity);
        buf.writeByte(status);
        if (status == TRANSPORT) {
            buf.writeDouble(bpm);
            buf.writeDouble(ppq);
            buf.writeBoolean(playing);
        } else {
            buf.writeByte(data1);
            buf.writeByte(data2);
            buf.writeVarInt(delay);
        }
    }

    private static SurgeControl read(FriendlyByteBuf buf) {
        int id = buf.readVarInt();
        UUID entity = buf.readUUID();
        int status = buf.readUnsignedByte();
        if (status == TRANSPORT) {
            return new SurgeControl(id, entity, status, 0, 0, 0, buf.readDouble(), buf.readDouble(), buf.readBoolean());
        }
        return new SurgeControl(id, entity, status, buf.readUnsignedByte(), buf.readUnsignedByte(), buf.readVarInt(), 0, 0, false);
    }

    private void receive(IPayloadContext context) {
        var player = context.player();
        if (!valid() || !(player.level().getEntity(id) instanceof InstrumentEntity source)
                || !source.getUUID().equals(entity) || !ModInstruments.SURGE.equals(source.getInstrumentId())) return;
        if (player.level() instanceof ServerLevel level) {
            if (!player.isAlive() || player.isSpectator() || !player.canInteractWithEntity(source, 3.0)) return;
            if (!BUDGETS.computeIfAbsent(player, ignored -> new Budget()).accept(player.tickCount, status)) return;
            relay(level, source, player);
        } else {
            Client.play(source, this);
        }
    }

    private void relay(ServerLevel level, InstrumentEntity source, Player sender) {
        if (!source.isAlive() || source.level() != level || !ModInstruments.SURGE.equals(source.getInstrumentId())) return;
        if ((status & 0xf0) == 0xc0) {
            if (sender != null && !EditSurge.canEdit(sender, source)) return;
            var ids = SurgeProfile.factoryIds();
            if (data1 >= ids.size()) return;
            var current = source.getData(ModAttachments.SURGE_PROFILE);
            source.setData(ModAttachments.SURGE_PROFILE, current.update(UUID.randomUUID(), ids.get(data1),
                    current.volume(), current.polyphony(), List.of()));
            return;
        }
        for (var watcher : level.getChunkSource().chunkMap.getPlayersWatching(source)) {
            if (watcher != sender) PacketDistributor.sendToPlayer(watcher, this);
        }
    }

    private static final class Budget {
        int tick;
        int controls;
        int programs;

        boolean accept(int now, int status) {
            if (tick != now) {
                tick = now;
                controls = programs = 0;
            }
            if ((status & 0xf0) == 0xc0) return ++programs <= 1;
            return ++controls <= 128;
        }
    }

    private static final class Client {
        static void send(InstrumentEntity source, SurgeControl message) {
            var client = Minecraft.getInstance();
            client.execute(() -> {
                if (client.getConnection() == null || source.isRemoved() || source.level() != client.level) return;
                play(source, message);
                PacketDistributor.sendToServer(message);
            });
        }

        static void play(InstrumentEntity source, SurgeControl message) {
            if (message.status == TRANSPORT) {
                PianoClient.transport(source, message.bpm, message.ppq, message.playing);
            } else if ((message.status & 0xf0) != 0xc0) {
                PianoClient.control(source, message.status, message.data1, message.data2, message.delay);
            }
        }
    }
}
