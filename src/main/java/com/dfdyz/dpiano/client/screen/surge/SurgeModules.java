package com.dfdyz.dpiano.client.screen.surge;

import com.dfdyz.dpiano.client.screen.surge.SurgeEditorController.Detail;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorController.Frame;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorController.View;
import com.dfdyz.dpiano.common.component.SurgeEdit;
import com.sighs.apricityui.init.Element;
import java.awt.Color;
import java.util.List;
import java.util.Locale;

final class SurgeModules {
    private final SurgeControls ui;
    private final SurgeEditorController engine;
    private final SurgePlots plots;
    private final SurgeShapeEditor shape;
    private final List<Element> macros;
    private View view;
    private Detail detail;
    private boolean showScript;
    private boolean stereo;
    private String script;
    private long generation;

    SurgeModules(SurgeControls ui, SurgeEditorController engine) {
        this.ui = ui;
        this.engine = engine;
        plots = new SurgePlots(ui, engine);
        ui.value("filename", engine.localName());
        ui.value("velocity", engine.velocity());
        ui.text("velocity-label", Integer.toString(engine.velocity()));
        ui.input("velocity", () -> {
            engine.velocity((int) ui.el("velocity").getValueAsNumber());
            ui.text("velocity-label", Integer.toString(engine.velocity()));
        });
        ui.click("center", () -> {
            ui.value("bend", 8192);
            perform();
        });
        for (String id : List.of("wheel", "bend", "pressure")) ui.input(id, this::perform);
        ui.value("scl", engine.scale());
        ui.value("kbm", engine.mapping());
        ui.change("lfo-preset", () -> {
            int index = ui.index("lfo-preset") - 1;
            int scene = view.scene(), lfo = view.entry();
            if (index >= 0) engine.localChange(synth -> synth.loadModulatorPreset(scene, lfo, index));
        });
        ui.menu("expression", List.of(SurgeControls.tr("volume"), SurgeControls.tr("pan"), SurgeControls.tr("pitch"),
                SurgeControls.tr("timbre"), SurgeControls.tr("touch")), 4);
        ui.change("expression", () -> {
            int type = ui.index("expression");
            ui.value("note-value", type == 0 ? 250 : type < 3 ? 500 : 0);
        });
        ui.input("note-value", () -> {
            int type = ui.index("expression");
            float normalized = (float) ui.el("note-value").getValueAsNumber() / 1000;
            engine.expression(type, switch (type) {
                case 0 -> normalized * 4;
                case 2 -> normalized * 240 - 120;
                default -> normalized;
            });
        });
        shape = new SurgeShapeEditor(ui, engine);
        macros = ui.document.querySelectorAll(".macro");
        for (int i = 0; i < macros.size(); i++) bindMacro(i, macros.get(i));
        ui.click("stereo", () -> {
            stereo = !stereo;
            engine.stereo(stereo);
            ui.select("stereo", stereo);
        });
        ui.menu("fx-target", SurgeEditorScreen.FX, 1);
        ui.click("swap", () -> reorder(1));
        ui.click("copy", () -> reorder(2));
        ui.click("move", () -> reorder(3));
        ui.change("fx-preset", () -> loadEffect(false));
        ui.change("impulse", () -> loadEffect(true));
        ui.change("wave-name", () -> {
            int id = ui.index("wave-name") - 1;
            if (id >= 0 && detail != null) engine.edit(SurgeEdit.wavetable(view.scene(), view.entry(), detail.wave().names().get(id)));
        });
        ui.click("wave-script", () -> {
            showScript = !showScript;
            scriptPanel();
        });
        ui.click("osc-copy", () -> {
            int scene = view.scene(), osc = view.entry();
            engine.submit(synth -> synth.captureOscillator(scene, osc));
        });
        ui.click("osc-paste", () -> {
            int scene = view.scene(), osc = view.entry();
            engine.localChange(synth -> synth.pasteOscillator(scene, osc));
        });
        ui.click("run", this::run);
        ui.menu("wave-slot", List.of(SurgeControls.tr("snapshot", "A"), SurgeControls.tr("snapshot", "B")), 0);
        ui.change("wave-slot", this::snapshotState);
        ui.click("capture", () -> snapshot(false));
        ui.click("restore", () -> snapshot(true));
        ui.click("wave-import", () -> engine.importWave(view.scene(), view.entry(), ui.value("wave-file")));
        ui.click("wave-share", () -> engine.shareWave(view.scene(), view.entry(), ui.value("wave-file")));
        ui.click("tune", () -> tune(ui.value("scl"), ui.value("kbm")));
        ui.click("equal", () -> tune("", ""));
        ui.click("mpe", () -> engine.mpe(!engine.mpe()));
        ui.click("save", () -> engine.exportPatch(ui.value("filename")));
        ui.click("import", () -> engine.importPatch(ui.value("filename")));
    }

