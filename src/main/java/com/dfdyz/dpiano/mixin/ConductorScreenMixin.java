package com.dfdyz.dpiano.mixin;

import com.dfdyz.dpiano.client.conductor.ConductorTracks;
import java.nio.file.Path;
import java.util.List;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.midi.gui.screen.ConductorScreen;
import org.ywzj.midi.instrument.Instrument;
import org.ywzj.midi.instrument.player.ConductorMidiPlayer;

@Mixin(value = ConductorScreen.class, remap = false)
abstract class ConductorScreenMixin {
    @Shadow private Path openedMidi;
    @Shadow private int selectedPart;
    @Shadow private List<Instrument> instruments;
    @Shadow private ConductorMidiPlayer player;
    @Shadow private void saveConfig() { throw new AssertionError(); }
    @Unique private ConductorTracks dpiano$tracks;

    @Inject(method = "bind", at = @At("HEAD"))
    private void dpiano$reset(CallbackInfo ci) { dpiano$tracks = null; }

    @Inject(method = "bind", at = @At("TAIL"))
    private void dpiano$bind(CallbackInfo ci) {
        dpiano$tracks = new ConductorTracks((ConductorScreen) (Object) this, player, instruments, this::saveConfig);
        dpiano$tracks.select(openedMidi, selectedPart);
    }

    @Inject(method = "renderPart", at = @At("TAIL"))
    private void dpiano$select(CallbackInfo ci) {
        if (dpiano$tracks != null) dpiano$tracks.select(openedMidi, selectedPart);
    }

    @Inject(method = "togglePlay", at = @At(value = "INVOKE",
            target = "Lorg/ywzj/midi/instrument/player/ConductorMidiPlayer;play(I)V"))
    private void dpiano$play(CallbackInfo ci) {
        dpiano$tracks.prepare(openedMidi);
    }
}
