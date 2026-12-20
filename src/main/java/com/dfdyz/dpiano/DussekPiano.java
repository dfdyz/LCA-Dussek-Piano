package com.dfdyz.dpiano;

import com.mojang.logging.LogUtils;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.component.CustomData;
import org.ywzj.midi.item.InstrumentEntityItem;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredRegister;
import org.slf4j.Logger;

@Mod(DussekPiano.MODID)
public class DussekPiano {
    public static final String MODID = "dussek_piano";
    public static final ResourceLocation GRAND_A = ResourceLocation.fromNamespaceAndPath("ywzj_midi", "dussek_grand_a");
    public static final Logger LOGGER = LogUtils.getLogger();
    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(MODID);
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(MODID);
    public static final DeferredBlock<PianoBlock> PIANO = BLOCKS.register("piano", () -> new PianoBlock(
            BlockBehaviour.Properties.of().strength(2).sound(SoundType.WOOD).noOcclusion()));

    public DussekPiano(IEventBus bus) {
        // Older saves and /give still use this item ID. Place the same entity as the concert tab.
        CompoundTag data = new CompoundTag();
        data.putString(InstrumentEntityItem.TAG_INSTRUMENT_ID, GRAND_A.toString());
        ITEMS.register("piano", () -> new InstrumentEntityItem(new Item.Properties()
                .component(DataComponents.CUSTOM_DATA, CustomData.of(data))));
        BLOCKS.register(bus);
        ITEMS.register(bus);
    }
}
