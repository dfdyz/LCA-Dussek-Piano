package com.dfdyz.dpiano.mixin;

import com.dfdyz.dpiano.client.audio.PianoPump;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.client.sounds.SoundEngineExecutor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SoundEngineExecutor.class)
abstract class SoundEngineExecutorMixin {
    @Inject(method = "waitForTasks", at = @At("HEAD"), cancellable = true)
    private void dussek$refill(CallbackInfo ci) {
        if (PianoPump.pump()) {
            LockSupport.parkNanos(2_000_000L);
            ci.cancel();
        }
    }
}
