package com.dfdyz.dpiano.mixin;

import com.dfdyz.dpiano.common.midi.SurgeReceiver;
import com.dfdyz.dpiano.registries.ModInstruments;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.ywzj.midi.custom.instrument.KeyboardInstrumentData;
import org.ywzj.midi.instrument.Instrument;
import org.ywzj.midi.instrument.receiver.MidiReceiver;

@Mixin(value = KeyboardInstrumentData.class, remap = false)
abstract class KeyboardReceiverMixin {
    @Inject(method = "createReceiver", at = @At("HEAD"), cancellable = true)
    private void surge$receiver(Instrument instrument, LivingEntity player, Vec3 pos, CallbackInfoReturnable<MidiReceiver> ci) {
        if (ModInstruments.SURGE.equals(instrument.getInstrumentId())) ci.setReturnValue(new SurgeReceiver(instrument, player, pos));
    }
}
