package com.dfdyz.dpiano.client.screen.surge;

import com.dfdyz.dpiano.client.audio.SurgeParameter;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorController.Detail;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorController.Frame;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorController.View;
import com.dfdyz.dpiano.common.component.SurgeEdit;
import com.sighs.apricityui.event.MouseEvent;
import com.sighs.apricityui.init.Element;
import com.sighs.apricityui.screen.ApricityScreen;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;
import net.minecraft.client.gui.screens.Screen;
import org.lwjgl.glfw.GLFW;
import static com.dfdyz.dpiano.client.screen.surge.SurgeControls.tr;

public final class SurgeEditorScreen extends ApricityScreen {
    public record Preset(String id, String name) {}
    public record Parameter(int index, String name, float value, String display) {}

    /** Increment generation when a patch or parameter layout changes. */
    public record Snapshot(long generation, String presetId, List<Parameter> parameters, String status, boolean busy) {
        public Snapshot {
            parameters = List.copyOf(parameters);
        }
    }

    /** Client-thread access to published state and the synth worker's command queue. */
    public interface Controller {
        List<Preset> presets();
        Snapshot snapshot();
        void loadPatch(String id);
        void setParameter(long generation, int index, float value);
    }

    static final List<String> FX = List.of("A1", "A2", "B1", "B2", "Send 1", "Send 2", "Global 1", "Global 2",
            "A3", "A4", "B3", "B4", "Send 3", "Send 4", "Global 3", "Global 4");
    private final List<String> lfos = IntStream.range(0, 12)
            .mapToObj(i -> tr(i < 6 ? "voice" : "scene_id", i % 6 + 1)).toList();
    private static final List<String> FLAGS = List.of("extend", "absolute", "sync", "off");
    private final List<String> sources = IntStream.rangeClosed(0, 40).mapToObj(SurgeEditorScreen::source).toList();

    private record Change(int index, float before, float after) {}
    static String source(int id) {
        if (id < 7) return tr(List.of("mod_off", "velocity", "keytrack", "poly", "touch", "pitch", "wheel").get(id));
        if (id < 15) return tr("macro", id - 6);
        if (id < 17) return tr(id == 15 ? "amp_eg" : "filter_eg");
        if (id < 29) return (id < 23 ? "LFO " : "S-LFO ") + ((id - 17) % 6 + 1);
        return tr(List.of("timbre", "release", "random", "random_uni", "alternate", "alternate_uni", "breath",
                "expression", "sustain", "lowest", "highest", "latest").get(id - 29));
    }
    private final Screen parent;
    private final Controller controller;
    private final SurgeEditorController engine;
    private final Deque<Change> undo = new ArrayDeque<>();
    private final Deque<Change> redo = new ArrayDeque<>();
    private SurgeControls ui;
    private SurgeModules modules;
    private SurgeOverview overview;
    private List<Preset> presets = List.of();
    private List<Preset> filtered = List.of();
    private List<Row> rows;
    private Snapshot state;
    private Frame frame;
    private Detail detail;
    private Change gesture;
    private Parameter selected;
    private int group;
    private int scene;
    private int entry;
    private int source;
    private int output;
    private int waveFrame;
    private int page;
    private long lastClick;
    private int lastIndex = -1;
    private boolean menuOpen;

    public SurgeEditorScreen(Screen parent, Controller controller) {
        super("screens/dussek_piano/surge.html");
        this.parent = parent;
        this.controller = controller;
        this.engine = controller instanceof SurgeEditorController c ? c : null;
        group = engine == null ? -1 : 10;
        setPauseGame(false);
    }

