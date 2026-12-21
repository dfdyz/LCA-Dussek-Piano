package com.dfdyz.dpiano.client.screen;

import com.dfdyz.dpiano.client.audio.PianoStream;
import com.dfdyz.dpiano.common.component.PianoProfile;
import com.dfdyz.dpiano.common.component.PianoSettings;
import com.dfdyz.dpiano.common.component.PianoSettings.Point;
import com.dfdyz.dpiano.common.component.PianoSettings.Tuning;
import com.dfdyz.dpiano.common.component.Tone;
import com.sighs.apricityui.element.Canvas;
import com.sighs.apricityui.init.Document;
import com.sighs.apricityui.init.Element;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import net.minecraft.network.chat.Component;

public final class SettingsPanel {
    private static final List<String> TABS = List.of("sound", "touch", "felt", "mics", "tuning", "wear");
    private static final List<String> SLIDERS = List.of("hardness", "sustain", "bass", "room", "condition",
            "dynamics", "variation", "volume", "pillow", "pitch", "stretch", "width", "seed", "hammers", "voicing",
            "action", "dampers", "unisons", "drift", "beats", "strings", "board");
    public static final List<String> FELT = List.of("stiffness", "exponent", "force", "depth");
    public final Document document;
    private final Consumer<PianoProfile> changed;
    private final Element variant;
    private final List<Element> helpTargets;
    private final Element tooltip;
    private Element hovered;
    private final CurveEditor editor;
    private Tone tone;
    private PianoSettings settings;
    private String tab = "sound";
    private int quantity;
    private boolean updating;
    public boolean visible;

    public SettingsPanel(Document document, PianoProfile profile, Consumer<PianoProfile> changed) {
        this.document = document;
        this.changed = changed;
        tone = profile.tone();
        settings = profile.settings();
        variant = document.getElementById("variant");
        helpTargets = document.querySelectorAll("[data-help]");
        tooltip = document.getElementById("dp-tooltip");
        editor = new CurveEditor(document, (Canvas) el("curve"), this::editCurve);
        variant.setSelectedIndex(tone.ordinal() + 1);
        variant.addEventListener("change", event -> {
            tone = Tone.fromVariant(variant.getSelectedIndex() - 1);
            editor.original = null;
            commit(settings);
        });
        document.getElementById("sound-settings").addEventListener("click", event -> show(!visible));
        click("close", () -> show(false));
        for (String id : TABS) click(id, () -> switchTab(id));
        for (String id : FELT) click(id, () -> {
            quantity = FELT.indexOf(id);
            refreshGraph();
        });
        for (String id : List.of("none", "default", "bright", "warm")) {
            var option = document.createElement("option");
            option.setAttribute("value", id);
            option.setTextContent(tr(id));
            el("preset").appendChild(option);
        }
        el("preset").addEventListener("change", event -> {
            int index = el("preset").getSelectedIndex();
            if (index == 0) return;
            tone = index == 3 ? Tone.GRAND_B : Tone.GRAND_A;
            variant.setSelectedIndex(tone.ordinal() + 1);
            editor.original = null;
            commit(switch (index) {
                case 2 -> PianoSettings.BRIGHT;
                case 3 -> PianoSettings.WARM;
                default -> PianoSettings.DEFAULT;
            });
            refresh();
        });
        for (int i = 0; i < 9; i++) option("temperament", tr("temperament." + i));
        for (String key : List.of("C", "C#", "D", "Eb", "E", "F", "F#", "G", "G#", "A", "Bb", "B")) option("root", key);
        for (String id : List.of("temperament", "root")) {
            el(id).addEventListener("change", event -> adjust(id));
        }
        for (String id : SLIDERS) el(id).addEventListener("input", event -> adjust(id));
        click("restrike", () -> {
            commit(new PianoSettings(settings.tuning(), settings.room(), settings.dynamics(), settings.variation(),
                    !settings.restrike(), settings.curve(), settings.volume()));
            refresh();
        });
        click("reset_curve", () -> editCurve(PianoSettings.STRAIGHT));
        click("original", () -> {
            editor.showOriginal = !editor.showOriginal;
            refreshGraph();
        });
        click("reset", () -> setFelt(PianoSettings.DEFAULT.tuning().felt()));
        refresh();
    }

    private void option(String id, String text) {
        var option = document.createElement("option");
        option.setAttribute("value", Integer.toString(el(id).getOptions().size()));
        option.setTextContent(text);
        el(id).appendChild(option);
    }

