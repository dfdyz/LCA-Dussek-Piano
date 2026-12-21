package com.dfdyz.dpiano.mixin;

import java.util.NavigableMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.ywzj.midi.instrument.player.MidiPlayer;

@Mixin(value = MidiPlayer.class, remap = false)
public interface MidiTempoAccessor {
    @Accessor("startedAt") long dussek$startedAt();
    @Accessor("tempoChanges") NavigableMap<Long, Integer> dussek$tempos();
    @Accessor("ticksPerBeat") int dussek$resolution();
}
