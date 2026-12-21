package com.dfdyz.dpiano.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.ywzj.midi.instrument.player.MidiPlayer;

import java.util.NavigableMap;

@Mixin(value = MidiPlayer.class, remap = false)
public interface MidiTempoAccessor {
    @Accessor("startedAt") long dussek$startedAt();
    @Accessor("tempoChanges") NavigableMap<Long, Integer> dussek$tempos();
    @Accessor("ticksPerBeat") int dussek$resolution();
}