    @Override protected void init() {
        super.init();
        if (getLinkedDocument() == null || ui != null && getLinkedDocument() == ui.document) return;
        if (modules != null) modules.release();
        ui = new SurgeControls(getLinkedDocument(), this::error);
        ui.el("search").setAttribute("placeholder", tr("find_parameter"));
        ui.el("patch-query").setAttribute("placeholder", tr("find_preset"));
        ui.el("filename").setAttribute("placeholder", tr("filename"));
        ui.el("wave-file").setAttribute("placeholder", tr("wave_file"));
        for (String id : List.of("search", "patch-query", "filename", "wave-file")) {
            ui.el(id).setAttribute("aria-label", ui.el(id).getAttribute("placeholder"));
        }
        ui.el("source").setAttribute("aria-label", tr("mod_source"));
        ui.el("output").setAttribute("aria-label", tr("mod_output"));
        ui.el("depth").setAttribute("aria-label", tr("mod_depth"));
        ui.el("keys").setAttribute("aria-label", tr("keyboard"));
        ui.el("context").setAttribute("aria-label", tr("menu"));
        ui.el("frame").setAttribute("aria-label", tr("frames"));
        ui.el("note-value").setAttribute("aria-label", tr("note_expression"));
        rows = ui.document.querySelectorAll(".parameter").stream().map(Row::new).toList();
        ui.click("zoom-out", () -> handleViewportZoom(false));
        ui.click("zoom-in", () -> handleViewportZoom(true));
        ui.click("back", this::onClose);
        ui.click("previous", () -> { page--; refresh(); });
        ui.click("next", () -> { page++; refresh(); });
        ui.click("undo", () -> history(undo, redo));
        ui.click("redo", () -> history(redo, undo));
        ui.input("search", () -> { page = 0; refresh(); });
        ui.input("patch-query", this::filterPresets);
        ui.change("preset", () -> choosePreset(ui.index("preset") - 1));
        ui.click("prev-preset", () -> choosePreset(ui.index("preset") - 2));
        ui.click("next-preset", () -> choosePreset(ui.index("preset")));
        ui.document.addEventListener("mouseup", e -> finishGesture(), true);
        if (engine != null) {
            modules = new SurgeModules(ui, engine);
            overview = new SurgeOverview(ui, this::refresh, this::pick, this::adjust, this::openContext,
                    (index, value) -> engine.edit(SurgeEdit.macro(index, value)));
            View previous = engine.lastView();
            if (previous != null) {
                scene = previous.scene();
                group = previous.group();
                entry = previous.entry();
                source = previous.source();
                output = previous.output();
                waveFrame = previous.frame();
                ui.el("main-osc").setSelectedIndex(previous.oscillator());
                ui.el("main-lfo").setSelectedIndex(previous.lfo());
            }
            bindModules();
        } else {
            for (String id : List.of("modules", "entry", "tempo", "set-tempo", "advanced", "macros", "steps", "step-edit", "mseg",
                    "overview", "shape", "wave", "wave-tools", "fx", "script", "inspector", "stereo", "keys", "octave-up", "octave-down", "scope")) {
                ui.show(id, false);
            }
        }
        state = controller.snapshot();
        filterPresets();
        refresh();
    }

