// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.ui;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;

import net.pgaskin.remotedesktop.control.input.Config;
import net.pgaskin.remotedesktop.control.input.ExtensionKeyboard;
import net.pgaskin.remotedesktop.control.input.FloatingMouse;
import net.pgaskin.remotedesktop.control.input.FullKeyboard;
import net.pgaskin.remotedesktop.control.input.MouseOverlay;
import net.pgaskin.remotedesktop.control.input.TapRegions;
import net.pgaskin.remotedesktop.control.input.Toolbar;

import java.util.function.Function;

/**
 * Draws the on-screen controls (the mouse overlay, the extension keyboard and
 * its info bar, the toolbar, the tap regions) and the cursor from the geometry
 * those models compute.
 *
 * <p>Those are models, not views: they decide where every part is and what
 * state it is in, and know nothing about a {@code Canvas}, which is what lets
 * them run under the JVM test harness. Something still has to put ink on the
 * screen, and two screens need the same ink (the playground and a real
 * session), so it lives here rather than in either.
 */
public final class Chrome {

    private static final float RIPPLE_NANOS = 260e6f; // a key's ripple, start to finish
    private static final float BAR_FADE_DP = 40f;     // where the cursor starts pushing the bar out
    private static final float BAR_FADE_MIN = 0.1f;   // what is left of it: a hint, not a panel

    private final Config cfg;

    private final Paint panel = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint marker = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    // keyPaint is also the label measurer, so its size must not change elsewhere.
    private final Paint keyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final RectF box = new RectF();
    private final Path path = new Path();       // the overlay's per-corner rounding
    private final float[] corners = new float[8];
    private final Rect bounds = new Rect();
    private final Matrix matrix = new Matrix();

    // The ripple: what was pressed, from where, and when. Both widgets claim
    // their own pointers, so no view ever sees the touch and has to be told.
    private Object lastPressed;
    private Object rippleOwner;
    private long rippleStartNanos;
    private float rippleX, rippleY;

    public Chrome(Config cfg) {
        this.cfg = cfg;
        marker.setStyle(Paint.Style.STROKE);
        marker.setStrokeWidth(1f);
        marker.setColor(0x66ffffff);
        text.setColor(0xffe8f0ff);
        keyPaint.setTextSize(cfg.dp(12.5f));
        keyPaint.setTextAlign(Paint.Align.CENTER);
        barPaint.setTextAlign(Paint.Align.CENTER);
    }

    /** The keyboard measures its labels with our font, so it must be ours. */
    public void attach(ExtensionKeyboard keyboard) {
        keyboard.setLabelWidth(keyPaint::measureText);
    }

    /**
     * Call from the keyboard's own change notification: a new press starts a
     * ripple, and the press is the only moment its origin is known.
     */
    public void keyboardChanged(ExtensionKeyboard keyboard) {
        final ExtensionKeyboard.Key pressed = keyboard.pressedKey();
        if (pressed == lastPressed) {
            return;
        }
        lastPressed = pressed;
        if (pressed == null) {
            return;
        }
        startRipple(pressed, keyboard.pressedX(), keyboard.pressedY());
    }

    /** The same, from the toolbar's change notification. */
    public void toolbarChanged(Toolbar toolbar) {
        final Toolbar.Item pressed = toolbar.pressedItem();
        if (pressed == lastPressed) {
            return;
        }
        lastPressed = pressed;
        if (pressed == null) {
            return;
        }
        // The press position is not reported: a 44 dp button pressed from its
        // middle is what the ripple looks like either way, and the toolbar has
        // no reason to carry the coordinate the row does.
        for (Toolbar.Bounds b : toolbar.items()) {
            if (b.item() == pressed) {
                startRipple(pressed, b.centreX(), b.centreY());
                return;
            }
        }
    }

    private void startRipple(Object owner, float x, float y) {
        rippleOwner = owner;
        rippleStartNanos = System.nanoTime();
        rippleX = x;
        rippleY = y;
    }

    // ---- the mouse overlay -------------------------------------------------

