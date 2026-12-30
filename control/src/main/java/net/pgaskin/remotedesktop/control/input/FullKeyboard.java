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
 * <p>Split layout, after Sogou's thumb keyboard: left and right halves
 * with a gap in the middle for two thumbs, translucent so the desktop
 * shows through. Swiping up off a key sends its small-print character
 * (digits over the top letter row, symbols elsewhere); a plain tap sends
 * the key itself.
 *
 * <p>Geometry is in surface pixels with the same touch-scale mapping as
 * {@link FloatingMouse}: in a secondary-display session the keyboard is
 * drawn on the phone while touches arrive scaled into the desktop view.
 * The model draws nothing; the view paints {@link #keys()}.
 */
public final class FullKeyboard implements TouchRouter.Claim {
    public static final float SHORTCUT_SCALE = 1.14f;
    private static final float HALF_ROW_UNITS = 6f;
    private static final String TOGGLE_SYMBOLS = "symbols";
    private static final String TOGGLE_NUMBERS = "numbers";

    private enum Page { LETTERS, NUMBERS, SYMBOLS }

    public interface Listener {
        void fullKeyboardChanged();

        default void keyAction(String name) {
        }

        default void keyFeedback(ExtensionKeyboard.Feedback what) {
        }
    }

    public record Bounds(ExtensionKeyboard.Key key, float left, float top,
                         float right, float bottom, String swipeLabel) {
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

    /** One key in a half-row: width in letter units, plus its swipe-up key. */
    private record Spec(ExtensionKeyboard.Key key, float units,
                        String swipeLabel, int swipeKeysym) {
    }

    /** A row split into left and right halves with a thumb gap between. */
    private record Row(List<Spec> left, List<Spec> right) {
    }

    private final Config cfg;
    private final KeySink sink;
    private final Scheduler scheduler;
    private Listener listener;

    private final List<Row> letterRows = layout(Page.LETTERS);
    private final List<Row> numberRows = layout(Page.NUMBERS);
    private final List<Row> symbolRows = layout(Page.SYMBOLS);
    private final List<Spec> allSpecs = new ArrayList<>();
    private final List<ExtensionKeyboard.Key> all = new ArrayList<>();
    private ExtensionKeyboard.Sticky[] state;

    private int surfaceW, surfaceH, bottomInset;
    private float touchScaleX = 1f, touchScaleY = 1f;
    private boolean visible;
    private Page page = Page.LETTERS;
    private boolean externalShiftHeld;

    // Claimed pointers, each on a key. Several at once is the point.
    private final int[] ptrId = new int[TouchFrame.MAX_POINTERS];
    private final ExtensionKeyboard.Key[] ptrKey =
            new ExtensionKeyboard.Key[TouchFrame.MAX_POINTERS];
    private final long[] ptrDownT = new long[TouchFrame.MAX_POINTERS];
    private final boolean[] ptrConsumed = new boolean[TouchFrame.MAX_POINTERS];
    private final boolean[] ptrUsed = new boolean[TouchFrame.MAX_POINTERS]; // a key fired while held
    private final float[] ptrDownX = new float[TouchFrame.MAX_POINTERS];
    private final float[] ptrDownY = new float[TouchFrame.MAX_POINTERS];
    private final boolean[] ptrSwiped = new boolean[TouchFrame.MAX_POINTERS];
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
        registerRows(letterRows);
        registerRows(numberRows);
        registerRows(symbolRows);
        state = new ExtensionKeyboard.Sticky[all.size()];
        java.util.Arrays.fill(state, ExtensionKeyboard.Sticky.OFF);
    }

    private void registerRows(List<Row> rows) {
        for (Row row : rows) {
            for (Spec s : row.left()) {
                all.add(s.key());
                allSpecs.add(s);
            }
            for (Spec s : row.right()) {
                all.add(s.key());
                allSpecs.add(s);
            }
        }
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
            page = Page.LETTERS;
        }
        changed();
    }

    public void setBottomInset(int inset) {
        if (inset != bottomInset) {
            bottomInset = inset;
            if (visible) {
                changed();
            }
        }
    }

    /** How tall the keyboard is on the surface; 0 while hidden. */
    public float heightPx() {
        return visible ? keypadHeight() + bottomInset : 0;
    }

    public float topPx() {
        return surfaceH - heightPx();
    }

    private float rowHeight() {
        return unscaledRowHeight() * keypadScale();
    }

    private float unscaledRowHeight() {
        return Math.min(cfg.dp(50), Math.max(0, surfaceH - bottomInset) * 0.12f);
    }

    private float shortcutHeight() {
        return Math.min(cfg.dp(36), unscaledRowHeight()) * SHORTCUT_SCALE;
    }

    private float keypadHeight() {
        return shortcutHeight() + (letterRows.size() - 1) * rowHeight();
    }

    public boolean setExternalShiftHeld(boolean held) {
        if (externalShiftHeld == held) {
            return false;
        }
        externalShiftHeld = held;
        return true;
    }

    public String displayLabel(ExtensionKeyboard.Key key) {
        return isLetter(key) ? Character.toString(letterKeysym(key)) : key.label();
    }

    private static boolean isLetter(ExtensionKeyboard.Key key) {
        return key.keysym() >= 'a' && key.keysym() <= 'z';
    }

    private int letterKeysym(ExtensionKeyboard.Key key) {
        return Keysym.forCharacter(key.keysym(), shiftHeld(), false);
    }

    private boolean shiftHeld() {
        if (externalShiftHeld) {
            return true;
        }
        for (ExtensionKeyboard.Key key : all) {
            if ((key.keysym() == Keysym.SHIFT_L || key.keysym() == Keysym.SHIFT_R)
                    && (sticky(key) != ExtensionKeyboard.Sticky.OFF || pressed(key))) {
                return true;
            }
        }
        return false;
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

    /** The centre thumb gap, in surface pixels. */
    public float gapPx() {
        return Math.min(surfaceW * 0.09f, cfg.dp(75));
    }

    /** Keep the original key proportions as the outside padding and thumb gap shrink. */
    public float keypadScale() {
        if (surfaceW <= 0) {
            return 1f;
        }
        final float originalGap = Math.min(surfaceW * 0.18f, cfg.dp(150));
        final float originalHalf = (surfaceW - originalGap) / 2f - surfaceW * 0.042f;
        final float halfW = (surfaceW - gapPx()) / 2f;
        return (halfW / HALF_ROW_UNITS) / (originalHalf / 5.6f);
    }

    /** The laid-out keys, bottom-anchored, split around the thumb gap. */
    public List<Bounds> keys() {
        final List<Bounds> out = new ArrayList<>();
        if (surfaceW <= 0 || surfaceH <= 0) {
            return out;
        }
        final float rh = rowHeight();
        final float gap = gapPx();
        final float halfW = (surfaceW - gap) / 2f;
        final float unit = halfW / HALF_ROW_UNITS;
        final List<Row> rows = switch (page) {
            case LETTERS -> letterRows;
            case NUMBERS -> numberRows;
            case SYMBOLS -> symbolRows;
        };
        float top = surfaceH - bottomInset - keypadHeight();
        final List<Spec> shortcuts = rows.getFirst().left();
        layoutHalf(out, shortcuts, 0, surfaceW / units(shortcuts), top, shortcutHeight());
        top += shortcutHeight();
        for (int i = 1; i < rows.size(); i++) {
            final Row row = rows.get(i);
            // QWERTY starts at the outer edge. The home row is staggered
            // inward on both sides, with the same letter widths throughout.
            final boolean home = i == 2;
            final float left = home ? halfW - units(row.left()) * unit : 0f;
            final float right = surfaceW - (home ? halfW : units(row.right()) * unit);
            layoutHalf(out, row.left(), left, unit, top, rh);
            layoutHalf(out, row.right(), right, unit, top, rh);
            top += rh;
        }
        return out;
    }

    private static float units(List<Spec> specs) {
        float units = 0;
        for (Spec s : specs) {
            units += s.units();
        }
        return units;
    }

    private void layoutHalf(List<Bounds> out, List<Spec> specs,
                            float left, float unit, float top, float rh) {
        float x = left;
        for (Spec s : specs) {
            final float w = unit * s.units();
            out.add(new Bounds(s.key(), x, top, x + w, top + rh, s.swipeLabel()));
            x += w;
        }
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
        ptrDownX[ptrCount] = sx;
        ptrDownY[ptrCount] = sy;
        ptrSwiped[ptrCount] = false;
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
        final int i = indexOf(id);
        if (i < 0 || ptrSwiped[i] || !swipeUp(i, x, y)) {
            return;
        }
        ptrSwiped[i] = true;
        if (longPressPtr == id) {
            scheduler.removeCallbacks(longPress);
            scheduler.removeCallbacks(repeat);
            longPressKey = null;
            longPressPtr = Integer.MIN_VALUE;
        }
        changed();
    }

    private boolean swipeUp(int i, float x, float y) {
        final float dx = x / touchScaleX - ptrDownX[i];
        final float dy = y / touchScaleY - ptrDownY[i];
        return dy <= -cfg.dp(18) && -dy > Math.abs(dx) && specOf(ptrKey[i]).swipeKeysym() != 0;
    }

    /** Whether this key's finger has armed its swipe-up character. */
    public boolean swiped(ExtensionKeyboard.Key k) {
        for (int i = 0; i < ptrCount; i++) {
            if (ptrKey[i] == k && ptrSwiped[i]) {
                return true;
            }
        }
        return false;
    }

    private Spec specOf(ExtensionKeyboard.Key k) {
        final int i = all.indexOf(k);
        return i < 0 ? new Spec(k, 1f, null, 0) : allSpecs.get(i);
    }

    @Override
    public void claimEnded(int id, float x, float y, long t) {
        final int i = indexOf(id);
        if (i < 0) {
            return;
        }
        final ExtensionKeyboard.Key key = ptrKey[i];
        final boolean swiped = ptrSwiped[i] || swipeUp(i, x, y);
        final boolean consumed = ptrConsumed[i];
        final boolean heldChord = ptrUsed[i] || t - ptrDownT[i] > 300;
        forget(i);
        if (longPressPtr == id) {
            scheduler.removeCallbacks(longPress);
            scheduler.removeCallbacks(repeat);
            longPressKey = null;
            longPressPtr = Integer.MIN_VALUE;
        }
        if (swiped && !key.modifier()) {
            final Spec spec = specOf(key);
            if (spec.swipeKeysym() != 0) {
                fireKeysym(spec.swipeKeysym(), keyId(key));
            }
        } else if (!consumed && key.modifier() && heldChord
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
        if (TOGGLE_SYMBOLS.equals(k.action())) {
            page = page == Page.SYMBOLS ? Page.LETTERS : Page.SYMBOLS;
        } else if (TOGGLE_NUMBERS.equals(k.action())) {
            page = page == Page.NUMBERS ? Page.LETTERS : Page.NUMBERS;
        } else if (k.action() != null) {
            if (listener != null) {
                listener.keyAction(k.action());
            }
        } else {
            fireKeysym(isLetter(k) ? letterKeysym(k) : k.keysym(), keyId(k));
        }
    }

    private void fireKeysym(int keysym, int id) {
        for (int i = 0; i < ptrCount; i++) {
            if (ptrKey[i].modifier()) {
                ptrUsed[i] = true;
            }
        }
        sink.keyDown(keysym, id);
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
        ptrDownX[i] = ptrDownX[ptrCount];
        ptrDownY[i] = ptrDownY[ptrCount];
        ptrSwiped[i] = ptrSwiped[ptrCount];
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
        return new Spec(ExtensionKeyboard.Key.normal(label, keysym, 0), 1f, null, 0);
    }

    private static Spec k(String label, int keysym, float units) {
        return new Spec(ExtensionKeyboard.Key.normal(label, keysym, 0), units, null, 0);
    }

    /** A letter/symbol key whose swipe-up sends {@code swipe}. */
    private static Spec ks(String label, String swipe) {
        return new Spec(ExtensionKeyboard.Key.normal(label, label.charAt(0), 0),
                1f, swipe, swipe.charAt(0));
    }

    private static Spec rep(String label, int keysym, float units) {
        return new Spec(ExtensionKeyboard.Key.normal(label, keysym, 0).repeating(),
                units, null, 0);
    }

    private static Spec mod(String label, int keysym, float units) {
        return mod(label, null, keysym, units);
    }

    private static Spec mod(String label, String icon, int keysym, float units) {
        return new Spec(ExtensionKeyboard.Key.modifier(label, icon, keysym, 0),
                units, null, 0);
    }

    private static Spec icon(String label, String name, int keysym, float units) {
        return new Spec(ExtensionKeyboard.Key.icon(label, name, keysym, 0), units, null, 0);
    }

    private static Spec action(String label, String icon, String name, float units) {
        return new Spec(ExtensionKeyboard.Key.action(label, icon, name, 0), units, null, 0);
    }

    private static List<Spec> characters(String text) {
        return text.chars().mapToObj(c -> k(Character.toString(c), c)).toList();
    }

    private static List<Row> layout(Page page) {
        final List<Row> rows = new ArrayList<>();
        rows.add(new Row(
                List.of(k("Esc", Keysym.ESCAPE),
                        mod("⇧", "shift", Keysym.SHIFT_R, 1f),
                        mod("Option", "option", Keysym.ISO_LEVEL3_SHIFT, 1f),
                        mod("Command", "command", Keysym.SUPER_R, 1f),
                        rep("⌫", Keysym.BACKSPACE, 1f), rep("Del", Keysym.DELETE, 1f),
                        k("Ins", Keysym.INSERT), icon("Enter", "return", Keysym.RETURN, 1f),
                        action("Paste", "paste", ExtensionKeyboard.ACTION_PASTE, 1f),
                        rep("Home", Keysym.HOME, 1.3f), rep("End", Keysym.END, 1f),
                        rep("←", Keysym.LEFT, 1f), rep("↑", Keysym.UP, 1f),
                        rep("↓", Keysym.DOWN, 1f), rep("→", Keysym.RIGHT, 1f)),
                List.of()));
        if (page != Page.LETTERS) {
            if (page == Page.NUMBERS) {
                rows.add(new Row(characters("12345"), characters("67890")));
                rows.add(new Row(characters("~!@#%"), characters("&\"'*?")));
            } else {
                rows.add(new Row(characters("!@#$%"), characters("^&*+=")));
                rows.add(new Row(characters("~`{}|"), characters("\\<>\"'")));
            }
            rows.add(new Row(characters("()[]-"), List.of(k("_", '_'), k(":", ':'),
                    k(";", ';'), k("/", '/'), rep("⌫", Keysym.BACKSPACE, 1.6f))));
        } else {
            rows.add(new Row(
                    List.of(ks("q", "1"), ks("w", "2"), ks("e", "3"), ks("r", "4"), ks("t", "5")),
                    List.of(ks("y", "6"), ks("u", "7"), ks("i", "8"), ks("o", "9"), ks("p", "0"))));
            rows.add(new Row(
                    List.of(ks("a", "~"), ks("s", "!"), ks("d", "@"), ks("f", "#"), ks("g", "%")),
                    List.of(ks("g", "%"), ks("h", "\""), ks("j", "'"), ks("k", "*"), ks("l", "?"))));
            rows.add(new Row(
                    List.of(mod("Shift", "shift", Keysym.SHIFT_L, 1.6f),
                            ks("z", "("), ks("x", ")"), ks("c", "-"), ks("v", "_")),
                    List.of(ks("v", "_"), ks("b", ":"), ks("n", ";"), ks("m", "/"),
                            rep("⌫", Keysym.BACKSPACE, 1.6f))));
        }
        final Row firstKeyRow = rows.get(1);
        final List<Spec> tabRow = new ArrayList<>();
        tabRow.add(rep("Tab", Keysym.TAB, 1f));
        tabRow.addAll(firstKeyRow.left());
        rows.set(1, new Row(tabRow, firstKeyRow.right()));
        rows.add(new Row(
                List.of(mod("Ctrl", Keysym.CONTROL_L, 0.9f),
                        mod("Win", "windows", Keysym.SUPER_L, 0.75f),
                        mod("Alt", Keysym.ALT_L, 0.8f),
                        action(page == Page.SYMBOLS ? "ABC" : "符号", null, TOGGLE_SYMBOLS, 0.95f),
                        action(page == Page.NUMBERS ? "ABC" : "123", null, TOGGLE_NUMBERS, 0.8f),
                        new Spec(ExtensionKeyboard.Key.normal(",", ',', 0), 0.6f, "<", '<'),
                        k("Space", ' ', 1.2f)),
                List.of(k("Space", ' ', 3.15f), ks(".", ">"),
                        icon("Enter", "return", Keysym.RETURN, 1.45f))));
        return rows;
    }
}
