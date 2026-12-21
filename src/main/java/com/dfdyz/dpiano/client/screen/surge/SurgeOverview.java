package com.dfdyz.dpiano.client.screen.surge;

import com.dfdyz.dpiano.client.audio.SurgeParameter;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorController.Detail;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorController.Frame;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorScreen.Parameter;
import com.sighs.apricityui.element.Canvas;
import com.sighs.apricityui.event.MouseEvent;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/** Connector coordinates use the 904 × 570 Surge skin coordinate space. */
final class SurgeOverview {
    private static final Color BACKGROUND = new Color(0x101925);
    private static final Color TRACK = new Color(0x28394e);
    private static final Color TEXT = new Color(0xe0ecf6);
    private static final Color BLUE = new Color(0x78cfff);
    private static final Color ORANGE = new Color(0xff993e);
    private static final Color GREEN = new Color(0x94e8bd);
    private static final Map<String, Connector> CONNECTORS = readConnectors();
    private final SurgeControls ui;
    private final Canvas canvas;
    private final Consumer<Parameter> select;
    private final Consumer<MouseEvent> menu;
    private final Runnable refresh;
    private final BiConsumer<Integer, Float> macroEdit;
    private int macro = -1;
    private final BiConsumer<Parameter, Float> edit;
    private List<Control> controls = List.of();
    private Control drag;
    private long generation;
    private double start;

    private record Connector(int x, int y, int width, int height, boolean vertical, String type) {
        boolean contains(double px, double py) {
            return px >= x && px < x + width && py >= y && py < y + height;
        }
        double position(double px, double py) {
            return vertical ? 1 - (py - y) / height : (px - x) / width;
        }
    }
    private record Control(Connector box, Parameter parameter, SurgeParameter definition) {}