    /** @return whether another frame is wanted (never; the overlay is static) */
    public boolean drawOverlay(Canvas c, MouseOverlay overlay) {
        for (MouseOverlay.Bounds b : overlay.parts()) {
            box.set(b.left(), b.top(), b.right(), b.bottom());
            final boolean down = overlay.pressed(b.part());
            // Faint on purpose: the overlay shares the touch surface with the
            // desktop rather than covering it, and a zoomed-in picture runs
            // underneath these. The fills carry the state (pressed is the same
            // colour half again as opaque), and the outline carries the shape,
            // which is why it is the one part that is not faint.
            panel.setColor(b.part() == MouseOverlay.Part.DISMISS
                    ? (down ? 0x99404a58 : 0x5005090e)
                    : (down ? 0x994a5a70 : 0x60151a20));
            edged(box, cfg.dp(3), 0, 0, overlay.viewWidth(), overlay.viewHeight());
            c.drawPath(path, panel);
            marker.setColor(0x70ffffff);
            c.drawPath(path, marker);

            // The three buttons are unlabelled: they are in the order a mouse
            // has them, left to right, which is the only thing a label could
            // have said. The dismiss keeps its glyph, being the one part whose
            // position does not say what it does.
            if (b.part() == MouseOverlay.Part.DISMISS) {
                text.setTextSize(cfg.dp(14));
                text.setTextAlign(Paint.Align.CENTER);
                text.setColor(0xffe8f0ff);
                c.drawText("✕", (b.left() + b.right()) / 2f,
                        b.centreY() + text.getTextSize() / 3f, text);
                text.setTextAlign(Paint.Align.LEFT);
            }
        }

        // The wheel strip's handle: where it sits is the scroll rate.
        final MouseOverlay.Bounds s = overlay.bounds(MouseOverlay.Part.SCROLL);
        if (s != null) {
            box.set(s.left() + cfg.dp(6), overlay.handleTop(),
                    s.right() - cfg.dp(6), overlay.handleBottom());
            panel.setColor(overlay.scrollRate() != 0 ? 0xaa6a7a90 : 0x772a3240);
            c.drawRoundRect(box, cfg.dp(6), cfg.dp(6), panel);
            marker.setColor(0x90ffffff);
            c.drawRoundRect(box, cfg.dp(6), cfg.dp(6), marker);
            for (int i = -1; i <= 1; i++) {
                final float gy = box.centerY() + i * cfg.dp(9);
                c.drawLine(box.left + cfg.dp(8), gy, box.right - cfg.dp(8), gy, marker);
            }
        }
        marker.setColor(0x66ffffff);
        return false;
    }

    /**
     * Round {@link #path} into a rounded rectangle whose corners against the
     * edge of {@code (wl, wt, wr, wb)} (the window, or whatever the thing is
     * flush against) are square.
     *
     * <p>The button row is flush with the bottom of the screen and the wheel
     * strip with the right of it, and a 3 dp arc against a screen edge reads as
     * a slip rather than as a corner, with a sliver of desktop in it. The
     * inner corners keep the radius, so the parts still read as separate
     * targets. The ✕ and the wheel's handle are inset from everything and so
     * come out fully round, which is the same rule and not an exception to it.
     */
    private void edged(RectF r, float radius, float wl, float wt, float wr, float wb) {
        final boolean l = r.left <= wl, t = r.top <= wt;
        final boolean b = r.bottom >= wb;
        final boolean g = r.right >= wr;
        final float tl = (l || t) ? 0 : radius;
        final float tr = (g || t) ? 0 : radius;
        final float br = (g || b) ? 0 : radius;
        final float bl = (l || b) ? 0 : radius;
        corners[0] = corners[1] = tl;
        corners[2] = corners[3] = tr;
        corners[4] = corners[5] = br;
        corners[6] = corners[7] = bl;
        path.rewind();
        path.addRoundRect(r, corners, Path.Direction.CW);
    }


    // ---- the floating mouse ------------------------------------------------

    /**
     * The mouse silhouette into {@link #path}, top view: one continuous egg,
     * narrower and more tapered at the button end, fullest a little below
     * the middle, no straight run anywhere (the flat base and hard shoulders
     * of the first version read as a rounded rectangle, not a mouse). Every
     * segment meets the next with matching tangents, so there is no corner
     * for the eye to catch on.
     */
    /** Draw the two button panels, center wheel and lower drag pad separately. */
    public void drawFloatingMouse(Canvas c, FloatingMouse mouse) {
        if (!mouse.visible() || mouse.windowRight() <= mouse.windowLeft()) {
            return;
        }
        final float w = mouse.windowRight() - mouse.windowLeft();
        final float h = mouse.windowBottom() - mouse.windowTop();
        final int save = c.save();
        c.translate(mouse.windowLeft(), mouse.windowTop());
        c.scale(w / 100f, h / 120f);

        drawMouseButton(c, mouse.pressed(FloatingMouse.Part.LEFT));
        final int flip = c.save();
        c.translate(100, 0);
        c.scale(-1, 1);
        drawMouseButton(c, mouse.pressed(FloatingMouse.Part.RIGHT) || mouse.longPressRightActive());
        c.restoreToCount(flip);

        final FloatingMouse.Bounds wheel = mouse.bounds(FloatingMouse.Part.WHEEL);
        if (wheel != null) {
            final float top = (wheel.top() - mouse.windowTop()) * 120f / h;
            final float bottom = (wheel.bottom() - mouse.windowTop()) * 120f / h;
            final float trackHeight = bottom - top;
            box.set(42, top, 58, bottom);
            panel.setColor(0xbb263443);
            c.drawRoundRect(box, 8, 8, panel);
            marker.setColor(0x99e2ebf3);
            marker.setStrokeWidth(1.4f);
            c.drawRoundRect(box, 8, 8, marker);

            final boolean dragging = mouse.pressed(FloatingMouse.Part.WHEEL);
            final float centre = (top + bottom) / 2f + mouse.wheelThumbOffset() * 120f / h;
            final float halfThumb = trackHeight * 0.19f;
            box.set(44.5f, centre - halfThumb, 55.5f, centre + halfThumb);
            panel.setColor(dragging ? 0xffc4e0ff : 0xff91a5b7);
            c.drawRoundRect(box, 5.5f, 5.5f, panel);
            marker.setColor(0xaa35495e);
            marker.setStrokeWidth(1f);
            c.drawLine(47.5f, centre, 52.5f, centre, marker);
        }

        path.rewind();
        path.moveTo(5, 71);
        path.quadTo(16, 69, 28, 66);
        path.quadTo(33, 65, 39, 69);
        path.quadTo(50, 76, 61, 69);
        path.quadTo(67, 65, 72, 66);
        path.quadTo(84, 69, 95, 71);
        path.quadTo(98, 72, 97, 77);
        path.cubicTo(94, 102, 76, 118, 50, 118);
        path.cubicTo(24, 118, 6, 102, 3, 77);
        path.quadTo(2, 72, 5, 71);
        path.close();
        drawMousePanel(c, mouse.pressed(FloatingMouse.Part.BODY));
        final KeyIcons.Icon move = KeyIcons.of("mouse_move");
        drawIcon(c, move, 40, 83, 20, 0xc7eef5ff);
        c.restoreToCount(save);
        marker.setStrokeWidth(1f);
        marker.setColor(0x66ffffff);
    }

