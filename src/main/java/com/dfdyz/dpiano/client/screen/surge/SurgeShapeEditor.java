package com.dfdyz.dpiano.client.screen.surge;

import com.dfdyz.dpiano.client.screen.surge.SurgeEditorController.Lfo;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorController.View;
import com.dfdyz.dpiano.common.component.SurgeEdit;
import com.sighs.apricityui.element.Canvas;
import com.sighs.apricityui.event.MouseEvent;
import java.awt.Color;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import static com.dfdyz.dpiano.client.screen.surge.SurgeControls.tr;

/** Native MSEG payloads start with loop/endpoint settings, followed by five floats per segment. */
final class SurgeShapeEditor {
    private static final int UNSET = -13214;
    private static final List<String> TYPES = List.of("Linear", "Bezier", "S curve", "Sine", "Stairs", "Brownian",
            "Square", "Triangle", "Hold", "Sawtooth", "Bump", "Smooth stairs", "Ratchet 1", "Ratchet 2", "Ratchet 3",
            "Ratchet 4", "Ratchet 5", "Ratchet 6", "Ratchet 7", "Ratchet 8");
    private final SurgeControls ui;
    private final SurgeEditorController engine;
    private final Canvas canvas;
    private View view;
    private Lfo lfo;
    private int selected;
    private int trigger;
    private int dragged = -1;
    private float[] segments;
    private final Deque<float[]> undo = new ArrayDeque<>();
    private final Deque<float[]> redo = new ArrayDeque<>();
    private long generation;

    SurgeShapeEditor(SurgeControls ui, SurgeEditorController engine) {
        this.ui = ui;
        this.engine = engine;
        canvas = ui.canvas("shape");
        canvas.addEventListener("mousedown", event -> {
            if (lfo != null && event instanceof MouseEvent mouse && (mouse.button == 0
                    || mouse.button == 1 && segments != null)) move(mouse, true);
        });
        ui.document.addEventListener("mousemove", event -> {
            if (dragged >= 0 && event instanceof MouseEvent mouse) move(mouse, false);
        }, true);
        ui.document.addEventListener("mouseup", event -> {
            if (dragged >= 0 && segments != null) commit(segments);
            if (dragged >= 0) engine.flush();
            dragged = -1;
        }, true);
        ui.change("ss-start", this::stepOptions);
        ui.click("apply-step", () -> engine.edit(SurgeEdit.step(view.scene(), view.entry(), trigger, ui.decimal("step-value"))));
        ui.menu("snap", List.of(tr("off"), "1/4", "1/8", "1/16", "1/32", "1/64"), 0);
        ui.click("undo-shape", () -> history(undo, redo));
        ui.click("redo-shape", () -> history(redo, undo));
        ui.click("half-time", () -> scale(.5f));
        ui.click("double-time", () -> scale(2));
        ui.change("ss-end", this::stepOptions);
        ui.change("ss-trigger", this::stepOptions);
        ui.change("ss-step", () -> {
            trigger = ui.index("ss-step");
            stepMenus();
        });
        ui.change("segment", () -> {
            selected = ui.index("segment");
            segmentMenus();
            draw();
        });
        ui.click("split", () -> resize(1));
        ui.click("delete", () -> resize(-1));
        ui.click("apply-segment", this::apply);
    }

    void refresh(View next, Lfo data) {
        if (generation != engine.snapshot().generation() || view == null || next.scene() != view.scene()
                || next.entry() != view.entry() || next.group() != view.group()
                || data != null && lfo != null && data.shape() != lfo.shape()) {
            generation = engine.snapshot().generation();
            undo.clear();
            redo.clear();
            dragged = -1;
            selected = 0;
        }
        if (data == null) dragged = -1;
        view = next;
        lfo = data;
        if (dragged < 0) segments = data == null || data.segments() == null ? null : data.segments().clone();
        ui.show("steps", data != null && data.steps() != null);
        ui.show("step-edit", data != null && data.steps() != null);
        ui.show("mseg", segments != null && segments.length >= 10);
        if (data == null) return;
        if (data.steps() != null) stepMenus();
        if (segments != null && segments.length >= 10) segmentMenus();
        draw();
    }

    private void stepMenus() {
        long[] options = lfo.options();
        ui.numbers("ss-start", 16, (int) options[0]);
        ui.numbers("ss-end", 16, (int) options[1]);
        ui.numbers("ss-step", 16, trigger);
        ui.value("step-value", lfo.steps()[trigger]);
        long flags = options[2] >>> trigger;
        int active = (flags & 1) != 0 ? 1 : (flags & 65536) != 0 ? 2 : (flags & 4294967296L) != 0 ? 3 : 0;
        ui.menu("ss-trigger", List.of(tr("off"), tr("both"), tr("filter_eg"), tr("amp_eg")), active);
    }

