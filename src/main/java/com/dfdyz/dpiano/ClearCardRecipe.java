package com.dfdyz.dpiano;

import net.minecraft.core.HolderLookup;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.level.Level;

final class ClearCardRecipe extends CustomRecipe {
    ClearCardRecipe(CraftingBookCategory category) {
        super(category);
    }

    @Override public boolean matches(CraftingInput input, Level level) {
        // CraftingInput trims empty rows and columns around the ingredients.
        if (input.ingredientCount() != 1) return false;
        ItemStack card = input.getItem(0);
        return card.is(DussekPiano.PARAMETER_CARD.get()) && card.has(DussekPiano.CARD_DATA.get());
    }

    @Override public ItemStack assemble(CraftingInput input, HolderLookup.Provider registries) {
        ItemStack result = input.getItem(0).copyWithCount(1);
        result.remove(DussekPiano.CARD_DATA.get());
        return result;
    }

    @Override public boolean canCraftInDimensions(int width, int height) {
        return width > 0 && height > 0;
    }

    @Override public RecipeSerializer<?> getSerializer() {
        return DussekPiano.CLEAR_CARD.get();
    }
}