    private void drawMouseButton(Canvas c, boolean pressed) {
        path.rewind();
        path.moveTo(41, 3);
        path.cubicTo(18, 8, 3, 25, 3, 47);
        path.lineTo(3, 60);
        path.quadTo(3, 65, 8, 65);
        path.lineTo(27, 61);
        path.quadTo(33, 60, 33, 54);
        path.lineTo(33, 35);
        path.quadTo(33, 22, 43, 17);
        path.quadTo(46, 15, 46, 12);
        path.lineTo(46, 7);
        path.quadTo(46, 2, 41, 3);
        path.close();
        drawMousePanel(c, pressed);
    }

    private void drawMousePanel(Canvas c, boolean pressed) {
        panel.setColor(pressed ? 0xbb7e91a2 : 0x88404b56);
        c.drawPath(path, panel);
        marker.setStrokeWidth(1.4f);
        marker.setColor(0x99e2ebf3);
        c.drawPath(path, marker);
    }

    // ---- the full keyboard ---------------------------------------------------

    /** A compact shortcut strip above two groups of QWERTY keys. */
    public void drawFullKeyboard(Canvas c, FullKeyboard keyboard) {
        if (!keyboard.visible()) {
            return;
        }
        final var keys = keyboard.keys();
        if (keys.isEmpty()) {
            return;
        }
        final float top = keys.getFirst().top();
        final float stripBottom = keys.getFirst().bottom();
        float right = 0, bottom = 0;
        for (FullKeyboard.Bounds b : keys) {
            right = Math.max(right, b.right());
            bottom = Math.max(bottom, b.bottom());
        }

        panel.setColor(0xff17191e);
        c.drawRect(0, top, right, bottom, panel);
        panel.setColor(0xff20242c);
        c.drawRect(0, top, right, stripBottom, panel);

        text.setTextAlign(Paint.Align.CENTER);
        final float keypadScale = keyboard.keypadScale();
        for (FullKeyboard.Bounds b : keys) {
            final boolean shortcut = b.top() == top;
            final float scale = shortcut ? FullKeyboard.SHORTCUT_SCALE : keypadScale;
            final float paddingX = Math.min(cfg.dp(3) * scale, b.width() * 0.10f);
            final float paddingY = Math.min(cfg.dp(3) * scale, b.height() * 0.12f);
            final float leftPadding = !shortcut && b.left() < 0.01f ? 0f : paddingX;
            final float rightPadding = !shortcut && right - b.right() < 0.01f ? 0f : paddingX;
            box.set(b.left() + leftPadding, b.top() + paddingY,
                    b.right() - rightPadding, b.bottom() - paddingY);
            final float radius = cfg.dp(shortcut ? 5 : 8) * scale;
            final ExtensionKeyboard.Sticky sticky = keyboard.sticky(b.key());
            final boolean swiped = keyboard.swiped(b.key());
            final boolean down = keyboard.pressed(b.key());
            panel.setColor(down ? 0xff52657c : sticky != ExtensionKeyboard.Sticky.OFF
                    ? 0xff38546d : shortcut ? 0xff272c35 : 0xff2d3138);
            c.drawRoundRect(box, radius, radius, panel);

            final float cx = b.centreX();
            final float mainY = b.centreY() + (b.swipeLabel() == null ? 0 : b.height() * 0.10f);
            if (b.swipeLabel() != null) {
                text.setTextSize(Math.min(cfg.dp(9) * scale, b.height() * 0.20f));
                text.setColor(swiped ? 0xffd7edff : 0xffaab5c3);
                c.drawText(b.swipeLabel(), cx, b.top() + b.height() * 0.28f, text);
            }

            final String icon = b.key().icon() != null ? b.key().icon() : switch (b.key().label()) {
                case "⌫" -> "backspace";
                case "↑" -> "arrow_up";
                case "↓" -> "arrow_down";
                case "←" -> "arrow_left";
                case "→" -> "arrow_right";
                default -> null;
            };
            if (icon != null) {
                final float size = Math.min(cfg.dp(20) * scale, Math.min(box.width(), box.height()) * 0.60f);
                drawToolbarIcon(c, icon, cx - size / 2, mainY - size / 2, size, 0xffeef1f6);
            } else {
                final String display = keyboard.displayLabel(b.key());
                text.setColor(0xffeef1f6);
                text.setTextSize(Math.min(cfg.dp(shortcut ? 13 : 20) * scale, box.height() * 0.56f));
                final float measured = text.measureText(display);
                if (measured > box.width() * 0.88f && box.width() > 0) {
                    text.setTextSize(text.getTextSize() * box.width() * 0.88f / measured);
                }
                c.drawText(display, cx, mainY - (text.ascent() + text.descent()) / 2, text);
            }
            if (sticky == ExtensionKeyboard.Sticky.LOCKED) {
                panel.setColor(0xffc0dcf8);
                c.drawRoundRect(cx - cfg.dp(5), box.bottom - cfg.dp(3),
                        cx + cfg.dp(5), box.bottom - cfg.dp(1.5f), cfg.dp(1), cfg.dp(1), panel);
            }
        }
        text.setTextAlign(Paint.Align.LEFT);
    }

