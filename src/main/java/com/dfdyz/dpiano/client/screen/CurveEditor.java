package com.dfdyz.dpiano.client.screen;

import com.dfdyz.dpiano.client.audio.DussekSynth;
import com.dfdyz.dpiano.common.component.PianoSettings;
import com.dfdyz.dpiano.common.component.PianoSettings.Point;
import com.sighs.apricityui.element.Canvas;
import com.sighs.apricityui.event.MouseEvent;
import com.sighs.apricityui.init.Document;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import static com.dfdyz.dpiano.client.screen.SettingsPanel.tr;

final class CurveEditor {
    private static final int LEFT = 68, TOP = 18, WIDTH = 988, HEIGHT = 266;
    private static final int[] MIN = {-36, 1, 0, 0};
    private static final int[] MAX = {24, 5, 100, 4};
    private static final String[] UNIT = {" dB", "", " N", " mm"};
    private final Canvas canvas;
    private final Consumer<List<Point>> change;
    // Include every integer velocity and eight subdivisions per interval.
    private final float[] velocities = new float[126 * 8 + 1];
    private List<Point> points;
    private int quantity;
    private int dragged = -1;
    private int first, last, min, max;
    float[] original;
    boolean showOriginal = true;

    CurveEditor(Document document, Canvas canvas, Consumer<List<Point>> change) {
        this.canvas = canvas;
        this.change = change;
        canvas.addEventListener("mousedown", event -> {
            if (event instanceof MouseEvent mouse && points != null) press(mouse);
        });
        document.addEventListener("mousemove", event -> {
            if (dragged >= 0 && event instanceof MouseEvent mouse) move(mouse);
        }, true);
        document.addEventListener("mouseup", event -> cancel(), true);
    }

    void cancel() {
        if (dragged < 0) return;
        dragged = -1;
        canvas.renderOperation(this::draw);
    }
    private boolean touch() { return quantity == -1; }

    void display(PianoSettings settings, int index) {
        quantity = index;
        first = touch() ? 1 : 21;
        last = touch() ? 127 : 108;
        min = touch() ? 1 : MIN[index];
        max = touch() ? 127 : MAX[index];
        points = touch() ? settings.curve() : settings.tuning().felt().get(index);
        if (touch()) DussekSynth.plot(settings.curveText(), velocities);
        canvas.renderOperation(this::draw);
    }

    private double base(int key) {
        return original == null ? 0 : original[quantity * 88 + key - 21];
    }

    private double value(Point p) { return touch() ? p.y() : base(p.x()) + p.y() / 100.0; }
    private static final int[] VELOCITY_TICKS = {1, 32, 64, 96, 127};
    private static final int[] KEY_TICKS = {21, 36, 60, 84, 108};
    private double x(double key) { return LEFT + (key - first) * WIDTH / (last - first); }
    private double y(double value) { return TOP + (max - Math.clamp(value, min, max)) * HEIGHT / (max - min); }

    private void press(MouseEvent mouse) {
        if (!touch() && original == null) return;
        var rect = canvas.getBoundingClientRect();
        double px = (mouse.clientX - rect.left) * 1080 / rect.width;
        double py = (mouse.clientY - rect.top) * 320 / rect.height;
        if (px < LEFT - 16 || px > LEFT + WIDTH + 16 || py < TOP - 16 || py > TOP + HEIGHT + 16) return;
        int hit = -1;
        for (int i = 0; i < points.size(); i++) {
            Point p = points.get(i);
            if (Math.hypot(x(p.x()) - px, y(value(p)) - py) < 20) hit = i;
        }
        if (mouse.button == 1) {
            if (hit >= 0 && (!touch() || hit > 0 && hit < points.size() - 1)) {
                var copy = new ArrayList<>(points);
                copy.remove(hit);
                change.accept(copy);
            }
        } else if (mouse.button == 0) {
            dragged = hit;
            if (hit == -1 && points.size() < 8) move(mouse);
        }
        mouse.consumeNative();
    }

