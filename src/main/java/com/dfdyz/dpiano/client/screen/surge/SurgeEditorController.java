package com.dfdyz.dpiano.client.screen.surge;

import com.dfdyz.dpiano.client.audio.SurgeParameter;
import com.dfdyz.dpiano.client.audio.SurgePatches;
import com.dfdyz.dpiano.client.audio.SurgeResources;
import com.dfdyz.dpiano.client.audio.SurgeSynth;
import com.dfdyz.dpiano.client.audio.SurgeWaveImport;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorScreen.Controller;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorScreen.Parameter;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorScreen.Preset;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorScreen.Snapshot;
import com.dfdyz.dpiano.common.component.SurgeEdit;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntUnaryOperator;
import net.neoforged.fml.loading.FMLPaths;

/** The UI publishes requests. Only reset, updated and drain run on the synthesis thread. */
public final class SurgeEditorController implements Controller {
    record View(int scene, int group, int entry, int source, int output, int frame, int oscillator, int lfo) {}
    record Macro(String label, boolean bipolar, float value) {}
    record Route(int index, int source, int scene, int output, float depth, boolean muted) {}
    record Wave(List<String> names, int id, int frames, float[] samples, String script, boolean canPaste,
                boolean snapshotA, boolean snapshotB) {}
    record Lfo(int shape, float[] steps, long[] options, float[] segments, float[] preview, String formula,
               List<String> presets) {}
    record Detail(View view, List<Macro> macros, List<Route> routes, BitSet targets, int outputs, Wave wave, Lfo lfo,
                  float[] plot, float[] second, List<String> effects, List<String> impulses) {}
    record Frame(Snapshot snapshot, List<SurgeParameter> definitions, double tempo, Detail detail) {}
    record Options(int index, int flags, int supported, String defaultText, String minimum, String maximum,
                   List<String> choices) {}
    private record Request(long generation, Consumer<SurgeSynth> action) {}

    private final Consumer<String> load;
    private final BiConsumer<Integer, Float> parameter;
    private final Consumer<SurgeEdit> edit;
    private final Runnable flush;
    private final BiConsumer<Integer, Boolean> note;
    private IntUnaryOperator noteIds = key -> -1;
    private int lastKey = -1;
    private int octave = 48;
    private int velocity = 100;
    private record Performance(int bend, int wheel, int pressure) {}
    private static final Performance NEUTRAL = new Performance(8192, 0, 0);
    private volatile Performance performance = NEUTRAL;
    private Performance appliedPerformance = NEUTRAL;
    private String localName = "";
    private View lastView;
    private volatile boolean mpe;
    private String scale = "";
    private String mapping = "";
    private final Consumer<Boolean> stereo;
    private final ArrayBlockingQueue<Request> commands = new ArrayBlockingQueue<>(64);
    private final ConcurrentLinkedQueue<Runnable> responses = new ConcurrentLinkedQueue<>();
    private volatile List<Preset> presets = List.of();
    private volatile Frame frame = new Frame(new Snapshot(0, "", List.of(), "…", true), List.of(), 120, null);
    private volatile View requested;
    private volatile int inspected = -1;
    private volatile Options options;
    private volatile float[] audio;
    private volatile float[] spectrum;
    private volatile boolean spectrumVisible;
    private volatile boolean capture;
    private volatile String message = "";
    private volatile boolean local;
    private volatile long fileRequest;

    // Only the owner of the native handle mutates these buffers.
    private final List<Parameter> parameters = new ArrayList<>();
    private final List<SurgeParameter> definitions = new ArrayList<>();
    private final BitSet dirty = new BitSet();
    private long generation;
    private String patchId;
    private int count;
    private double tempo;
    private int settle;
    private boolean publish;
    private Detail detail;
    private List<String> wavetables;
    private List<String> modulatorPresets;

