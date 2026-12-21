package com.dfdyz.dpiano.client.screen;

import com.dfdyz.dpiano.client.audio.PianoSound;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Path2D;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import static com.dfdyz.dpiano.client.audio.DussekSynth.KEY_COUNT;
import static com.dfdyz.dpiano.client.audio.DussekSynth.KEY_STRIDE;

/** Dussek VizPanel's displacement envelope and phase snapshot, scaled for the keyboard strip. */
final class StringDisplay {
    private static final int SAMPLES = 24;
    private static final int PARTIALS = KEY_STRIDE - 4;
    private static final double[][] SHAPE = new double[SAMPLES + 1][PARTIALS];
    private static final Color BACKGROUND = new Color(0x0c0e18);
    private static final Color WIRE = new Color(0x464a58);
    private static final Color PIN = new Color(0x89795e);
    private static final Color FELT = new Color(0xe2d9c7);
    private static final int FRONT = 113;

    static {
        for (int i = 1; i < SAMPLES; i++) {
            for (int k = 0; k < PARTIALS; k++) {
                SHAPE[i][k] = Math.sin(Math.PI * i * (k + 1) / SAMPLES);
            }
        }
    }

    static void draw(Graphics2D g, int width, int height, float[] frame, Map<Integer, PianoSound.Note> notes) {
        g.scale(width / 1760.0, height / 144.0);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        g.setColor(BACKGROUND);
        g.fillRect(0, 0, 1760, 144);
        double longest = 0;
        for (int offset = 0; offset < frame.length; offset += KEY_STRIDE) {
            longest = Math.max(longest, frame[offset]);
        }
        if (longest <= 0) return;
        g.setColor(WIRE);
        g.drawLine(0, FRONT, 1760, FRONT);
        for (int key = 0; key < KEY_COUNT; key++) {
            int offset = key * KEY_STRIDE;
            int x = 10 + 20 * key;
            int length = (int) Math.round(103 * Math.pow(frame[offset] / longest, 0.6));
            g.setColor(WIRE);
            g.drawLine(x, FRONT, x, FRONT - length);
            g.setColor(PIN);
            g.fillOval(x - 2, FRONT - length - 2, 4, 4);
            double power = 0;
            for (int k = 0; k < PARTIALS; k++) {
                float amp = frame[offset + 4 + k];
                power += amp * amp;
            }
            double level = Math.sqrt(power * 0.5);
            if (level > 3e-8) drawMotion(g, x, length, frame, offset + 4, level, key);

            float damper = frame[offset + 1];
            if (damper >= 0) {
                int shade = 40 + Math.round(50 * Math.clamp(damper, 0f, 1f));
                g.setColor(new Color(shade, shade - 8, shade - 16));
                int y = FRONT - Math.max(7, length / 6) - Math.round(5 * (1 - damper));
                g.fillRoundRect(x - 7, y - 3, 14, 7, 3, 3);
            }
            float age = frame[offset + 2];
            float speed = frame[offset + 3];
            double rebound = age < 0 ? 0 : 1 - age * Math.max(0.3, speed) / 0.1;
            double lift = Math.max(notes.containsKey(key + 21) ? 0.38 : 0, rebound);
            int hammer = 134 - (int) Math.round(17 * lift);
            g.setColor(PIN);
            g.drawLine(x, hammer, x, 142);
            g.setColor(FELT);
            g.fillRoundRect(x - 7, hammer - 3, 14, 7, 4, 4);
        }
    }

    private static double displacement(double meters) {
        return Math.min(15, 9 * Math.sqrt(Math.abs(meters) / 0.0012));
    }

    private static void drawMotion(Graphics2D g, int x, int length, float[] frame, int offset, double level, int key) {
        double[] phase = new double[PARTIALS];
        double[] width = new double[SAMPLES + 1];
        for (int k = 0; k < PARTIALS; k++) {
            phase[k] = Math.cos(ThreadLocalRandom.current().nextDouble(Math.TAU));
        }
        var band = new Path2D.Double();
        var string = new Path2D.Double();
        band.moveTo(x, FRONT);
        string.moveTo(x, FRONT);
        for (int i = 0; i <= SAMPLES; i++) {
            double energy = 0;
            double snapshot = 0;
            for (int k = 0; k < PARTIALS; k++) {
                double amplitude = frame[offset + k] * SHAPE[i][k];
                energy += amplitude * amplitude;
                snapshot += amplitude * phase[k];
            }
            double y = FRONT - (double) length * i / SAMPLES;
            width[i] = displacement(Math.sqrt(energy)) + 0.6;
            band.lineTo(x - width[i], y);
            string.lineTo(x + Math.copySign(displacement(snapshot), snapshot), y);
        }
        for (int i = SAMPLES; i >= 0; i--) {
            band.lineTo(x + width[i], FRONT - (double) length * i / SAMPLES);
        }
        float brightness = (float) Math.clamp(Math.pow(level / 0.0006, 0.35), 0.08, 1.0);
        float hue = 0.04f + 0.7f * key / (KEY_COUNT - 1);
        g.setColor(Color.getHSBColor(hue, 0.70f, brightness * 0.75f));
        g.fill(band);
        g.setColor(Color.getHSBColor(hue, 0.54f, Math.min(1, 0.4f + 1.1f * brightness)));
        g.setStroke(new BasicStroke(1.5f));
        g.draw(string);
        g.setStroke(new BasicStroke(1));
    }
}
