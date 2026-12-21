package com.dfdyz.dpiano;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import org.ywzj.midi.entity.InstrumentEntity;

import java.util.List;

final class TuningItem extends Item {
    TuningItem() {
        super(new Properties().stacksTo(1));
    }

    @Override public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> lines, TooltipFlag flag) {
        if (stack.is(DussekPiano.PARAMETER_CARD.get())) {
            var profile = stack.get(DussekPiano.CARD_DATA.get());
            lines.add((profile == null ? Component.translatable("item.dussek_piano.parameter_card.empty")
                    : Component.literal(profile.tone().label)).withStyle(ChatFormatting.AQUA));
            lines.add(Component.translatable("item.dussek_piano.parameter_card.copy").withStyle(ChatFormatting.GRAY));
            if (profile != null) {
                lines.add(Component.translatable("item.dussek_piano.parameter_card.clear").withStyle(ChatFormatting.GRAY));
            }
        }
        lines.add(Component.translatable("item.dussek_piano.tuning_tool.hands").withStyle(ChatFormatting.GRAY));
        lines.add(Component.translatable("item.dussek_piano.tuning_tool.apply").withStyle(ChatFormatting.GRAY));
    }

    static void interact(PlayerInteractEvent.EntityInteract event) {
        if (event.getHand() != InteractionHand.MAIN_HAND || !(event.getTarget() instanceof InstrumentEntity piano)
                || !DussekPiano.GRAND_A.equals(piano.getInstrumentId())) return;
        var player = event.getEntity();
        var main = player.getMainHandItem();
        boolean copying = main.is(DussekPiano.PARAMETER_CARD.get());
        if (!copying && !main.is(DussekPiano.TUNING_TOOL.get())) return;
        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.sidedSuccess(event.getLevel().isClientSide()));
        if (event.getLevel().isClientSide() || player.isSpectator()) return;

        String message;
        if (copying) {
            main.set(DussekPiano.CARD_DATA.get(), piano.getData(DussekPiano.PROFILE));
            message = "copied";
        } else {
            var card = player.getOffhandItem();
            var profile = card.get(DussekPiano.CARD_DATA.get());
            if (!card.is(DussekPiano.PARAMETER_CARD.get()) || profile == null) {
                message = "missing_card";
            } else {
                piano.setData(DussekPiano.PROFILE, profile);
                message = "applied";
            }
        }
        player.displayClientMessage(Component.translatable("message.dussek_piano." + message), true);
    }
}