    // ---- the extension keyboard --------------------------------------------

    /**
     * The key row and its info bar.
     *
     * @param cursorY where the cursor is on screen; the info bar gets out of
     *                its way (see {@link #barFade})
     * @return whether another frame is wanted (a ripple is mid-flight)
     */
    public boolean drawKeyboard(Canvas c, ExtensionKeyboard keyboard, int viewWidth,
                                float cursorY) {
        final float barTop = keyboard.infoBarTop();
        final float rowTop = keyboard.keyRowTop();
        final float rowBottom = keyboard.keyRowBottom();
        final float barMid = (barTop + rowTop) / 2;
        // Solid means the desktop is inset by the bar, so there is no cursor
        // under it to get out of the way of and nothing to see through it.
        final float fade = cfg.keyboardInfoSolid ? 1f
                : barFade(0, barTop, viewWidth, rowTop, 0, cursorY);

        // ---- the info bar --------------------------------------------------
        // A step lighter than the key row below it, which is black: the two are
        // one widget and the readout is the part that is not a key.
        box.set(0, barTop, viewWidth, rowTop);
        panel.setColor(cfg.keyboardInfoSolid ? 0xff101418 : alpha(0xe6101418, fade));
        c.drawRect(box, panel);

        // Status lights, one per modifier: dim is off, bright is armed, an
        // underline means locked.
        final float cell = keyboard.lightCell();
        final float ink = cfg.dp(13);
        barPaint.setTextSize(cfg.dp(14));
        float x = keyboard.lightsLeft();
        for (ExtensionKeyboard.Key m : keyboard.modifiers()) {
            final ExtensionKeyboard.Sticky s = keyboard.sticky(m);
            final int colour = alpha(s == ExtensionKeyboard.Sticky.OFF ? 0x4dffffff : 0xffe8f0ff,
                    fade);
            barPaint.setColor(colour);
            final KeyIcons.Icon icon = KeyIcons.of(m.icon());
            if (icon != null) {
                drawIcon(c, icon, x + (cell - ink) / 2, barMid - ink / 2, ink, colour);
            } else {
                // The original's info bar draws Ctrl and Alt as a bare C and A:
                // the initial is all the room there is, and all that is needed.
                final String initial = m.label().substring(0, 1);
                barPaint.getTextBounds(initial, 0, initial.length(), bounds);
                c.drawText(initial, x + cell / 2, barMid - bounds.exactCenterY(), barPaint);
            }
            if (s == ExtensionKeyboard.Sticky.LOCKED) {
                final float uy = barMid + ink / 2 + cfg.dp(2.5f);
                panel.setColor(colour);
                c.drawRect(x + (cell - ink) / 2, uy,
                        x + (cell + ink) / 2, uy + cfg.dp(1.2f), panel);
            }
            x += cell;
        }

        // The line being typed, ellipsized from the start: the tail is the part
        // still being typed.
        barPaint.setTextAlign(Paint.Align.LEFT);
        barPaint.setTextSize(keyboard.masked() ? cfg.dp(10) : cfg.dp(11));
        barPaint.setColor(alpha(0x99ffffff, fade));
        final String info = keyboard.infoText();
        final float avail = keyboard.textRight() - keyboard.textLeft();
        int from = 0;
        while (from < info.length() && barPaint.measureText(info, from, info.length()) > avail) {
            from++;
        }
        c.drawText(info.substring(from), keyboard.textLeft(), barMid + cfg.dp(4), barPaint);
        barPaint.setTextAlign(Paint.Align.CENTER);

        barPaint.setTextSize(cfg.dp(12));
        barPaint.setColor(alpha(0x99ffffff, fade));
        for (ExtensionKeyboard.Part p : ExtensionKeyboard.Part.values()) {
            final ExtensionKeyboard.Bounds b = keyboard.part(p);
            c.drawText(p == ExtensionKeyboard.Part.DISMISS
                            ? "✕" : (keyboard.masked() ? "•••" : "abc"),
                    b.centreX(), b.centreY() + cfg.dp(4), barPaint);
        }

        // ---- the key row ---------------------------------------------------
        // Solid, unlike the info bar above it. The eye reads a key's face against
        // its background, and desktop content showing through turns forty faint
        // glyphs into forty ambiguities, worst over a light window, where the
        // labels vanish altogether. The bar above is a readout with nothing to
        // aim at, so letting the desktop through there costs nothing.
        box.set(0, rowTop, viewWidth, rowBottom);
        panel.setColor(0xff000000);
        c.drawRect(box, panel);

        boolean animating = false;
        for (ExtensionKeyboard.Bounds b : keyboard.keys()) {
            if (b.right() < 0 || b.left() > viewWidth) {
                continue;
            }
            final boolean down = keyboard.pressedKey() == b.key();
            final ExtensionKeyboard.Sticky s = keyboard.sticky(b.key());
            // The key's own bounds, not the row's: a list of more than one line
            // puts them on different lines, and the two are the same rectangle
            // only while there is one.
            box.set(b.left(), b.top(), b.right(), b.bottom());

            // Flush rectangles with no chrome of their own, as the original draws
            // them: borders and margins turn forty keys into forty slabs, and
            // the group gaps are the only division the row needs.
            if (s != ExtensionKeyboard.Sticky.OFF) {
                panel.setColor(s == ExtensionKeyboard.Sticky.LOCKED ? 0x38ffffff : 0x20ffffff);
                c.drawRect(box, panel);
            }
            if (down) {
                panel.setColor(0x1affffff);
                c.drawRect(box, panel);
            }

            animating |= drawRipple(c, b.key(), b.left(), b.top(), b.right(), b.bottom());

            final int colour = s == ExtensionKeyboard.Sticky.OFF ? 0xa3ffffff : 0xf2ffffff;
            final KeyIcons.Icon icon = KeyIcons.of(b.key().icon());
            final float underlineHalf;
            if (icon != null) {
                final float size = cfg.keyboardIconWidthPx;
                drawIcon(c, icon, b.centreX() - size / 2, b.centreY() - size / 2, size, colour);
                underlineHalf = size / 2;
            } else {
                keyPaint.setColor(colour);
                c.drawText(b.key().label(), b.centreX(), b.centreY() + cfg.dp(4.5f), keyPaint);
                underlineHalf = keyPaint.measureText(b.key().label()) / 2;
            }
            if (s == ExtensionKeyboard.Sticky.LOCKED) {
                panel.setColor(colour);
                c.drawRect(b.centreX() - underlineHalf, b.centreY() + cfg.dp(8),
                        b.centreX() + underlineHalf, b.centreY() + cfg.dp(9.2f), panel);
            }
        }
        return animating;
    }

