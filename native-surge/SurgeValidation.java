import com.dfdyz.dpiano.client.audio.SurgeSynth;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Run with the JDK 21 commands in VALIDATION.md. No Minecraft runtime required. */
public final class SurgeValidation {
    private static final int FRAMES = 192;
    private static final int ROUNDS = 1000;
    private final Path library;
    private final Path data;

    private SurgeValidation(Path library, Path data) {
        this.library = library;
        this.data = data;
    }

    private static String timings(long[] nanos) {
        Arrays.sort(nanos);
        return String.format(Locale.ROOT, "%.4f %.4f %.4f %.4f", nanos[(nanos.length - 1) / 2] / 1e6,
                nanos[(nanos.length * 95 - 1) / 100] / 1e6, nanos[(nanos.length * 99 - 1) / 100] / 1e6,
                nanos[nanos.length - 1] / 1e6);
    }

    private static float peak(ByteBuffer pcm) {
        float max = 0;
        while (pcm.hasRemaining()) max = Math.max(max, Math.abs(pcm.getFloat()));
        if (!Float.isFinite(max)) throw new AssertionError("Non-finite sample");
        return max;
    }

    private void factory() throws Exception {
        Path directory = data.resolve("patches_factory");
        List<Path> files;
        try (var stream = Files.walk(directory)) {
            files = stream.filter(path -> path.toString().endsWith(".fxp")).sorted().toList();
        }
        long[] loads = new long[files.size()];
        long[] renders = new long[files.size() * 128];
        int silent = 0, aboveUnity = 0;
        float max = 0;
        try (var synth = new SurgeSynth(library, data)) {
            System.out.println("Wavetables " + synth.wavetables().length);
            for (int i = 0; i < files.size(); i++) {
                Path file = files.get(i);
                long start = System.nanoTime();
                if (!synth.loadPatch(file)) throw new AssertionError(file);
                loads[i] = System.nanoTime() - start;
                float patchPeak = 0;
                for (int block = 0; block < 128; block++) {
                    if (block == 0) synth.midi(0, 0x90, 60, 100, 1);
                    if (block == 96) synth.midi(0, 0x80, 60, 0, 1);
                    long before = System.nanoTime();
                    ByteBuffer pcm = synth.render(FRAMES);
                    renders[i * 128 + block] = System.nanoTime() - before;
                    patchPeak = Math.max(patchPeak, peak(pcm));
                }
                if (patchPeak < 1e-6f) {
                    silent++;
                    System.out.println("Silent " + directory.relativize(file));
                }
                if (patchPeak > 1) aboveUnity++;
                max = Math.max(max, patchPeak);
            }
        }
        System.out.printf(Locale.ROOT, "Factory %d silent %d above-unity %d max %.6f%n",
                files.size(), silent, aboveUnity, max);
        System.out.println("Load ms " + timings(loads));
        System.out.println("Render ms " + timings(renders));
    }

    private static void memory(int count) throws Exception {
        if (!System.getProperty("os.name").startsWith("Windows")) return;
        long pid = ProcessHandle.current().pid();
        var process = new ProcessBuilder("powershell.exe", "-NoProfile", "-Command",
                "Get-Process -Id " + pid + " | Select-Object WorkingSet64,PrivateMemorySize64 | ConvertTo-Csv -NoTypeInformation")
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        if (process.waitFor() != 0) throw new IllegalStateException(output);
        System.out.println("Memory " + count + " " + output.lines().reduce((a, b) -> b).orElseThrow());
    }