    private static Map<String, Connector> readConnectors() {
        String resource = "/assets/apricityui/apricity/screens/dussek_piano/connectors.tsv";
        Map<String, Connector> result = new HashMap<>();
        try (var stream = SurgeOverview.class.getResourceAsStream(resource)) {
            if (stream == null) throw new IOException(resource);
            var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
            for (String line; (line = reader.readLine()) != null;) {
                String[] columns = line.split("\t");
                Connector parent = result.get(columns[1]);
                int x = Integer.parseInt(columns[2]) + (parent == null ? 0 : parent.x());
                int y = Integer.parseInt(columns[3]) + (parent == null ? 0 : parent.y());
                int w = Integer.parseInt(columns[4]), h = Integer.parseInt(columns[5]);
                boolean vertical = columns[6].equals("V");
                if (columns[7].equals("Slider") && !vertical) h = 20;
                if (columns[0].equals("filter.cutoff_2") || columns[0].equals("filter.resonance_2")) w = 132;
                if (columns[0].equals("lfo.envelope.panel")) y -= 7;
                result.put(columns[0], new Connector(x, y, w, h, vertical, columns[7]));
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return Map.copyOf(result);
    }

    SurgeOverview(SurgeControls ui, Runnable refresh, Consumer<Parameter> select, BiConsumer<Parameter, Float> edit,
                  Consumer<MouseEvent> menu, BiConsumer<Integer, Float> macroEdit) {
        this.refresh = refresh;
        this.macroEdit = macroEdit;
        this.ui = ui;
        this.select = select;
        this.edit = edit;
        this.menu = menu;
        canvas = ui.canvas("layout");
        ui.menu("main-osc", List.of("OSC 1", "OSC 2", "OSC 3"), 0);
        ui.menu("main-lfo", IntStream.range(0, 12).mapToObj(i -> (i < 6 ? "LFO " : "S-LFO ") + (i % 6 + 1)).toList(), 0);
        ui.menu("main-fx", SurgeEditorScreen.FX, 0);
        ui.menu("main-send", List.of(SurgeControls.tr("send12"), SurgeControls.tr("send34")), 0);
        for (String id : List.of("main-osc", "main-fx", "main-lfo", "main-send")) ui.change(id, refresh);
        canvas.addEventListener("mousedown", event -> {
            if (event instanceof MouseEvent mouse) pointer(mouse, true);
        });
        ui.document.addEventListener("mousemove", event -> {
            if ((drag != null || macro >= 0) && event instanceof MouseEvent mouse) pointer(mouse, false);
        }, true);
        ui.document.addEventListener("mouseup", event -> { drag = null; macro = -1; }, true);
    }

    private void pointer(MouseEvent mouse, boolean down) {
        var rect = canvas.getBoundingClientRect();
        double x = (mouse.clientX - rect.left) * 904 / rect.width;
        double y = (mouse.clientY - rect.top) * 570 / rect.height;
        if (down) {
            drag = null;
            macro = -1;
            var fx = CONNECTORS.get("fx.selector");
            if (fx.contains(x, y)) {
                int row = (int) ((y - fx.y()) * 4 / fx.height());
                int column = (int) ((x - fx.x()) * 4 / fx.width());
                ui.el("main-fx").setSelectedIndex(fxIndex(row, column));
                refresh.run();
            }
            if (mouse.button == 0 && x >= 8 && x < 744 && y >= 429 && y <= 447) macro = (int) (x - 8) / 92;
            for (Control control : controls.reversed()) {
                if (!control.box().contains(x, y)) continue;
                select.accept(control.parameter());
                if (mouse.button == 1) {
                    menu.accept(mouse);
                } else if (mouse.clickCount >= 2) {
                    edit.accept(control.parameter(), control.definition().defaultValue());
                } else if (control.definition().type() == 1) {
                    edit.accept(control.parameter(), control.parameter().value() >= .5f ? 0f : 1f);
                } else if (control.box().type().equals("Slider")) {
                    drag = control;
                    start = control.box().position(x, y);
                }
                break;
            }
        }
        if (macro >= 0) macroEdit.accept(macro, (float) Math.clamp((x - 8 - macro * 92) / 85, 0, 1));
        if (drag != null) {
            double now = drag.box().position(x, y);
            double value = mouse.shiftKey ? drag.parameter().value() + (now - start) / 10 : now;
            edit.accept(drag.parameter(), (float) Math.clamp(value, 0, 1));
        }
        mouse.consumeNative();
    }

    Parameter refresh(Frame frame, int scene, Parameter selected, Detail detail) {
        if (frame.snapshot().generation() != generation) {
            drag = null;
            macro = -1;
        }
        generation = frame.snapshot().generation();
        var next = new ArrayList<Control>();
        boolean pair = ui.index("main-send") == 1;
        Parameter current = null;
        for (var definition : frame.definitions()) {
            String id = definition.uiIdentifier();
            var connector = CONNECTORS.get(id);
            if (connector == null || definition.controlType() == 0 || id.equals("global.fx_disable")) continue;
            if (definition.scene() > 0 && definition.scene() != scene + 1) continue;
            if (definition.group() == 2 && definition.entry() != ui.index("main-osc")) continue;
            if (definition.group() == 6 && definition.entry() != ui.index("main-lfo") + 17) continue;
            if (definition.group() == 7 && definition.entry() != ui.index("main-fx")) continue;
            if (id.startsWith("scene.send_fx_") && (id.endsWith("3") || id.endsWith("4")) != pair) continue;
            if (id.startsWith("global.fx") && id.endsWith("_return") && (id.contains("3") || id.contains("4")) != pair) continue;
            Parameter parameter = frame.snapshot().parameters().get(definition.index());
            if (selected != null && parameter.index() == selected.index()) current = parameter;
            next.add(new Control(connector, parameter, definition));
        }
        controls = List.copyOf(next);
        if (current == null && !next.isEmpty()) current = next.getFirst().parameter();
        var chosen = current;
        String preset = frame.snapshot().presetId();
        canvas.renderOperation(g -> render(g, next, chosen, detail, preset));
        return current;
    }

    private void render(Graphics2D g, List<Control> values, Parameter chosen, Detail detail, String preset) {
        g.scale(canvas.getBitmapWidth() / 904.0, canvas.getBitmapHeight() / 570.0);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(BACKGROUND);
        g.fillRect(0, 0, 904, 570);
        g.setColor(TRACK);
        for (int x = 150; x < 900; x += 150) g.fillRect(x, 62, 1, 331);
        for (int y : new int[]{59, 190, 397, 471}) g.fillRect(0, y, 904, 1);
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 14));
        g.setColor(ORANGE);
        g.drawString(fit(g, preset, 445), 155, 29);
        if (chosen != null) {
            g.setColor(BLUE);
            g.drawString(fit(g, chosen.name() + "   " + chosen.display(), 445), 155, 50);
        }
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 11));
        g.setColor(ORANGE);
        String[] captions = {"OSC", SurgeControls.tr("scene"), "FM", SurgeControls.tr("filters"), SurgeControls.tr("output"), "FX"};
        for (int i = 0; i < captions.length; i++) g.drawString(captions[i], i * 150 + 6, 73);
        g.drawString("FILTER EG", 460, 296);
        g.drawString("AMP EG", 610, 296);
        g.drawString("PB − / +", 157, 105);
        g.drawString("KEY", 358, 276);
        g.drawString("OCT", 160, 207);
        g.drawString("LFO " + (ui.index("main-lfo") % 6 + 1), 752, 496);
        drawFxSlots(g);
        if (detail != null) {
            graph(g, "osc.display", detail.plot());
            graph(g, "lfo.shape", detail.second());
            for (int i = 0; i < detail.macros().size(); i++) {
                var macro = detail.macros().get(i);
                int x = 8 + i * 92;
                g.setColor(TEXT);
                String label = macro.label().isBlank() || macro.label().equals("-") ? SurgeControls.tr("macro", i + 1) : macro.label();
                g.drawString(fit(g, label, 85), x, 422);
                g.setColor(TRACK);
                g.fillRect(x, 432, 85, 12);
                g.setColor(BLUE);
                g.fillRect(x, 432, Math.round(macro.value() * 85), 12);
            }
        }
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 10));
        for (Control control : values) {
            var box = control.box();
            var parameter = control.parameter();
            var context = (Graphics2D) g.create(box.x(), box.y(), box.width(), box.height());
            try {
                boolean target = detail != null && detail.targets().get(parameter.index());
                drawControl(context, control, parameter == chosen ? ORANGE : target ? GREEN : BLUE);
            } finally {
                context.dispose();
            }
        }
    }

    private static void graph(Graphics2D g, String id, float[] data) {
        if (data == null) return;
        Connector box = CONNECTORS.get(id);
        var inner = (Graphics2D) g.create(box.x(), box.y(), box.width(), box.height());
        try {
            SurgePlots.grid(inner, box.width(), box.height());
            SurgePlots.line(inner, data, 0, 1, box.width(), box.height(), BLUE);
        } finally {
            inner.dispose();
        }
    }

    private static int fxIndex(int row, int column) {
        return row * 2 + column % 2 + column / 2 * 8;
    }

    private void drawFxSlots(Graphics2D g) {
        var box = CONNECTORS.get("fx.selector");
        for (int row = 0; row < 4; row++) {
            for (int col = 0; col < 4; col++) {
                int x = box.x() + col * box.width() / 4;
                int y = box.y() + row * box.height() / 4;
                boolean active = ui.index("main-fx") == fxIndex(row, col);
                g.setColor(active ? ORANGE : TRACK);
                g.fillRoundRect(x, y, 32, 13, 3, 3);
                g.setColor(active ? BACKGROUND : BLUE);
                g.drawString("ABSG".substring(row, row + 1) + (col + 1), x + 8, y + 11);
            }
        }
    }

    private static String fit(Graphics2D g, String text, int width) {
        var metrics = g.getFontMetrics();
        if (metrics.stringWidth(text) <= width) return text;
        int end = text.length();
        while (end > 0 && metrics.stringWidth(text.substring(0, end) + "…") > width) end--;
        return text.substring(0, end) + "…";
    }

    private static String verticalLabel(String id) {
        return switch (id.substring(id.indexOf('.') + 1)) {
            case "level_o1" -> "1";
            case "level_o2" -> "2";
            case "level_o3" -> "3";
            case "level_ring12" -> "12";
            case "level_ring23" -> "23";
            case "level_noise" -> "N";
            case "level_prefiltergain" -> "G";
            case "keytrack_1" -> "K1";
            case "keytrack_2" -> "K2";
            case "envmod_1" -> "E1";
            case "envmod_2" -> "E2";
            case "highpass" -> "HP";
            case "waveshaper_drive" -> "Drv";
            case "velocity_sensitivity" -> "Vel";
            case "gain" -> "Amp";
            case "attack" -> "A";
            case "decay" -> "D";
            case "sustain" -> "S";
            case "release" -> "R";
            case "delay" -> "Dly";
            case "hold" -> "H";
            default -> "";
        };
    }

    private static String buttonLabel(String id, Control control) {
        var p = control.parameter();
        var d = control.definition();
        int value = Math.round(d.min() + (d.max() - d.min()) * (p.value() - .005f) / .99f);
        if (id.startsWith("mixer.mute_")) return "M";
        if (id.startsWith("mixer.solo_")) return "S";
        if (id.startsWith("mixer.route_")) return p.display().equalsIgnoreCase("Both") ? "1+2" : p.display().replaceAll("[^12]", "");
        return switch (id) {
            case "global.active_scene" -> p.value() < .5 ? "A" : "B";
            case "osc.keytrack" -> "KEY";
            case "osc.retrigger" -> "RETRIG";
            case "lfo.unipolar" -> "UNI";
            case "filter.subtype_1", "filter.subtype_2" -> Integer.toString(value + 1);
            case "filter.f2_offset_mode" -> "Δ";
            case "filter.f2_link_resonance" -> "=";
            case "scene.pbrange_dn" -> "−" + Math.abs(value);
            case "scene.pbrange_up" -> "+" + value;
            case "aeg.mode", "feg.mode" -> p.display().startsWith("Dig") ? "DIG" : "ANA";
            default -> p.display();
        };
    }

    private static void drawControl(Graphics2D g, Control control, Color accent) {
        var box = control.box();
        var p = control.parameter();
        String id = control.definition().uiIdentifier();
        int w = box.width() - 2, h = box.height() - 2;
        g.setColor(TRACK);
        if (box.vertical()) {
            int filled = Math.round((h - 17) * p.value());
            g.fillRect(6, 0, 7, h - 17);
            g.setColor(accent);
            g.fillRect(6, h - 17 - filled, 7, filled);
            String label = verticalLabel(id);
            if (g.getFontMetrics().stringWidth(label) > w) g.setFont(g.getFont().deriveFont(9f));
            g.drawString(label, (w - g.getFontMetrics().stringWidth(label)) / 2, h - 4);
        } else if (box.type().equals("Slider")) {
            g.fillRect(1, h - 3, w - 2, 3);
            g.setColor(accent);
            g.fillRect(1, h - 3, Math.round((w - 2) * p.value()), 3);
            String name = p.name().replaceFirst("^[AB] (?:OSC [1-3] |LFO [0-9]+ )?", "");
            g.drawString(fit(g, name, w - 4), 2, 11);
            int label = w - g.getFontMetrics().stringWidth(p.display());
            if (label > g.getFontMetrics().stringWidth(name) + 3) {
                g.setColor(TEXT);
                g.drawString(p.display(), label, 11);
            }
        } else {
            if (box.type().equals("LFODisplay")) {
                g.setColor(accent);
                g.drawString(p.display(), 3, 12);
                return;
            }
            boolean on = control.definition().type() == 1 && p.value() >= .5f;
            g.setColor(on ? accent : TRACK);
            g.fillRoundRect(0, 0, w, h, 3, 3);
            g.setColor(on ? BACKGROUND : accent);
            if (id.endsWith("_shape")) {
                boolean rising = id.contains("attack");
                double power = p.display().startsWith("Lin") ? 1 : p.display().startsWith("Qua") ? 2 : 3;
                for (int i = 0; i < w - 5; i++) {
                    double a = Math.pow(i / (w - 5.0), power);
                    double b = Math.pow((i + 1) / (w - 5.0), power);
                    g.drawLine(i + 2, 2 + (int) ((rising ? 1 - a : a) * (h - 5)),
                            i + 3, 2 + (int) ((rising ? 1 - b : b) * (h - 5)));
                }
                return;
            }
            String label = buttonLabel(id, control);
            if (h < 11 || g.getFontMetrics().stringWidth(label) > w - 2) g.setFont(g.getFont().deriveFont(8f));
            label = fit(g, label, w);
            g.drawString(label, (w - g.getFontMetrics().stringWidth(label)) / 2, (h + g.getFont().getSize() - 2) / 2);
        }
    }
}