    private void stepOptions() {
        int mode = ui.index("ss-trigger");
        long mask = lfo.options()[2] & ~(0x100010001L << trigger);
        if (mode > 0) mask |= 1L << (trigger + (mode - 1) * 16);
        engine.edit(SurgeEdit.stepOptions(view.scene(), view.entry(), ui.index("ss-start"), ui.index("ss-end"), mask));
    }

    private void segmentMenus() {
        int count = segments.length / 5 - 1;
        selected = Math.clamp(selected, 0, count - 1);
        int at = (selected + 1) * 5;
        ui.numbers("segment", count, selected);
        int type = (int) segments[at + 2];
        ui.menu("curve", TYPES, type > 11 ? type - 2 : type - 1);
        ui.menu("loop", List.of(tr("one_shot"), tr("loop"), tr("gated")), (int) segments[0] - 1);
        ui.menu("endpoint", List.of(tr("locked"), tr("free")), (int) segments[3] - 1);
        ui.value("duration", segments[at]);
        ui.value("level", segments[at + 1]);
        ui.value("end-value", segments[4]);
        ui.el("undo-shape").setDisabled(undo.isEmpty());
        ui.el("redo-shape").setDisabled(redo.isEmpty());
        ui.value("cp-time", segments[at + 3]);
        ui.value("cp-level", segments[at + 4]);
        ui.value("loop-start", segments[1] == UNSET ? "" : Integer.toString((int) segments[1] + 1));
        ui.value("loop-end", segments[2] == UNSET ? "" : Integer.toString((int) segments[2] + 1));
        ui.el("delete").setDisabled(count == 1);
        ui.el("split").setDisabled(count == 256);
    }

    private void apply() {
        float[] copy = segments.clone();
        int at = (selected + 1) * 5;
        copy[0] = ui.index("loop") + 1;
        copy[1] = ui.value("loop-start").isBlank() ? UNSET : ui.number("loop-start") - 1;
        copy[2] = ui.value("loop-end").isBlank() ? UNSET : ui.number("loop-end") - 1;
        copy[3] = ui.index("endpoint") + 1;
        copy[at] = ui.decimal("duration");
        copy[at + 1] = ui.decimal("level");
        copy[4] = ui.decimal("end-value");
        int type = ui.index("curve") + 1;
        copy[at + 2] = type >= 11 ? type + 1 : type;
        copy[at + 3] = ui.decimal("cp-time");
        copy[at + 4] = ui.decimal("cp-level");
        commit(copy);
    }

    private void resize(int delta) {
        resize(delta, .5f, Float.NaN);
    }

    private void resize(int delta, float fraction, float level) {
        if (delta < 0 && segments.length <= 10 || delta > 0 && segments.length >= 1285) return;
        int at = (selected + 1) * 5;
        float[] copy = new float[segments.length + delta * 5];
        System.arraycopy(segments, 0, copy, 0, at);
        if (delta > 0) {
            System.arraycopy(segments, at, copy, at, 5);
            System.arraycopy(segments, at, copy, at + 5, segments.length - at);
            copy[at] *= fraction;
            copy[at + 5] -= copy[at];
            copy[at + 6] = Float.isFinite(level) ? level : (copy[at + 1] + (at + 10 < copy.length ? copy[at + 11] : copy[4])) / 2;
        } else {
            System.arraycopy(segments, at + 5, copy, at, copy.length - at);
            copy[Math.max(5, at - 5)] += segments[at];
        }
        for (int i = 1; i <= 2; i++) {
            if (copy[i] > selected || delta > 0 && i == 2 && copy[i] == selected) copy[i] += delta;
            copy[i] = Math.min(copy[i], copy.length / 5 - 2);
        }
        commit(copy);
    }

    private void scale(float factor) {
        float[] copy = segments.clone();
        for (int i = 5; i < copy.length; i += 5) copy[i] *= factor;
        commit(copy);
    }

    private void history(Deque<float[]> from, Deque<float[]> to) {
        if (from.isEmpty()) return;
        try {
            engine.edit(SurgeEdit.mseg(view.scene(), view.entry(), from.getFirst()));
        } catch (IllegalArgumentException invalid) {
            engine.error(tr("invalid_segment"));
            return;
        }
        to.push(segments.clone());
        segments = from.pop();
        segmentMenus();
        draw();
    }