    private void stress() throws Exception {
        List<SurgeSynth> engines = new ArrayList<>();
        long[] creation = new long[32];
        long[] disposal = new long[32];
        for (int i = 0; i < creation.length; i++) {
            long start = System.nanoTime();
            var synth = new SurgeSynth(library, data);
            creation[i] = System.nanoTime() - start;
            start = System.nanoTime();
            synth.close();
            disposal[i] = System.nanoTime() - start;
        }
        System.out.println("First create ms " + creation[0] / 1e6);
        System.out.println("Create ms " + timings(creation));
        System.out.println("Close ms " + timings(disposal));
        memory(0);
        try {
            for (int instances : new int[]{1, 2, 4, 8}) {
                while (engines.size() < instances) engines.add(new SurgeSynth(library, data));
                for (int voices : new int[]{8, 16, 32}) {
                    for (var synth : engines) {
                        if (!synth.loadPatch(data.resolve("patches_factory/Basses/Bass 4.fxp"))) {
                            throw new AssertionError("Missing Bass 4");
                        }
                        synth.setPolyphony(voices);
                        for (int i = 0; i < voices; i++) synth.midi(0, 0x90, 36 + i, 96, i);
                        for (int i = 0; i < 64; i++) peak(synth.render(FRAMES));
                        for (int i = 0; i < voices; i++) {
                            if (!synth.noteActive(i)) throw new AssertionError("Voice dropped " + i);
                        }
                    }
                    long[] samples = new long[ROUNDS];
                    int late = 0;
                    for (int i = 0; i < ROUNDS; i++) {
                        long start = System.nanoTime();
                        for (int j = 0; j < instances; j++) engines.get(j).render(FRAMES);
                        samples[i] = System.nanoTime() - start;
                        if (samples[i] >= 4_000_000L) late++;
                    }
                    for (var synth : engines) {
                        peak(synth.render(FRAMES));
                        for (int i = 0; i < voices; i++) {
                            if (!synth.noteActive(i)) throw new AssertionError("Voice ended " + i);
                        }
                        synth.midi(0, 0xb0, 123, 0);
                        synth.render(FRAMES);
                    }
                    System.out.println("Stress " + instances + " " + voices + " " + timings(samples) + " late=" + late);
                }
                memory(instances);
            }
        } finally {
            engines.forEach(SurgeSynth::close);
        }
        memory(0);
    }

