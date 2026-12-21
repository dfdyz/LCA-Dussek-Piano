package com.dfdyz.dpiano;

import net.minecraft.core.UUIDUtil;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.ywzj.midi.entity.InstrumentEntity;

import java.util.UUID;

public record EditPiano(UUID pianoId, PianoProfile profile) implements CustomPacketPayload {
    private static final Type<EditPiano> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(DussekPiano.MODID, "edit_piano"));

    @Override public Type<EditPiano> type() { return TYPE; }

    static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("1").playToServer(TYPE, StreamCodec.composite(
                UUIDUtil.STREAM_CODEC, EditPiano::pianoId, PianoProfile.STREAM, EditPiano::profile, EditPiano::new),
                EditPiano::apply);
    }

    private void apply(IPayloadContext context) {
        var player = context.player();
        if (!(player.level() instanceof ServerLevel level) || player.isSpectator() || !player.isAlive()) return;
        if (!(level.getEntity(pianoId) instanceof InstrumentEntity piano) || !DussekPiano.GRAND_A.equals(piano.getInstrumentId())) return;
        if (piano.isAlive() && player.canInteractWithEntity(piano, 3.0)) piano.setData(DussekPiano.PROFILE, profile);
    }
}
