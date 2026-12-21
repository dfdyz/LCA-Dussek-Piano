package com.dfdyz.dpiano.common.component;

import java.util.Locale;

public enum Tone {
    GRAND_A("Grand A 路 Yamaha C5"),
    GRAND_B("Grand B 路 Steinway B (Iowa)"),
    GRAND_C("Grand C 路 Yamaha C3"),
    GRAND_D("Grand D 路 Steinway B (Ivy)"),
    GRAND_E("Grand E 路 Steinway B 1895");

    public final String label;
    public final String folder = name().toLowerCase(Locale.ROOT);

    Tone(String label) { this.label = label; }

    private static final Tone[] VARIANTS = values();

    public static Tone fromVariant(int id) {
        return id >= 0 && id < VARIANTS.length ? VARIANTS[id] : GRAND_A;
    }
}