    /**
     * How opaque a thing floating over the desktop should be, given how far the
     * cursor is from it.
     *
     * <p>Unless {@link Config#keyboardInfoSolid} is set, the desktop insets only
     * above the key row, and the info bar floats over the bottom of the desktop
     * and so over the <em>cursor</em> once it is pushed to the bottom edge. The
     * chrome is drawn after the cursor, so the bar would swallow it exactly
     * while the pointer was being pushed downwards. Fading rather than
     * reordering, because only one of them can be on top; ramped rather than
     * switched, so it does not blink as the cursor grazes the boundary.
     *
     * <p>The toolbar wants the same thing for the same reason, so the ramp is
     * one piece of code and the distance is to a rectangle. The info bar is the
     * degenerate case of a rect that spans the window, where the horizontal
     * distance is never positive and this is {@code barTop - cursorY} exactly.
     */
    private float barFade(float l, float t, float r, float b, float cursorX, float cursorY) {
        final float d = Math.max(Math.max(l - cursorX, cursorX - r),
                Math.max(t - cursorY, cursorY - b));
        if (d <= 0) {
            return BAR_FADE_MIN;
        }
        final float ramp = cfg.dp(BAR_FADE_DP);
        if (d >= ramp) {
            return 1f;
        }
        return BAR_FADE_MIN + (1f - BAR_FADE_MIN) * (d / ramp);
    }

    // ---- the toolbar --------------------------------------------------------