    public static String tr(String id) { return Component.translatable("ui.dussek_piano." + id).getString(); }
    private Element el(String id) { return document.getElementById("dp-" + id); }
    private void click(String id, Runnable action) { el(id).addEventListener("click", event -> action.run()); }
    private void select(String id, boolean selected) { el(id).getClassList().toggle("selected", selected); }

    public void updateHelp() {
        Element next = null;
        for (var target : helpTargets) {
            if (target.isHover && (visible || "variant".equals(target.getAttribute("data-help")))) {
                next = target;
                break;
            }
        }
        if (next == hovered) return;
        hovered = next;
        tooltip.getClassList().toggle("hidden", next == null);
        if (next == null) return;

        String id = next.getAttribute("data-help");
        if (id.equals("curve")) id = tab + "_curve";
        tooltip.setTextContent(tr("help." + id));
        var rect = next.getBoundingClientRect();
        var viewport = document.getViewportSize();
        double width = Math.min(280, viewport.width() - 24);
        double left = rect.right + 8;
        if (left + width > viewport.width() - 12) left = Math.max(12, rect.left - width - 8);
        double top = Math.max(8, Math.min(rect.top - 6, viewport.height() - 120));
        tooltip.setInlineStyleProperty("width", width + "px");
        tooltip.setInlineStyleProperty("left", left + "px");
        tooltip.setInlineStyleProperty("top", top + "px");
    }

    public void show(boolean open) {
        visible = open;
        el("panel").getClassList().toggle("hidden", !open);
        document.getElementById("sound-settings").getClassList().toggle("selected", open);
        if (open) switchTab(tab);
        else editor.cancel();
    }

    private void switchTab(String id) {
        tab = id;
        editor.cancel();
        for (String name : TABS) {
            select(name, name.equals(tab));
            el(name + "-page").getClassList().toggle("hidden", !name.equals(tab));
        }
        el("graph").getClassList().toggle("hidden", !tab.equals("touch") && !tab.equals("felt"));
        el("graph").getClassList().toggle("felt-view", tab.equals("felt"));
        refreshGraph();
    }

    public void tick(PianoStream stream) {
        if (!visible) return;
        boolean pending = stream.loadedTone() != tone || !settings.tuning().equals(stream.loadedTuning);
        if (pending != updating) {
            updating = pending;
            el("status").setTextContent(pending ? tr("updating") : "");
        }
        if (stream.loadedTone() == tone && editor.original != stream.originalFelt) {
            editor.original = stream.originalFelt;
            refreshGraph();
        }
    }

    private void refreshGraph() {
        if (!tab.equals("touch") && !tab.equals("felt")) return;
        for (int i = 0; i < FELT.size(); i++) select(FELT.get(i), i == quantity);
        select("original", editor.showOriginal);
        editor.display(settings, tab.equals("touch") ? -1 : quantity);
    }

    private void editCurve(List<Point> points) {
        if (tab.equals("touch")) {
            commit(new PianoSettings(settings.tuning(), settings.room(), settings.dynamics(), settings.variation(), settings.restrike(), points, settings.volume()));
            refreshGraph();
        } else {
            var curves = new ArrayList<>(settings.tuning().felt());
            curves.set(quantity, points);
            setFelt(curves);
        }
    }

    private void setFelt(List<List<Point>> felt) {
        var t = settings.tuning();
        var tuning = new Tuning(t.hardness(), t.sustain(), t.bass(), t.condition(), felt, t.regulation(), t.wear());
        commit(new PianoSettings(tuning, settings.room(), settings.dynamics(), settings.variation(), settings.restrike(), settings.curve(), settings.volume()));
        refreshGraph();
    }

    public void restore(PianoProfile profile) {
        editor.cancel();
        if (tone != profile.tone()) editor.original = null;
        tone = profile.tone();
        settings = profile.settings();
        variant.setSelectedIndex(tone.ordinal() + 1);
        refresh();
    }

    private void commit(PianoSettings value) {
        settings = value;
        updatePreset();
        changed.accept(new PianoProfile(tone, settings));
    }

    private void updatePreset() {
        int index = 0;
        if (tone == Tone.GRAND_A && settings.equals(PianoSettings.DEFAULT)) index = 1;
        if (tone == Tone.GRAND_A && settings.equals(PianoSettings.BRIGHT)) index = 2;
        if (tone == Tone.GRAND_B && settings.equals(PianoSettings.WARM)) index = 3;
        el("preset").setSelectedIndex(index);
    }

