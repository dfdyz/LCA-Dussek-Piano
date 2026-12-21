package com.dfdyz.dpiano.registries;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.component.PianoProfile;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import java.util.function.Supplier;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredRegister;

public final class ModComponents {
    private ModComponents() {}

    private static final DeferredRegister.DataComponents COMPONENTS = DeferredRegister.createDataComponents(Registries.DATA_COMPONENT_TYPE, DussekPiano.MODID);
    public static final Supplier<DataComponentType<PianoProfile>> CARD_DATA = COMPONENTS.registerComponentType("profile",
            builder -> builder.persistent(PianoProfile.CODEC).networkSynchronized(PianoProfile.STREAM));
    public static final Supplier<DataComponentType<SurgeProfile>> SURGE_CARD = COMPONENTS.registerComponentType("surge_profile",
            builder -> builder.persistent(SurgeProfile.CODEC).networkSynchronized(SurgeProfile.STREAM));

    public static void register(IEventBus bus) {
        COMPONENTS.register(bus);
    }
}