    private void perform() {
        engine.performance((int) ui.el("bend").getValueAsNumber(), (int) ui.el("wheel").getValueAsNumber(),
                (int) ui.el("pressure").getValueAsNumber());
    }

    private void snapshot(boolean restore) {
        int scene = view.scene(), osc = view.entry(), slot = ui.index("wave-slot");
        if (restore) engine.localChange(synth -> synth.restoreWavetable(scene, osc, slot));
        else engine.submit(synth -> synth.captureWavetable(scene, osc, slot));
    }

    private void tune(String scl, String kbm) {
        engine.submit(synth -> synth.setTuning(scl, kbm));
    }

    private void run() {
        int scene = view.scene(), entry = view.entry();
        String code = ui.value("code");
        if (view.group() == 2) {
            int base = ui.number("resolution") - 4;
            int frames = ui.number("frames");
            engine.localChange(synth -> synth.setWavetableScript(scene, entry, code, base, frames));
        } else engine.localChange(synth -> synth.setFormula(scene, entry, code));
    }

    private void loadEffect(boolean impulse) {
        int slot = view.entry();
        int index = ui.index(impulse ? "impulse" : "fx-preset") - 1;
        if (index < 0) return;
        if (impulse) engine.localChange(synth -> synth.loadImpulseResponse(slot, index));
        else engine.localChange(synth -> synth.loadFxPreset(slot, index));
    }

    private void reorder(int mode) {
        int target = ui.index("fx-target");
        if (view.entry() != target) engine.edit(SurgeEdit.reorderFx(view.entry(), target, mode));
    }

    private void bindMacro(int index, Element row) {
        Element slider = row.querySelector(".level");
        slider.setAttribute("aria-label", SurgeControls.tr("macro", index + 1));
        ui.bind(slider, "input", () -> engine.edit(SurgeEdit.macro(index, (float) slider.getValueAsNumber() / 1000)));
        ui.bind(row.querySelector(".rename"), "click", () -> configure(index, row, false));
        ui.bind(row.querySelector(".bipolar"), "click", () -> configure(index, row, true));
    }

    private void configure(int index, Element row, boolean toggle) {
        if (detail == null) return;
        boolean bipolar = detail.macros().get(index).bipolar();
        engine.edit(SurgeEdit.configureMacro(index, row.querySelector(".name").getValue(), bipolar != toggle));
    }

    void tick(int group) { plots.tick(group == 9); }
    void release() {
        engine.rememberTuning(ui.value("scl"), ui.value("kbm"));
        plots.release();
    }
    boolean keyPressed(int key) { return plots.keyPressed(key); }
    boolean keyReleased(int key) { return plots.keyReleased(key); }

    void refresh(View next, Detail data, Frame frame) {
        if (generation != frame.snapshot().generation() || view == null || view.scene() != next.scene()
                || view.group() != next.group() || view.entry() != next.entry()) {
            script = null;
            showScript = false;
            generation = frame.snapshot().generation();
        }
        view = next;
        detail = data;
        int group = view.group();
        String hint = switch (group) {
            case 2 -> "wave_scope";
            case 6 -> "lfo_scope";
            case 7 -> "fx_scope";
            case 9 -> "advanced_scope";
            default -> null;
        };
        ui.show("scope-hint", hint != null);
        if (hint != null) ui.text("scope-hint", SurgeControls.tr(hint));
        ui.select("mpe", engine.mpe());
        ui.show("lfo-preset", group == 6 && data != null);
        ui.show("advanced", group == 9);
        ui.show("performance", group == 8);
        ui.show("macros", group == 8 && data != null);
        ui.show("fx", group == 7 && data != null);
        ui.show("wave", group == 2 && data != null);
        ui.show("wave-tools", group == 2 && data != null);
        ui.el("wave-share").setDisabled(engine.local());
        ui.show("parameters", group < 8);
        shape.refresh(next, data == null ? null : data.lfo());
        ui.show("shape", data != null && group != 10 && (data.plot() != null || data.wave() != null && data.wave().samples().length > 0
                || data.lfo() != null && data.lfo().shape() != 9));
        scriptPanel();
        if (data == null) return;
        if (group == 6) effectMenu("lfo-preset", "lfo_preset", data.lfo().presets());
        if (data.wave() != null) wave();
        if (group != 10 && data.plot() != null) plot(data);
        if (group == 7) {
            effectMenu("fx-preset", "effect_preset", data.effects());
            effectMenu("impulse", "impulse", data.impulses());
        }
        if (group == 8) {
            for (int i = 0; i < macros.size(); i++) {
                var macro = data.macros().get(i);
                Element row = macros.get(i);
                int source = 7 + i;
                row.getClassList().toggle("routed", data.routes().stream().anyMatch(route -> route.source() == source));
                ui.value(row.querySelector(".name"), macro.label());
                ui.value(row.querySelector(".level"), Math.round(macro.value() * 1000));
                SurgeControls.text(row.querySelector(".bipolar"), macro.bipolar() ? "±" : "+");
            }
            var routes = data.routes().stream().map(r -> String.format(Locale.ROOT, "%s · %s → %s   %+.1f%% %s",
                    r.scene() == 0 ? "A" : "B", SurgeEditorScreen.source(r.source()), frame.snapshot().parameters().get(r.index()).name(),
                    r.depth() * 100, r.muted() ? SurgeControls.tr("mute") : "")).toList();
            ui.menu("routes", routes, Math.clamp(ui.index("routes"), 0, Math.max(0, routes.size() - 1)));
            ui.el("go").setDisabled(routes.isEmpty());
        }
    }