    private void adjust(String id) {
        var t = settings.tuning();
        boolean slider = SLIDERS.contains(id);
        int raw = slider ? (int) el(id).getValueAsNumber() : el(id).getSelectedIndex();
        var r = t.regulation();
        var regulation = new PianoSettings.Regulation(id.equals("pillow") ? raw : r.pillow(),
                id.equals("pitch") ? raw / 10.0 : r.pitch(), id.equals("temperament") ? raw : r.temperament(),
                id.equals("root") ? raw : r.root(), id.equals("stretch") ? raw / 100.0 : r.stretch(),
                id.equals("width") ? raw : r.width());
        var w = t.wear();
        var wear = new PianoSettings.Wear(
                id.equals("seed") ? raw : w.seed(),
                id.equals("hammers") ? raw : w.hammers(),
                id.equals("voicing") ? raw : w.voicing(),
                id.equals("action") ? raw : w.action(),
                id.equals("dampers") ? raw : w.dampers(),
                id.equals("unisons") ? raw : w.unisons(),
                id.equals("drift") ? raw : w.drift(),
                id.equals("beats") ? raw : w.beats(),
                id.equals("strings") ? raw : w.strings(),
                id.equals("board") ? raw : w.board());
        var tuning = new Tuning(id.equals("hardness") ? raw / 10.0 : t.hardness(),
                id.equals("sustain") ? raw : t.sustain(), id.equals("bass") ? raw / 10.0 : t.bass(),
                id.equals("condition") ? raw : t.condition(), t.felt(), regulation, wear);
        commit(new PianoSettings(tuning, id.equals("room") ? raw / 10.0 : settings.room(),
                id.equals("dynamics") ? raw / 10.0 : settings.dynamics(),
                id.equals("variation") ? raw : settings.variation(), settings.restrike(), settings.curve(),
                id.equals("volume") ? raw / 10.0 : settings.volume()));
        if (slider) readout(id, raw);
    }

    private void refresh() {
        updatePreset();
        var t = settings.tuning();
        var r = t.regulation();
        var w = t.wear();
        el("temperament").setSelectedIndex(r.temperament());
        el("root").setSelectedIndex(r.root());
        double[] values = {t.hardness() * 10, t.sustain(), t.bass() * 10, settings.room() * 10,
                t.condition(), settings.dynamics() * 10, settings.variation(), settings.volume() * 10,
                r.pillow(), r.pitch() * 10, r.stretch() * 100, r.width(), w.seed(), w.hammers(), w.voicing(),
                w.action(), w.dampers(), w.unisons(), w.drift(), w.beats(), w.strings(), w.board()};
        for (int i = 0; i < values.length; i++) {
            int value = (int) Math.round(values[i]);
            el(SLIDERS.get(i)).setValue(Integer.toString(value));
            readout(SLIDERS.get(i), value);
        }
        el("restrike").setTextContent(tr(settings.restrike() ? "on" : "off"));
        select("restrike", settings.restrike());
        refreshGraph();
    }

    private void readout(String id, int value) {
        var input = el(id);
        int min = Integer.parseInt(input.getAttribute("min"));
        int max = Integer.parseInt(input.getAttribute("max"));
        String left = (100.0 * (value - min) / (max - min)) + "%";
        input.parentElement.querySelector(".fader-cap").setInlineStyleProperty("left", left);
        input.parentElement.querySelector(".rail-fill").setInlineStyleProperty("width", left);
        String text = switch (id) {
            case "condition" -> value + " % · " + tr(value == 0 ? "mint" : value <= 10 ? "normal" : value <= 35 ? "worn" : "broken");
            case "seed" -> Integer.toString(value);
            case "pitch" -> String.format(Locale.ROOT, "%.1f Hz", value / 10.0);
            case "stretch" -> String.format(Locale.ROOT, "%+.2f", value / 100.0);
            case "hammers", "voicing", "action", "dampers", "unisons", "drift", "beats", "strings", "board" ->
                    String.format(Locale.ROOT, "%+d %%", value);
            case "variation", "sustain", "pillow", "width" -> value + " %";
            case "dynamics" -> String.format(Locale.ROOT, "%.1f dB", value / 10.0);
            default -> value == -400 ? tr("off") : String.format(Locale.ROOT, "%+.1f dB", value / 10.0);
        };
        el(id + "-value").setTextContent(text);
    }
}