    public SurgeEditorController(Consumer<String> loadPatch, BiConsumer<Integer, Float> setParameter,
                                 Runnable flush, Consumer<SurgeEdit> edit, BiConsumer<Integer, Boolean> note,
                                 Consumer<Boolean> stereo) {
        this.load = loadPatch;
        this.parameter = setParameter;
        this.flush = flush;
        this.edit = edit;
        this.note = note;
        this.stereo = stereo;
    }

    public void setPresets(List<Preset> presets) { this.presets = List.copyOf(presets); }
    public boolean active() { return requested != null; }
    public boolean idle() { return commands.isEmpty(); }
    public void restoreLocal(SurgeSynth synth, byte[] data) {
        synth.loadRaw(data);
        reset(synth, patchId);
        local = true;
    }
    public boolean local() { return local; }
    @Override public List<Preset> presets() { return presets; }
    @Override public Snapshot snapshot() { return frame.snapshot(); }
    @Override public void loadPatch(String id) {
        fileRequest++;
        flush.run();
        load.accept(id);
        local = false;
    }
    @Override public void setParameter(long generation, int index, float value) {
        if (generation != snapshot().generation() || snapshot().busy()) return;
        if (local) edit(SurgeEdit.parameter(index, value));
        else parameter.accept(index, value);
    }

    public void error(String message) {
        this.message = message == null ? "Surge XT" : message;
    }

    Frame frame() { return frame; }
    String message() { return message; }
    public void setNoteIdResolver(IntUnaryOperator lookup) { noteIds = lookup; }
    public int velocity() { return velocity; }
    void velocity(int velocity) { this.velocity = Math.clamp(velocity, 1, 127); }
    void performance(int bend, int wheel, int pressure) {
        performance = new Performance(bend, wheel, pressure);
    }

    private void perform(SurgeSynth synth) {
        Performance value = performance;
        if (value.bend() != appliedPerformance.bend()) synth.midi(0, 0xe0, value.bend() & 127, value.bend() >> 7);
        if (value.wheel() != appliedPerformance.wheel()) synth.midi(0, 0xb0, 1, value.wheel());
        if (value.pressure() != appliedPerformance.pressure()) synth.midi(0, 0xd0, value.pressure(), 0);
        appliedPerformance = value;
    }
    void note(int key, boolean down) {
        note.accept(key, down);
        if (down) lastKey = key;
    }
    void expression(int type, float value) {
        int id = noteIds.applyAsInt(lastKey);
        if (id >= 0) submit(synth -> synth.noteExpression(id, type, value));
    }
    int octave() { return octave; }
    void octave(int root) { octave = root; }
    String localName() { return localName; }
    boolean mpe() { return mpe; }
    void mpe(boolean enabled) {
        submit(synth -> {
            synth.setMpe(enabled);
            mpe = enabled;
        });
    }
    String scale() { return scale; }
    String mapping() { return mapping; }
    void rememberTuning(String scl, String kbm) {
        scale = scl;
        mapping = kbm;
    }
    void stereo(boolean enabled) { stereo.accept(enabled); }
    void edit(SurgeEdit change) {
        if (!local) edit.accept(change);
        else submit(synth -> {
            if (!local) return;
            SurgePatches.apply(synth, change);
            updated(synth, change);
        });
    }

    void localChange(Consumer<SurgeSynth> change) {
        flush.run();
        long token = fileRequest;
        submit(synth -> {
            if (token != fileRequest) return;
            change.accept(synth);
            local = true;
            settle = 2;
            message = "";
        });
    }

    private static Path file(String name) {
        String filename = name.strip();
        if (filename.isEmpty() || filename.length() > 128 || !filename.matches("[\\p{L}\\p{N} _().-]+")) {
            throw new IllegalArgumentException("Invalid filename");
        }
        return FMLPaths.CONFIGDIR.get().resolve("dussek_piano/surge/local").resolve(filename);
    }

    private static Path fxp(String name) {
        Path path = file(name);
        if (path.toString().toLowerCase(java.util.Locale.ROOT).endsWith(".fxp")) return path;
        return path.resolveSibling(path.getFileName() + ".fxp");
    }

