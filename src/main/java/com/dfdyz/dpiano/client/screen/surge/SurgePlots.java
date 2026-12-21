package com.dfdyz.dpiano.client.screen.surge;

import com.sighs.apricityui.element.Canvas;
import com.sighs.apricityui.event.MouseEvent;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Path2D;
import java.util.HashMap;
import java.util.Map;

final class SurgePlots {
    private static final Color GRID = new Color(0x2c3a4e);
    private static final Color ORANGE = new Color(0xff9b40);
    private static final Color BLUE = new Color(0x72cdfc);
    private static final int[] WHITE = {0, 2, 4, 5, 7, 9, 11};
    private static final String KEYMAP = "ZSXDCVGBHNJM,L.;/";
    private final Map<Integer, Integer> pressed = new HashMap<>();
    private final SurgeControls ui;
    private final SurgeEditorController engine;
    private final Canvas keyboard;
    private int root;
    private int held = -1;
    private boolean spectrum;

    SurgePlots(SurgeControls ui, SurgeEditorController engine) {
        this.ui = ui;
        this.engine = engine;
        root = engine.octave();
        keyboard = ui.canvas("keys");
        keyboard.addEventListener("mousedown", event -> {
            if (event instanceof MouseEvent mouse && mouse.button == 0) play(mouse);
        });
        keyboard.addEventListener("mousemove", event -> {
            if (held >= 0 && event instanceof MouseEvent mouse) play(mouse);
        });
        ui.document.addEventListener("mouseup", event -> releaseMouse(), true);
        ui.click("octave-down", () -> transpose(-12));
        ui.click("octave-up", () -> transpose(12));
        ui.click("scope-size", () -> {
            spectrum = !spectrum;
            ui.text("scope-size", SurgeControls.tr(spectrum ? "spectrum" : "scope"));
        });
        transpose(0);
    }

    private void transpose(int offset) {
        release();
        root = Math.clamp(root + offset, 0, 84);
        engine.octave(root);
        ui.text("octave", "C" + (root / 12 - 1));
        drawKeys();
    }

    boolean keyPressed(int key) {
        int offset = KEYMAP.indexOf(key);
        if (offset < 0) return false;
        int note = root + offset;
        if (pressed.putIfAbsent(key, note) == null && held != note) engine.note(note, true);
        drawKeys();
        return true;
    }

    boolean keyReleased(int key) {
        Integer note = pressed.remove(key);
        if (note == null) return false;
        if (note != held) engine.note(note, false);
        drawKeys();
        return true;
    }

    void release() {
        releaseMouse();
        for (int note : pressed.values()) engine.note(note, false);
        pressed.clear();
        drawKeys();
    }

    private void releaseMouse() {
        if (held < 0) return;
        if (!pressed.containsValue(held)) engine.note(held, false);
        held = -1;
        drawKeys();
    }

    private static int white(int index) { return 12 * (index / 7) + WHITE[index % 7]; }

    private void play(MouseEvent mouse) {
        var rect = keyboard.getBoundingClientRect();
        double x = (mouse.clientX - rect.left) * 21 / rect.width;
        int key = white(Math.clamp((int) x, 0, 20));
        int border = (int) Math.round(x);
        if (border > 0 && border < 21 && Math.abs(border - x) < .3 && mouse.clientY < rect.top + rect.height * .6
                && white(border) - white(border - 1) == 2) key = white(border) - 1;
        if (held == root + key) return;
        releaseMouse();
        held = root + key;
        if (!pressed.containsValue(held)) engine.note(held, true);
        drawKeys();
    }