    /**
     * The column of buttons on the left edge, and the grip under it; collapsed,
     * only its handle.
     *
     * <p>Two rules the info bar does not have. <b>The hit test does not fade</b>:
     * a toolbar at a tenth is still a target at full size, which is the answer
     * to "can I press what I can barely see". And <b>a finger on it cancels the
     * fade</b>, since the widget under the finger must not be the faintest thing
     * on the screen. The handle does not fade at all: it is a sliver whose whole
     * job is to be found, and the cursor passing it costs nothing like what a
     * column over the picture costs.
     *
     * @return whether another frame is wanted (a ripple is mid-flight)
     */
    public boolean drawToolbar(Canvas c, Toolbar toolbar, int viewWidth, int viewHeight,
                               float cursorX, float cursorY) {
        if (!toolbar.visible() || toolbar.items().isEmpty()) {
            return false;
        }
        if (!toolbar.floating() && !toolbar.expanded()) {
            drawToolbarHandle(c, toolbar, viewWidth, viewHeight);
            return false;
        }
        if (toolbar.floating()) {
            return drawFloatingShortcuts(c, toolbar);
        }
        final float fade = toolbar.touched() ? 1f
                : barFade(toolbar.left(), toolbar.top(), toolbar.right(), toolbar.bottom(),
                        cursorX, cursorY);
        drawEdgeToolbarBackground(c, toolbar, viewWidth, viewHeight, fade);

        boolean animating = false;
        final float icon = cfg.dp(22);
        for (Toolbar.Bounds b : toolbar.items()) {
            if (toolbar.pressedItem() == b.item()) {
                panel.setColor(alpha(0x1affffff, fade));
                c.drawRect(b.left(), b.top(), b.right(), b.bottom(), panel);
            }
            animating |= drawRipple(c, b.item(), b.left(), b.top(), b.right(), b.bottom());
            final KeyIcons.Icon glyph = KeyIcons.of(b.item().icon());
            if (glyph != null) {
                // A button whose thing is on reads like an armed modifier in the
                // info bar, and for the same reason: it is the one piece of
                // state this widget has to show.
                drawIcon(c, glyph, b.centreX() - icon / 2, b.centreY() - icon / 2, icon,
                        alpha(toolbar.active(b.item()) ? 0xffe8f0ff : 0x66ffffff, fade));
            }
        }

        final Toolbar.Bounds g = toolbar.grip();
        if (g != null) {
            final KeyIcons.Icon glyph = KeyIcons.of(KeyIcons.GRIP);
            if (glyph != null) {
                drawIcon(c, glyph, g.centreX() - icon / 2, g.centreY() - icon / 2, icon,
                        // Dimmer than the buttons: it is a handle rather than
                        // one of the four things this widget is for.
                        alpha(toolbar.dragging() ? 0xb3ffffff : 0x40ffffff, fade));
            }
        }
        return animating;
    }

    private boolean drawFloatingShortcuts(Canvas c, Toolbar toolbar) {
        box.set(toolbar.left(), toolbar.top(), toolbar.right(), toolbar.bottom());
        panel.setColor(0x990d1522);
        c.drawRoundRect(box, cfg.dp(15), cfg.dp(15), panel);
        boolean animating = false;
        for (Toolbar.Bounds item : toolbar.items()) {
            final float radius = Math.min(cfg.dp(15), Math.min(item.width(), item.height()) * 0.43f);
            final boolean active = toolbar.active(item.item());
            final boolean pressed = toolbar.pressedItem() == item.item();
            panel.setColor(pressed ? 0xff49627e : active ? 0xe636506e : 0xd22b3443);
            c.drawCircle(item.centreX(), item.centreY(), radius, panel);
            final float icon = radius * 1.18f;
            final int save = c.save();
            path.rewind();
            path.addCircle(item.centreX(), item.centreY(), radius, Path.Direction.CW);
            c.clipPath(path);
            animating |= drawRipple(c, item.item(), item.left(), item.top(), item.right(), item.bottom());
            drawToolbarIcon(c, item.item().icon(), item.centreX() - icon / 2,
                    item.centreY() - icon / 2, icon, 0xfff4f7fc);
            c.restoreToCount(save);
        }
        return animating;
    }

    public void drawToolbarIcon(Canvas canvas, String id, float left, float top, float size, int color) {
        final KeyIcons.Icon icon = KeyIcons.of(id);
        if (icon != null) {
            drawIcon(canvas, icon, left, top, size, color);
        }
    }

    private void drawEdgeToolbarBackground(Canvas c, Toolbar toolbar, int viewWidth,
                                           int viewHeight, float fade) {
        // Fainter than the info bar, which is a readout with nothing behind it:
        // this covers 200 dp of the picture, and what it has to do is be
        // findable rather than be looked at.
        final float l = toolbar.left(), top = toolbar.top();
        final float r = toolbar.right(), bottom = toolbar.bottom();
        final float radius = cfg.dp(8);
        box.set(l, top, r, bottom);
        panel.setColor(alpha(0x8c0b0f14, fade));
        edged(box, radius, l, 0, viewWidth, viewHeight);
        c.drawPath(path, panel);

        // An outline on three sides: at this opacity the panel's own edge is
        // lost against a dark picture, and the left one is against the side of
        // the screen, where a line reads as a sliver of something rather than as
        // the edge of this.
        path.rewind();
        path.moveTo(l, top);
        path.lineTo(r - radius, top);
        box.set(r - 2 * radius, top, r, top + 2 * radius);
        path.arcTo(box, 270, 90);
        path.lineTo(r, bottom - radius);
        box.set(r - 2 * radius, bottom - 2 * radius, r, bottom);
        path.arcTo(box, 0, 90);
        path.lineTo(l, bottom);
        marker.setColor(alpha(0x33ffffff, fade));
        c.drawPath(path, marker);
        marker.setColor(0x66ffffff);
    }

