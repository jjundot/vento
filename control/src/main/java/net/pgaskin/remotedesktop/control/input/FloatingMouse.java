// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

/**
 * Floating mouse buttons, scroll wheel and drag surface. Claimed touches are
 * routed here for their lifetime; the session handles touches outside the body.
 *
 * <p>In an absolute-pointer session the host projects the virtual pointer back
 * onto the surface after a move. A relative-pointer session keeps the local
 * body position and forwards movement deltas to the backend.
 *
 * <p>Geometry is in pixels of the surface hosting the mouse. On a secondary
 * display, {@link #setSurfaceSize} maps the phone and desktop coordinates.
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
        RIGHT(Button.RIGHT);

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
    private boolean visible, anchored;

    // Window position as fractions of the surface, so it survives rotation
    // and a fold/unfold; the host persists them.
    private float fractionX = 0.62f, fractionY = 0.55f;
    private float winLeft, winTop, winW, winH;
    private int sizingHeight;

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
    private float wheelThumbOffset;
    private static final float WHEEL_TOP = 0.18f;
    private static final float WHEEL_BOTTOM = 0.49f;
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
        setSurfaceSize(w, h, touchScaleX, touchScaleY, h);
    }

    /** Use the full window height to size the mouse when the IME resizes the surface. */
    public void setSurfaceSize(int w, int h, float touchScaleX, float touchScaleY, int windowHeight) {
        if (w == surfaceW && h == surfaceH && windowHeight == sizingHeight
                && touchScaleX == this.touchScaleX && touchScaleY == this.touchScaleY) {
            return;
        }
        surfaceW = w;
        surfaceH = h;
        sizingHeight = windowHeight;
        this.touchScaleX = touchScaleX <= 0 ? 1f : touchScaleX;
        this.touchScaleY = touchScaleY <= 0 ? 1f : touchScaleY;
        layout();
        changed();
    }

    /** The host projects the desktop pointer back onto this surface as it moves. */
    public void setAnchored(boolean anchored) {
        this.anchored = anchored;
    }

    public void setPosition(float fractionX, float fractionY) {
        // Stored positions may come from a relative-pointer session.
        if (Float.isFinite(fractionX) && Float.isFinite(fractionY)) {
            this.fractionX = fractionX;
            this.fractionY = fractionY;
        }
        layout();
        changed();
    }

    /**
     * Put the top-left corner on a surface point: the host syncing the body
     * to the virtual pointer after it moves. In relative mode an active drag
     * owns the local body position.
     *
     * @return whether the body moved
     */
    public boolean syncTopLeftTo(float x, float y) {
        if (surfaceW <= 0 || surfaceH <= 0 || (bodyDragging && !anchored)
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

    /** Scroll wheel thumb displacement in surface pixels. */
    public float wheelThumbOffset() {
        return wheelThumbOffset;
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
        winH = Math.min(winW * 1.23f, sizingHeight * 0.34f);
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
        final float buttonBottom = winTop + winH * 0.53f;
        final float wheelHalf = winW * 0.085f;
        out.add(new Bounds(Part.BODY, winLeft, buttonBottom,
                winLeft + winW, winTop + winH));
        out.add(new Bounds(Part.LEFT, winLeft, winTop, cx, buttonBottom));
        out.add(new Bounds(Part.RIGHT, cx, winTop, winLeft + winW, buttonBottom));
        // The wheel capsule straddles the button/body boundary, as on a mouse.
        out.add(new Bounds(Part.WHEEL, cx - wheelHalf, winTop + winH * WHEEL_TOP,
                cx + wheelHalf, winTop + winH * WHEEL_BOTTOM));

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
            // Body parts follow the silhouette; the wheel is
            // a small target of its own.
            if ((b.part() == Part.BODY || b.part() == Part.LEFT
                    || b.part() == Part.RIGHT) && !insideShape(sx, sy)) {
                continue;
            }
            hit = b.part(); // the wheel wins over the body and buttons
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
                final float limit = winH * (WHEEL_BOTTOM - WHEEL_TOP) * 0.25f;
                wheelThumbOffset = Math.max(-limit, Math.min(limit, wheelThumbOffset + dy));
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

    /** Track the finger's travel in surface pixels, converted to view pixels for the host. */
    private void dragBodyBy(float dx, float dy) {
        if (!anchored && surfaceW > 0 && surfaceH > 0) {
            fractionX += dx / surfaceW;
            fractionY += dy / surfaceH;
            layout();
        }
        sink.mouseMove(dx * touchScaleX, dy * touchScaleY);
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
        if (wasDragPtr && dragMoved && (sx != ptrLastX[i] || sy != ptrLastY[i])) {
            dragBodyBy(sx - ptrLastX[i], sy - ptrLastY[i]);
        }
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
            case WHEEL -> {
                // A tap on the wheel is the middle button; a slide scrolled.
                if (tap && !wheelScrolled) {
                    click(Button.MIDDLE);
                }
                wheelAccum = 0;
                if (!pressed(Part.WHEEL)) {
                    wheelThumbOffset = 0;
                }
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
        wheelThumbOffset = 0;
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
