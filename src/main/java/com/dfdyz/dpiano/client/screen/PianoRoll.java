package com.dfdyz.dpiano.client.screen;

import com.dfdyz.dpiano.mixin.MidiTempoAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.util.FastColor;
import org.ywzj.midi.gui.waterfall.WaterfallPlayer;

final class PianoRoll {
    private static final int[] COLORS = {0x69bfee, 0xf0b875, 0x7adac0, 0xb69af0, 0xe58fa5, 0x92c780};
    private record Key(double center, boolean black) {}
    private static final Key[] KEYS = new Key[88];
    static {
        int whites = 0;
        for (int i = 0; i < KEYS.length; i++) {
            boolean black = switch ((i + 21) % 12) {
                case 1, 3, 6, 8, 10 -> true;
                default -> false;
            };
            KEYS[i] = new Key(black ? whites : whites + 0.5, black);
            if (!black) whites++;
        }
    }

    private record Tempo(long tick, double millis, double millisPerTick) {
        double time(long at) { return millis + (at - tick) * millisPerTick; }
    }
    private record Note(int key, int color, double start, double end, double latestEnd) {}
    private final List<Note> notes = new ArrayList<>();
    private final int[] lights = new int[88];

    PianoRoll(WaterfallPlayer player) {
        if (player.getWaterNotes().isEmpty()) return;
        // Use the playback clock in milliseconds, including tempo changes inside a held note.
        var source = (MidiTempoAccessor) player;
        var tempos = new TreeMap<Long, Tempo>();
        Tempo previous = new Tempo(0, 0, 500.0 / source.dussek$resolution());
        tempos.put(0L, previous);
        for (var change : source.dussek$tempos().entrySet()) {
            long tick = change.getKey();
            previous = new Tempo(tick, previous.time(tick), change.getValue() / (1000.0 * source.dussek$resolution()));
            tempos.put(tick, previous);
        }
        double latestEnd = 0;
        for (var event : player.getWaterNotes()) {
            int key = event.note() - 21;
            if (key < 0 || key >= KEYS.length) continue;
            long tick = event.startTick();
            long release = tick + event.duration();
            double start = tempos.floorEntry(tick).getValue().time(tick);
            double end = tempos.floorEntry(release).getValue().time(release);
            latestEnd = Math.max(end, latestEnd);
            notes.add(new Note(key, COLORS[event.channel() % COLORS.length], start, end, latestEnd));
        }
    }

    // Prefix maxima keep long held notes visible when seeking past shorter ones.
    private int firstVisible(long now) {
        int low = 0, high = notes.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (notes.get(mid).latestEnd <= now) low = mid + 1;
            else high = mid;
        }
        return low;
    }

    void draw(GuiGraphics g, int width, int height, long now, double speed, boolean playing) {
        double unit = width / 52.0;
        int line = height - (int) Math.min(height * 0.27, unit * 3.5);
        double scale = line * speed / 4000.0;
        g.fillGradient(0, 0, width, line, 0xff11151a, 0xff1d242c);
        Arrays.fill(lights, 0);
        for (int i = firstVisible(now); i < notes.size(); i++) {
            Note note = notes.get(i);
            if (note.start > now + 4000 / speed) break;
            if (note.end <= now) continue;
            Key key = KEYS[note.key];
            int x = (int) Math.round(key.center * unit);
            int radius = Math.max(2, (int) (unit * (key.black ? 0.24 : 0.32)));
            boolean active = note.start <= now && playing;
            int bottom = line - (int) Math.round(Math.max(0, note.start - now) * scale);
            int top = Math.max(0, Math.min(bottom - 3, line - (int) Math.round((note.end - now) * scale)));
            if (bottom <= top) continue;
            int color = note.color | 0xff000000;
            if (active) lights[note.key] = color;
            int edge = FastColor.ARGB32.lerp(active ? 0.52f : 0.18f, color, 0xffffffff);
            g.fillGradient(x - radius, top + 1, x + radius, bottom - 1, color, edge);
            g.fill(x - radius + 1, top, x + radius - 1, top + 1, color);
            g.fill(x - radius + 1, bottom - 1, x + radius - 1, bottom, edge);
        }
        g.fill(0, line, width, height, 0xff101318);
        drawKeys(g, unit, line, height, false);
        drawKeys(g, unit, line, height, true);
        g.fill(0, line - 2, width, line, 0xff67869c);
        for (int i = 0; i < lights.length; i++) {
            if (lights[i] == 0) continue;
            int x = (int) Math.round(KEYS[i].center * unit);
            int rgb = lights[i] & 0xffffff;
            for (int layer = 1; layer <= 6; layer++) {
                int r = (int) (unit * layer / 6);
                g.fillGradient(x - r, line - r, x + r, line, rgb, 0x4a000000 | rgb);
                g.fillGradient(x - r, line, x + r, line + r / 2, 0x32000000 | rgb, rgb);
            }
            int core = (int) (unit * 0.32);
            g.fill(x - core, line - 2, x + core, line + 1, 0xfff0faff);
        }
    }

    private void drawKeys(GuiGraphics g, double unit, int line, int height, boolean black) {
        int bottom = black ? line + (height - line) * 62 / 100 : height;
        double radius = black ? 0.29 : 0.5;
        for (int i = 0; i < KEYS.length; i++) {
            Key key = KEYS[i];
            if (key.black != black) continue;
            int left = (int) Math.round((key.center - radius) * unit);
            int right = (int) Math.round((key.center + radius) * unit);
            int face = black ? 0xff2a3038 : 0xffe2e6eb;
            if (lights[i] != 0) face = FastColor.ARGB32.lerp(0.7f, face, lights[i]);
            g.fill(left, line, right, bottom, 0xff13171d);
            g.fillGradient(left + 1, line, right - 1, bottom - 3, FastColor.ARGB32.lerp(0.16f, face, 0xff000000), face);
            g.fill(left + 1, bottom - 3, right - 1, bottom, black ? 0xff101317 : 0xffa4acb5);
        }
    }
}
