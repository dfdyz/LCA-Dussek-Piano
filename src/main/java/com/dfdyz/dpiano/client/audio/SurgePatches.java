package com.dfdyz.dpiano.client.audio;

import com.dfdyz.dpiano.common.component.SurgeEdit;
import com.dfdyz.dpiano.common.network.SurgeWaveCache;
import java.util.Arrays;

public final class SurgePatches {
    private SurgePatches() {}

    public static void apply(SurgeSynth synth, SurgeEdit edit) {
        switch (edit.kind()) {
            case PARAMETER -> synth.setParameter(edit.index(), edit.value());
            case FLAGS -> synth.setParameterFlags(edit.index(), edit.flags() & synth.supportedParameterFlags(edit.index()));
            case TEMPO -> synth.setTempo(edit.value());
            case MACRO -> synth.setMacro(edit.index(), edit.value());
            case CONFIGURE_MACRO -> synth.configureMacro(edit.index(), edit.text(), edit.value() != 0);
            case MODULATION, MUTE, CLEAR -> {
                // Dynamic targets and formula outputs can disappear when an algorithm changes.
                if (edit.output() >= synth.modulationOutputs(edit.source(), edit.scene())) return;
                if (edit.kind() == SurgeEdit.Kind.CLEAR) synth.clearModulation(edit.index(), edit.source(), edit.scene(), edit.output());
                else if (edit.kind() == SurgeEdit.Kind.MUTE) synth.muteModulation(edit.index(), edit.source(), edit.scene(), edit.output(), edit.value() != 0);
                else if (synth.validModulation(edit.index(), edit.source())) synth.setModulation(edit.index(), edit.source(), edit.scene(), edit.output(), edit.value());
            }
            case STEP -> synth.setStep(edit.scene(), edit.index(), edit.source(), edit.value());
            case STEP_OPTIONS -> synth.setStepOptions(edit.scene(), edit.index(), edit.source(), edit.output(), edit.mask());
            case PCM_WAVETABLE -> {
                var wave = SurgeWaveCache.wave(edit.text());
                synth.setWavetablePcm(edit.scene(), edit.index(), wave.size(), wave.samples());
            }
            case WAVETABLE -> {
                int id = Arrays.asList(synth.wavetables()).indexOf(edit.text());
                if (id < 0) throw new IllegalArgumentException("Missing Surge wavetable " + edit.text());
                synth.setWavetable(edit.scene(), edit.index(), id);
            }
            case MSEG -> {
                float[] data = new float[edit.points().size()];
                for (int i = 0; i < data.length; i++) data[i] = edit.points().get(i);
                synth.setMseg(edit.scene(), edit.index(), data);
            }
            case REORDER_FX -> synth.reorderFx(edit.index(), edit.source(), edit.output());
        }
    }
}
