package com.dfdyz.dpiano.client.screen.surge;

import com.sighs.apricityui.element.Canvas;
import com.sighs.apricityui.init.Document;
import com.sighs.apricityui.init.Element;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import net.minecraft.network.chat.Component;

final class SurgeControls {
    final Document document;
    private final Consumer<String> error;
    private final Map<String, List<String>> menus = new HashMap<>();
    boolean refreshing;

    SurgeControls(Document document, Consumer<String> error) {
        this.document = document;
        this.error = error;
    }

    Element el(String id) { return document.getElementById(id); }
    static String tr(String key, Object... args) {
        return Component.translatable("ui.dussek_piano.surge." + key, args).getString();
    }
    Canvas canvas(String id) { return (Canvas) el(id); }
    String value(String id) { return el(id).getValue(); }
    int index(String id) { return el(id).getSelectedIndex(); }
    int number(String id) { return Integer.parseInt(value(id).strip()); }
    float decimal(String id) { return Float.parseFloat(value(id).strip()); }
    void show(String id, boolean visible) { el(id).getClassList().toggle("hidden", !visible); }
    void select(String id, boolean selected) { el(id).getClassList().toggle("selected", selected); }
    void text(String id, String value) { text(el(id), value); }
    void value(String id, Object value) { value(el(id), value); }
    void click(String id, Runnable action) { bind(el(id), "click", action); }
    void change(String id, Runnable action) { bind(el(id), "change", action); }
    void input(String id, Runnable action) { bind(el(id), "input", action); }

    static void text(Element target, String value) {
        if (!value.equals(target.getTextContent())) target.setTextContent(value);
    }

    void value(Element target, Object value) {
        String next = value.toString();
        if (document.getPressedElement() != target && (document.getFocusedElement() != target || "range".equals(target.getAttribute("type")))
                && !next.equals(target.getValue())) target.setValue(next);
    }

    void bind(Element element, String event, Runnable action) {
        element.addEventListener(event, e -> {
            if (refreshing || element.isDisabled()) return;
            try {
                action.run();
            } catch (IllegalArgumentException failure) {
                error.accept(failure.getMessage());
            }
        });
    }

    void numbers(String id, int count, int selected) {
        menu(id, IntStream.rangeClosed(1, count).mapToObj(Integer::toString).toList(), selected);
    }

    void menu(String id, List<String> items, int selected) {
        var target = el(id);
        boolean wasRefreshing = refreshing;
        refreshing = true;
        try {
            if (!items.equals(menus.get(id))) {
                menus.put(id, items);
                Element[] options = new Element[items.size()];
                for (int i = 0; i < options.length; i++) {
                    var option = document.createElement("option");
                    option.setAttribute("value", Integer.toString(i));
                    option.setTextContent(items.get(i));
                    options[i] = option;
                }
                target.replaceChildren(options);
            }
            target.setDisabled(items.isEmpty());
            if (selected >= 0 && selected < items.size() && target.getSelectedIndex() != selected) {
                target.setSelectedIndex(selected);
            }
        } finally {
            refreshing = wasRefreshing;
        }
    }
}
