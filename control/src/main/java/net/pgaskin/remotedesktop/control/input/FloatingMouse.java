// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

/**
 * A floating virtual mouse: a translucent, mouse-shaped body whose top-left
 * corner is the remote cursor point. Dragging the body (or holding a button
 * and dragging) moves body and cursor together by the same travel, so the
 * arrow stays at the body's top-left; the body may be dragged off the right
 * and bottom edges so the arrow can reach them. The top is split into
 * left/right buttons with a wheel capsule between them (slide to scroll,
 * tap for middle click); the rest of the body is the drag surface (tap for
 * left click, still long press for right click). It is a
 * {@link TouchRouter.Claim} like {@link MouseOverlay}, which is the whole
 * point: a pointer landing in the window is claimed for its whole life, and
 * every pointer outside it keeps driving the desktop through the gesture
 * layer at the same time. The two are not modes.
 *
 * <p>Geometry is in <em>surface</em> pixels: the screen the window is drawn
 * on. In a secondary-display session that is the phone, while touches arrive
 * scaled into the monitor-sized desktop view, so claim coordinates are
 * divided by the touch scale the host sets ({@link #setSurfaceSize}) before
 * hit-testing. Motion deltas go back out multiplied by it, in the desktop
 * view's screen pixels, which is what {@link MouseSink} speaks.
 *
 * <p>Position is the top-left corner as fractions of the surface and is
 * deliberately not clamped to [0, 1]: fractions above 1 or below 0 put the
 * body partly or wholly off screen, which is how the arrow reaches the
 * far edges. The host persists them as-is.
 *
 * <p>This class is the <em>model</em> and draws nothing: the view asks it for
 * {@link #parts()} and paints them.
 */
public final class FloatingMouse implements TouchRouter.Claim {

    public interface Listener {
        void floatingMouseChanged();

        /** The window was dragged and let go; fractions of the surface. */
        default void floatingMouseMoved(float fractionX, float fractionY) {
        }
    }

    public enum Part {
        BODY(null),     // the drag surface below the buttons
        WHEEL(null),    // the wheel capsule between the buttons
        LEFT(Button.LEFT),
        RIGHT(Button.RIGHT),
        DISMISS(null);

        private final Button button;

        Part(Button button) {
            this.button = button;
        }

        public Button button() {
            return button;
        }
    }

    public record Bounds(Part part, float left, float top, float right, float bottom) {
        public boolean contains(float x, float y) {
            return x >= left && x < right && y >= top && y < bottom;
        }

        public float width() {
            return right - left;
        }

        public float height() {
            return bottom - top;
        }

        public float centreX() {
            return (left + right) / 2.0f;
        }

        public float centreY() {
            return (top + bottom) / 2.0f;
        }
    }

    private final Config cfg;
    private final MouseSink sink;
    private final Scheduler scheduler;
    private Listener listener;

    private int surfaceW, surfaceH;
    private float touchScaleX = 1f, touchScaleY = 1f;
    private boolean visible;

    // Window position as fractions of the surface, so it survives rotation
    // and a fold/unfold; the host persists them.
    private float fractionX = 0.62f, fractionY = 0.55f;
    private float winLeft, winTop, winW, winH;

    private final int[] ptrId = new int[TouchFrame.MAX_POINTERS];
    private final Part[] ptrPart = new Part[TouchFrame.MAX_POINTERS];
    private final float[] ptrLastX = new float[TouchFrame.MAX_POINTERS];
    private final float[] ptrLastY = new float[TouchFrame.MAX_POINTERS];
    private final float[] ptrDownX = new float[TouchFrame.MAX_POINTERS];
    private final float[] ptrDownY = new float[TouchFrame.MAX_POINTERS];
    private final long[] ptrDownT = new long[TouchFrame.MAX_POINTERS];
    private int ptrCount;
    private int heldMask;

    // The primary body/button finger: the one that may drag the body.
    // Further body fingers are claimed but inert, so they cannot double-move.
    private int dragPtrId = -1;
    private boolean dragMoved;
    private boolean bodyDragging;

    // A still body finger held for cfg.keyLongPressMs is a right
    // click. Movement past the drag threshold before then cancels it and
    // the accumulated travel is emitted, so starting a drag loses nothing.
    private boolean longPressPending;
    private boolean longPressFired;
    private boolean bodyLongPressFired;
    private int longPressPtrId;
    private float longPressX, longPressY;
    private final Runnable longPressTask = () -> {
        if (!longPressPending || !visible || dragMoved) {
            return;
        }
        final int i = indexOf(longPressPtrId);
        if (i < 0 || ptrPart[i] != Part.BODY) {
            return;
        }
        longPressPending = false;
        longPressFired = true;
        bodyLongPressFired = true;
        longPressX = ptrLastX[i];
        longPressY = ptrLastY[i];
        click(Button.RIGHT);
        changed();
    };

