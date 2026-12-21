package com.dfdyz.dpiano.registries;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.block.PianoBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredRegister;

public final class ModBlocks {
    private ModBlocks() {}

    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(DussekPiano.MODID);
    public static final DeferredBlock<PianoBlock> PIANO = BLOCKS.register("piano", () -> new PianoBlock(
            BlockBehaviour.Properties.of().strength(2).sound(SoundType.WOOD).noOcclusion()));

    public static void register(IEventBus bus) {
        BLOCKS.register(bus);
    }
}
