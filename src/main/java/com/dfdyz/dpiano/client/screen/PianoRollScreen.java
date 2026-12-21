package com.dfdyz.dpiano.client.screen;

import com.dfdyz.dpiano.client.PianoClient;
import com.dfdyz.dpiano.mixin.MidiTempoAccessor;
import com.sighs.apricityui.init.Document;
import com.sighs.apricityui.init.Element;
import com.sighs.apricityui.screen.ApricityScreen;
import java.util.Locale;
import net.minecraft.client.gui.GuiGraphics;
import org.ywzj.midi.gui.screen.ClavichordScreen;
import org.ywzj.midi.gui.waterfall.WaterfallPlayer;

public final class PianoRollScreen extends ApricityScreen {
    private final WaterfallPlayer player;
    private final ClavichordScreen piano;
    private final PianoRoll roll;
    private Document bound;
    private Element progress;
    private int seek = -1;
    private long clockStart;
    private long lastFrame;
    private long requestedAt;
    private static double speed = 1;

    public PianoRollScreen(WaterfallPlayer player, ClavichordScreen piano) {
        super("screens/dussek_piano/roll.html");
        this.player = player;
        this.piano = piano;
        roll = new PianoRoll(player);
    }

    @Override protected void init() {
        super.init();
        if (getLinkedDocument() == null || bound == getLinkedDocument()) return;
        bound = getLinkedDocument();
        bound.getElementById("back").addEventListener("click", event -> onClose());
        var slider = bound.getElementById("speed");
        slider.setValue(Long.toString(Math.round(speed * 100)));
        slider.addEventListener("input", event -> updateSpeed(slider));
        updateSpeed(slider);
        progress = bound.getElementById("progress");
        progress.addEventListener("input", event -> seek = (int) progress.getValueAsNumber());
        updateProgress();
    }

    private void updateSpeed(Element slider) {
        speed = Math.clamp(slider.getValueAsNumber() / 100.0, 0.25, 4.0);
        bound.getElementById("factor").setTextContent(String.format(Locale.ROOT, "%.2f×", speed));
    }

    @Override public void tick() {
        if (!piano.canOpen()) {
            super.onClose();
            return;
        }
        if (bound != null) updateProgress();
    }

    @Override public boolean mouseReleased(double x, double y, int button) {
        boolean handled = super.mouseReleased(x, y, button);
        if (seek >= 0) updateProgress();
        return handled;
    }

    private long position() {
        return seek < 0 ? player.getPosition() : player.getDurationMillis() * seek / 10000;
    }

    private void updateProgress() {
        long duration = player.getDurationMillis();
        progress.setDisabled(duration <= 0 || !player.isPlaying());
        if (seek >= 0 && bound.getPressedElement() != progress) {
            if (player.isPlaying()) {
                requestedAt = System.nanoTime();
                player.requestSeek(seek);
            }
            seek = -1;
        }
        long now = position();
        if (seek < 0) progress.setValue(Long.toString(duration == 0 ? 0 : now * 10000 / duration));
        var time = bound.getElementById("time");
        String label = clock(now) + " / " + clock(duration);
        if (!label.equals(time.getTextContent())) time.setTextContent(label);
    }

    public long audiblePosition() {
        long start = ((MidiTempoAccessor) player).dussek$startedAt();
        if (start == 0 || minecraft.level == null) return player.getPosition();
        var sound = PianoClient.soundFor(minecraft.level.getEntity(piano.instrumentEntityId));
        long latency = sound == null ? 0 : sound.stream.outputLatencyNanos();
        // YWZJ schedules non-looping MIDI notes 50 ms after dispatch.
        long audible = System.nanoTime() - latency - (piano.receiver.useLoop() ? 0 : 50_000_000L);
        if (clockStart != start) {
            if (audible < requestedAt) return lastFrame;
            clockStart = start;
            lastFrame = 0;
        }
        lastFrame = Math.clamp((audible - start) / 1_000_000L, lastFrame, player.getDurationMillis());
        return lastFrame;
    }

    private static String clock(long millis) {
        return String.format(Locale.ROOT, "%02d:%02d", millis / 60000, millis / 1000 % 60);
    }

    @Override public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        if (bound == null) return;
        int top = (int) Math.ceil(bound.getElementById("field").getBoundingClientRect().top * bound.getViewport().renderScale());
        if (height <= top || width < 52) return;
        var pose = graphics.pose();
        pose.pushPose();
        try {
            pose.translate(0, top, 200);
            pose.scale(0.5f, 0.5f, 1);
            roll.draw(graphics, width * 2, (height - top) * 2, audiblePosition(), speed, player.isPlaying());
            if (player.getWaterNotes().isEmpty()) {
                graphics.drawCenteredString(font, SettingsPanel.tr("empty_roll"), width, (height - top) * 3 / 4, 0xffabb3bb);
            }
        } finally {
            pose.popPose();
        }
    }

    @Override public void onClose() {
        super.onClose();
        if (piano.canOpen()) minecraft.setScreen(piano);
    }
}