    // Wheel: accumulated travel, one click per wheelStepPx.
    private float wheelAccum;
    private final boolean[] ptrWheelScrolled = new boolean[TouchFrame.MAX_POINTERS];

    public FloatingMouse(Config cfg, MouseSink sink, Scheduler scheduler) {
        this.cfg = cfg;
        this.sink = sink;
        this.scheduler = scheduler;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    /**
     * The surface the window is drawn on, and how claim coordinates map to
     * it: {@code surface = claim / touchScale}. Both 1 in the phone window.
     */
    public void setSurfaceSize(int w, int h, float touchScaleX, float touchScaleY) {
        if (w == surfaceW && h == surfaceH
                && touchScaleX == this.touchScaleX && touchScaleY == this.touchScaleY) {
            return;
        }
        surfaceW = w;
        surfaceH = h;
        this.touchScaleX = touchScaleX <= 0 ? 1f : touchScaleX;
        this.touchScaleY = touchScaleY <= 0 ? 1f : touchScaleY;
        layout();
        changed();
    }

    public void setPosition(float fractionX, float fractionY) {
        // Not clamped: off-screen fractions are the point (see class doc).
        if (Float.isFinite(fractionX) && Float.isFinite(fractionY)) {
            this.fractionX = fractionX;
            this.fractionY = fractionY;
        }
        layout();
        changed();
    }

    /**
     * Put the top-left corner on a surface point: the host syncing the body
     * to the remote cursor after something else moved it. Ignored while the
     * body itself is being dragged (it is driving the cursor then).
     *
     * @return whether the body moved
     */
    public boolean syncTopLeftTo(float x, float y) {
        if (surfaceW <= 0 || surfaceH <= 0 || bodyDragging
                || !Float.isFinite(x) || !Float.isFinite(y)) {
            return false;
        }
        final float fx = x / surfaceW, fy = y / surfaceH;
        if (fx == fractionX && fy == fractionY) {
            return false;
        }
        fractionX = fx;
        fractionY = fy;
        layout();
        return true;
    }

    /** Whether a finger is currently dragging the body (and the cursor). */
    public boolean bodyDragging() {
        return bodyDragging;
    }

    public float fractionX() {
        return fractionX;
    }

    public float fractionY() {
        return fractionY;
    }

    public boolean visible() {
        return visible;
    }

    public void toggle() {
        setVisible(!visible);
    }

    public void setVisible(boolean v) {
        if (visible == v) {
            return;
        }
        visible = v;
        if (!visible) {
            releaseAll();
        }
        changed();
    }

    public int heldMask() {
        return heldMask;
    }

    /** A body long press has fired and the finger is still down. */
    public boolean longPressRightActive() {
        return longPressFired;
    }

    /** Where that long press fired, in surface pixels. */
    public float longPressX() {
        return longPressX;
    }

    public float longPressY() {
        return longPressY;
    }

    public float windowLeft() {
        return winLeft;
    }

    public float windowTop() {
        return winTop;
    }

    public float windowRight() {
        return winLeft + winW;
    }

    public float windowBottom() {
        return winTop + winH;
    }

    private void layout() {
        if (surfaceW <= 0 || surfaceH <= 0) {
            winW = winH = 0;
            return;
        }
        // Mouse proportions: taller than wide, like the real thing. Half the
        // size it first shipped at (190x300 dp covered too much desktop);
        // the parts below scale with it.
        winW = Math.min(cfg.dp(95), surfaceW * 0.36f);
        winH = Math.min(cfg.dp(150), surfaceH * 0.34f);
        // No clamping to the surface: the body may sit off screen.
        winLeft = fractionX * surfaceW;
        winTop = fractionY * surfaceH;
    }

    /** The parts, in draw order (later parts win hit-tests). */
    public java.util.List<Bounds> parts() {
        final java.util.List<Bounds> out = new java.util.ArrayList<>(5);
        if (winW <= 0) {
            return out;
        }
        final float cx = winLeft + winW / 2f;
        final float buttonBottom = winTop + winH * 0.40f;
        final float wheelHalf = cfg.dp(8.5f);
        out.add(new Bounds(Part.BODY, winLeft, buttonBottom,
                winLeft + winW, winTop + winH));
        out.add(new Bounds(Part.LEFT, winLeft, winTop, cx, buttonBottom));
        out.add(new Bounds(Part.RIGHT, cx, winTop, winLeft + winW, buttonBottom));
        // The wheel capsule straddles the button/body boundary, as on a mouse.
        out.add(new Bounds(Part.WHEEL, cx - wheelHalf, winTop + cfg.dp(15),
                cx + wheelHalf, winTop + winH * 0.52f));
        // Not quite halved: a 15 dp dismiss is not a finger target, and the
        // toolbar toggle is the other way out, not the only one.
        final float d = cfg.dp(20);
        out.add(new Bounds(Part.DISMISS, winLeft + winW - d, winTop,
                winLeft + winW, winTop + d));
        return out;
    }

    /**
     * Inside the mouse outline: narrower at the top, bulging at the base,
     * corners rounded (a superellipse whose width profile grows downward).
     * The rectangular part bounds alone would claim the corners outside the
     * silhouette, stealing touches meant for the desktop.
     */
    public boolean insideShape(float x, float y) {
        if (winW <= 0 || winH <= 0) {
            return false;
        }
        final float nx = (x - (winLeft + winW / 2f)) / (winW / 2f);
        final float ny = (y - (winTop + winH / 2f)) / (winH / 2f);
        final float profile = 0.82f + 0.18f * (ny + 1f) / 2f;
        final float px = Math.abs(nx) / profile;
        // Exponent 3, not 4: the squarer superellipse read as a rounded
        // rectangle with corners, not as a mouse. This is the same egg the
        // chrome draws, close enough that ink and hit-test agree.
        return Math.pow(px, 3) + Math.pow(Math.abs(ny), 3) <= 1.18f;
    }

    public Bounds bounds(Part p) {
        for (Bounds b : parts()) {
            if (b.part() == p) {
                return b;
            }
        }
        return null;
    }

    public boolean pressed(Part p) {
        for (int i = 0; i < ptrCount; i++) {
            if (ptrPart[i] == p) {
                return true;
            }
        }
        return false;
    }

    // ---- TouchRouter.Claim ------------------------------------------------

    @Override
    public boolean claimTouch(int id, float x, float y, long t) {
        if (!visible || ptrCount == ptrId.length || winW <= 0) {
            return false;
        }
        final float sx = x / touchScaleX, sy = y / touchScaleY;
        Part hit = null;
        for (Bounds b : parts()) {
            if (!b.contains(sx, sy)) {
                continue;
            }
            // Body parts follow the silhouette; wheel/dismiss are
            // small targets of their own and keep their rectangles.
            if ((b.part() == Part.BODY || b.part() == Part.LEFT
                    || b.part() == Part.RIGHT) && !insideShape(sx, sy)) {
                continue;
            }
            hit = b.part(); // later parts (dismiss) win over earlier
        }
        if (hit == null) {
            return false;
        }
        ptrId[ptrCount] = id;
        ptrPart[ptrCount] = hit;
        ptrLastX[ptrCount] = ptrDownX[ptrCount] = sx;
        ptrLastY[ptrCount] = ptrDownY[ptrCount] = sy;
        ptrDownT[ptrCount] = t;
        ptrWheelScrolled[ptrCount] = false;
        ptrCount++;
        if (hit.button() != null) {
            press(hit.button());
        }
        if (hit == Part.BODY || hit.button() != null) {
            if (dragPtrId < 0) {
                // The first body/button finger owns dragging (and, on the
                // body, the long press); later ones are claimed but inert.
                dragPtrId = id;
                dragMoved = false;
                bodyLongPressFired = false;
                if (hit == Part.BODY) {
                    scheduleLongPress(id);
                }
            } else if (hit == Part.BODY) {
                cancelLongPress();
            }
        }
        changed();
        return true;
    }

    @Override
    public void claimMoved(int id, float x, float y, long t) {
        final int i = indexOf(id);
        if (i < 0) {
            return;
        }
        final float sx = x / touchScaleX, sy = y / touchScaleY;
        final float dx = sx - ptrLastX[i], dy = sy - ptrLastY[i];
        ptrLastX[i] = sx;
        ptrLastY[i] = sy;
        switch (ptrPart[i]) {
            case BODY, LEFT, RIGHT -> {
                if (id == dragPtrId) {
                    final boolean travelled = Math.abs(sx - ptrDownX[i]) > cfg.dp(6)
                            || Math.abs(sy - ptrDownY[i]) > cfg.dp(6);
                    if (!dragMoved && !travelled) {
                        // Jitter under the drag threshold: neither body nor
                        // cursor moves, and a pending long press survives.
                    } else if (!dragMoved) {
                        // The drag wins over the long press; emit the travel
                        // accumulated while it was pending.
                        cancelLongPress();
                        dragMoved = true;
                        bodyDragging = true;
                        dragBodyBy(sx - ptrDownX[i], sy - ptrDownY[i]);
                    } else {
                        dragBodyBy(dx, dy);
                    }
                }
            }
            case WHEEL -> {
                wheelAccum += dy;
                final float step = Math.max(1f, cfg.wheelStepPx);
                while (wheelAccum >= step) {
                    wheelAccum -= step;
                    ptrWheelScrolled[i] = true;
                    click(Button.WHEEL_DOWN);
                }
                while (wheelAccum <= -step) {
                    wheelAccum += step;
                    ptrWheelScrolled[i] = true;
                    click(Button.WHEEL_UP);
                }
            }
            default -> {
            }
        }
        changed();
    }

    /**
     * Move body and cursor by the same travel: the body by finger travel
     * times the speed coefficient in surface pixels, the cursor by that in
     * desktop-view pixels, so the top-left corner stays on the arrow.
     * Neither is clamped to the surface.
     */
    private void dragBodyBy(float dx, float dy) {
        if (surfaceW > 0 && surfaceH > 0) {
            fractionX += dx * cfg.floatingMouseSpeed / surfaceW;
            fractionY += dy * cfg.floatingMouseSpeed / surfaceH;
            layout();
        }
        sink.mouseMove(dx * touchScaleX * cfg.floatingMouseSpeed,
                dy * touchScaleY * cfg.floatingMouseSpeed);
    }

    @Override
    public void claimEnded(int id, float x, float y, long t) {
        final int i = indexOf(id);
        if (i < 0) {
            return;
        }
        final Part part = ptrPart[i];
        final float sx = x / touchScaleX, sy = y / touchScaleY;
        final boolean wheelScrolled = ptrWheelScrolled[i];
        final boolean wasDragPtr = id == dragPtrId;
        final boolean tap = !dragMoved && t - ptrDownT[i] <= 300
                && Math.abs(sx - ptrDownX[i]) <= cfg.dp(10)
                && Math.abs(sy - ptrDownY[i]) <= cfg.dp(10);
        forget(i);
        if (wasDragPtr) {
            cancelLongPress();
            longPressFired = false;
            dragPtrId = -1;
            bodyDragging = false;
        }
        switch (part) {
            case LEFT, RIGHT -> release(part.button());
            case BODY -> {
                if (wasDragPtr && tap && !bodyLongPressFired) {
                    click(Button.LEFT);
                }
            }
            case DISMISS -> {
                final Bounds b = bounds(Part.DISMISS);
                if (b != null && b.contains(sx, sy)) {
                    setVisible(false);
                }
            }
            case WHEEL -> {
                // A tap on the wheel is the middle button; a slide scrolled.
                if (tap && !wheelScrolled) {
                    click(Button.MIDDLE);
                }
                wheelAccum = 0;
            }
        }
        if (wasDragPtr && dragMoved && listener != null) {
            // Persist where the body ended up, off-screen fractions included.
            listener.floatingMouseMoved(fractionX, fractionY);
        }
        if (wasDragPtr) {
            dragMoved = false;
            bodyLongPressFired = false;
        }
        changed();
    }

    @Override
    public void claimCancelled(long t) {
        releaseAll();
        changed();
    }

    private void press(Button b) {
        if ((heldMask & b.mask()) == 0) {
            heldMask |= b.mask();
            sink.mouseDown(b.mask());
        }
    }

    private void release(Button b) {
        for (int i = 0; i < ptrCount; i++) {
            if (ptrPart[i].button() == b) {
                return;
            }
        }
        if ((heldMask & b.mask()) != 0) {
            heldMask &= ~b.mask();
            sink.mouseUp(b.mask());
        }
    }

    private void click(Button b) {
        sink.mouseDown(b.mask());
        sink.mouseUp(b.mask());
    }

    private void scheduleLongPress(int id) {
        cancelLongPress();
        longPressPending = true;
        longPressPtrId = id;
        scheduler.postDelayed(longPressTask, cfg.keyLongPressMs);
    }

    private void cancelLongPress() {
        longPressPending = false;
        scheduler.removeCallbacks(longPressTask);
    }

    private void releaseAll() {
        cancelLongPress();
        longPressFired = false;
        ptrCount = 0;
        dragPtrId = -1;
        dragMoved = false;
        bodyDragging = false;
        bodyLongPressFired = false;
        wheelAccum = 0;
        if (heldMask != 0) {
            final int m = heldMask;
            heldMask = 0;
            sink.mouseUp(m);
        }
    }

    private int indexOf(int id) {
        for (int i = 0; i < ptrCount; i++) {
            if (ptrId[i] == id) {
                return i;
            }
        }
        return -1;
    }

    private void forget(int i) {
        ptrCount--;
        ptrId[i] = ptrId[ptrCount];
        ptrPart[i] = ptrPart[ptrCount];
        ptrLastX[i] = ptrLastX[ptrCount];
        ptrLastY[i] = ptrLastY[ptrCount];
        ptrDownX[i] = ptrDownX[ptrCount];
        ptrDownY[i] = ptrDownY[ptrCount];
        ptrDownT[i] = ptrDownT[ptrCount];
        ptrWheelScrolled[i] = ptrWheelScrolled[ptrCount];
    }

    private void changed() {
        if (listener != null) {
            listener.floatingMouseChanged();
        }
    }

}
