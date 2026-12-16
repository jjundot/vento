// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

import java.util.ArrayList;
import java.util.List;

/**
 * A complete QWERTY keyboard drawn by the client, sending keysyms straight
 * to the far end. It exists because a phone IME cannot be made to do that:
 * {@code TYPE_NULL} asks it for key events, and some IMEs (Sogou on vivo,
 * verified by the user) compose anyway, so pinyin never reaches the remote
 * machine's own input method. Here every letter is a key press at the far
 * end, and composition and candidate selection happen there.
 *
 * <p>Keys are {@link ExtensionKeyboard.Key}s and modifiers behave as they do
 * there — tap arms one-shot, long-press or double-tap locks, held down at
 * the far end meanwhile — so chords work the same way, and the sink is the
 * same {@link KeySink} path. Unlike the extension row this claims several
 * fingers at once: holding Shift with one and tapping a letter with another
 * is ordinary typing, and a modifier held by touch is held only while the
 * finger is down unless it was armed/locked by a tap.
 *
 * <p>Geometry is in surface pixels with the same touch-scale mapping as
 * {@link FloatingMouse}: in a secondary-display session the keyboard is
 * drawn on the phone while touches arrive scaled into the desktop view.
 * The model draws nothing; the view paints {@link #keys()}.
 */
public final class FullKeyboard implements TouchRouter.Claim {

    public interface Listener {
        void fullKeyboardChanged();

        default void keyFeedback(ExtensionKeyboard.Feedback what) {
        }
    }

