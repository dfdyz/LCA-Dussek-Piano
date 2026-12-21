package com.dfdyz.dpiano.common.recipe;

import com.dfdyz.dpiano.registries.ModComponents;
import com.dfdyz.dpiano.registries.ModItems;
import com.dfdyz.dpiano.registries.ModRecipes;
import net.minecraft.core.HolderLookup;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.level.Level;

public final class ClearCardRecipe extends CustomRecipe {
    public ClearCardRecipe(CraftingBookCategory category) {
        super(category);
    }

    @Override public boolean matches(CraftingInput input, Level level) {
        // CraftingInput trims empty rows and columns around the ingredients.
        if (input.ingredientCount() != 1) return false;
        ItemStack card = input.getItem(0);
        return card.is(ModItems.PARAMETER_CARD.get())
                && (card.has(ModComponents.CARD_DATA.get()) || card.has(ModComponents.SURGE_CARD.get()));
    }

    @Override public ItemStack assemble(CraftingInput input, HolderLookup.Provider registries) {
        ItemStack result = input.getItem(0).copyWithCount(1);
        result.remove(ModComponents.CARD_DATA.get());
        result.remove(ModComponents.SURGE_CARD.get());
        return result;
    }

    @Override public boolean canCraftInDimensions(int width, int height) {
        return width > 0 && height > 0;
    }

    @Override public RecipeSerializer<?> getSerializer() {
        return ModRecipes.CLEAR_CARD.get();
    }
}
