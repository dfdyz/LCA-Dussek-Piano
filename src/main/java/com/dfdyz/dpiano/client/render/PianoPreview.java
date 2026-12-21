package com.dfdyz.dpiano.client.render;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.math.Axis;
import com.sighs.apricityui.event.MouseEvent;
import com.sighs.apricityui.init.Document;
import com.sighs.apricityui.init.Element;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.LightTexture;
import org.lwjgl.glfw.GLFW;
import org.ywzj.midi.entity.InstrumentEntity;

public final class PianoPreview {
    private InstrumentEntity piano;
    private Element showcase;
    private float yaw = 132;
    private float pitch = 26;
    private boolean dragging;
    private boolean synth;
    private double lastX;
    private double lastY;

    public void bind(Document document, InstrumentEntity source) {
        synth = com.dfdyz.dpiano.registries.ModInstruments.SURGE.equals(source.getInstrumentId());
        if (synth && piano != source) {
            yaw = 158;
            pitch = 39;
        }
        piano = source;
        dragging = false;
        var area = document.getElementById("showcase");
        if (area == null || showcase == area) return;
        showcase = area;
        var artwork = showcase.querySelector(".instrument-art");
        if (artwork != null) showcase.removeChild(artwork);
        showcase.addEventListener("mousedown", event -> {
            if (event.target == area && event instanceof MouseEvent mouse && mouse.button == GLFW.GLFW_MOUSE_BUTTON_RIGHT) {
                dragging = true;
                lastX = mouse.clientX;
                lastY = mouse.clientY;
                mouse.consumeNative();
            }
        });
        document.addEventListener("mousemove", event -> {
            if (!dragging || !(event instanceof MouseEvent mouse)) return;
            yaw += (float) (mouse.clientX - lastX) * 0.65f;
            pitch = Math.clamp(pitch + (float) (mouse.clientY - lastY) * 0.45f, 5f, 75f);
            lastX = mouse.clientX;
            lastY = mouse.clientY;
        }, true);
        document.addEventListener("mouseup", event -> {
            if (event instanceof MouseEvent mouse && mouse.button == GLFW.GLFW_MOUSE_BUTTON_RIGHT) dragging = false;
        }, true);
    }

    // YWZJ caches screens by UUID, even after the entity unloads.
    public void detach() {
        showcase = null;
        piano = null;
        dragging = false;
    }

    public void render(GuiGraphics graphics, float unit, float partialTick) {
        if (showcase == null || piano.isRemoved()) return;
        var rect = showcase.getBoundingClientRect();
        if (rect.width <= 0 || rect.height <= 0) return;
        float scale = (float) Math.min(rect.width / (synth ? 2.65 : 5.4), rect.height / (synth ? 2.05 : 4.35)) * unit;
        var pose = graphics.pose();
        graphics.flush();
        graphics.enableScissor((int) (rect.left * unit), (int) (rect.top * unit),
                (int) (rect.right * unit), (int) (rect.bottom * unit));
        pose.pushPose();
        try {
            pose.translate((rect.left + rect.width / 2) * unit, (rect.top + rect.height / 2) * unit, 300);
            pose.scale(scale, -scale, scale);
            pose.mulPose(Axis.XP.rotationDegrees(pitch));
            pose.mulPose(Axis.YP.rotationDegrees(yaw));
            // Center the D-274 body around its pivot, allowing space above for the lid.
            if (synth) pose.translate(0, -0.1, 0);
            else pose.translate(-0.20, -0.78, 0.17);
            pose.mulPose(Axis.YP.rotationDegrees(piano.getViewYRot(partialTick)));
            Lighting.setupForEntityInInventory();
            var renderer = Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(piano);
            renderer.render(piano, 0, partialTick, pose, graphics.bufferSource(), LightTexture.FULL_BRIGHT);
            graphics.flush();
        } finally {
            Lighting.setupFor3DItems();
            pose.popPose();
            graphics.disableScissor();
        }
    }
}