    private void effectMenu(String id, String key, List<String> items) {
        ui.show(id, !items.isEmpty());
        if (items.isEmpty()) return;
        var labels = new java.util.ArrayList<String>();
        labels.add(SurgeControls.tr(key));
        labels.addAll(items);
        ui.menu(id, labels, 0);
    }

    private void plot(Detail data) {
        var canvas = ui.canvas("shape");
        int group = data.view().group();
        float[] values = data.plot().clone();
        float[] other = data.second() == null ? null : data.second().clone();
        if (group == 5) {
            for (int i = 0; i < values.length; i++) values[i] = values[i] * 2 - 1;
        } else if (group == 4) {
            for (int i = 0; i < values.length; i++) {
                values[i] = (values[i] + 24) / 48;
                other[i] = (other[i] + 24) / 48;
            }
        }
        canvas.renderOperation(g -> {
            int width = canvas.getBitmapWidth(), height = canvas.getBitmapHeight();
            SurgePlots.grid(g, width, height);
            SurgePlots.line(g, values, 0, 1, width, height, new Color(0xff9b40));
            if (other != null) {
                SurgePlots.line(g, other, 0, 1, width, height, new Color(0x78cfff));
                g.drawString("20 Hz", 5, height - 6);
                g.drawString("20 kHz", width - 50, height - 6);
            }
        });
    }

    private void snapshotState() {
        var wave = detail.wave();
        ui.el("restore").setDisabled(!(ui.index("wave-slot") == 0 ? wave.snapshotA() : wave.snapshotB()));
    }

    private void wave() {
        var wave = detail.wave();
        snapshotState();
        ui.el("capture").setDisabled(wave.frames() == 0);
        ui.el("osc-paste").setDisabled(!wave.canPaste());
        var names = new java.util.ArrayList<String>();
        names.add(SurgeControls.tr("wavetable"));
        names.addAll(wave.names());
        ui.menu("wave-name", names, wave.id() + 1);
        ui.el("frame").setAttribute("max", Integer.toString(Math.max(1, wave.frames() - 1)));
        ui.el("frame").setDisabled(wave.frames() < 2);
        ui.value("frame", Math.min(view.frame(), Math.max(0, wave.frames() - 1)));
        var canvas = ui.canvas("shape");
        canvas.renderOperation(g -> {
            SurgePlots.grid(g, canvas.getBitmapWidth(), canvas.getBitmapHeight());
            SurgePlots.line(g, wave.samples(), 0, 1, canvas.getBitmapWidth(), canvas.getBitmapHeight(), new Color(0xff9b40));
        });
    }

    private void scriptPanel() {
        boolean wave = detail != null && detail.wave() != null && showScript;
        boolean formula = detail != null && detail.lfo() != null && detail.lfo().shape() == 9;
        ui.show("script", wave || formula);
        ui.show("wt-options", wave);
        if (!wave && !formula) return;
        String code = wave ? detail.wave().script() : detail.lfo().formula();
        if (!code.equals(script)) {
            script = code;
            ui.el("code").setValue(code);
        }
    }
}
