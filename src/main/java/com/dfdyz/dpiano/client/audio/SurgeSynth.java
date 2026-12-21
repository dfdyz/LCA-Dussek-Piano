package com.dfdyz.dpiano.client.audio;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Create, play, edit and close each instance on its synthesis thread. */
public final class SurgeSynth implements PianoSynth {
    public static final int MIN_POLYPHONY = 2;
    public static final int MAX_POLYPHONY = 64;
    public static final int EXTENDED = 1;
    public static final int ABSOLUTE = 2;
    public static final int TEMPO_SYNC = 4;
    public static final int DEACTIVATED = 8;
    private static final int EVENT_BYTES = 4 * Integer.BYTES;
    private static final int FRAME_BYTES = 2 * Float.BYTES;

    private volatile Thread owner = Thread.currentThread();
    private final ByteBuffer events = ByteBuffer.allocateDirect(MAX_EVENTS * EVENT_BYTES).order(ByteOrder.nativeOrder());
    private final ByteBuffer pcm = ByteBuffer.allocateDirect(BLOCK * FRAME_BYTES).order(ByteOrder.nativeOrder());
    private long handle;
    private final ByteBuffer noteIds = ByteBuffer.allocateDirect(MAX_EVENTS * Integer.BYTES).order(ByteOrder.nativeOrder());
    private boolean identifiedNotes;
    private int lastFrame = -1;

    public SurgeSynth(Path library, Path dataPath) {
        System.load(library.toAbsolutePath().toString());
        handle = create(RATE, dataPath.toAbsolutePath().toString());
        if (handle == 0) throw new IllegalStateException("Cannot create Surge engine");
    }

