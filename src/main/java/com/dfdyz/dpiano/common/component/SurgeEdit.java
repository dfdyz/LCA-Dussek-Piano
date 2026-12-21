package com.dfdyz.dpiano.common.component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.FriendlyByteBuf;

/** Ordered, bounded edits against a factory patch. Kind ordinals are part of the save format. */
public record SurgeEdit(Kind kind, int index, int source, int scene, int output, float value,
                        long mask, String text, List<Float> points) {
    public enum Kind {
        PARAMETER, TEMPO, MACRO, CONFIGURE_MACRO, MODULATION, MUTE, CLEAR,
        STEP, STEP_OPTIONS, WAVETABLE, MSEG, REORDER_FX, FLAGS, PCM_WAVETABLE
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid Surge edit");
    }

    public SurgeEdit {
        points = List.copyOf(points);
        require(Float.isFinite(value) && scene >= 0 && scene <= 1 && index >= 0);
        switch (kind) {
            case PARAMETER -> require(index < 766 && value >= 0 && value <= 1);
            case FLAGS -> require(index < 766 && source >= 0 && source <= 15);
            case TEMPO -> require(value >= 20 && value <= 400);
            case MACRO -> require(index < 8 && value >= 0 && value <= 1);
            case CONFIGURE_MACRO -> require(index < 8 && text.getBytes(StandardCharsets.UTF_8).length <= 19
                    && text.chars().noneMatch(Character::isISOControl) && (value == 0 || value == 1));
            case MODULATION, MUTE, CLEAR -> {
                int maxOutput = switch (source) {
                    case 31, 32 -> 1;
                    default -> source >= 17 && source <= 28 ? 15 : 0;
                };
                require(index < 766 && source >= 1 && source <= 40 && output >= 0 && output <= maxOutput);
                // Surge XT 1.4.1: 219 global slots, two 273-slot scenes, then one global slot.
                if (index >= 219 && index < 765) require(scene == (index - 219) / 273);
                require(value >= -1 && value <= 1 && (kind != Kind.MUTE || value == 0 || value == 1));
            }
            case STEP -> require(index < 12 && source >= 0 && source < 16 && value >= -1 && value <= 1);
            case STEP_OPTIONS -> require(index < 12 && source >= 0 && source < 16 && output >= 0 && output < 16
                    && (mask >>> 48) == 0);
            case WAVETABLE -> require(index < 3 && text.length() <= 256 && SurgeProfile.hasWavetable(text));
            case PCM_WAVETABLE -> require(index < 3 && text.matches("[0-9a-f]{64}"));
            case MSEG -> {
                require(index < 12);
                validateMseg(points);
            }
            case REORDER_FX -> require(index < 16 && source >= 0 && source < 16 && index != source
                    && output >= 1 && output <= 3);
        }
    }

    private static void validateMseg(List<Float> data) {
        require(data.size() >= 10 && data.size() <= 1285 && data.size() % 5 == 0);
        int segments = data.size() / 5 - 1;
        float mode = data.get(0), start = data.get(1), end = data.get(2);
        require(mode == 1 || mode == 2 || mode == 3);
        require(start == -13214 || (start == (int) start && start >= 0 && start <= segments));
        require(end == -13214 || (end == (int) end && end >= -1 && end < segments));
        require(data.get(3) == 1 || data.get(3) == 2);
        require(Math.abs(data.get(4)) <= 1);
        float totalDuration = 0;
        for (int offset = 5; offset < data.size(); offset += 5) {
            float duration = data.get(offset), type = data.get(offset + 2), cp = data.get(offset + 3);
            require(duration >= 0 && duration <= 3600 && cp >= 0 && cp <= 1);
            totalDuration += duration;
            require(type == (int) type && type >= 1 && type <= 21 && type != 11);
            require(Math.abs(data.get(offset + 1)) <= 1 && Math.abs(data.get(offset + 4)) <= 1);
        }
        require(totalDuration > 0);
    }

    public static SurgeEdit parameter(int index, float value) {
        return new SurgeEdit(Kind.PARAMETER, index, 0, 0, 0, value, 0, "", List.of());
    }

    public static SurgeEdit flags(int index, int flags) {
        return new SurgeEdit(Kind.FLAGS, index, flags, 0, 0, 0, 0, "", List.of());
    }

    public int flags() { return source; }

    public static SurgeEdit tempo(double bpm) {
        return new SurgeEdit(Kind.TEMPO, 0, 0, 0, 0, (float) bpm, 0, "", List.of());
    }

    public static SurgeEdit macro(int index, float value) {
        return new SurgeEdit(Kind.MACRO, index, 0, 0, 0, value, 0, "", List.of());
    }

    public static SurgeEdit configureMacro(int index, String label, boolean bipolar) {
        return new SurgeEdit(Kind.CONFIGURE_MACRO, index, 0, 0, 0, bipolar ? 1 : 0, 0, label, List.of());
    }

    public static SurgeEdit modulation(int index, int source, int scene, int output, float depth) {
        return new SurgeEdit(Kind.MODULATION, index, source, scene, output, depth, 0, "", List.of());
    }

    public static SurgeEdit mute(int index, int source, int scene, int output, boolean muted) {
        return new SurgeEdit(Kind.MUTE, index, source, scene, output, muted ? 1 : 0, 0, "", List.of());
    }

    public static SurgeEdit clear(int index, int source, int scene, int output) {
        return new SurgeEdit(Kind.CLEAR, index, source, scene, output, 0, 0, "", List.of());
    }

    public static SurgeEdit step(int scene, int lfo, int step, float value) {
        return new SurgeEdit(Kind.STEP, lfo, step, scene, 0, value, 0, "", List.of());
    }

    public static SurgeEdit stepOptions(int scene, int lfo, int start, int end, long mask) {
        return new SurgeEdit(Kind.STEP_OPTIONS, lfo, start, scene, end, 0, mask, "", List.of());
    }

    public static SurgeEdit wavetable(int scene, int osc, String name) {
        return new SurgeEdit(Kind.WAVETABLE, osc, 0, scene, 0, 0, 0, name, List.of());
    }

    public static SurgeEdit pcmWavetable(int scene, int osc, String hash) {
        return new SurgeEdit(Kind.PCM_WAVETABLE, osc, 0, scene, 0, 0, 0, hash, List.of());
    }

    public static SurgeEdit reorderFx(int source, int target, int mode) {
        return new SurgeEdit(Kind.REORDER_FX, source, target, 0, mode, 0, 0, "", List.of());
    }

    public static SurgeEdit mseg(int scene, int lfo, float[] data) {
        List<Float> points = new ArrayList<>(data.length);
        for (float point : data) points.add(point);
        return new SurgeEdit(Kind.MSEG, lfo, 0, scene, 0, 0, 0, "", points);
    }

    boolean replaces(SurgeEdit previous) {
        if (kind != previous.kind || index != previous.index || scene != previous.scene) return false;
        return switch (kind) {
            case REORDER_FX -> false;
            case MODULATION, MUTE, CLEAR -> source == previous.source && output == previous.output;
            case STEP -> source == previous.source;
            default -> true;
        };
    }

    public int maxEncodedBytes() {
        return 20 + Float.BYTES * points.size() + 3 * text.length();
    }

    void write(FriendlyByteBuf buf) {
        buf.writeEnum(kind);
        buf.writeVarInt(index);
        buf.writeByte(source);
        buf.writeByte(scene);
        buf.writeByte(output);
        buf.writeFloat(value);
        switch (kind) {
            case STEP_OPTIONS -> buf.writeVarLong(mask);
            case CONFIGURE_MACRO, WAVETABLE, PCM_WAVETABLE -> buf.writeUtf(text, 256);
            case MSEG -> {
                buf.writeVarInt(points.size());
                for (float point : points) buf.writeFloat(point);
            }
        }
    }

    public static SurgeEdit read(FriendlyByteBuf buf) {
        Kind kind = buf.readEnum(Kind.class);
        int index = buf.readVarInt();
        int source = buf.readUnsignedByte(), scene = buf.readUnsignedByte(), output = buf.readUnsignedByte();
        float value = buf.readFloat();
        long mask = kind == Kind.STEP_OPTIONS ? buf.readVarLong() : 0;
        String text = switch (kind) {
            case CONFIGURE_MACRO, WAVETABLE, PCM_WAVETABLE -> buf.readUtf(256);
            default -> "";
        };
        List<Float> points = List.of();
        if (kind == Kind.MSEG) {
            int size = buf.readVarInt();
            require(size >= 10 && size <= 1285);
            points = new ArrayList<>(size);
            for (int i = 0; i < size; i++) points.add(buf.readFloat());
        }
        return new SurgeEdit(kind, index, source, scene, output, value, mask, text, points);
    }
}
