package com.dfdyz.dpiano.mixin;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.client.PianoClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.midi.network.handler.PlayNoteHandler;
import org.ywzj.midi.network.message.CPlayNote;

// Intercept only the final sample playback calls, after YWZJ updates poses and keys.
@Mixin(value = PlayNoteHandler.class, remap = false)
abstract class PlayNoteHandlerMixin {
    @Inject(method = "play", cancellable = true, at = @At(value = "INVOKE",
            target = "Lorg/ywzj/midi/audio/NotePlayer;playClientNote(Ljava/util/UUID;Lnet/minecraft/world/phys/Vec3;Lorg/ywzj/midi/instrument/Instrument;IIIII)V"))
    private static void dussek$press(CPlayNote note, CallbackInfo ci) {
        if (DussekPiano.GRAND_A.equals(note.instrumentId)) {
            PianoClient.press(note);
            ci.cancel();
        }
    }

    @Inject(method = "play", cancellable = true, at = @At(value = "INVOKE",
            target = "Lorg/ywzj/midi/audio/NotePlayer;stopClientNote(Ljava/util/UUID;)V"))
    private static void dussek$stop(CPlayNote note, CallbackInfo ci) {
        if (PianoClient.stop(note.uuid)) ci.cancel();
    }
}