    /**
     * The collapsed toolbar: a translucent rounded sliver flush with the left
     * edge, with a chevron pointing the way the column comes out. Square
     * corners against the edge, as the column's are ({@link #edged}).
     */
    private void drawToolbarHandle(Canvas c, Toolbar toolbar,
                                   int viewWidth, int viewHeight) {
        final Toolbar.Bounds h = toolbar.handle();
        if (h == null) {
            return;
        }
        box.set(h.left(), h.top(), h.right(), h.bottom());
        panel.setColor(toolbar.handlePressed() ? 0x990b0f14 : 0x730b0f14);
        edged(box, cfg.dp(6), h.left(), 0, viewWidth, viewHeight);
        c.drawPath(path, panel);
        marker.setColor(toolbar.handlePressed() ? 0x66ffffff : 0x40ffffff);
        c.drawPath(path, marker);

        final float cx = h.centreX(), cy = h.centreY();
        marker.setStrokeWidth(cfg.dp(1.8f));
        marker.setStrokeCap(Paint.Cap.ROUND);
        marker.setStrokeJoin(Paint.Join.ROUND);
        marker.setColor(toolbar.handlePressed() ? 0xe6ffffff : 0xb3ffffff);
        path.rewind();
        path.moveTo(cx - cfg.dp(2), cy - cfg.dp(5));
        path.lineTo(cx + cfg.dp(2.5f), cy);
        path.lineTo(cx - cfg.dp(2), cy + cfg.dp(5));
        c.drawPath(path, marker);
        marker.setStrokeWidth(1f);
        marker.setColor(0x66ffffff);
    }

    /** {@code argb} with its alpha scaled by {@code f}. */
    private static int alpha(int argb, float f) {
        final int a = Math.round(((argb >>> 24) & 0xff) * f);
        return (a << 24) | (argb & 0xffffff);
    }

    /**
     * A material-style ripple from where the finger landed, on the one thing it
     * belongs to. Hand-drawn because neither widget is a view per target (which
     * is the whole point of the claim-based routing), so there is no
     * {@code Drawable} to hang a {@code RippleDrawable} on.
     *
     * <p>Keyed on the object rather than on a key, so a toolbar button and an
     * extension key are the same case: whichever was last reported pressed owns
     * it.
     */
    private boolean drawRipple(Canvas c, Object owner,
                               float left, float top, float right, float bottom) {
        if (rippleStartNanos == 0 || rippleOwner == null || rippleOwner != owner) {
            return false;
        }
        final float t = (System.nanoTime() - rippleStartNanos) / RIPPLE_NANOS;
        if (t >= 1f) {
            rippleStartNanos = 0;
            return false;
        }
        // Fast out, slow in on the radius; linear fade, so a quick tap still
        // leaves a visible mark and a long hold does not glow for ever.
        final float grow = 1f - (1f - t) * (1f - t);
        final float max = Math.max(right - left, bottom - top);
        final int save = c.save();
        box.set(left, top, right, bottom);
        c.clipRect(box);
        panel.setColor((int) (0x2e * (1f - t)) << 24 | 0xffffff);
        c.drawCircle(rippleX, rippleY, max * (0.35f + 0.65f * grow), panel);
        c.restoreToCount(save);
        return true;
    }

    /**
     * A {@link KeyIcons} glyph, scaled from its unit box into a {@code size}
     * square at {@code (left, top)}. Stroked icons keep their weight relative to
     * the box, so ⇧ at 13 px and ⇧ at 18 px look like the same glyph.
     */
    private void drawIcon(Canvas c, KeyIcons.Icon icon, float left, float top,
                          float size, int colour) {
        final int save = c.save();
        c.translate(left, top);
        c.scale(size, size);
        if (icon.stroke() > 0) {
            iconPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStrokeWidth(icon.stroke());
            // Round ends and corners: these are line drawings at 13–18 dp, where
            // a mitred corner on a 2 px stroke is a spike.
            iconPaint.setStrokeCap(Paint.Cap.ROUND);
            iconPaint.setStrokeJoin(Paint.Join.ROUND);
        } else {
            iconPaint.setStyle(Paint.Style.FILL);
        }
        iconPaint.setColor(colour);
        c.drawPath(icon.path(), iconPaint);
        c.restoreToCount(save);
    }

    // ---- the tap regions ---------------------------------------------------

    /**
     * The tap regions, which are otherwise invisible, drawn only so that "did
     * my finger land in the band?" is answerable while testing. Screen
     * coordinates, so this goes outside the viewport transform.
     */
    public void drawRegions(Canvas c, TapRegions regions, int viewWidth, int viewHeight) {
        text.setTextSize(cfg.dp(10));
        text.setColor(0xffe8f0ff);
        for (TapRegions.Region r : regions.regions()) {
            box.set(r.left() * viewWidth, r.top() * viewHeight,
                    r.right() * viewWidth, r.bottom() * viewHeight);
            c.drawRect(box, marker);
            // Labelled at the top of the band, not the middle: the bottom band
            // is where a HUD tends to live.
            c.drawText(r.name(), box.left + cfg.dp(6),
                    box.top + text.getTextSize() + cfg.dp(4), text);
        }
    }

