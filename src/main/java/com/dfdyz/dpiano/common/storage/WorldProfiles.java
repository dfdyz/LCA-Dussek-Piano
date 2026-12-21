package com.dfdyz.dpiano.common.storage;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.component.PianoProfile;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import com.dfdyz.dpiano.registries.ModAttachments;
import com.dfdyz.dpiano.registries.ModInstruments;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.tick.EntityTickEvent;
import org.ywzj.midi.entity.InstrumentEntity;

/** Attachments carry live sync and provide migration/recovery for older worlds. */
public final class WorldProfiles {
    private static final Map<InstrumentEntity, WorldProfiles> LOADED = new WeakHashMap<>();
    private final Path file;
    private final boolean surge;
    private Object saved;

    private WorldProfiles(ServerLevel level, InstrumentEntity entity, boolean surge) {
        this.surge = surge;
        file = ProfileFiles.path(ProfileFiles.root(level.getServer()), entity.getUUID(), surge);
    }

    public static void join(EntityJoinLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level) || !(event.getEntity() instanceof InstrumentEntity entity)) return;
        boolean surge = ModInstruments.SURGE.equals(entity.getInstrumentId());
        if (!surge && !ModInstruments.GRAND_A.equals(entity.getInstrumentId())) return;
        var store = new WorldProfiles(level, entity, surge);
        LOADED.put(entity, store);
        if (!Files.exists(store.file)) {
            store.flush(entity);
            return;
        }
        try {
            store.saved = ProfileFiles.read(store.file, surge);
            if (surge) entity.setData(ModAttachments.SURGE_PROFILE, (SurgeProfile) store.saved);
            else entity.setData(ModAttachments.PROFILE, (PianoProfile) store.saved);
        } catch (IOException failure) {
            DussekPiano.LOGGER.warn("Falling back to entity data for {}", store.file, failure);
            store.saved = store.current(entity);
        }
    }

    private Object current(InstrumentEntity entity) {
        return surge ? entity.getData(ModAttachments.SURGE_PROFILE) : entity.getData(ModAttachments.PROFILE);
    }

    private void flush(InstrumentEntity entity) {
        Object next = current(entity);
        if (saved == next) return;
        try {
            ProfileFiles.write(file, ProfileFiles.encode(next));
            saved = next;
        } catch (IOException | RuntimeException failure) {
            DussekPiano.LOGGER.error("Cannot save {}", file, failure);
        }
    }

    public static void tick(EntityTickEvent.Post event) {
        if (!(event.getEntity() instanceof InstrumentEntity entity) || entity.level().isClientSide || entity.tickCount % 10 != 0) return;
        var store = LOADED.get(entity);
        if (store != null) store.flush(entity);
    }

    public static void leave(EntityLeaveLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel) || !(event.getEntity() instanceof InstrumentEntity entity)) return;
        var store = LOADED.remove(entity);
        if (store != null) store.flush(entity);
    }
}
