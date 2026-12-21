package com.dfdyz.dpiano;

import com.mojang.logging.LogUtils;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.NeoForgeRegistries;
import org.slf4j.Logger;
import org.ywzj.midi.all.AllTabs;
import org.ywzj.midi.item.InstrumentEntityItem;

import java.util.function.Supplier;

@Mod(DussekPiano.MODID)
public class DussekPiano {
    public static final String MODID = "dussek_piano";
    public static final ResourceLocation GRAND_A = ResourceLocation.fromNamespaceAndPath("ywzj_midi", "dussek_grand_a");
    public static final Logger LOGGER = LogUtils.getLogger();
    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(MODID);
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(MODID);
    public static final DeferredBlock<PianoBlock> PIANO = BLOCKS.register("piano", () -> new PianoBlock(
            BlockBehaviour.Properties.of().strength(2).sound(SoundType.WOOD).noOcclusion()));

    private static final DeferredRegister<AttachmentType<?>> ATTACHMENTS = DeferredRegister.create(NeoForgeRegistries.Keys.ATTACHMENT_TYPES, MODID);
    private static final DeferredRegister.DataComponents COMPONENTS = DeferredRegister.createDataComponents(Registries.DATA_COMPONENT_TYPE, MODID);
    public static final Supplier<AttachmentType<PianoProfile>> PROFILE = ATTACHMENTS.register("profile", () ->
            AttachmentType.builder(() -> PianoProfile.DEFAULT).serialize(PianoProfile.CODEC).sync(PianoProfile.STREAM).build());
    public static final Supplier<DataComponentType<PianoProfile>> CARD_DATA = COMPONENTS.registerComponentType("profile",
            builder -> builder.persistent(PianoProfile.CODEC).networkSynchronized(PianoProfile.STREAM));
    public static final Supplier<Item> PARAMETER_CARD = ITEMS.register("parameter_card", TuningItem::new);
    public static final Supplier<Item> TUNING_TOOL = ITEMS.register("tuning_tool", TuningItem::new);

    private static final DeferredRegister<RecipeSerializer<?>> RECIPES = DeferredRegister.create(Registries.RECIPE_SERIALIZER, MODID);
    static final Supplier<SimpleCraftingRecipeSerializer<ClearCardRecipe>> CLEAR_CARD = RECIPES.register(
            "clear_parameter_card", () -> new SimpleCraftingRecipeSerializer<>(ClearCardRecipe::new));

    public DussekPiano(IEventBus bus) {
        RECIPES.register(bus);
        ATTACHMENTS.register(bus);
        COMPONENTS.register(bus);
        bus.addListener(EditPiano::register);
        bus.addListener((BuildCreativeModeTabContentsEvent event) -> {
            if (event.getTabKey().equals(AllTabs.TAB_MISC.getKey())) {
                event.accept(TUNING_TOOL.get());
                event.accept(PARAMETER_CARD.get());
            }
        });
        NeoForge.EVENT_BUS.addListener(TuningItem::interact);
        // Older saves and /give still use this item ID. Place the same entity as the concert tab.
        CompoundTag data = new CompoundTag();
        data.putString(InstrumentEntityItem.TAG_INSTRUMENT_ID, GRAND_A.toString());
        ITEMS.register("piano", () -> new InstrumentEntityItem(new Item.Properties()
                .component(DataComponents.CUSTOM_DATA, CustomData.of(data))));
        BLOCKS.register(bus);
        ITEMS.register(bus);
    }
}