    private static void expectInvalid(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("Accepted invalid input");
        } catch (IllegalArgumentException expected) {
            // Expected JNI or wrapper validation.
        }
    }

    private void bridge() throws Exception {
        var prepared = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            var synth = new SurgeSynth(library, data);
            if (!synth.loadPatch(data.resolve("patches_factory/Basses/Bass 4.fxp"))) {
                synth.close();
                throw new AssertionError("Missing Bass 4");
            }
            return synth.detach();
        }).get();
        try (var synth = prepared.attach(); var second = new SurgeSynth(library, data)) {
            if (!second.loadPatch(data.resolve("patches_factory/Winds/Flute 1.fxp"))) {
                throw new AssertionError("Missing Flute 1");
            }
            assert java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    synth.render(FRAMES);
                    return false;
                } catch (IllegalStateException expected) {
                    return true;
                }
            }).get();
            synth.setTransport(7, false);
            synth.render(FRAMES);
            synth.setTransport(0, true);
            synth.setPolyphony(2);
            assert synth.polyphony() == 2;
            synth.setPolyphony(64);
            assert synth.polyphony() == 64;
            expectInvalid(() -> synth.setPolyphony(1));
            expectInvalid(() -> synth.setTempo(Double.NaN));
            expectInvalid(() -> synth.parameter(-1));
            expectInvalid(() -> synth.setMseg(0, 0, new float[2]));
            expectInvalid(() -> synth.setWavetable(0, 3, 0));
            expectInvalid(() -> synth.setStep(1, 12, 0, 1));
            expectInvalid(() -> synth.configureMacro(-1, "", false));
            expectInvalid(() -> synth.render(257));
            expectInvalid(() -> synth.midi(0, 144, 128, 1));
            checkNotes(synth);
            checkEditor(synth, second);
        }
        var cancelled = new SurgeSynth(library, data).detach();
        cancelled.close();
        cancelled.close();
        System.out.println("JNI checks passed");
    }

    private static void checkNotes(SurgeSynth synth) {
        synth.midi(0, 0x90, 60, 100, 25);
        synth.midi(31, 0x90, 60, 100, 26);
        synth.render(32);
        assert synth.noteActive(25) && !synth.noteActive(26);
        synth.render(32);
        assert synth.noteActive(25) && synth.noteActive(26);
        synth.midi(0, 0x80, 60, 0, 25);
        synth.render(32);
        assert !synth.noteActive(25) && synth.noteActive(26);
        synth.midi(0, 0xb0, 64, 127);
        synth.midi(0, 0x90, 60, 0, 26);
        synth.render(32);
        assert synth.noteActive(26);
        synth.midi(0, 0xb0, 64, 0);
        synth.midi(32, 0x90, 62, 100, 27);
        synth.midi(191, 0x90, 64, 100, 28);
        synth.render(FRAMES);
        assert !synth.noteActive(26) && synth.noteActive(27) && !synth.noteActive(28);
        synth.render(1);
        assert synth.noteActive(28);
        synth.noteExpression(28, 2, 1);
        synth.midi(0, 0xe0, 0, 64);
        synth.midi(0, 0xd0, 90, 0);
        synth.midi(0, 0xa0, 64, 100);
        synth.midi(0, 0xb0, 123, 0);
        synth.render(32);
        assert !synth.noteActive(27) && !synth.noteActive(28);
        assert synth.spectrum(256).length == 128 && synth.levels().length == 2;
        assert synth.visualization(4096).length == 8192;
        synth.midi(0, 0x90, 65, 100, 29);
        synth.midi(32, 0xb0, 120, 0);
        for (int i = 0; i < 16; i++) peak(synth.render(FRAMES));
        assert !synth.noteActive(29);
    }

    private void checkEditor(SurgeSynth synth, SurgeSynth second) throws Exception {
        var oscType = Arrays.stream(second.parameters()).filter(p -> p.scene() == 1 && p.entry() == 0
                && p.uiIdentifier().equals("osc.type")).findFirst().orElseThrow();
        var oscValue = Arrays.stream(second.parameters()).filter(p -> p.scene() == 1 && p.entry() == 0
                && p.uiIdentifier().equals("osc.param_1")).findFirst().orElseThrow();
        second.setParameter(oscType.index(), 1f / oscType.max());
        second.setParameters(new int[]{oscType.index(), oscValue.index()}, new float[]{0, .375f});
        assert Math.abs(second.getParameter(oscValue.index()) - .375f) < 1e-6;
        peak(second.render(FRAMES));
        assert Math.abs(second.getParameter(oscValue.index()) - .375f) < 1e-6;
        for (int scene = 0; scene < 2; scene++) {
            for (int osc = 0; osc < 3; osc++) {
                checkPreview(synth.oscillatorPreview(scene, osc, 257));
            }
            for (int index = 0; index < 2; index++) {
                checkPreview(synth.envelopePreview(scene, index, 257));
                checkPreview(synth.filterResponse(scene, index, 257));
            }
        }
        int destination = -1;
        String[] presets = synth.modulatorPresets();
        assert presets.length == 128;
        for (int index = 0; index < presets.length; index++) {
            synth.loadModulatorPreset(1, 7, index);
            int shape = synth.lfoShape(1, 7);
            if (presets[index].startsWith("Step Seq/")) assert shape == 7;
            if (presets[index].startsWith("MSEG/")) {
                assert shape == 8;
                var segments = synth.mseg(1, 7);
                synth.setMseg(1, 7, segments);
                assert Arrays.equals(segments, synth.mseg(1, 7));
            }
            if (presets[index].startsWith("Formula/")) assert shape == 9;
        }
        assert synth.parameters().length == 766 && synth.parameterValues().length == 766;
        assert synth.parameterDisplays().length == 766;
        for (int i = 0; i < synth.parameterCount(); i++) {
            var p = synth.parameter(i);
            assert p.index() == i && Float.isFinite(p.defaultValue());
            assert (synth.parameterFlags(i) & ~synth.supportedParameterFlags(i)) == 0;
            synth.parameterDisplayAt(i, .6f);
            if (p.scene() == 1 && p.group() == 4 && synth.validModulation(i, 7)) destination = i;
            if (p.scene() == 1 && p.uiIdentifier().equals("lfo.shape") && p.entry() >= 18 && p.entry() <= 20) {
                synth.setParameter(i, (p.entry() - 11) / 9f);
            }
        }
        float before = second.getParameter(1);
        synth.setParameters(new int[]{0, 1}, new float[]{.3f, .4f});
        assert synth.getParameter(1) == .4f && second.getParameter(1) == before;
        assert Float.isFinite(synth.parseParameter(0, "-6"));
        synth.setTempo(130);
        synth.configureMacro(0, "测试", true);
        synth.setMacro(0, .75f);
        assert synth.macroLabel(0).equals("测试") && synth.macroBipolar(0) && synth.getMacro(0) == .75f;
        synth.setModulation(destination, 7, 0, 0, -.33f);
        assert Math.abs(synth.getModulation(destination, 7, 0, 0) + .33f) < .001f;
        synth.muteModulation(destination, 7, 0, 0, true);
        var routes = synth.modulationRoutes();
        boolean muted = false;
        for (int i = 0; i < routes.length; i += 5) {
            if (routes[i] == destination && routes[i + 1] == 7 && routes[i + 4] == 1) muted = true;
        }
        assert muted;
        synth.clearModulation(destination, 7, 0, 0);
        assert synth.lfoShape(0, 1) == 7;
        synth.setStep(0, 1, 5, .75f);
        synth.setStepOptions(0, 1, 3, 7, 0x100000004L);
        assert synth.stepOptions(0, 1)[2] == 0x100000004L;
        synth.setMseg(0, 2, new float[]{1, 0, 1, 2, 0, .5f, 0, 1, .5f, .5f, .5f, 1, 1, .5f, .5f});
        assert synth.msegPreview(0, 2, 9)[4] == 1;
        var waves = synth.wavetables();
        assert Arrays.stream(waves).distinct().count() == waves.length;
        synth.importWavetable(0, 0, data.resolve("wavetables").resolve(waves[1]));
        synth.captureWavetable(0, 0, 0);
        assert synth.hasWavetableSnapshot(0, 0, 0);
        synth.restoreWavetable(0, 0, 0);
        synth.setWavetable(0, 0, 1);
        assert synth.wavetableId(0, 0) == 1 && synth.wavetableFrames(0, 0) > 0;
        synth.setFormula(0, 3, "function process(state) state.output = state.phase return state end");
        var formula = synth.formula(0, 3);
        expectInvalid(() -> synth.setFormula(0, 3, "function process(state)"));
        expectInvalid(() -> synth.setFormula(0, 3, "function process(state) return 0/0 end"));
        expectInvalid(() -> synth.setFormula(0, 3,
                "function process(state) local x = 0 for i = 1,1000000 do x = x+i end return x end"));
        assert synth.formula(0, 3).equals(formula);
        expectInvalid(() -> synth.setWavetableScript(0, 0, "function generate(wt) error('bad frame') end", 5, 1));
        for (int i = 0; i < 12; i++) assert synth.lfoPreview(0, i, 128).length == 128;
        synth.setWavetableScript(0, 0, """
                function generate(wt)
                    local r = {}
                    for i=1,wt.sample_count do r[i] = sin(2*pi*i/wt.sample_count) end
                    return r
                end
                """, 5, 4);
        assert synth.wavetableScript(0, 0).startsWith("function") && synth.wavetableFrame(0, 0, 1).length == 512;
        float[] pcm = new float[64];
        pcm[32] = Float.NaN;
        expectInvalid(() -> synth.setWavetablePcm(0, 0, 32, pcm));
        expectInvalid(() -> synth.setWavetablePcm(0, 0, 33, new float[33]));
        expectInvalid(() -> synth.setWavetablePcm(0, 0, 32, new float[32 * 257]));
        assert synth.wavetableScript(0, 0).startsWith("function");
        pcm[32] = .75f;
        synth.setWavetablePcm(0, 0, 32, pcm);
        assert synth.wavetableScript(0, 0).isEmpty() && synth.wavetableFrames(0, 0) == 2;
        assert synth.wavetableFrame(0, 0, 1)[0] == .75f;
        assert !synth.hasOscillatorClipboard();
        synth.captureOscillator(0, 0);
        assert synth.hasOscillatorClipboard();
        synth.pasteOscillator(1, 1);
        assert synth.wavetableFrame(1, 1, 1)[0] == .75f;
        synth.setTuning("! scale\nThree notes\n3\n400.0\n800.0\n2/1\n", "");
        synth.setTuning("", "");
        synth.reorderFx(0, 1, 1);
        var fx = Arrays.stream(synth.parameters()).filter(p -> p.uiIdentifier().equals("fx.type")
                && p.entry() == 0).findFirst().orElseThrow();
        synth.setParameter(fx.index(), 1f / fx.max());
        assert synth.fxPresets(0).length > 0 && synth.impulseResponses(0).length == 0;
        synth.loadFxPreset(0, 0);
        synth.setParameter(fx.index(), 1f);
        assert synth.impulseResponses(0).length == 336;
        expectInvalid(() -> synth.loadImpulseResponse(0, -1));
        synth.loadImpulseResponse(0, 0);
        synth.midi(0, 0x90, 60, 100);
        peak(synth.render(FRAMES));
        synth.setMpe(true);
        synth.setMpe(false);
        var state = synth.saveRaw();
        second.loadRaw(state);
        assert second.steps(0, 1)[5] == .75f && second.mseg(0, 2).length == 15;
        assert second.formula(0, 3).startsWith("function");
        expectInvalid(() -> second.loadRaw(Arrays.copyOf(state, 64)));
        var file = Files.createTempFile("音色", ".fxp");
        try {
            synth.savePatch(file);
            assert second.loadPatch(file);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void checkPreview(float[] samples) {
        assert samples.length == 257;
        for (float sample : samples) assert Float.isFinite(sample);
    }

    private void resources() {
        try (var synth = new SurgeSynth(library, data)) {
            if (!synth.loadPatch(data.resolve("patches_factory/Basses/Bass 4.fxp"))) {
                throw new AssertionError("Missing Bass 4");
            }
            var waves = synth.wavetables();
            for (int i = 0; i < waves.length; i++) {
                synth.setWavetable(0, 0, i);
                assert synth.wavetableId(0, 0) == i && synth.wavetableFrames(0, 0) > 0 : waves[i];
                if (waves[i].endsWith(".wtscript")) assert !synth.wavetableScript(0, 0).isEmpty();
                checkPreview(synth.oscillatorPreview(0, 0, 257));
            }
            System.out.println("Wave previews " + waves.length);
            var fx = Arrays.stream(synth.parameters()).filter(p -> p.uiIdentifier().equals("fx.type")
                    && p.entry() == 0).findFirst().orElseThrow();
            int count = 0;
            for (int type = 1; type <= fx.max(); type++) {
                synth.setParameter(fx.index(), type / fx.max());
                var presets = synth.fxPresets(0);
                for (int i = 0; i < presets.length; i++) {
                    synth.loadFxPreset(0, i);
                    peak(synth.render(FRAMES));
                    count++;
                }
            }
            System.out.println("FX presets " + count);
            var impulses = synth.impulseResponses(0);
            long[] timings = new long[impulses.length];
            for (int i = 0; i < impulses.length; i++) {
                long start = System.nanoTime();
                synth.loadImpulseResponse(0, i);
                timings[i] = System.nanoTime() - start;
                peak(synth.render(FRAMES));
            }
            System.out.println("Impulse responses " + impulses.length + " ms " + timings(timings));
        }
    }

    public static void main(String[] args) throws Exception {
        var test = new SurgeValidation(Path.of(args[0]), Path.of(args[1]));
        if (args.length == 3) {
            if (!SurgeValidation.class.desiredAssertionStatus()) throw new IllegalStateException("Use -ea");
            switch (args[2]) {
                case "bridge" -> test.bridge();
                case "resources" -> test.resources();
                default -> throw new IllegalArgumentException(args[2]);
            }
            return;
        }
        test.stress();
        test.factory();
    }
}
