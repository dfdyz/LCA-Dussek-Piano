package com.dfdyz.dpiano.client.screen;

import com.dfdyz.dpiano.client.audio.PianoSound;
import com.dfdyz.dpiano.client.conductor.TrackSettings;
import com.dfdyz.dpiano.common.component.Tone;
import com.sighs.apricityui.screen.ApricityScreen;
import net.minecraft.client.gui.screens.Screen;

public final class TrackPianoScreen extends ApricityScreen {
    private final Screen parent;
    private final TrackSettings settings;
    private final PianoSound sound;
    private SettingsPanel panel;

    public TrackPianoScreen(Screen parent, TrackSettings settings, PianoSound sound) {
        super("screens/ywzj_midi/dussek_piano.html");
        this.parent = parent;
        this.settings = settings;
        this.sound = sound;
    }

    @Override protected void init() {
        super.init();
        var doc = getLinkedDocument();
        if (doc == null || panel != null && panel.document == doc) return;
        doc.getElementById("page-title").setTextContent(SettingsPanel.tr("settings"));
        doc.getElementById("device").getParentElement().getClassList().add("hidden");
        doc.getElementById("midi").getParentElement().getClassList().add("hidden");
        doc.getElementById("performance").getClassList().add("hidden");
        doc.getElementById("dussek-strings").getClassList().add("hidden");
        var variant = doc.getElementById("variant");
        variant.appendChild(doc.createElement("option"));
        for (Tone tone : Tone.values()) {
            var option = doc.createElement("option");
            option.setTextContent(tone.label);
            variant.appendChild(option);
        }
        PianoTheme.bind(doc);
        panel = new SettingsPanel(doc, settings.piano, profile -> {
            settings.piano = profile;
            settings.changed();
            sound.apply(profile);
        });
        panel.show(true);
        doc.getElementById("sound-settings").setAttribute("style", "display:none");
        for (String id : new String[]{"close", "dp-close"}) {
            doc.getElementById(id).addEventListener("click", e -> minecraft.tell(this::onClose));
        }
    }

    @Override public void tick() {
        super.tick();
        if (panel != null) {
            panel.tick(sound.stream);
            panel.updateHelp();
        }
    }

    @Override public void removed() {
        settings.flush();
        super.removed();
    }

    @Override public void onClose() { minecraft.setScreen(parent); }
}