    private void bindModules() {
        ui.document.addEventListener("mousedown", event -> {
            if (menuOpen && event.target instanceof Element el && !ui.el("context").contains(el)) closeContext();
        }, true);
        ui.click("edit-value", this::editValue);
        ui.click("copy-value", () -> {
            closeContext();
            minecraft.keyboardHandler.setClipboard(selected.display());
        });
        ui.click("paste-value", () -> {
            closeContext();
            Parameter target = selected;
            engine.parse(target.index(), minecraft.keyboardHandler.getClipboard(), value -> adjust(target, value));
        });
        ui.click("default-value", () -> {
            closeContext();
            adjust(selected, definition(selected).defaultValue());
        });
        ui.click("mod-value", () -> {
            closeContext();
            ui.el("source").focus();
        });
        for (Element button : ui.document.querySelectorAll("[data-group]")) {
            int id = Integer.parseInt(button.getAttribute("data-group"));
            ui.bind(button, "click", () -> switchTo(id, scene, 0));
        }
        ui.click("a", () -> switchTo(group, 0, entry));
        ui.click("b", () -> switchTo(group, 1, entry));
        ui.change("entry", () -> switchTo(group, scene, ui.index("entry")));
        ui.input("frame", () -> { waveFrame = (int) ui.el("frame").getValueAsNumber(); refresh(); });
        ui.click("set-tempo", () -> engine.edit(SurgeEdit.tempo(ui.decimal("tempo"))));
        ui.click("dec", () -> step(selected, -1));
        ui.click("inc", () -> step(selected, 1));
        ui.click("reset", () -> adjust(selected, definition(selected).defaultValue()));
        ui.click("apply", this::parse);
        ui.change("choices", () -> {
            var options = engine.options(selected.index());
            if (options != null && options.choices().size() > 1) {
                adjust(selected, .005f + .99f * ui.index("choices") / (options.choices().size() - 1));
            }
        });
        for (String id : FLAGS) ui.click(id, () -> {
            var options = engine.options(selected.index());
            if (options != null) engine.edit(SurgeEdit.flags(selected.index(), options.flags() ^ (1 << FLAGS.indexOf(id))));
        });
        ui.menu("source", sources, source);
        ui.change("source", () -> {
            source = ui.index("source");
            output = 0;
            refresh();
        });
        ui.change("output", () -> { output = ui.index("output"); refresh(); });
        ui.input("depth", () -> {
            if (validTarget()) engine.edit(SurgeEdit.modulation(selected.index(), source, scene, output,
                    (float) ui.el("depth").getValueAsNumber() / 1000));
        });
        ui.click("mute", () -> {
            var route = route();
            if (route != null) engine.edit(SurgeEdit.mute(selected.index(), source, scene, output, !route.muted()));
        });
        ui.click("clear", () -> {
            if (route() != null) engine.edit(SurgeEdit.clear(selected.index(), source, scene, output));
        });
        ui.click("go", () -> {
            if (detail == null || ui.index("routes") < 0) return;
            var route = detail.routes().get(ui.index("routes"));
            source = route.source();
            output = route.output();
            switchTo(-1, route.scene(), 0);
            ui.el("search").setValue("#" + route.index());
            selected = state.parameters().get(route.index());
            refresh();
        });
    }

    private void pick(Parameter parameter) {
        selected = parameter;
        refresh();
    }

    private void editValue() {
        closeContext();
        ui.el("value").focus();
        ui.el("value").selectAllInnerText();
    }

    private void openContext(MouseEvent mouse) {
        var viewport = ui.document.getViewportSize();
        double x = mouse == null ? viewport.width() / 2.0 : mouse.clientX;
        double y = mouse == null ? viewport.height() / 2.0 : mouse.clientY;
        var menu = ui.el("context");
        menu.setInlineStyleProperty("left", Math.max(0, Math.min(x, viewport.width() - 264)) + "px");
        menu.setInlineStyleProperty("top", Math.max(0, Math.min(y, viewport.height() - 295)) + "px");
        ui.show("context", true);
        menuOpen = true;
        if (mouse != null) mouse.consumeNative();
        else ui.el("edit-value").focus();
    }

    private void closeContext() {
        if (menuOpen) ui.show("context", false);
        menuOpen = false;
    }

    private void parse() {
        if (selected == null) return;
        Parameter target = selected;
        engine.parse(target.index(), ui.value("value"), value -> adjust(target, value));
    }

    private void switchTo(int module, int nextScene, int nextEntry) {
        closeContext();
        finishGesture();
        group = module;
        scene = nextScene;
        entry = nextEntry;
        page = 0;
        waveFrame = 0;
        selected = null;
        ui.el("search").setValue("");
        refresh();
    }

    private void error(String message) {
        if (engine != null) engine.error(message);
        else ui.text("status", message);
    }

