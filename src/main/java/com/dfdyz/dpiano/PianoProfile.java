package com.dfdyz.dpiano;

import com.dfdyz.dpiano.audio.DussekSynth.Tone;
import com.dfdyz.dpiano.audio.PianoSettings;
import com.dfdyz.dpiano.audio.PianoSettings.Point;
import com.dfdyz.dpiano.audio.PianoSettings.Regulation;
import com.dfdyz.dpiano.audio.PianoSettings.Wear;
import com.dfdyz.dpiano.audio.PianoSettings.Tuning;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;

import java.util.Objects;

/** The same immutable snapshot travels with the entity, the card and the edit packet. */
public record PianoProfile(Tone tone, PianoSettings settings) {
    public static final PianoProfile DEFAULT = new PianoProfile(Tone.GRAND_A, PianoSettings.DEFAULT);

    public PianoProfile {
        Objects.requireNonNull(tone);
        Objects.requireNonNull(settings);
    }

    private static final Codec<Tone> TONE = Codec.STRING.comapFlatMap(name -> {
        for (Tone tone : Tone.values()) {
            if (tone.name().equals(name)) return DataResult.success(tone);
        }
        return DataResult.error(() -> "Unknown Dussek voice " + name);
    }, Tone::name);
    private static final Codec<Point> POINT = RecordCodecBuilder.create(instance -> instance.group(
            Codec.INT.fieldOf("x").forGetter(Point::x), Codec.INT.fieldOf("y").forGetter(Point::y)
    ).apply(instance, Point::new));
    private static final Codec<Regulation> REGULATION = RecordCodecBuilder.create(instance -> instance.group(
            Codec.DOUBLE.fieldOf("pillow").forGetter(Regulation::pillow),
            Codec.DOUBLE.fieldOf("pitch").forGetter(Regulation::pitch),
            Codec.INT.fieldOf("temperament").forGetter(Regulation::temperament),
            Codec.INT.fieldOf("root").forGetter(Regulation::root),
            Codec.DOUBLE.fieldOf("stretch").forGetter(Regulation::stretch),
            Codec.INT.fieldOf("width").forGetter(Regulation::width)
    ).apply(instance, Regulation::new));
    private static final Codec<Wear> WEAR = RecordCodecBuilder.create(instance -> instance.group(
            Codec.INT.fieldOf("seed").forGetter(Wear::seed),
            Codec.INT.fieldOf("hammers").forGetter(Wear::hammers),
            Codec.INT.fieldOf("voicing").forGetter(Wear::voicing),
            Codec.INT.fieldOf("action").forGetter(Wear::action),
            Codec.INT.fieldOf("dampers").forGetter(Wear::dampers),
            Codec.INT.fieldOf("unisons").forGetter(Wear::unisons),
            Codec.INT.fieldOf("drift").forGetter(Wear::drift),
            Codec.INT.fieldOf("beats").forGetter(Wear::beats),
            Codec.INT.fieldOf("strings").forGetter(Wear::strings),
            Codec.INT.fieldOf("board").forGetter(Wear::board)
    ).apply(instance, Wear::new));
    private static final Codec<Tuning> TUNING = RecordCodecBuilder.create(instance -> instance.group(
            Codec.DOUBLE.fieldOf("hardness").forGetter(Tuning::hardness),
            Codec.DOUBLE.fieldOf("sustain").forGetter(Tuning::sustain),
            Codec.DOUBLE.fieldOf("bass").forGetter(Tuning::bass),
            Codec.INT.fieldOf("condition").forGetter(Tuning::condition),
            POINT.listOf(0, 8).listOf(4, 4).fieldOf("felt").forGetter(Tuning::felt),
            REGULATION.optionalFieldOf("regulation", Regulation.DEFAULT).forGetter(Tuning::regulation),
            WEAR.optionalFieldOf("wear", Wear.DEFAULT).forGetter(Tuning::wear)
    ).apply(instance, Tuning::new));
    private static final Codec<PianoSettings> SETTINGS = RecordCodecBuilder.create(instance -> instance.group(
            TUNING.fieldOf("tuning").forGetter(PianoSettings::tuning),
            Codec.DOUBLE.fieldOf("room").forGetter(PianoSettings::room),
            Codec.DOUBLE.fieldOf("dynamics").forGetter(PianoSettings::dynamics),
            Codec.INT.fieldOf("variation").forGetter(PianoSettings::variation),
            Codec.BOOL.fieldOf("restrike").forGetter(PianoSettings::restrike),
            POINT.listOf(2, 8).fieldOf("curve").forGetter(PianoSettings::curve),
            Codec.DOUBLE.optionalFieldOf("volume", 0.0).forGetter(PianoSettings::volume)
    ).apply(instance, PianoSettings::new));
    public static final Codec<PianoProfile> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            TONE.fieldOf("tone").forGetter(PianoProfile::tone),
            SETTINGS.fieldOf("settings").forGetter(PianoProfile::settings)
    ).apply(instance, PianoProfile::new));
    public static final StreamCodec<ByteBuf, PianoProfile> STREAM = ByteBufCodecs.fromCodec(CODEC);
}
