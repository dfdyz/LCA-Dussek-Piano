package com.dfdyz.dpiano.common.component;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/** Immutable snapshot shared by the UI and the synthesizer. */
public record PianoSettings(Tuning tuning, double room, double dynamics, int variation,
                            boolean restrike, List<Point> curve, double volume) {
    public record Point(int x, int y) {}
    public static final List<Point> STRAIGHT = List.of(new Point(1, 1), new Point(127, 127));
    public static final PianoSettings DEFAULT = new PianoSettings(
            new Tuning(-3, 114.1208724975586, 0.8441028594970703, 10),
            20 * Math.log10(1.6722739), 45, 0, false, STRAIGHT, 0);
    public static final PianoSettings BRIGHT = new PianoSettings(new Tuning(12, 100, 0, 10), -12, 45, 0, false, STRAIGHT, 0);
    public static final PianoSettings WARM = new PianoSettings(new Tuning(0, 100, 0, 10), 0, 25, 0, false, STRAIGHT, 0);

    // Felt bends use hundredths of dB, exponent, N or mm at each MIDI key.
    public record Regulation(double pillow, double pitch, int temperament, int root, double stretch, int width) {
        public static final Regulation DEFAULT = new Regulation(14.901132583618165, 440, 0, 0, 0, 100);

        public Regulation {
            requireRange(pillow, 0, 100);
            requireRange(pitch, 415, 466);
            requireRange(temperament, 0, 8);
            requireRange(root, 0, 11);
            requireRange(stretch, -1, 10);
            requireRange(width, 0, 400);
        }
    }

    public record Wear(int seed, int hammers, int voicing, int action, int dampers,
                       int unisons, int drift, int beats, int strings, int board) {
        public static final Wear DEFAULT = new Wear(1, 0, 0, 0, 0, 0, 0, 0, 0, 0);

        public Wear {
            requireRange(seed, 1, 99);
            for (int offset : new int[]{hammers, voicing, action, dampers, unisons, drift, beats, strings, board}) {
                requireRange(offset, -100, 100);
            }
        }
    }

    public record Tuning(double hardness, double sustain, double bass, int condition, List<List<Point>> felt,
                         Regulation regulation, Wear wear) {
        public Tuning(double hardness, double sustain, double bass, int condition) {
            this(hardness, sustain, bass, condition, List.of(List.of(), List.of(), List.of(), List.of()), Regulation.DEFAULT, Wear.DEFAULT);
        }

        // The plugin's Condition zones start with uneven voicing alone, then age all parts.
        private double effective(int offset, boolean voicing) {
            double base;
            if (condition <= 10) base = voicing ? condition * 0.005 : 0;
            else if (condition <= 35) {
                double t = (condition - 10) / 25.0;
                base = voicing ? 0.05 + 0.15 * t : 0.2 * t;
            } else base = 0.2 + 0.8 * (condition - 35) / 65.0;
            return Math.clamp(base + offset / 100.0, 0, 1);
        }

        public String tuningText() {
            return "a4=" + regulation.pitch + ",temperament=" + regulation.temperament + ",key=" + regulation.root
                    + ",stretch=" + regulation.stretch + ",width=" + regulation.width / 100.0 + ",pillow=" + regulation.pillow / 100.0
                    + ",sustain=" + sustain / 100.0 + ",bass=" + bass + ",seed=" + wear.seed
                    + ",unisons=" + effective(wear.unisons, false) + ",tuning=" + effective(wear.drift, false)
                    + ",falsebeats=" + effective(wear.beats, false) + ",strings=" + effective(wear.strings, false)
                    + ",board=" + effective(wear.board, false);
        }

        public String wearText() {
            return "hammer=" + effective(wear.hammers, false) + ",voicing=" + effective(wear.voicing, true)
                    + ",damper=" + effective(wear.dampers, false) + ",action=" + effective(wear.action, false);
        }

        public String feltText() {
            StringBuilder result = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                result.append("spcd".charAt(i)).append(':');
                for (Point p : felt.get(i)) result.append(p.x).append('=').append(p.y / 100.0).append(',');
                result.append(';');
            }
            return result.toString();
        }

        public Tuning {
            Objects.requireNonNull(regulation);
            Objects.requireNonNull(wear);
            requireRange(hardness, -24, 24);
            requireRange(sustain, 50, 400);
            requireRange(bass, -12, 24);
            requireRange(condition, 0, 100);
            felt = felt.stream().map(List::copyOf).toList();
            requireRange(felt.size(), 4, 4);
            for (var points : felt) {
                requireRange(points.size(), 0, 8);
                int next = 21;
                for (Point p : points) {
                    requireRange(p.x, next, 108);
                    requireRange(p.y, -10000, 10000);
                    next = p.x + 1;
                }
            }
        }
    }

    public PianoSettings {
        Objects.requireNonNull(tuning);
        requireRange(volume, -40, 24);
        requireRange(room, -40, 12);
        requireRange(dynamics, 10, 70);
        requireRange(variation, 0, 400);
        curve = List.copyOf(curve);
        requireRange(curve.size(), 2, 8);
        if (curve.getFirst().x != 1 || curve.getLast().x != 127) throw new IllegalArgumentException("Curve endpoints");
        Point previous = new Point(0, 1);
        for (Point p : curve) {
            requireRange(p.x, previous.x + 1, 127);
            requireRange(p.y, previous.y, 127);
            previous = p;
        }
    }

    private static void requireRange(double value, int min, int max) {
        if (!(value >= min && value <= max)) throw new IllegalArgumentException("Out of range: " + value);
    }

    public String curveText() {
        return curve.stream().map(p -> p.x + ":" + p.y).collect(Collectors.joining(","));
    }
}