    private void filterPresets() {
        presets = controller.presets();
        String query = ui.value("patch-query").strip().toLowerCase(Locale.ROOT);
        filtered = presets.stream().filter(p -> (p.id() + " " + p.name()).toLowerCase(Locale.ROOT).contains(query)).toList();
        var names = new ArrayList<String>();
        names.add("—");
        for (Preset preset : filtered) names.add(preset.name());
        ui.menu("preset", names, 0);
        updatePreset();
    }

    private void updatePreset() {
        int index = 0;
        for (int i = 0; i < filtered.size(); i++) {
            if (filtered.get(i).id().equals(state.presetId())) index = i + 1;
        }
        if (ui.index("preset") != index) ui.el("preset").setSelectedIndex(index);
        boolean disabled = state.busy() || filtered.isEmpty();
        for (String id : List.of("preset", "prev-preset", "next-preset")) ui.el(id).setDisabled(disabled);
    }

    private void choosePreset(int index) {
        if (state.busy() || filtered.isEmpty()) return;
        finishGesture();
        controller.loadPatch(filtered.get(Math.floorMod(index, filtered.size())).id());
        refresh();
    }

    public boolean uses(SurgeEditorController target) { return engine == target; }

    @Override public void tick() {
        super.tick();
        if (ui == null) return;
        if (engine != null) {
            engine.poll();
            modules.tick(group);
            String status = engine.message().isEmpty() ? state.status() : engine.message();
            if (engine.local()) status = status.isBlank() ? tr("local_hint") : tr("local_mode") + "  " + status;
            ui.text("status", status.isBlank() ? tr("sharing") + " · " + tr("tip") : status);
        }
        if (!presets.equals(controller.presets())) filterPresets();
        if (gesture != null && ui.document.getPressedElement() == null) finishGesture();
        if (controller.snapshot() != state) refresh();
    }

    private void refresh() {
        ui.refreshing = true;
        try {
            frame = engine == null ? null : engine.frame();
            Snapshot next = frame == null ? controller.snapshot() : frame.snapshot();
            if (next.generation() != state.generation()) {
                closeContext();
                undo.clear();
                redo.clear();
                gesture = null;
                selected = null;
                page = 0;
            }
            state = next;
            updatePreset();
            ui.el("undo").setDisabled(undo.isEmpty());
            ui.el("redo").setDisabled(redo.isEmpty());
            if (frame == null) ui.text("status", state.status());
            else refreshModules();
            if (group == 10) {
                selected = overview.refresh(frame, scene, selected, detail);
                inspector();
                return;
            }
            String query = ui.value("search").strip().toLowerCase(Locale.ROOT);
            List<Parameter> matches = state.parameters().stream().filter(this::matches).filter(p -> query.isEmpty()
                    || query.equals("#" + p.index())
                    || p.name().toLowerCase(Locale.ROOT).contains(query) || Integer.toString(p.index()).equals(query)
                    || frame != null && definition(p).storageName().toLowerCase(Locale.ROOT).contains(query)).toList();
            int pages = Math.ceilDiv(matches.size(), rows.size());
            page = Math.clamp(page, 0, Math.max(0, pages - 1));
            ui.el("previous").setDisabled(page == 0);
            ui.el("next").setDisabled(page + 1 >= pages);
            ui.text("page", pages == 0 ? "0 / 0" : (page + 1) + " / " + pages);
            int start = page * rows.size();
            List<Parameter> visible = matches.subList(start, Math.min(matches.size(), start + rows.size()));
            selected = visible.stream().filter(p -> selected != null && selected.index() == p.index()).findFirst()
                    .orElse(visible.isEmpty() ? null : visible.getFirst());
            for (int i = 0; i < rows.size(); i++) rows.get(i).bind(i < visible.size() ? visible.get(i) : null);
            if (engine != null) inspector();
        } finally {
            ui.refreshing = false;
        }
    }