    private void move(MouseEvent mouse) {
        var rect = canvas.getBoundingClientRect();
        double u = ((mouse.clientX - rect.left) * 1080 / rect.width - LEFT) / WIDTH;
        double v = ((mouse.clientY - rect.top) * 320 / rect.height - TOP) / HEIGHT;
        int key = first + (int) Math.round(Math.clamp(u, 0, 1) * (last - first));
        double target = max - Math.clamp(v, 0, 1) * (max - min);
        var copy = new ArrayList<>(points);
        if (dragged == -1) {
            dragged = 0;
            while (dragged < copy.size() && copy.get(dragged).x() < key) dragged++;
            if (dragged == copy.size() || copy.get(dragged).x() != key) copy.add(dragged, new Point(key, 0));
        }
        Point prev = dragged > 0 ? copy.get(dragged - 1) : null;
        Point next = dragged + 1 < copy.size() ? copy.get(dragged + 1) : null;
        key = Math.clamp(key, prev == null ? first : prev.x() + 1, next == null ? last : next.x() - 1);
        int bend;
        if (touch()) {
            if (prev == null) key = first;
            if (next == null) key = last;
            bend = Math.clamp(Math.round(target), prev == null ? min : prev.y(), next == null ? max : next.y());
        } else {
            bend = Math.clamp(Math.round((target - base(key)) * 100), -10000, 10000);
        }
        copy.set(dragged, new Point(key, bend));
        if (!copy.equals(points)) change.accept(copy);
    }

    private double felt(int key) {
        if (points.isEmpty()) return base(key);
        Point a = points.getFirst();
        for (Point b : points) {
            if (key <= b.x()) {
                double t = a == b ? 0 : (double) (key - a.x()) / (b.x() - a.x());
                return base(key) + (a.y() + t * (b.y() - a.y())) / 100;
            }
            a = b;
        }
        return base(key) + a.y() / 100.0;
    }

    private void draw(Graphics2D g) {
        g.scale(canvas.getBitmapWidth() / 1080.0, canvas.getBitmapHeight() / 320.0);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        g.setColor(new Color(0x1d1f21));
        g.fillRect(0, 0, 1080, 320);
        g.setColor(new Color(0x25282b));
        g.fillRect(LEFT, TOP, WIDTH, HEIGHT);
        g.setFont(new Font(Font.DIALOG, Font.PLAIN, 20));
        for (int i = 0; i <= 4; i++) {
            int k = touch() ? VELOCITY_TICKS[i] : KEY_TICKS[i];
            int level = touch() ? k : min + i * (max - min) / 4;
            g.setColor(new Color(0x40464c));
            g.draw(new Line2D.Double(x(k), TOP, x(k), TOP + HEIGHT));
            g.draw(new Line2D.Double(LEFT, y(level), LEFT + WIDTH, y(level)));
            g.setColor(new Color(0xa6b1ba));
            g.drawString(Integer.toString(k), (float) x(k) - 10, 308);
            g.drawString(Integer.toString(level), 17, (float) y(level) + 6);
        }
        String label = touch() ? tr("output") : tr(SettingsPanel.FELT.get(quantity)) + UNIT[quantity];
        if (dragged >= 0) {
            Point p = points.get(dragged);
            label += String.format(Locale.ROOT, "   %d → %.2f", p.x(), value(p));
        }
        g.drawString(label, LEFT + 12, 45);
        g.drawString(tr(touch() ? "input" : "key"), LEFT + WIDTH - 145, TOP + HEIGHT - 12);
        if (touch() || showOriginal) {
            g.setStroke(new BasicStroke(2, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1, new float[]{14, 12}, 0));
            g.setColor(new Color(0x808a94));
            line(g, true);
        }
        g.setColor(new Color(0x95cce8));
        g.setStroke(new BasicStroke(4, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        line(g, false);
        g.setColor(new Color(0xe3e8ec));
        for (Point p : points) g.fill(new Ellipse2D.Double(x(p.x()) - 7, y(value(p)) - 7, 14, 14));
    }

    private void line(Graphics2D g, boolean reference) {
        var path = new Path2D.Double();
        if (touch() && reference) {
            path.moveTo(x(first), y(first));
            path.lineTo(x(last), y(last));
        } else if (touch()) {
            path.moveTo(x(first), y(velocities[0]));
            for (int i = 1; i < velocities.length; i++) {
                path.lineTo(LEFT + (double) i * WIDTH / (velocities.length - 1), y(velocities[i]));
            }
        } else {
            path.moveTo(x(first), y(reference ? base(first) : felt(first)));
            for (int key = first + 1; key <= last; key++) {
                path.lineTo(x(key), y(reference ? base(key) : felt(key)));
            }
        }
        g.draw(path);
    }
}
