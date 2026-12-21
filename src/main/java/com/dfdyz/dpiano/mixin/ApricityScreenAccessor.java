package com.dfdyz.dpiano.mixin;

import com.sighs.apricityui.screen.ApricityScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = ApricityScreen.class, remap = false)
public interface ApricityScreenAccessor {
    @Mutable
    @Accessor("templatePath")
    void dussek$setTemplatePath(String path);
}
