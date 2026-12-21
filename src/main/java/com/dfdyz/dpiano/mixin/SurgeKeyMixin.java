package com.dfdyz.dpiano.mixin;

import com.dfdyz.dpiano.common.midi.SurgeReceiver;
import com.llamalad7.mixinextras.sugar.Local;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.ywzj.midi.gui.screen.ClavichordScreen;
import org.ywzj.midi.util.MidiUtils;

@Mixin(value = ClavichordScreen.class, remap = false)
abstract class SurgeKeyMixin {
    @ModifyArg(method = "playKey", index = 1, at = @At(value = "INVOKE",
            target = "Lorg/ywzj/midi/gui/screen/ClavichordScreen;releaseAfter(ILjava/lang/Runnable;)V"))
    private Runnable surge$release(Runnable original, @Local(argsOnly = true) String notation) {
        var screen = (ClavichordScreen) (Object) this;
        return screen.receiver instanceof SurgeReceiver surge
                ? surge.releaseCurrent(MidiUtils.notationToNote(notation)) : original;
    }
}
