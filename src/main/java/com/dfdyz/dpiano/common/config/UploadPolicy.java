package com.dfdyz.dpiano.common.config;

import java.util.List;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.common.ModConfigSpec;

public final class UploadPolicy {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();
    private static final ModConfigSpec.BooleanValue ENABLED = BUILDER
            .comment("Allow trusted players to upload instrument profiles and custom PCM waves.",
                    "The local owner of a private single-player world is always allowed.")
            .define("allowProfileUploads", false);
    private static final ModConfigSpec.ConfigValue<List<? extends String>> TRUSTED = BUILDER
            .comment("Player UUIDs allowed to upload when allowProfileUploads is true. Empty denies everyone.")
            .defineListAllowEmpty("trustedUploadPlayers", List.of(), () -> "00000000-0000-0000-0000-000000000000",
                    value -> value instanceof String id && valid(id));
    public static final ModConfigSpec SPEC = BUILDER.build();

    private UploadPolicy() {}

    private static boolean valid(String id) {
        try {
            return UUID.fromString(id).toString().equalsIgnoreCase(id);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public static boolean allows(ServerPlayer player) {
        var server = player.serverLevel().getServer();
        if (!server.isDedicatedServer() && !server.isPublished() && server.isSingleplayerOwner(player.getGameProfile())) return true;
        return ENABLED.get() && TRUSTED.get().stream().anyMatch(player.getStringUUID()::equalsIgnoreCase);
    }
}
