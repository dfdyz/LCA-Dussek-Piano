package com.dfdyz.dpiano.mixin;

import com.dfdyz.dpiano.common.midi.SurgeReceiver;
import java.util.HashSet;
import java.util.List;
import java.util.NavigableMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.midi.instrument.player.MidiPlayer;

@Mixin(value = MidiPlayer.class, remap = false)
abstract class MidiClockMixin {
    @Shadow private int ticksPerBeat;
    @Shadow @org.spongepowered.asm.mixin.Final private NavigableMap<Long, Integer> tempoChanges;
    @Shadow public abstract List<MidiPlayer.Channel> getChannels();

    @Inject(method = "resetClock", at = @At("RETURN"))
    private void surge$seek(long tick, CallbackInfo ci) { surge$publish(tick); }

    @Inject(method = "tickWait", at = @At("RETURN"))
    private void surge$tempo(long tick, CallbackInfo ci) {
        if (tick > 0 && tempoChanges.containsKey(tick)) surge$publish(tick);
    }

    @org.spongepowered.asm.mixin.Unique
    private void surge$publish(long tick) {
        if (ticksPerBeat <= 0) return;
        double tempo = Math.clamp(60_000_000.0 / tempoChanges.floorEntry(tick).getValue(), 20, 400);
        var notified = new HashSet<SurgeReceiver>();
        for (var channel : getChannels()) {
            for (var receiver : channel.getReceivers().values()) {
                if (receiver instanceof SurgeReceiver surge && notified.add(surge)) surge.transport(tempo, (double) tick / ticksPerBeat);
            }
        }
    }
}