    private void commit(float[] copy) {
        if (copy[3] == 1) copy[4] = copy[6];
        float[] before = copy == segments ? lfo.segments() : segments;
        if (Arrays.equals(before, copy)) return;
        try {
            engine.edit(SurgeEdit.mseg(view.scene(), view.entry(), copy));
            undo.push(before.clone());
            if (undo.size() > 64) undo.removeLast();
            redo.clear();
            segments = copy;
        } catch (IllegalArgumentException invalid) {
            engine.error(tr("invalid_segment"));
            segments = before.clone();
        }
        segmentMenus();
        draw();
    }

    private static float[] times(float[] segments) {
        float[] times = new float[segments.length / 5];
        for (int i = 1; i < times.length; i++) times[i] = times[i - 1] + segments[i * 5];
        return times;
    }

    private void move(MouseEvent mouse, boolean first) {
        var rect = canvas.getBoundingClientRect();
        float x = (float) Math.clamp((mouse.clientX - rect.left) / rect.width, 0, 1);
        float y = (float) Math.clamp((.5 - (mouse.clientY - rect.top) / rect.height) / .46, -1, 1);
        int divisions = segments != null && ui.index("snap") > 0 ? 2 << ui.index("snap") : mouse.shiftKey ? 16 : 0;
        if (divisions > 0) y = Math.round(y * divisions) / (float) divisions;
        if (lfo.steps() != null) {
            dragged = Math.min(15, (int) (16 * x));
            trigger = dragged;
            engine.edit(SurgeEdit.step(view.scene(), view.entry(), dragged, y));
        } else if (segments != null && segments.length >= 10) {
            float[] times = times(segments);
            int last = times.length - 1;
            float time = x * times[last];
            if (divisions > 0) time = Math.round(time * divisions) / (float) divisions;
            if (first) {
                dragged = 0;
                for (int i = 1; i <= last; i++) {
                    if (Math.abs(time - times[i]) < Math.abs(time - times[dragged])) dragged = i;
                }
                selected = Math.min(last - 1, dragged);
                boolean nearNode = Math.abs(time - times[dragged]) * rect.width <= 8 * times[last];
                if (mouse.button == 1 || mouse.clickCount >= 2 || !nearNode) {
                    dragged = -1;
                    if (mouse.button == 1 && nearNode) resize(-1);
                    else if (mouse.button == 0 && mouse.clickCount >= 2) {
                        while (selected > 0 && times[selected] > time) selected--;
                        float fraction = (time - times[selected]) / segments[(selected + 1) * 5];
                        if (fraction > 0 && fraction < 1) resize(1, fraction, y);
                    } else {
                        while (selected > 0 && times[selected] > time) selected--;
                        segmentMenus();
                        draw();
                    }
                    mouse.consumeNative();
                    return;
                }
                segmentMenus();
            }
            if (dragged > 0 && dragged < last && time > times[dragged - 1] && time < times[dragged + 1]) {
                segments[dragged * 5] = time - times[dragged - 1];
                segments[dragged * 5 + 5] = times[dragged + 1] - time;
            }
            int index = dragged == last ? (segments[3] == 1 ? 6 : 4) : dragged * 5 + 6;
            segments[index] = y;
            if (segments[3] == 1) segments[4] = segments[6];
            draw();
        }
        mouse.consumeNative();
    }

    private void draw() {
        if (lfo == null) return;
        Lfo data = lfo;
        float[] points = segments == null ? null : segments.clone();
        canvas.renderOperation(g -> {
            int width = canvas.getBitmapWidth(), height = canvas.getBitmapHeight();
            SurgePlots.grid(g, width, height);
            if (data.steps() != null) {
                for (int i = 0; i < 16; i++) {
                    int h = Math.round(data.steps()[i] * height * .46f);
                    g.setColor(i == trigger ? new Color(0xff9738) : new Color(0x78cfff));
                    g.fillRect(i * width / 16 + 2, height / 2 - Math.max(0, h), width / 16 - 4, Math.max(2, Math.abs(h)));
                    if ((data.options()[2] & (0x100010001L << i)) != 0) g.fillOval(i * width / 16 + 4, 3, 6, 6);
                }
            } else if (points != null && points.length >= 10) {
                SurgePlots.line(g, data.preview(), 0, 1, width, height, new Color(0x78cfff));
                float[] times = times(points);
                for (int i = 0; i < times.length; i++) {
                    float value = i == times.length - 1 ? points[4] : points[i * 5 + 6];
                    int x = Math.round(times[i] * width / times[times.length - 1]);
                    int y = Math.round(height * (.5f - .46f * value));
                    g.setColor(i == selected ? new Color(0xff9738) : Color.WHITE);
                    g.fillOval(x - 5, y - 5, 10, 10);
                }
            } else if (data.preview() != null) {
                SurgePlots.line(g, data.preview(), 0, 1, width, height, new Color(0x78cfff));
            }
        });
    }
}