    void importWave(int scene, int oscillator, String name) {
        Path source = file(name);
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (!lower.endsWith(".wt") && !lower.endsWith(".wav")) throw new IllegalArgumentException("Expected .wt / .wav");
        localChange(synth -> synth.importWavetable(scene, oscillator, source));
    }

    void shareWave(int scene, int oscillator, String name) {
        if (local) throw new IllegalArgumentException(SurgeControls.tr("local_only"));
        Path source = file(name);
        long current = snapshot().generation();
        CompletableFuture.runAsync(() -> {
            try {
                var wave = SurgeWaveImport.read(source, scene, oscillator);
                responses.add(() -> {
                    if (!local && current == snapshot().generation()) edit.accept(wave);
                });
            } catch (IOException | IllegalArgumentException failure) {
                error(failure.getMessage());
            }
        });
    }

    void importPatch(String name) {
        Path source = fxp(name);
        localName = name.strip();
        flush.run();
        long token = ++fileRequest;
        long version = snapshot().generation();
        message = "…";
        CompletableFuture.runAsync(() -> {
            try (var staging = SurgeResources.prepare(FMLPaths.CONFIGDIR.get()).open()) {
                if (!staging.loadPatch(source)) throw new IOException("Cannot open " + source);
                byte[] data = staging.saveRaw();
                if (fileRequest != token || version != snapshot().generation()) return;
                submit(synth -> {
                    if (token != fileRequest || version != generation) return;
                    synth.loadRaw(data);
                    reset(synth, source.getFileName().toString());
                    local = true;
                    message = source.getFileName().toString();
                });
            } catch (IOException | RuntimeException failure) {
                if (token == fileRequest) error(failure.getMessage());
            }
        });
    }

    void exportPatch(String name) {
        Path target = fxp(name);
        localName = name.strip();
        flush.run();
        submit(synth -> {
            byte[] data = synth.saveRaw();
            CompletableFuture.runAsync(() -> {
                try (var staging = SurgeResources.prepare(FMLPaths.CONFIGDIR.get()).open()) {
                    Files.createDirectories(target.getParent());
                    staging.loadRaw(data);
                    staging.savePatch(target);
                    message = target.toString();
                } catch (IOException | RuntimeException failure) {
                    error(failure.getMessage());
                }
            });
        });
    }
    void flush() { flush.run(); }
    View lastView() { return lastView; }
    void view(View view) {
        lastView = view;
        requested = view;
    }
    Options options(int index) {
        inspected = index;
        var current = options;
        return current != null && current.index() == index ? current : null;
    }
    float[] spectrum() { return spectrum; }

    float[] capture(boolean showSpectrum) {
        spectrumVisible = showSpectrum;
        capture = true;
        return audio;
    }

    void detach() {
        requested = null;
        performance = NEUTRAL;
        capture = false;
        stereo.accept(false);
        flush.run();
    }

    void submit(Consumer<SurgeSynth> action) {
        message = "";
        if (!commands.offer(new Request(snapshot().generation(), action))) error("Surge XT • busy");
    }

    void parse(int index, String text, Consumer<Float> accept) {
        long current = snapshot().generation();
        submit(synth -> {
            float value = synth.parseParameter(index, text);
            if (!Float.isFinite(value) || value < 0 || value > 1) throw new IllegalArgumentException(text);
            responses.add(() -> {
                if (current == snapshot().generation()) accept.accept(value);
            });
        });
    }

    void poll() {
        for (Runnable task; (task = responses.poll()) != null;) task.run();
    }

    public void reset(SurgeSynth synth, String presetId) {
        reset(synth, presetId, List.of());
    }