    private void refreshModules() {
        ui.select("a", scene == 0);
        ui.select("b", scene == 1);
        for (Element button : ui.document.querySelectorAll("[data-group]")) {
            button.getClassList().toggle("selected", group == Integer.parseInt(button.getAttribute("data-group")));
        }
        List<String> entries = switch (group) {
            case 2 -> List.of("OSC 1", "OSC 2", "OSC 3");
            case 5 -> List.of(tr("amp_eg"), tr("filter_eg"));
            case 6 -> lfos;
            case 7 -> FX;
            default -> List.of();
        };
        ui.show("toolbar", group < 8);
        ui.show("overview", group == 10);
        ui.show("entry", !entries.isEmpty());
        ui.menu("entry", entries, entry);
        ui.value("tempo", (float) frame.tempo());
        View view = new View(scene, group, entry, source, output, waveFrame, ui.index("main-osc"), ui.index("main-lfo"));
        engine.view(view);
        detail = frame.detail() != null && frame.detail().view().equals(view) ? frame.detail() : null;
        modules.refresh(view, detail, frame);
    }

    private SurgeParameter definition(Parameter p) { return frame.definitions().get(p.index()); }

    private boolean matches(Parameter parameter) {
        if (group < 0) return true;
        var p = definition(parameter);
        if (p.controlType() == 0 || p.scene() > 0 && p.scene() != scene + 1) return false;
        return switch (group) {
            case 0 -> p.group() == 0 && p.scene() == 0;
            case 1 -> p.group() == 0 && p.scene() > 0;
            case 2, 5, 7 -> p.group() == group && p.entry() == entry;
            case 3 -> p.group() == 3 || p.uiIdentifier().startsWith("scene.fm")
                    || p.uiIdentifier().startsWith("scene.send_fx_") || p.uiIdentifier().equals("scene.noise_color");
            case 4 -> p.group() == 4 || p.uiIdentifier().startsWith("filter.");
            case 6 -> p.group() == 6 && p.entry() == 17 + entry;
            default -> p.group() == group;
        };
    }

    private boolean validTarget() {
        return detail != null && selected != null && detail.targets().get(selected.index());
    }

    private SurgeEditorController.Route route() {
        if (detail == null || selected == null) return null;
        for (var route : detail.routes()) {
            if (route.index() == selected.index() && route.source() == source && route.output() == output
                    && route.scene() == scene) return route;
        }
        return null;
    }

    private void inspector() {
        ui.show("inspector", selected != null);
        if (selected == null) return;
        var p = definition(selected);
        var options = engine.options(selected.index());
        boolean choices = options != null && !options.choices().isEmpty();
        ui.text("context-name", selected.name());
        ui.text("range-hint", options == null ? "" : tr("min_max", options.minimum(), options.maximum()));
        ui.text("context-range", options == null ? selected.display() : options.minimum() + " … " + options.maximum());
        ui.el("value").setAttribute("aria-label", selected.name());
        ui.show("choices", choices);
        if (choices) {
            int count = options.choices().size() - 1;
            int index = Math.round((selected.value() - .005f) * count / .99f);
            ui.menu("choices", options.choices(), Math.clamp(index, 0, count));
        }
        for (int i = 0; i < FLAGS.size(); i++) {
            ui.show(FLAGS.get(i), options != null && (options.supported() & (1 << i)) != 0);
            ui.select(FLAGS.get(i), options != null && (options.flags() & (1 << i)) != 0);
        }
        ui.text("default-text", options == null ? "" : options.defaultText());
        ui.text("param-name", selected.name());
        ui.text("identity", p.storageName() + " · " + p.uiIdentifier());
        ui.value("value", selected.display());
        ui.text("info", p.deactivated() ? SurgeControls.tr("off") : "");
        ui.menu("source", sources, source);
        int outputs = detail == null ? 1 : detail.outputs();
        if (detail != null && output >= outputs) output = 0;
        ui.numbers("output", outputs, output);
        ui.show("output", outputs > 1);
        ui.show("route", validTarget());
        if (!validTarget()) return;
        var route = route();
        float depth = route == null ? 0 : route.depth();
        ui.value("depth", Math.round(depth * 1000));
        String percent = String.format(Locale.ROOT, "%+.1f%%", depth * 100);
        ui.text("amount", percent);
        ui.el("depth").setAttribute("aria-valuetext", percent);
        ui.select("mute", route != null && route.muted());
        ui.el("mute").setDisabled(route == null);
        ui.el("clear").setDisabled(route == null);
    }

