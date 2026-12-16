// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

/**
 * A floating virtual mouse, after the one vivo ships: a translucent window
 * that can be dragged anywhere, holding a touchpad, left/right buttons and a
 * wheel strip. It is a {@link TouchRouter.Claim} like {@link MouseOverlay},
 * which is the whole point: a pointer landing in the window is claimed for
 * its whole life, and every pointer outside it keeps driving the desktop
 * through the gesture layer at the same time. The two are not modes.
 *
 * <p>Geometry is in <em>surface</em> pixels: the screen the window is drawn
 * on. In a secondary-display session that is the phone, while touches arrive
 * scaled into the monitor-sized desktop view, so claim coordinates are
 * divided by the touch scale the host sets ({@link #setSurfaceSize}) before
 * hit-testing. Motion deltas go back out multiplied by it, in the desktop
 * view's screen pixels, which is what {@link MouseSink} speaks.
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
        HANDLE(null),   // the drag bar across the top
        PAD(null),      // the touchpad
        WHEEL(null),    // the wheel strip down the right side of the pad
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

    // Pad fingers: one moves, a second landing while the first is down makes
    // the pair a right-click candidate (both lift quickly, neither travelled).
    private int padCount;
    private boolean padMoved;
    private boolean padWasTwo;
    private long padFirstDownT;

    // Wheel: accumulated travel, one click per wheelStepPx.
    private float wheelAccum;

    public FloatingMouse(Config cfg, MouseSink sink) {
        this.cfg = cfg;
        this.sink = sink;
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
        this.fractionX = clamp(fractionX, 0, 1);
        this.fractionY = clamp(fractionY, 0, 1);
        layout();
        changed();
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
        winW = Math.min(cfg.dp(230), surfaceW * 0.72f);
        winH = Math.min(cfg.dp(250), surfaceH * 0.62f);
        winLeft = clamp(fractionX * surfaceW, 0, Math.max(0, surfaceW - winW));
        winTop = clamp(fractionY * surfaceH, 0, Math.max(0, surfaceH - winH));
    }

    /** The parts, in draw order. */
    public java.util.List<Bounds> parts() {
        final java.util.List<Bounds> out = new java.util.ArrayList<>(6);
        if (winW <= 0) {
            return out;
        }
        final float handleH = cfg.dp(30);
        final float buttonH = cfg.dp(52);
        final float wheelW = cfg.dp(44);
        final float padTop = winTop + handleH;
        final float padBottom = winTop + winH - buttonH;
        out.add(new Bounds(Part.HANDLE, winLeft, winTop, winLeft + winW, padTop));
        out.add(new Bounds(Part.PAD, winLeft, padTop,
                winLeft + winW - wheelW, padBottom));
        out.add(new Bounds(Part.WHEEL, winLeft + winW - wheelW, padTop,
                winLeft + winW, padBottom));
        out.add(new Bounds(Part.LEFT, winLeft, padBottom,
                winLeft + winW / 2f, winTop + winH));
        out.add(new Bounds(Part.RIGHT, winLeft + winW / 2f, padBottom,
                winLeft + winW, winTop + winH));
        final float d = cfg.dp(30);
        out.add(new Bounds(Part.DISMISS, winLeft + winW - d, winTop,
                winLeft + winW, winTop + handleH));
        return out;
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
            if (b.contains(sx, sy)) {
                hit = b.part(); // later parts (dismiss) win over earlier
            }
        }
        if (hit == null) {
            return false;
        }
        ptrId[ptrCount] = id;
        ptrPart[ptrCount] = hit;
        ptrLastX[ptrCount] = ptrDownX[ptrCount] = sx;
        ptrLastY[ptrCount] = ptrDownY[ptrCount] = sy;
        ptrDownT[ptrCount] = t;
        ptrCount++;
        if (hit.button() != null) {
            press(hit.button());
        } else if (hit == Part.PAD) {
            if (padCount == 0) {
                padMoved = false;
                padFirstDownT = t;
            }
            padCount++;
            if (padCount >= 2) {
                padWasTwo = true;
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
            case HANDLE -> {
                if (surfaceW > 0 && surfaceH > 0) {
                    fractionX = clamp((winLeft + dx) / surfaceW, 0, 1);
                    fractionY = clamp((winTop + dy) / surfaceH, 0, 1);
                    layout();
                }
            }
            case PAD -> {
                if (Math.abs(sx - ptrDownX[i]) > cfg.dp(6)
                        || Math.abs(sy - ptrDownY[i]) > cfg.dp(6)) {
                    padMoved = true;
                }
                if (padCount == 1) {
                    // Relative motion, in desktop-view screen pixels.
                    sink.mouseMove(dx * touchScaleX * cfg.floatingMouseSpeed,
                            dy * touchScaleY * cfg.floatingMouseSpeed);
                }
            }
            case WHEEL -> {
                wheelAccum += dy;
                final float step = Math.max(1f, cfg.wheelStepPx);
                while (wheelAccum >= step) {
                    wheelAccum -= step;
                    click(Button.WHEEL_DOWN);
                }
                while (wheelAccum <= -step) {
                    wheelAccum += step;
                    click(Button.WHEEL_UP);
                }
            }
            default -> {
                // Buttons stay down while the finger drifts, as a Button does.
            }
        }
        changed();
    }

    @Override
    public void claimEnded(int id, float x, float y, long t) {
        final int i = indexOf(id);
        if (i < 0) {
            return;
        }
        final Part part = ptrPart[i];
        final float sx = x / touchScaleX, sy = y / touchScaleY;
        final boolean tap = !padMoved && t - ptrDownT[i] <= 300
                && Math.abs(sx - ptrDownX[i]) <= cfg.dp(10)
                && Math.abs(sy - ptrDownY[i]) <= cfg.dp(10);
        forget(i);
        switch (part) {
            case LEFT, RIGHT -> release(part.button());
            case PAD -> {
                padCount = Math.max(0, padCount - 1);
                if (tap && padCount == 0) {
                    // One finger was a left click, two a right click; decided
                    // when the last pad finger lifts, so a second finger
                    // landing turns the click rather than adding one.
                    click(t - padFirstDownT <= 400 && padWasTwo ? Button.RIGHT : Button.LEFT);
                }
                if (padCount == 0) {
                    padWasTwo = false;
                }
            }
            case HANDLE -> {
                if (listener != null) {
                    listener.floatingMouseMoved(fractionX, fractionY);
                }
            }
            case DISMISS -> {
                final Bounds b = bounds(Part.DISMISS);
                if (b != null && b.contains(sx, sy)) {
                    setVisible(false);
                }
            }
            case WHEEL -> wheelAccum = 0;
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

    private void releaseAll() {
        ptrCount = 0;
        padCount = 0;
        padWasTwo = false;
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
    }

    private void changed() {
        if (listener != null) {
            listener.floatingMouseChanged();
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
