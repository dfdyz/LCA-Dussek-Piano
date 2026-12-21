package com.dfdyz.dpiano;

import com.dfdyz.dpiano.common.config.UploadPolicy;
import com.dfdyz.dpiano.common.storage.WorldProfiles;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import com.dfdyz.dpiano.registries.ModAttachments;
import com.dfdyz.dpiano.registries.ModBlocks;
import com.dfdyz.dpiano.registries.ModComponents;
import com.dfdyz.dpiano.registries.ModItems;
import com.dfdyz.dpiano.registries.ModPayloads;
import com.dfdyz.dpiano.registries.ModRecipes;
import com.mojang.logging.LogUtils;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import org.slf4j.Logger;

@Mod(DussekPiano.MODID)
public class DussekPiano {
    public static final String MODID = "dussek_piano";
    public static final Logger LOGGER = LogUtils.getLogger();

    public DussekPiano(IEventBus bus, ModContainer container) {
        container.registerConfig(ModConfig.Type.SERVER, UploadPolicy.SPEC, "dussek_piano-server.toml");
        NeoForge.EVENT_BUS.addListener(WorldProfiles::join);
        NeoForge.EVENT_BUS.addListener(WorldProfiles::tick);
        NeoForge.EVENT_BUS.addListener(WorldProfiles::leave);
        ModRecipes.register(bus);
        ModAttachments.register(bus);
        ModComponents.register(bus);
        ModPayloads.register(bus);
        ModBlocks.register(bus);
        ModItems.register(bus);
    }
}
