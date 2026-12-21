package com.dfdyz.dpiano.registries;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.recipe.ClearCardRecipe;
import java.util.function.Supplier;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredRegister;

public final class ModRecipes {
    private ModRecipes() {}

    private static final DeferredRegister<RecipeSerializer<?>> RECIPES = DeferredRegister.create(Registries.RECIPE_SERIALIZER, DussekPiano.MODID);
    public static final Supplier<SimpleCraftingRecipeSerializer<ClearCardRecipe>> CLEAR_CARD = RECIPES.register(
            "clear_parameter_card", () -> new SimpleCraftingRecipeSerializer<>(ClearCardRecipe::new));

    public static void register(IEventBus bus) {
        RECIPES.register(bus);
    }
}