    private void step(Parameter p, int direction) {
        if (p == null) return;
        float value = p.value() + direction * (hasShiftDown() ? .001f : .01f);
        if (frame != null) {
            var d = definition(p);
            if (d.type() == 1) value = direction > 0 ? 1 : 0;
            if (d.type() == 0 && d.max() > d.min()) {
                float interval = .99f / (d.max() - d.min());
                value = Math.clamp(p.value() + direction * interval, .005f, .995f);
            }
        }
        adjust(p, Math.clamp(value, 0f, 1f));
    }

    private void adjust(Parameter p, float value) {
        if (state.busy() || !Float.isFinite(value) || value < 0 || value > 1) return;
        if (gesture == null || gesture.index() != p.index()) {
            finishGesture();
            gesture = new Change(p.index(), p.value(), value);
        } else gesture = new Change(p.index(), gesture.before(), value);
        controller.setParameter(state.generation(), p.index(), value);
        if (ui.document.getPressedElement() == null) finishGesture();
    }

    private void finishGesture() {
        if (gesture == null) return;
        if (gesture.before() != gesture.after()) {
            undo.push(gesture);
            if (undo.size() > 128) undo.removeLast();
            redo.clear();
        }
        gesture = null;
        if (engine != null) engine.flush();
        refresh();
    }

    private void history(Deque<Change> from, Deque<Change> to) {
        if (from.isEmpty() || state.busy()) return;
        Change change = from.pop();
        controller.setParameter(state.generation(), change.index(), from == undo ? change.before() : change.after());
        to.push(change);
        refresh();
    }

    private final class Row {
        private final Element root;
        private final Element slider;
        private Parameter parameter;
        private long generation;
        private float origin;
        private float initial;

        Row(Element root) {
            this.root = root;
            slider = root.querySelector("input");
            ui.bind(slider, "focus", () -> {
                if (parameter == null) return;
                pick(parameter);
                minecraft.getNarrator().sayNow(parameter.name() + " " + parameter.display());
            });
            ui.bind(slider, "input", () -> {
                if (parameter == null || state.busy() || generation != state.generation()) return;
                selected = parameter;
                float value = (float) (slider.getValueAsNumber() / 10000.0);
                if (hasShiftDown()) value = Math.clamp(initial + (value - origin) / 10, 0f, 1f);
                adjust(parameter, value);
            });
            root.addEventListener("mousedown", event -> {
                if (parameter == null || !(event instanceof MouseEvent mouse)) return;
                selected = parameter;
                var rect = slider.getBoundingClientRect();
                origin = (float) ((mouse.clientX - rect.left) / Math.max(1, rect.width));
                initial = parameter.value();
                long now = System.nanoTime();
                if (mouse.button == 1 && engine != null) {
                    refresh();
                    openContext(mouse);
                    return;
                } else if (frame != null && lastIndex == parameter.index() && now - lastClick < 300_000_000L) {
                    adjust(parameter, definition(parameter).defaultValue());
                    mouse.consumeNative();
                } else refresh();
                lastClick = now;
                lastIndex = parameter.index();
            });
            ui.bind(root.querySelector(".display"), "click", () -> {
                if (frame == null || parameter == null) return;
                if (definition(parameter).type() == 1) adjust(parameter, parameter.value() >= .5 ? 0 : 1);
                else editValue();
            });
        }

