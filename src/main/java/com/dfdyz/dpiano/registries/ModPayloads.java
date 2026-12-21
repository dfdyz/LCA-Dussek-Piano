package com.dfdyz.dpiano.registries;

import com.dfdyz.dpiano.common.network.EditPiano;
import com.dfdyz.dpiano.common.network.ProfileTransfer;
import com.dfdyz.dpiano.common.network.TrackEvent;
import com.dfdyz.dpiano.common.network.EditSurge;
import com.dfdyz.dpiano.common.network.SurgeControl;
import com.dfdyz.dpiano.common.network.SurgeWaveTransfer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.common.NeoForge;

public final class ModPayloads {
    private ModPayloads() {}

    public static void register(IEventBus bus) {
        bus.addListener(EditPiano::register);
        bus.addListener(ProfileTransfer::register);
        bus.addListener(TrackEvent::register);
        bus.addListener(EditSurge::register);
        bus.addListener(SurgeControl::register);
        NeoForge.EVENT_BUS.addListener(SurgeWaveTransfer::expire);
    }
}