    public void reset(SurgeSynth synth, String presetId, List<SurgeEdit> edits) {
        local = false;
        mpe = false;
        appliedPerformance = NEUTRAL;
        generation++;
        patchId = presetId;
        tempo = 120;
        for (SurgeEdit change : edits) if (change.kind() == SurgeEdit.Kind.TEMPO) tempo = change.value();
        count = synth.parameterCount();
        parameters.clear();
        definitions.clear();
        dirty.clear();
        settle = 0;
        detail = null;
        options = null;
        audio = null;
        spectrum = null;
        message = "";
        frame = new Frame(new Snapshot(generation, patchId, List.of(), "…", true), List.of(), tempo, null);
        publish = true;
    }

    public void updated(SurgeSynth synth, int index) {
        if (index < 0 || index >= count) return;
        dirty.set(index);
        if (detail != null && detail.view().group() != 7 && index < definitions.size()) {
            var changed = definitions.get(index);
            var view = detail.view();
            if (view.group() != 10 || changed.group() == 2 && changed.entry() == view.oscillator()
                    || changed.group() == 6 && changed.entry() == view.lfo() + 17) detail = null;
        }
        if (index < definitions.size() && definitions.get(index).type() != 2) {
            // OSC/FX algorithms update their dependent controls during the next DSP block.
            settle = 2;
        }
    }

    public void updated(SurgeSynth synth, SurgeEdit change) {
        switch (change.kind()) {
            case PARAMETER, FLAGS -> updated(synth, change.index());
            case TEMPO -> tempo = change.value();
            case REORDER_FX, WAVETABLE, PCM_WAVETABLE -> settle = 2;
            default -> detail = null;
        }
        publish = true;
    }

    private void read(SurgeSynth synth, int index) {
        if (index == inspected) options = null;
        var definition = synth.parameter(index);
        var parameter = new Parameter(index, synth.parameterName(index), synth.getParameter(index), synth.parameterDisplay(index));
        if (index == parameters.size()) {
            parameters.add(parameter);
            definitions.add(definition);
        } else {
            parameters.set(index, parameter);
            definitions.set(index, definition);
        }
    }

    private Options inspect(SurgeSynth synth, int index) {
        var p = definitions.get(index);
        List<String> choices = new ArrayList<>();
        int steps = Math.round(p.max() - p.min());
        if (p.type() == 0 && steps > 0 && steps <= 128) {
            for (int i = 0; i <= steps; i++) {
                String label = synth.parameterDisplayAt(index, .005f + .99f * i / steps);
                choices.add(label.isBlank() ? Integer.toString(Math.round(p.min()) + i) : label);
            }
        }
        String label = Float.isFinite(p.defaultValue()) && p.defaultValue() >= 0 && p.defaultValue() <= 1
                ? synth.parameterDisplayAt(index, p.defaultValue()) : "";
        return new Options(index, synth.parameterFlags(index), synth.supportedParameterFlags(index), label,
                synth.parameterDisplayAt(index, 0), synth.parameterDisplayAt(index, 1), List.copyOf(choices));
    }

    public void drain(SurgeSynth synth) {
        View view = requested;
        try {
            if (appliedPerformance != performance) perform(synth);
            if (view == null) {
                detail = null;
                if (commands.isEmpty()) return;
            }
            Request command = commands.poll();
            if (command != null && command.generation() == generation) {
                command.action().accept(synth);
                detail = null;
            }
            if (view == null) return;
            if (capture) {
                capture = false;
                if (spectrumVisible) spectrum = synth.spectrum(4096);
                audio = synth.visualization(2048);
            }
            if (settle > 0 && --settle == 0) {
                dirty.set(0, count);
                detail = null;
            }
            // Spread initialization and dynamic rebinds across audio blocks.
            for (int budget = 32; budget > 0; budget--) {
                int index = dirty.nextSetBit(0);
                if (index < 0 || index >= parameters.size()) index = parameters.size();
                if (index == count) break;
                read(synth, index);
                dirty.clear(index);
                publish = true;
            }
            if (parameters.size() < count || !dirty.isEmpty()) return;
            int target = inspected;
            if (target >= 0 && target < count && (options == null || options.index() != target)) {
                options = inspect(synth, target);
                publish = true;
            }
            if (detail == null || !detail.view().equals(view)) {
                detail = detail(synth, view);
                publish = true;
            }
            if (publish) {
                frame = new Frame(new Snapshot(generation, patchId, parameters, "", false), List.copyOf(definitions), tempo, detail);
                publish = false;
            }
        } catch (RuntimeException failure) {
            error(failure.getMessage());
        }
    }

