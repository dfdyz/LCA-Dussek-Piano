package com.dfdyz.dpiano.common.item;

import com.dfdyz.dpiano.common.network.EditSurge;
import com.dfdyz.dpiano.common.network.SurgeWaveCache;
import com.dfdyz.dpiano.common.network.SurgeWaveTransfer;
import com.dfdyz.dpiano.registries.ModAttachments;
import com.dfdyz.dpiano.registries.ModComponents;
import com.dfdyz.dpiano.registries.ModInstruments;
import com.dfdyz.dpiano.registries.ModItems;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import org.ywzj.midi.entity.InstrumentEntity;

public final class TuningItem extends Item {
    public TuningItem() {
        super(new Properties().stacksTo(1));
    }

    @Override public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> lines, TooltipFlag flag) {
        if (stack.is(ModItems.PARAMETER_CARD.get())) {
            var profile = stack.get(ModComponents.CARD_DATA.get());
            var surge = stack.get(ModComponents.SURGE_CARD.get());
            var title = Component.translatable("item.dussek_piano.parameter_card.empty");
            if (profile != null) title = Component.literal(profile.tone().label);
            if (surge != null) title = Component.literal("Surge XT · " + surge.patchId());
            lines.add(title.withStyle(ChatFormatting.AQUA));
            lines.add(Component.translatable("item.dussek_piano.parameter_card.copy").withStyle(ChatFormatting.GRAY));
            if (profile != null || surge != null) {
                lines.add(Component.translatable("item.dussek_piano.parameter_card.clear").withStyle(ChatFormatting.GRAY));
            }
        }
        lines.add(Component.translatable("item.dussek_piano.tuning_tool.hands").withStyle(ChatFormatting.GRAY));
        lines.add(Component.translatable("item.dussek_piano.tuning_tool.apply").withStyle(ChatFormatting.GRAY));
    }

    public static void interact(PlayerInteractEvent.EntityInteract event) {
        if (event.getHand() != InteractionHand.MAIN_HAND || !(event.getTarget() instanceof InstrumentEntity piano)) return;
        boolean surge = ModInstruments.SURGE.equals(piano.getInstrumentId());
        if (!surge && !ModInstruments.GRAND_A.equals(piano.getInstrumentId())) return;
        var player = event.getEntity();
        var main = player.getMainHandItem();
        boolean copying = main.is(ModItems.PARAMETER_CARD.get());
        if (!copying && !main.is(ModItems.TUNING_TOOL.get())) return;
        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.sidedSuccess(event.getLevel().isClientSide()));
        if (player.isSpectator()) return;
        if (event.getLevel().isClientSide()) {
            if (surge) {
                if (copying) SurgeWaveCache.request(piano, piano.getData(ModAttachments.SURGE_PROFILE));
                else SurgeWaveTransfer.authorizeCard(player, piano);
            }
            return;
        }
        if (!(player instanceof ServerPlayer sender) || surge && !EditSurge.canEdit(player, piano)) return;

        String message;
        if (copying) {
            if (surge) {
                main.remove(ModComponents.CARD_DATA.get());
                main.set(ModComponents.SURGE_CARD.get(), piano.getData(ModAttachments.SURGE_PROFILE));
            } else {
                main.remove(ModComponents.SURGE_CARD.get());
                main.set(ModComponents.CARD_DATA.get(), piano.getData(ModAttachments.PROFILE));
            }
            message = "copied";
        } else {
            var card = player.getOffhandItem();
            var profile = card.get(ModComponents.CARD_DATA.get());
            var sound = card.get(ModComponents.SURGE_CARD.get());
            if (!card.is(ModItems.PARAMETER_CARD.get()) || (surge ? sound == null : profile == null)) {
                message = "missing_card";
            } else if (surge) {
                var current = piano.getData(ModAttachments.SURGE_PROFILE);
                message = SurgeWaveTransfer.restoreCard(sender, piano, current, sound) ? "applied" : "restoring_wave";
            } else {
                piano.setData(ModAttachments.PROFILE, profile);
                message = "applied";
            }
        }
        player.displayClientMessage(Component.translatable("message.dussek_piano." + message), true);
    }
}
