package com.dfdyz.dpiano.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.ywzj.midi.instrument.Instrument;
import org.ywzj.midi.instrument.receiver.MidiReceiver;

@Mixin(value = MidiReceiver.class, remap = false)
public interface MidiReceiverAccessor {
    @Accessor("instrument") Instrument dpiano$instrument();
    @Accessor("instrumentEntityId") int dpiano$entity();
}