    private void checkOwner() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("Wrong synth thread");
        if (handle == 0) throw new IllegalStateException("Closed synth");
    }

    /** Release the current thread's ownership for handoff to a synthesis worker. */
    public synchronized SurgeSynth detach() {
        checkOwner();
        detach(handle);
        owner = null;
        return this;
    }

    /** Claim a detached instance on the calling thread. */
    public synchronized SurgeSynth attach() {
        if (handle == 0 || owner != null) throw new IllegalStateException("Expected detached Surge synth");
        attach(handle);
        owner = Thread.currentThread();
        return this;
    }

    public boolean loadPatch(Path path) {
        checkOwner();
        return loadPatch(handle, path.toAbsolutePath().toString());
    }

    @Override public void midi(int frame, int status, int data1, int data2) {
        midi(frame, status, data1, data2, -1);
    }

    public void midi(int frame, int status, int data1, int data2, int noteId) {
        checkOwner();
        if (frame < 0 || frame < lastFrame || frame >= BLOCK || !events.hasRemaining() || noteId < -1
                || status < 0x80 || status > 0xef || (status & 0xf0) == 0xc0
                || data1 < 0 || data1 > 127 || data2 < 0 || data2 > 127) {
            throw new IllegalArgumentException("Invalid MIDI event or block full");
        }
        events.putInt(frame).putInt(status).putInt(data1).putInt(data2);
        noteIds.putInt(noteId);
        identifiedNotes |= noteId >= 0;
        lastFrame = frame;
    }

    public int eventCapacity() {
        checkOwner();
        return events.remaining() / EVENT_BYTES;
    }

    @Override public ByteBuffer render(int frames) {
        checkOwner();
        if (frames <= lastFrame || frames < 1 || frames > BLOCK) throw new IllegalArgumentException("Invalid block size");
        pcm.clear().order(ByteOrder.nativeOrder());
        int count = events.position() / EVENT_BYTES;
        if (identifiedNotes) processNotes(handle, events, count, pcm, frames, noteIds);
        else process(handle, events, count, pcm, frames);
        noteIds.clear();
        identifiedNotes = false;
        events.clear();
        lastFrame = -1;
        return pcm.limit(frames * FRAME_BYTES);
    }

    public int parameterCount() {
        checkOwner();
        return parameterCount(handle);
    }

    public String parameterName(int index) {
        checkOwner();
        return parameterName(handle, index);
    }

    public String parameterDisplay(int index) {
        checkOwner();
        return parameterDisplay(handle, index);
    }

    public float getParameter(int index) {
        checkOwner();
        return getParameter(handle, index);
    }

    public void setParameter(int index, float value) {
        checkOwner();
        if (!Float.isFinite(value) || value < 0 || value > 1) {
            throw new IllegalArgumentException("Expected a normalized Surge parameter in [0, 1]");
        }
        setParameter(handle, index, value);
    }

    public void importWavetable(int scene, int osc, Path path) {
        checkOwner();
        importWavetable(handle, scene, osc, path.toAbsolutePath().toString());
    }

    public void savePatch(Path path) {
        checkOwner();
        Path destination = path.toAbsolutePath();
        try {
            Path temporary = Files.createTempFile(destination.getParent(), "surge-", ".fxp");
            try {
                savePatch(handle, temporary.toString());
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public SurgeParameter parameter(int index) {
        checkOwner();
        return parameter(handle, index);
    }

    public float parseParameter(int index, String text) {
        checkOwner();
        return parseParameter(handle, index, text);
    }

    public void setTempo(double bpm) {
        checkOwner();
        setTempo(handle, bpm);
    }

    public float[] visualization(int frames) {
        checkOwner();
        return visualization(handle, frames);
    }

    public void setMacro(int macro, float value) {
        checkOwner();
        setMacro(handle, macro, value);
    }

    public float getMacro(int macro) {
        checkOwner();
        return getMacro(handle, macro);
    }

    public void configureMacro(int macro, String label, boolean bipolar) {
        checkOwner();
        configureMacro(handle, macro, label, bipolar);
    }

    public String macroLabel(int macro) {
        checkOwner();
        return macroLabel(handle, macro);
    }

    public boolean macroBipolar(int macro) {
        checkOwner();
        return macroBipolar(handle, macro);
    }

    public boolean validModulation(int index, int source) {
        checkOwner();
        return validModulation(handle, index, source);
    }

    public int[] modulationRoutes() {
        checkOwner();
        return modulationRoutes(handle);
    }

    public float getModulation(int index, int source, int scene, int output) {
        checkOwner();
        return getModulation(handle, index, source, scene, output);
    }

    public void setModulation(int index, int source, int scene, int output, float depth) {
        checkOwner();
        setModulation(handle, index, source, scene, output, depth);
    }

    public void muteModulation(int index, int source, int scene, int output, boolean muted) {
        checkOwner();
        muteModulation(handle, index, source, scene, output, muted);
    }

    public void clearModulation(int index, int source, int scene, int output) {
        checkOwner();
        clearModulation(handle, index, source, scene, output);
    }

    public int lfoShape(int scene, int lfo) {
        checkOwner();
        return lfoShape(handle, scene, lfo);
    }

    public float[] steps(int scene, int lfo) {
        checkOwner();
        return steps(handle, scene, lfo);
    }

    public void setStep(int scene, int lfo, int step, float value) {
        checkOwner();
        setStep(handle, scene, lfo, step, value);
    }

    public long[] stepOptions(int scene, int lfo) {
        checkOwner();
        return stepOptions(handle, scene, lfo);
    }

    public void setStepOptions(int scene, int lfo, int start, int end, long mask) {
        checkOwner();
        setStepOptions(handle, scene, lfo, start, end, mask);
    }

    public float[] mseg(int scene, int lfo) {
        checkOwner();
        return mseg(handle, scene, lfo);
    }

    public void setMseg(int scene, int lfo, float[] data) {
        checkOwner();
        setMseg(handle, scene, lfo, data);
    }

    public float[] msegPreview(int scene, int lfo, int frames) {
        checkOwner();
        return msegPreview(handle, scene, lfo, frames);
    }

    public String[] wavetables() {
        checkOwner();
        return wavetables(handle);
    }

    public void setWavetablePcm(int scene, int osc, int frameSize, float[] samples) {
        checkOwner();
        setWavetablePcm(handle, scene, osc, frameSize, samples);
    }

    public void setWavetable(int scene, int osc, int id) {
        checkOwner();
        setWavetable(handle, scene, osc, id);
    }

    public int wavetableId(int scene, int osc) {
        checkOwner();
        return wavetableId(handle, scene, osc);
    }

    public int wavetableFrames(int scene, int osc) {
        checkOwner();
        return wavetableFrames(handle, scene, osc);
    }

    public float[] wavetableFrame(int scene, int osc, int frame) {
        checkOwner();
        return wavetableFrame(handle, scene, osc, frame);
    }

    public void reorderFx(int source, int target, int mode) {
        checkOwner();
        reorderFx(handle, source, target, mode);
    }

    public void setTuning(String scl, String kbm) {
        checkOwner();
        setTuning(handle, scl, kbm);
    }

    public String formula(int scene, int lfo) {
        checkOwner();
        return formula(handle, scene, lfo);
    }

    public void setFormula(int scene, int lfo, String code) {
        checkOwner();
        setFormula(handle, scene, lfo, code);
    }

    public String wavetableScript(int scene, int osc) {
        checkOwner();
        return wavetableScript(handle, scene, osc);
    }

    public void setWavetableScript(int scene, int osc, String code, int resolutionBase, int frames) {
        checkOwner();
        setWavetableScript(handle, scene, osc, code, resolutionBase, frames);
    }

    public void setMpe(boolean enabled) {
        checkOwner();
        setMpe(handle, enabled);
    }

    public void noteExpression(int noteId, int type, float value) {
        checkOwner();
        noteExpression(handle, noteId, type, value);
    }

    public byte[] saveRaw() {
        checkOwner();
        return saveRaw(handle);
    }

    public void loadRaw(byte[] data) {
        checkOwner();
        loadRaw(handle, data);
    }

    public void setPolyphony(int voices) {
        checkOwner();
        setPolyphony(handle, voices);
    }

    public int polyphony() {
        checkOwner();
        return polyphony(handle);
    }

    public void setTransport(double ppq, boolean playing) {
        checkOwner();
        setTransport(handle, ppq, playing);
    }

    public boolean noteActive(int noteId) {
        checkOwner();
        return noteActive(handle, noteId);
    }

    public float[] spectrum(int frames) {
        checkOwner();
        return spectrum(handle, frames);
    }

    public float[] levels() {
        checkOwner();
        return levels(handle);
    }

    public float[] parameterValues() {
        checkOwner();
        return parameterValues(handle);
    }

    public String[] parameterDisplays() {
        checkOwner();
        return parameterDisplays(handle);
    }

    public SurgeParameter[] parameters() {
        checkOwner();
        return parameters(handle);
    }

    public void setParameters(int[] indices, float[] values) {
        checkOwner();
        setParameters(handle, indices, values);
    }

    public void captureWavetable(int scene, int osc, int slot) {
        checkOwner();
        captureWavetable(handle, scene, osc, slot);
    }

    public void restoreWavetable(int scene, int osc, int slot) {
        checkOwner();
        restoreWavetable(handle, scene, osc, slot);
    }

    public boolean hasWavetableSnapshot(int scene, int osc, int slot) {
        checkOwner();
        return hasWavetableSnapshot(handle, scene, osc, slot);
    }

    public void setParameterFlags(int index, int flags) {
        checkOwner();
        setParameterFlags(handle, index, flags);
    }

    public int parameterFlags(int index) {
        checkOwner();
        return parameterFlags(handle, index);
    }

    public int supportedParameterFlags(int index) {
        checkOwner();
        return supportedParameterFlags(handle, index);
    }

    public String parameterDisplayAt(int index, float normalized) {
        checkOwner();
        return parameterDisplayAt(handle, index, normalized);
    }

    public String[] modulationSources() {
        checkOwner();
        return modulationSources(handle);
    }

    public int modulationOutputs(int source, int scene) {
        checkOwner();
        return modulationOutputs(handle, source, scene);
    }

    public boolean modulationBipolar(int source) {
        checkOwner();
        return modulationBipolar(handle, source);
    }

    public float[] lfoPreview(int scene, int lfo, int frames) {
        checkOwner();
        return lfoPreview(handle, scene, lfo, frames);
    }

    public float[] oscillatorPreview(int scene, int osc, int frames) {
        checkOwner();
        return oscillatorPreview(handle, scene, osc, frames);
    }

    public float[] envelopePreview(int scene, int envelope, int frames) {
        checkOwner();
        return envelopePreview(handle, scene, envelope, frames);
    }

    public float[] filterResponse(int scene, int filter, int bins) {
        checkOwner();
        return filterResponse(handle, scene, filter, bins);
    }

    public String[] fxPresets(int slot) {
        checkOwner();
        return fxPresets(handle, slot);
    }

    public void loadFxPreset(int slot, int index) {
        checkOwner();
        loadFxPreset(handle, slot, index);
    }

    public String[] impulseResponses(int slot) {
        checkOwner();
        return impulseResponses(handle, slot);
    }

    public void loadImpulseResponse(int slot, int index) {
        checkOwner();
        loadImpulseResponse(handle, slot, index);
    }

    public String[] modulatorPresets() {
        checkOwner();
        return modulatorPresets(handle);
    }

    public void loadModulatorPreset(int scene, int lfo, int index) {
        checkOwner();
        loadModulatorPreset(handle, scene, lfo, index);
    }

    private static native String[] modulatorPresets(long handle);
    private static native void loadModulatorPreset(long handle, int scene, int lfo, int index);

    public void captureOscillator(int scene, int osc) {
        checkOwner();
        captureOscillator(handle, scene, osc);
    }

    public void pasteOscillator(int scene, int osc) {
        checkOwner();
        pasteOscillator(handle, scene, osc);
    }

    public boolean hasOscillatorClipboard() {
        checkOwner();
        return hasOscillatorClipboard(handle);
    }

    private static native void captureOscillator(long handle, int scene, int osc);
    private static native void pasteOscillator(long handle, int scene, int osc);
    private static native boolean hasOscillatorClipboard(long handle);

    private static native float[] oscillatorPreview(long handle, int scene, int osc, int frames);
    private static native float[] envelopePreview(long handle, int scene, int envelope, int frames);
    private static native float[] filterResponse(long handle, int scene, int filter, int bins);
    private static native String[] fxPresets(long handle, int slot);
    private static native void loadFxPreset(long handle, int slot, int index);
    private static native String[] impulseResponses(long handle, int slot);
    private static native void loadImpulseResponse(long handle, int slot, int index);

    private static native void setPolyphony(long handle, int voices);
    private static native int polyphony(long handle);
    private static native void setTransport(long handle, double ppq, boolean playing);
    private static native boolean noteActive(long handle, int noteId);
    private static native float[] spectrum(long handle, int frames);
    private static native float[] levels(long handle);
    private static native float[] parameterValues(long handle);
    private static native String[] parameterDisplays(long handle);
    private static native SurgeParameter[] parameters(long handle);
    private static native void setParameters(long handle, int[] indices, float[] values);
    private static native void captureWavetable(long handle, int scene, int osc, int slot);
    private static native void restoreWavetable(long handle, int scene, int osc, int slot);
    private static native boolean hasWavetableSnapshot(long handle, int scene, int osc, int slot);
    private static native void setParameterFlags(long handle, int index, int flags);
    private static native int parameterFlags(long handle, int index);
    private static native int supportedParameterFlags(long handle, int index);
    private static native String parameterDisplayAt(long handle, int index, float normalized);
    private static native String[] modulationSources(long handle);
    private static native int modulationOutputs(long handle, int source, int scene);
    private static native boolean modulationBipolar(long handle, int source);
    private static native float[] lfoPreview(long handle, int scene, int lfo, int frames);
    private static native void importWavetable(long handle, int scene, int osc, String path);
    private static native void savePatch(long handle, String path);
    private static native void processNotes(long handle, ByteBuffer events, int count, ByteBuffer pcm, int frames, ByteBuffer ids);
    private static native SurgeParameter parameter(long handle, int index);
    private static native float parseParameter(long handle, int index, String text);
    private static native void setTempo(long handle, double bpm);
    private static native float[] visualization(long handle, int frames);
    private static native void setMacro(long handle, int macro, float value);
    private static native float getMacro(long handle, int macro);
    private static native void configureMacro(long handle, int macro, String label, boolean bipolar);
    private static native String macroLabel(long handle, int macro);
    private static native boolean macroBipolar(long handle, int macro);
    private static native boolean validModulation(long handle, int index, int source);
    private static native int[] modulationRoutes(long handle);
    private static native float getModulation(long handle, int index, int source, int scene, int output);
    private static native void setModulation(long handle, int index, int source, int scene, int output, float depth);
    private static native void muteModulation(long handle, int index, int source, int scene, int output, boolean muted);
    private static native void clearModulation(long handle, int index, int source, int scene, int output);
    private static native int lfoShape(long handle, int scene, int lfo);
    private static native float[] steps(long handle, int scene, int lfo);
    private static native void setStep(long handle, int scene, int lfo, int step, float value);
    private static native long[] stepOptions(long handle, int scene, int lfo);
    private static native void setStepOptions(long handle, int scene, int lfo, int start, int end, long mask);
    private static native float[] mseg(long handle, int scene, int lfo);
    private static native void setMseg(long handle, int scene, int lfo, float[] data);
    private static native float[] msegPreview(long handle, int scene, int lfo, int frames);
    private static native String[] wavetables(long handle);
    private static native void setWavetablePcm(long handle, int scene, int osc, int frameSize, float[] samples);
    private static native void setWavetable(long handle, int scene, int osc, int id);
    private static native int wavetableId(long handle, int scene, int osc);
    private static native int wavetableFrames(long handle, int scene, int osc);
    private static native float[] wavetableFrame(long handle, int scene, int osc, int frame);
    private static native void reorderFx(long handle, int source, int target, int mode);
    private static native void setTuning(long handle, String scl, String kbm);
    private static native String formula(long handle, int scene, int lfo);
    private static native void setFormula(long handle, int scene, int lfo, String code);
    private static native String wavetableScript(long handle, int scene, int osc);
    private static native void setWavetableScript(long handle, int scene, int osc, String code, int resolutionBase, int frames);
    private static native void setMpe(long handle, boolean enabled);
    private static native void noteExpression(long handle, int noteId, int type, float value);
    private static native byte[] saveRaw(long handle);
    private static native void loadRaw(long handle, byte[] data);

    @Override public synchronized void close() {
        if (handle == 0) return;
        if (owner != null) checkOwner();
        destroy(handle);
        handle = 0;
    }

    private static native void detach(long handle);
    private static native void attach(long handle);
    private static native long create(int rate, String dataPath);
    private static native void destroy(long handle);
    private static native boolean loadPatch(long handle, String path);
    private static native void process(long handle, ByteBuffer events, int count, ByteBuffer pcm, int frames);
    private static native void setParameter(long handle, int index, float value);
    private static native int parameterCount(long handle);
    private static native float getParameter(long handle, int index);
    private static native String parameterName(long handle, int index);
    private static native String parameterDisplay(long handle, int index);
}