    public record Bounds(ExtensionKeyboard.Key key, float left, float top,
                         float right, float bottom) {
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

    /** One key in a row, with its width in units of a letter key. */
    private record Spec(ExtensionKeyboard.Key key, float units) {
    }

    private final Config cfg;
    private final KeySink sink;
    private final Scheduler scheduler;
    private Listener listener;

    private final List<List<Spec>> rows = layout();
    private final List<ExtensionKeyboard.Key> all = new ArrayList<>();
    private ExtensionKeyboard.Sticky[] state;

    private int surfaceW, surfaceH;
    private float touchScaleX = 1f, touchScaleY = 1f;
    private boolean visible;

    // Claimed pointers, each on a key. Several at once is the point.
    private final int[] ptrId = new int[TouchFrame.MAX_POINTERS];
    private final ExtensionKeyboard.Key[] ptrKey =
            new ExtensionKeyboard.Key[TouchFrame.MAX_POINTERS];
    private final long[] ptrDownT = new long[TouchFrame.MAX_POINTERS];
    private final boolean[] ptrConsumed = new boolean[TouchFrame.MAX_POINTERS];
    private final boolean[] ptrUsed = new boolean[TouchFrame.MAX_POINTERS]; // a key fired while held
    private int ptrCount;

    private ExtensionKeyboard.Key lastTapKey;
    private long lastTapTime;

    private final Runnable longPress = this::onLongPress;
    private ExtensionKeyboard.Key longPressKey;
    private int longPressPtr = Integer.MIN_VALUE;

    private final Runnable repeat = new Runnable() {
        @Override
        public void run() {
            if (longPressKey == null || !longPressKey.repeats()) {
                return;
            }
            fire(longPressKey);
            feedback(ExtensionKeyboard.Feedback.REPEAT);
            scheduler.postDelayed(this, cfg.keyRepeatMs);
        }
    };

    public FullKeyboard(Config cfg, KeySink sink, Scheduler scheduler) {
        this.cfg = cfg;
        this.sink = sink;
        this.scheduler = scheduler;
        for (List<Spec> row : rows) {
            for (Spec s : row) {
                all.add(s.key());
            }
        }
        state = new ExtensionKeyboard.Sticky[all.size()];
        java.util.Arrays.fill(state, ExtensionKeyboard.Sticky.OFF);
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public void setSurfaceSize(int w, int h, float touchScaleX, float touchScaleY) {
        if (w == surfaceW && h == surfaceH
                && touchScaleX == this.touchScaleX && touchScaleY == this.touchScaleY) {
            return;
        }
        surfaceW = w;
        surfaceH = h;
        this.touchScaleX = touchScaleX <= 0 ? 1f : touchScaleX;
        this.touchScaleY = touchScaleY <= 0 ? 1f : touchScaleY;
        changed();
    }

    public boolean visible() {
        return visible;
    }

    public void toggle() {
        setVisible(!visible);
    }

    /** Hiding releases every modifier: a hidden one must never eat a key. */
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

    /** How tall the keyboard is on the surface; 0 while hidden. */
    public float heightPx() {
        return visible ? rows.size() * rowHeight() : 0;
    }

    public float topPx() {
        return surfaceH - heightPx();
    }

    private float rowHeight() {
        return cfg.dp(52);
    }

    public ExtensionKeyboard.Sticky sticky(ExtensionKeyboard.Key k) {
        final int i = all.indexOf(k);
        return i < 0 ? ExtensionKeyboard.Sticky.OFF : state[i];
    }

    public boolean pressed(ExtensionKeyboard.Key k) {
        for (int i = 0; i < ptrCount; i++) {
            if (ptrKey[i] == k) {
                return true;
            }
        }
        return false;
    }

    /** The laid-out keys, bottom-anchored, each row filling the width. */
    public List<Bounds> keys() {
        final List<Bounds> out = new ArrayList<>();
        if (surfaceW <= 0 || surfaceH <= 0) {
            return out;
        }
        final float rh = rowHeight();
        float top = surfaceH - rows.size() * rh;
        for (List<Spec> row : rows) {
            float units = 0;
            for (Spec s : row) {
                units += s.units();
            }
            float x = 0;
            for (Spec s : row) {
                final float w = surfaceW * s.units() / units;
                out.add(new Bounds(s.key(), x, top, x + w, top + rh));
                x += w;
            }
            top += rh;
        }
        return out;
    }

    // ---- TouchRouter.Claim ------------------------------------------------

    @Override
    public boolean claimTouch(int id, float x, float y, long t) {
        if (!visible || ptrCount == ptrId.length) {
            return false;
        }
        final float sx = x / touchScaleX, sy = y / touchScaleY;
        if (sy < topPx()) {
            return false;
        }
        ExtensionKeyboard.Key hit = null;
        for (Bounds b : keys()) {
            if (b.contains(sx, sy)) {
                hit = b.key();
                break;
            }
        }
        if (hit == null) {
            return false;
        }
        ptrId[ptrCount] = id;
        ptrKey[ptrCount] = hit;
        ptrDownT[ptrCount] = t;
        ptrConsumed[ptrCount] = false;
        ptrUsed[ptrCount] = false;
        ptrCount++;
        if (hit.modifier()) {
            // Held by touch: down at the far end while the finger is, unless
            // it was already armed/locked (then the tap toggles it, below).
            if (sticky(hit) == ExtensionKeyboard.Sticky.OFF) {
                sink.keyDown(hit.keysym(), keyId(hit));
            }
        }
        longPressKey = hit;
        longPressPtr = id;
        scheduler.postDelayed(longPress, cfg.keyLongPressMs);
        feedback(ExtensionKeyboard.Feedback.PRESS);
        changed();
        return true;
    }

    @Override
    public void claimMoved(int id, float x, float y, long t) {
        // A key stays the key it started on; sliding off does not retype.
    }

    @Override
    public void claimEnded(int id, float x, float y, long t) {
        final int i = indexOf(id);
        if (i < 0) {
            return;
        }
        final ExtensionKeyboard.Key key = ptrKey[i];
        final boolean consumed = ptrConsumed[i];
        final boolean heldChord = ptrUsed[i] || t - ptrDownT[i] > 300;
        forget(i);
        if (longPressPtr == id) {
            scheduler.removeCallbacks(longPress);
            scheduler.removeCallbacks(repeat);
            longPressKey = null;
            longPressPtr = Integer.MIN_VALUE;
        }
        if (!consumed && key.modifier() && heldChord
                && sticky(key) == ExtensionKeyboard.Sticky.OFF) {
            // Held for a chord (or just held): release, do not arm.
            sink.keyUp(keyId(key));
        } else if (!consumed) {
            tap(key, t);
        } else if (key.modifier() && sticky(key) == ExtensionKeyboard.Sticky.OFF) {
            sink.keyUp(keyId(key));
        }
        changed();
    }

    @Override
    public void claimCancelled(long t) {
        releaseAll();
        changed();
    }

    private void onLongPress() {
        if (longPressKey == null) {
            return;
        }
        final int i = indexOf(longPressPtr);
        if (i < 0) {
            return;
        }
        if (longPressKey.modifier()) {
            ptrConsumed[i] = true;
            set(longPressKey, sticky(longPressKey) == ExtensionKeyboard.Sticky.LOCKED
                    ? ExtensionKeyboard.Sticky.OFF : ExtensionKeyboard.Sticky.LOCKED);
            feedback(ExtensionKeyboard.Feedback.LOCK);
        } else if (longPressKey.repeats()) {
            ptrConsumed[i] = true;
            scheduler.postDelayed(repeat, cfg.keyRepeatMs);
        }
        changed();
    }

    private void tap(ExtensionKeyboard.Key k, long t) {
        if (!k.modifier()) {
            fire(k);
            return;
        }
        final boolean second = k == lastTapKey && t - lastTapTime <= cfg.keyDoubleTapMs;
        lastTapKey = k;
        lastTapTime = t;
        if (second) {
            set(k, sticky(k) == ExtensionKeyboard.Sticky.LOCKED
                    ? ExtensionKeyboard.Sticky.OFF : ExtensionKeyboard.Sticky.LOCKED);
            feedback(ExtensionKeyboard.Feedback.LOCK);
        } else if (sticky(k) == ExtensionKeyboard.Sticky.OFF) {
            // The touch already sent keyDown; arming keeps it down.
            state[all.indexOf(k)] = ExtensionKeyboard.Sticky.ONESHOT;
        } else {
            set(k, ExtensionKeyboard.Sticky.OFF);
        }
    }

    private void fire(ExtensionKeyboard.Key k) {
        for (int i = 0; i < ptrCount; i++) {
            if (ptrKey[i].modifier()) {
                ptrUsed[i] = true;
            }
        }
        final int id = keyId(k);
        sink.keyDown(k.keysym(), id);
        sink.keyUp(id);
        releaseOneShotModifiers();
    }

    private void releaseOneShotModifiers() {
        for (ExtensionKeyboard.Key k : all) {
            if (k.modifier() && sticky(k) == ExtensionKeyboard.Sticky.ONESHOT) {
                set(k, ExtensionKeyboard.Sticky.OFF);
            }
        }
    }

    public void clearModifiers() {
        for (ExtensionKeyboard.Key k : all) {
            if (k.modifier()) {
                set(k, ExtensionKeyboard.Sticky.OFF);
            }
        }
    }

    private void set(ExtensionKeyboard.Key k, ExtensionKeyboard.Sticky to) {
        final int i = all.indexOf(k);
        if (i < 0 || state[i] == to) {
            return;
        }
        final boolean was = state[i] != ExtensionKeyboard.Sticky.OFF;
        state[i] = to;
        final boolean now = to != ExtensionKeyboard.Sticky.OFF;
        if (was == now) {
            return;
        }
        // Another key with the same keysym (two Shifts) may hold it.
        for (int j = 0; j < all.size(); j++) {
            if (j != i && all.get(j).keysym() == k.keysym()
                    && state[j] != ExtensionKeyboard.Sticky.OFF) {
                return;
            }
        }
        if (now) {
            sink.keyDown(k.keysym(), keyId(k));
        } else {
            sink.keyUp(keyId(k));
        }
    }

    private int keyId(ExtensionKeyboard.Key k) {
        return KeySink.ID_FULL_KEYBOARD + Math.max(0, all.indexOf(k));
    }

    private void releaseAll() {
        scheduler.removeCallbacks(longPress);
        scheduler.removeCallbacks(repeat);
        longPressKey = null;
        longPressPtr = Integer.MIN_VALUE;
        // Touch-held modifiers that were never armed.
        for (int i = 0; i < ptrCount; i++) {
            if (ptrKey[i].modifier()
                    && sticky(ptrKey[i]) == ExtensionKeyboard.Sticky.OFF) {
                sink.keyUp(keyId(ptrKey[i]));
            }
        }
        ptrCount = 0;
        clearModifiers();
        lastTapKey = null;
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
        ptrKey[i] = ptrKey[ptrCount];
        ptrDownT[i] = ptrDownT[ptrCount];
        ptrConsumed[i] = ptrConsumed[ptrCount];
        ptrUsed[i] = ptrUsed[ptrCount];
    }

    private void feedback(ExtensionKeyboard.Feedback what) {
        if (listener != null && cfg.keyboardHaptics) {
            listener.keyFeedback(what);
        }
    }

    private void changed() {
        if (listener != null) {
            listener.fullKeyboardChanged();
        }
    }

    // ---- layout -----------------------------------------------------------

    private static Spec k(String label, int keysym) {
        return new Spec(ExtensionKeyboard.Key.normal(label, keysym, 0), 1f);
    }

    private static Spec k(String label, int keysym, float units) {
        return new Spec(ExtensionKeyboard.Key.normal(label, keysym, 0), units);
    }

    private static Spec rep(String label, int keysym, float units) {
        return new Spec(ExtensionKeyboard.Key.normal(label, keysym, 0).repeating(), units);
    }

    private static Spec mod(String label, int keysym, float units) {
        return new Spec(ExtensionKeyboard.Key.modifier(label, null, keysym, 0), units);
    }

    private static List<List<Spec>> layout() {
        final List<List<Spec>> rows = new ArrayList<>();
        // Letters are their lowercase keysyms; Shift held/armed at the far
        // end makes them capitals there, exactly as on a physical keyboard.
        rows.add(List.of(
                k("Esc", Keysym.ESCAPE, 1.2f),
                k("1", '1'), k("2", '2'), k("3", '3'), k("4", '4'), k("5", '5'),
                k("6", '6'), k("7", '7'), k("8", '8'), k("9", '9'), k("0", '0'),
                k("-", '-'), k("=", '='),
                rep("⌫", Keysym.BACKSPACE, 1.6f)));
        rows.add(List.of(
                rep("Tab", Keysym.TAB, 1.4f),
                k("q", 'q'), k("w", 'w'), k("e", 'e'), k("r", 'r'), k("t", 't'),
                k("y", 'y'), k("u", 'u'), k("i", 'i'), k("o", 'o'), k("p", 'p'),
                k("[", '['), k("]", ']'), k("\\", '\\', 1.2f)));
        rows.add(List.of(
                k("Caps", Keysym.CAPS_LOCK, 1.6f),
                k("a", 'a'), k("s", 's'), k("d", 'd'), k("f", 'f'), k("g", 'g'),
                k("h", 'h'), k("j", 'j'), k("k", 'k'), k("l", 'l'),
                k(";", ';'), k("'", '\''),
                k("Enter", Keysym.RETURN, 1.9f)));
        rows.add(List.of(
                mod("Shift", Keysym.SHIFT_L, 2.0f),
                k("z", 'z'), k("x", 'x'), k("c", 'c'), k("v", 'v'), k("b", 'b'),
                k("n", 'n'), k("m", 'm'),
                k(",", ','), k(".", '.'), k("/", '/'),
                mod("Shift", Keysym.SHIFT_R, 1.6f),
                rep("↑", Keysym.UP, 1f)));
        rows.add(List.of(
                mod("Ctrl", Keysym.CONTROL_L, 1.4f),
                mod("Win", Keysym.SUPER_L, 1.2f),
                mod("Alt", Keysym.ALT_L, 1.2f),
                k("Space", ' ', 5.2f),
                mod("Alt", Keysym.ISO_LEVEL3_SHIFT, 1.2f),
                k("Menu", Keysym.MENU, 1.2f),
                mod("Ctrl", Keysym.CONTROL_R, 1.4f),
                rep("←", Keysym.LEFT, 1f),
                rep("↓", Keysym.DOWN, 1f),
                rep("→", Keysym.RIGHT, 1f)));
        return rows;
    }
}
