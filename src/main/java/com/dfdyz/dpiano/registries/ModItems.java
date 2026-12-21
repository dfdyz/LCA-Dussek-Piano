package com.dfdyz.dpiano.registries;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.item.TuningItem;
import java.util.function.Supplier;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.component.CustomData;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent;
import net.neoforged.neoforge.registries.DeferredRegister;
import org.ywzj.midi.all.AllTabs;
import org.ywzj.midi.item.InstrumentEntityItem;

public final class ModItems {
    private ModItems() {}

    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(DussekPiano.MODID);
    public static final Supplier<Item> PARAMETER_CARD = ITEMS.register("parameter_card", TuningItem::new);
    public static final Supplier<Item> TUNING_TOOL = ITEMS.register("tuning_tool", TuningItem::new);

    public static void register(IEventBus bus) {
        bus.addListener((BuildCreativeModeTabContentsEvent event) -> {
            if (event.getTabKey().equals(AllTabs.TAB_MISC.getKey())) {
                event.accept(TUNING_TOOL.get());
                event.accept(PARAMETER_CARD.get());
            }
        });
        NeoForge.EVENT_BUS.addListener(TuningItem::interact);
        // Older saves and /give still use this item ID. Place the same entity as the concert tab.
        ITEMS.register("piano", () -> instrument(ModInstruments.GRAND_A));
        ITEMS.register("surge_xt", () -> instrument(ModInstruments.SURGE));
        ITEMS.register(bus);
    }

    private static InstrumentEntityItem instrument(ResourceLocation id) {
        CompoundTag data = new CompoundTag();
        data.putString(InstrumentEntityItem.TAG_INSTRUMENT_ID, id.toString());
        return new InstrumentEntityItem(new Item.Properties().component(DataComponents.CUSTOM_DATA, CustomData.of(data)));
    }
}