    private Detail detail(SurgeSynth synth, View view) {
        int scene = view.scene(), entry = view.entry();
        List<Macro> macros = new ArrayList<>();
        List<Route> routes = new ArrayList<>();
        BitSet targets = new BitSet();
        if (view.source() > 0) {
            for (SurgeParameter p : definitions) {
                if (p.modulatable() && (p.scene() == 0 || p.scene() == scene + 1)
                        && synth.validModulation(p.index(), view.source())) targets.set(p.index());
            }
        }
        if (view.group() == 8 || view.group() == 10 || view.source() > 0) {
            for (int i = 0; i < 8; i++) macros.add(new Macro(synth.macroLabel(i), synth.macroBipolar(i), synth.getMacro(i)));
        }
        if (view.group() == 8 || view.source() > 0) {
            int[] ids = synth.modulationRoutes();
            for (int i = 0; i + 4 < ids.length; i += 5) {
                float depth = synth.getModulation(ids[i], ids[i + 1], ids[i + 2], ids[i + 3]);
                routes.add(new Route(ids[i], ids[i + 1], ids[i + 2], ids[i + 3], depth, ids[i + 4] != 0));
            }
        }
        Wave wave = null;
        Lfo lfo = null;
        float[] plot = null, second = null;
        List<String> effects = List.of(), impulses = List.of();
        if (view.group() == 2) {
            if (wavetables == null) wavetables = List.of(synth.wavetables());
            int frames = synth.wavetableFrames(scene, entry);
            float[] samples = frames > 0 ? synth.wavetableFrame(scene, entry, Math.min(view.frame(), frames - 1)) : new float[0];
            wave = new Wave(wavetables, synth.wavetableId(scene, entry), frames, samples, synth.wavetableScript(scene, entry),
                    synth.hasOscillatorClipboard(), synth.hasWavetableSnapshot(scene, entry, 0), synth.hasWavetableSnapshot(scene, entry, 1));
        } else if (view.group() == 6) {
            if (modulatorPresets == null) modulatorPresets = List.of(synth.modulatorPresets());
            int shape = synth.lfoShape(scene, entry);
            lfo = new Lfo(shape, shape == 7 ? synth.steps(scene, entry) : null,
                    shape == 7 ? synth.stepOptions(scene, entry) : null,
                    shape == 8 ? synth.mseg(scene, entry) : null,
                    shape == 8 ? synth.msegPreview(scene, entry, 512) : synth.lfoPreview(scene, entry, 512),
                    shape == 9 ? synth.formula(scene, entry) : null, modulatorPresets);
        }
        switch (view.group()) {
            case 2 -> {
                if (wave.frames() == 0) plot = synth.oscillatorPreview(scene, entry, 512);
            }
            case 4 -> {
                plot = synth.filterResponse(scene, 0, 1024);
                second = synth.filterResponse(scene, 1, 1024);
            }
            case 5 -> plot = synth.envelopePreview(scene, entry, 512);
            case 7 -> {
                effects = List.of(synth.fxPresets(entry));
                impulses = List.of(synth.impulseResponses(entry));
            }
            case 10 -> {
                plot = synth.oscillatorPreview(scene, view.oscillator(), 256);
                second = synth.lfoPreview(scene, view.lfo(), 512);
            }
        }
        int outputs = view.source() > 0 ? synth.modulationOutputs(view.source(), scene) : 1;
        return new Detail(view, List.copyOf(macros), List.copyOf(routes), targets, outputs, wave, lfo,
                plot, second, effects, impulses);
    }
}
