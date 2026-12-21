package com.dfdyz.dpiano.client.screen;

import com.dfdyz.dpiano.client.audio.PianoSound;
import com.sighs.apricityui.element.Canvas;
import com.sighs.apricityui.init.Document;

public final class PianoTheme {
    public static void bind(Document document) {
        for (var scale : document.querySelectorAll(".fader-scale")) {
            if (scale.querySelector(".rail-fill") != null) continue;
            var fill = document.createElement("i");
            fill.setClassName("rail-fill");
            scale.querySelector(".horizontal-rail").appendChild(fill);
        }
    }

    public static void update(Document document, PianoSound sound) {
        if (document == null || !(document.getElementById("dussek-strings") instanceof Canvas canvas)) return;
        var frame = sound.stream.stringFrame();
        if (frame != null) {
            canvas.renderOperation(g -> StringDisplay.draw(g, canvas.getBitmapWidth(), canvas.getBitmapHeight(), frame, sound.notes));
        }
        sound.stream.requestStrings();
        updateRails(document);
    }

    public static void updateRails(Document document) {
        // Concert moves the progress cap directly, without an input event.
        for (var scale : document.querySelectorAll(".fader-scale")) {
            var fill = scale.querySelector(".rail-fill");
            var left = scale.querySelector(".fader-cap").getInlineStylePropertyValue("left");
            if (fill != null && left != null && !left.equals(fill.getInlineStylePropertyValue("width"))) {
                fill.setInlineStyleProperty("width", left);
            }
        }
    }
}
