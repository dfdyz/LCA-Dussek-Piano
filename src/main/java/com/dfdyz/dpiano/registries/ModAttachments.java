package com.dfdyz.dpiano.registries;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.component.PianoProfile;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import java.util.function.Supplier;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.NeoForgeRegistries;

public final class ModAttachments {
    private ModAttachments() {}

    private static final DeferredRegister<AttachmentType<?>> ATTACHMENTS = DeferredRegister.create(NeoForgeRegistries.Keys.ATTACHMENT_TYPES, DussekPiano.MODID);
    public static final Supplier<AttachmentType<PianoProfile>> PROFILE = ATTACHMENTS.register("profile", () ->
            AttachmentType.builder(() -> PianoProfile.DEFAULT).serialize(PianoProfile.CODEC).sync(PianoProfile.STREAM).build());
    public static final Supplier<AttachmentType<SurgeProfile>> SURGE_PROFILE = ATTACHMENTS.register("surge_profile", () ->
            AttachmentType.builder(() -> SurgeProfile.DEFAULT).serialize(SurgeProfile.CODEC).sync(SurgeProfile.SYNC).build());

    public static void register(IEventBus bus) {
        ATTACHMENTS.register(bus);
    }
}