    private void drawKeys() {
        int note = held - root;
        keyboard.renderOperation(g -> {
            g.scale(keyboard.getBitmapWidth() / 668.0, keyboard.getBitmapHeight() / 60.0);
            g.setColor(new Color(0x0b1420));
            g.fillRect(0, 0, 668, 60);
            for (int i = 0; i < 21; i++) {
                g.setColor(white(i) == note || pressed.containsValue(root + white(i)) ? ORANGE : new Color(0xe2ebf4));
                int left = i * 668 / 21;
                g.fillRect(left, 0, (i + 1) * 668 / 21 - left - 1, 60);
                if (white(i) < KEYMAP.length()) {
                    g.setColor(new Color(0x293d51));
                    g.drawString(KEYMAP.substring(white(i), white(i) + 1), left + 11, 54);
                }
            }
            for (int i = 1; i < 21; i++) {
                if (white(i) - white(i - 1) == 1) continue;
                g.setColor(white(i) - 1 == note || pressed.containsValue(root + white(i) - 1) ? ORANGE : new Color(0x101723));
                g.fillRect(i * 668 / 21 - 9, 0, 19, 36);
                if (white(i) <= KEYMAP.length()) {
                    g.setColor(Color.WHITE);
                    g.drawString(KEYMAP.substring(white(i) - 1, white(i)), i * 668 / 21 - 4, 26);
                }
            }
        });
    }

    void tick(boolean large) {
        float[] samples = engine.capture(large && spectrum);
        if (samples == null || samples.length < 4) return;
        float peak = 0;
        for (float sample : samples) peak = Math.max(peak, Math.abs(sample));
        ui.text("peak", peak < .00001 ? "−∞ dBFS" : Math.round(20 * Math.log10(peak)) + " dBFS");
        scope(ui.canvas("scope"), samples);
        if (large) {
            if (spectrum) spectrum(ui.canvas("scope-large"), engine.spectrum());
            else scope(ui.canvas("scope-large"), samples);
        }
    }

    private static void scope(Canvas canvas, float[] samples) {
        canvas.renderOperation(g -> {
            int width = canvas.getBitmapWidth(), height = canvas.getBitmapHeight();
            grid(g, width, height);
            line(g, samples, 0, 2, width, height, BLUE);
            line(g, samples, 1, 2, width, height, ORANGE);
        });
    }

    private static void spectrum(Canvas canvas, float[] magnitudes) {
        if (magnitudes == null) return;
        // Log-spaced bands from 30 Hz to 18 kHz. Retain narrow peaks at high frequencies.
        double[] bins = new double[96];
        double scale = magnitudes.length / 24000.0;
        for (int i = 0; i < bins.length; i++) {
            double from = 30 * Math.pow(600, (double) i / bins.length) * scale;
            double to = 30 * Math.pow(600, (double) (i + 1) / bins.length) * scale;
            int index = (int) from;
            double peak = magnitudes[index] + (from - index) * (magnitudes[index + 1] - magnitudes[index]);
            for (int k = index + 1; k < to; k++) peak = Math.max(peak, magnitudes[k]);
            bins[i] = Math.clamp(1 + Math.log10(Math.max(peak, 1e-6)) / 4.5, 0, 1);
        }
        canvas.renderOperation(g -> {
            int width = canvas.getBitmapWidth(), height = canvas.getBitmapHeight();
            grid(g, width, height);
            g.setColor(BLUE);
            for (int i = 0; i < bins.length; i++) {
                int h = (int) (height * bins[i]);
                int left = width * i / bins.length;
                int right = width * (i + 1) / bins.length;
                g.fillRect(left, height - h, Math.max(1, right - left - 1), h);
            }
        });
    }

    static void grid(Graphics2D g, int width, int height) {
        g.setColor(new Color(0x0b1420));
        g.fillRect(0, 0, width, height);
        g.setColor(GRID);
        for (int i = 1; i < 16; i++) g.drawLine(i * width / 16, 0, i * width / 16, height);
        for (int i = 1; i < 4; i++) g.drawLine(0, i * height / 4, width, i * height / 4);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
    }

    static void line(Graphics2D g, float[] data, int offset, int stride, int width, int height, Color color) {
        if (data.length < 2 * stride) return;
        var curve = new Path2D.Double();
        for (int i = offset; i < data.length; i += stride) {
            double x = (i - offset) * (double) width / (data.length - stride);
            double y = height * (.5 - .46 * Math.clamp(data[i], -1f, 1f));
            if (i == offset) curve.moveTo(x, y);
            else curve.lineTo(x, y);
        }
        g.setColor(color);
        // Normalized Java2D strokes snap every sample to the pixel grid, even with AA on.
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(curve);
    }
}
