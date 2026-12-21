package com.dfdyz.dpiano.mixin;

import com.dfdyz.dpiano.client.PianoClient;
import com.dfdyz.dpiano.client.screen.PianoRollScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.midi.gui.ScreenManager;
import org.ywzj.midi.gui.screen.ClavichordScreen;
import org.ywzj.midi.gui.waterfall.WaterfallPlayer;

@Mixin(value = ScreenManager.class, remap = false)
abstract class ScreenManagerMixin {
    @Inject(method = "openWaterfallScreen", at = @At("HEAD"), cancellable = true)
    private static void dussek$openRoll(WaterfallPlayer player, Screen parent, CallbackInfo ci) {
        if (!(parent instanceof ClavichordScreen piano) || !PianoClient.supportsRoll(piano)) return;
        ci.cancel();
        Minecraft mc = Minecraft.getInstance();
        mc.tell(() -> {
            if (mc.screen == parent) mc.setScreen(new PianoRollScreen(player, piano));
        });
    }
}