        void bind(Parameter next) {
            boolean pressed = ui.document.getPressedElement() == slider;
            if (pressed && (parameter == null || next == null || generation != state.generation()
                    || parameter.index() != next.index() || state.busy())) {
                parameter = null;
                return;
            }
            parameter = next;
            generation = state.generation();
            root.getClassList().toggle("hidden", next == null);
            if (next == null) return;
            root.getClassList().toggle("selected", selected == next);
            root.getClassList().toggle("target", detail != null && detail.targets().get(next.index()));
            SurgeControls.text(root.querySelector(".slot"), Integer.toString(next.index()));
            SurgeControls.text(root.querySelector("label"), next.name());
            SurgeControls.text(root.querySelector(".display"), next.display());
            slider.setAttribute("aria-label", next.name());
            slider.setAttribute("aria-valuetext", next.display());
            slider.setDisabled(state.busy() || frame != null && definition(next).controlType() == 0);
            int position = Math.round(next.value() * 10000);
            if (!pressed && slider.getValueAsNumber() != position) slider.setValue(Integer.toString(position));
        }
    }

    @Override public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (ui != null && !hasControlDown() && vertical != 0) {
            for (Row row : rows) {
                if (row.parameter != null && row.slider.isHover && !row.slider.isDisabled()) {
                    step(row.parameter, vertical > 0 ? 1 : -1);
                    return true;
                }
            }
        }
        return super.mouseScrolled(x, y, horizontal, vertical);
    }

    @Override public boolean keyPressed(int key, int scan, int modifiers) {
        if (menuOpen) {
            if (key != GLFW.GLFW_KEY_ESCAPE) return super.keyPressed(key, scan, modifiers);
            closeContext();
            ui.document.clearFocus();
            return true;
        }
        Element focus = ui == null ? null : ui.document.getFocusedElement();
        boolean typing = focus != null && ("textarea".equalsIgnoreCase(focus.tagName) || "select".equalsIgnoreCase(focus.tagName)
                || "input".equalsIgnoreCase(focus.tagName) && !"range".equalsIgnoreCase(focus.getAttribute("type")));
        if (ui != null && !typing) {
            if (hasControlDown() && (key == GLFW.GLFW_KEY_Z || key == GLFW.GLFW_KEY_Y)) {
                finishGesture();
                if (key == GLFW.GLFW_KEY_Y || hasShiftDown()) history(redo, undo);
                else history(undo, redo);
                return true;
            }
            if (engine != null && selected != null && (key == GLFW.GLFW_KEY_MENU || key == GLFW.GLFW_KEY_F10 && hasShiftDown())) {
                openContext(null);
                return true;
            }
            for (Row row : rows) {
                if (focus != row.slider || row.parameter == null || row.slider.isDisabled()) continue;
                if (key == GLFW.GLFW_KEY_LEFT || key == GLFW.GLFW_KEY_RIGHT) {
                    step(row.parameter, key == GLFW.GLFW_KEY_LEFT ? -1 : 1);
                    return true;
                }
                if (engine != null && key == GLFW.GLFW_KEY_ENTER) {
                    editValue();
                    return true;
                }
            }
            if (modules != null && !hasControlDown() && !hasAltDown() && modules.keyPressed(key)) return true;
        }
        if (ui != null && ui.document.getFocusedElement() != null) {
            if (key == GLFW.GLFW_KEY_ESCAPE) {
                ui.document.clearFocus();
                return true;
            }
            if (key == GLFW.GLFW_KEY_ENTER && ui.document.getFocusedElement() == ui.el("value")) {
                parse();
                ui.document.clearFocus();
                return true;
            }
        }
        return super.keyPressed(key, scan, modifiers);
    }

    @Override public boolean keyReleased(int key, int scan, int modifiers) {
        return modules != null && modules.keyReleased(key) || super.keyReleased(key, scan, modifiers);
    }

    @Override public void removed() {
        if (modules != null) modules.release();
        if (engine != null) engine.detach();
        super.removed();
    }

    @Override public void onClose() {
        super.onClose();
        if (parent != null) minecraft.setScreen(parent);
    }
}