    /**
     * The tap regions shown as a hint to a user who does not know they are
     * there.
     *
     * <p>The bands are the whole affordance this surface has: there is no
     * toolbar to notice and no button to find, which is the point of them and
     * also the one thing wrong with them. So they are drawn once, over a
     * desktop that is already up, with each band saying what it does.
     *
     * <p>Names are the region's, which are the caller's; {@code label} turns one
     * into the words a person reads, and a region it has nothing to say about is
     * outlined without one.
     *
     * @param alpha 0 to 1, so the caller owns the fade
     */
    public void drawRegionHints(Canvas c, TapRegions regions, int viewWidth, int viewHeight,
                                float alpha, Function<String, String> label) {
        final int a = Math.round(Math.max(0f, Math.min(1f, alpha)) * 255f);
        if (a == 0) {
            return;
        }
        final float inset = cfg.dp(3);
        final float radius = cfg.dp(8);
        text.setTextSize(cfg.dp(15));
        text.setTextAlign(Paint.Align.CENTER);
        for (TapRegions.Region r : regions.regions()) {
            box.set(r.left() * viewWidth + inset, r.top() * viewHeight + inset,
                    r.right() * viewWidth - inset, r.bottom() * viewHeight - inset);
            panel.setColor(0x151a20 | (a * 0xaa / 255) << 24);
            c.drawRoundRect(box, radius, radius, panel);
            marker.setColor(0xffffff | (a * 0x80 / 255) << 24);
            c.drawRoundRect(box, radius, radius, marker);

            final String words = label == null ? null : label.apply(r.name());
            if (words != null && !words.isEmpty()) {
                text.setColor(0xe8f0ff | a << 24);
                c.drawText(words, box.centerX(), box.centerY() + text.getTextSize() / 3f, text);
            }
        }
        marker.setColor(0x66ffffff);
        text.setTextAlign(Paint.Align.LEFT);
    }

    // ---- the cursor --------------------------------------------------------

    /**
     * {@code CursorView.b}: cap the bitmap at 32 logical px and apply the
     * hotspot, which arrives here as a positive offset into the bitmap. The
     * original translates by {@code pos + hot*scale} with a <em>negated</em>
     * hotspot, because its native parser rewrites the cursor's rect to
     * {@code Rect(-hot, size - hot)}; subtracting the positive one gives the
     * same result.
     */
    public void drawCursor(Canvas c, android.graphics.Bitmap shape, float hotX, float hotY,
                           float screenX, float screenY, Paint bitmapPaint) {
        drawCursor(c, shape, hotX, hotY, screenX, screenY, bitmapPaint, cfg.density);
    }

    public void drawPointerArrow(Canvas c, float x, float y) {
        drawPointerArrow(c, x, y, cfg.dp(10));
    }

    public void drawPointerArrow(Canvas c, float x, float y, float size) {
        path.rewind();
        path.moveTo(x, y);
        path.lineTo(x + size * 0.7f, y + size * 0.63f);
        path.lineTo(x + size * 0.38f, y + size * 0.62f);
        path.lineTo(x + size * 0.51f, y + size * 0.93f);
        path.lineTo(x + size * 0.34f, y + size);
        path.lineTo(x + size * 0.21f, y + size * 0.68f);
        path.lineTo(x, y + size * 0.9f);
        path.close();
        panel.setColor(0xfff4f8ff);
        c.drawPath(path, panel);
        marker.setColor(0xff263140);
        c.drawPath(path, marker);
        marker.setColor(0x66ffffff);
    }

    /**
     * As above, with the density of the display the cursor is actually drawn
     * on. It differs from {@link Config#density} when the desktop is hosted
     * on an external display (Presentation) while the config was built from
     * the phone's metrics: scaling a 32 px server cursor by a phone density
     * of ~3 makes it ~96 px on a monitor. An external monitor is density 1,
     * so the server shape renders at its native Windows size.
     */
    public void drawCursor(Canvas c, android.graphics.Bitmap shape, float hotX, float hotY,
                           float screenX, float screenY, Paint bitmapPaint,
                           float displayDensity) {
        if (shape == null || shape.isRecycled()) {
            return;
        }
        float k = Math.max(displayDensity, 0.25f)
                * Math.max(0.25f, Math.min(cfg.cursorScale, 3.0f));
        final int longest = Math.max(shape.getWidth(), shape.getHeight());
        if (longest > 32) {
            k *= 32.0f / longest;
        }
        matrix.reset();
        matrix.preScale(k, k);
        matrix.postTranslate(screenX - hotX * k, screenY - hotY * k);
        c.drawBitmap(shape, matrix, bitmapPaint);
    }
}
