package com.dfdyz.dpiano.client.command;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.network.ProfileTransfer;
import com.dfdyz.dpiano.common.storage.ProfileFiles;
import com.dfdyz.dpiano.registries.ModAttachments;
import com.dfdyz.dpiano.registries.ModInstruments;
import com.mojang.brigadier.arguments.StringArgumentType;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.EntityHitResult;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.ywzj.midi.entity.InstrumentEntity;

public final class ProfileCommands {
    private ProfileCommands() {}

    public static Path directory() { return FMLPaths.CONFIGDIR.get().resolve("lca_daw/profiles"); }

    public static void register(RegisterClientCommandsEvent event) {
        var command = Commands.literal("lca_daw");
        for (String action : new String[]{"export", "upload"}) {
            command.then(Commands.literal(action).then(Commands.argument("file", StringArgumentType.greedyString())
                    .executes(ctx -> execute(action, StringArgumentType.getString(ctx, "file")))));
        }
        event.getDispatcher().register(command);
    }

    private static int execute(String action, String name) {
        var mc = Minecraft.getInstance();
        if (mc.player == null) return 0;
        if (!(mc.hitResult instanceof EntityHitResult hit) || !(hit.getEntity() instanceof InstrumentEntity target)
                || !ModInstruments.SURGE.equals(target.getInstrumentId()) && !ModInstruments.GRAND_A.equals(target.getInstrumentId())) {
            mc.player.displayClientMessage(Component.translatable("message.dussek_piano.aim"), true);
            return 0;
        }
        try {
            if (!name.matches("[\\p{L}\\p{N}_ -][\\p{L}\\p{N}_ .-]{0,119}") || name.endsWith(".") || name.endsWith(" ")) {
                throw new IOException("Invalid profile filename");
            }
            boolean surge = ModInstruments.SURGE.equals(target.getInstrumentId());
            var file = directory().resolve(name);
            if (action.equals("export")) {
                if (Files.exists(file)) {
                    mc.player.displayClientMessage(Component.translatable("message.dussek_piano.exists", name), true);
                    return 0;
                }
                Object value = surge ? target.getData(ModAttachments.SURGE_PROFILE) : target.getData(ModAttachments.PROFILE);
                ProfileFiles.write(file, ProfileFiles.encode(value));
                mc.player.displayClientMessage(Component.translatable("message.dussek_piano.exported", file.toString()), false);
            } else {
                byte[] data = ProfileFiles.encode(ProfileFiles.read(file, surge));
                PacketDistributor.sendToServer(new ProfileTransfer(target.getUUID(), false, surge, data));
            }
            return 1;
        } catch (IOException | IllegalArgumentException failure) {
            DussekPiano.LOGGER.warn("Cannot {} profile {}", action, name, failure);
            mc.player.displayClientMessage(Component.translatable("message.dussek_piano.profile_error"), true);
            return 0;
        }
    }
}
