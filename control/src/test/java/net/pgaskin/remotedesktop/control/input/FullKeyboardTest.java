// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.pgaskin.remotedesktop.control.harness.FakeScheduler;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** The built-in full keyboard: letters go straight to the far end. */
public class FullKeyboardTest {

    private static final class Sink implements KeySink {
        final List<String> events = new ArrayList<>();

        @Override
        public void keyDown(int keysym, int keyId) {
            events.add("down " + keysym);
        }

        @Override
        public void keyUp(int keyId) {
            events.add("up " + keyId);
        }
    }

    private static FullKeyboard keyboard(Sink sink) {
        final FullKeyboard k = new FullKeyboard(
                Config.improved(2f), sink, new FakeScheduler());
        k.setSurfaceSize(1400, 2400, 1f, 1f);
        k.setVisible(true);
        return k;
    }

    private static float[] centre(FullKeyboard k, String label) {
        for (FullKeyboard.Bounds b : k.keys()) {
            if (b.key().label().equals(label)) {
                return new float[]{b.centreX(), b.centreY()};
            }
        }
        throw new AssertionError("no key " + label);
    }

    private static String display(FullKeyboard k, String label) {
        return k.keys().stream().filter(b -> b.key().label().equals(label)).findFirst()
                .map(b -> k.displayLabel(b.key())).orElseThrow();
    }

    private static void tap(FullKeyboard k, int id, String label, long t) {
        final float[] p = centre(k, label);
        assertTrue(k.claimTouch(id, p[0], p[1], t));
        k.claimEnded(id, p[0], p[1], t + 50);
    }

    @Test
    public void shortcutStripTouchesTheLetterRowsAndSendsNavigationKeys() {
        final Sink sink = new Sink();
        final FullKeyboard k = keyboard(sink);
        final var shortcut = k.keys().getFirst();
        final var letter = k.keys().stream().filter(b -> b.key().label().equals("q")).findFirst().orElseThrow();
        assertEquals("Esc", shortcut.key().label());
        assertTrue(k.keys().stream().filter(b -> b.top() == shortcut.top())
                .noneMatch(b -> b.key().keysym() == Keysym.SHIFT_R
                        || b.key().keysym() == Keysym.SHIFT_L
                        || b.key().keysym() == Keysym.BACKSPACE || b.key().keysym() == Keysym.RETURN));
        assertTrue(centre(k, "Home")[0] > 700);
        assertTrue(centre(k, "End")[0] > centre(k, "Home")[0]);
        assertTrue(centre(k, "←")[0] > centre(k, "End")[0]);
        assertEquals(shortcut.bottom(), letter.top(), 0.001f);
        assertEquals(72f * FullKeyboard.SHORTCUT_SCALE, shortcut.height(), 0.001f);
        tap(k, 0, "Home", 0);
        tap(k, 0, "↓", 200);
        assertTrue(sink.events.contains("down " + Keysym.HOME));
        assertTrue(sink.events.contains("down " + Keysym.DOWN));
    }

    @Test
    public void lettersAndSpaceSendKeysymsDirectly() {
        final Sink sink = new Sink();
        final FullKeyboard k = keyboard(sink);
        tap(k, 0, "n", 0);
        tap(k, 0, "i", 200);
        tap(k, 0, "Space", 400);
        assertEquals(List.of(
                "down " + (int) 'n', "up " + (KeySink.ID_FULL_KEYBOARD + indexOf(k, "n")),
                "down " + (int) 'i', "up " + (KeySink.ID_FULL_KEYBOARD + indexOf(k, "i")),
                "down " + (int) ' ', "up " + (KeySink.ID_FULL_KEYBOARD + indexOf(k, "Space"))),
                sink.events);
    }

    private static int indexOf(FullKeyboard k, String label) {
        int i = 0;
        for (FullKeyboard.Bounds b : k.keys()) {
            if (b.key().label().equals(label)) {
                return i;
            }
            i++;
        }
        return -1;
    }

    @Test
    public void armedShiftAppliesToOneLetterThenReleases() {
        final Sink sink = new Sink();
        final FullKeyboard k = keyboard(sink);
        assertEquals("a", display(k, "a"));
        tap(k, 0, "Shift", 0);
        assertEquals("A", display(k, "a"));
        assertEquals(List.of("down " + Keysym.SHIFT_L), sink.events);
        tap(k, 0, "a", 200);
        assertTrue(sink.events.contains("down " + (int) 'A'));
        // Shift released after the letter it armed for.
        assertEquals("up " + (KeySink.ID_FULL_KEYBOARD + indexOf(k, "Shift")),
                sink.events.get(sink.events.size() - 1));
        assertEquals("a", display(k, "a"));
    }

    @Test
    public void heldShiftWithSecondFingerTypesCapitalChord() {
        final Sink sink = new Sink();
        final FullKeyboard k = keyboard(sink);
        final float[] shift = centre(k, "Shift");
        assertTrue(k.claimTouch(0, shift[0], shift[1], 0));
        tap(k, 1, "a", 100);
        k.claimEnded(0, shift[0], shift[1], 300);
        assertEquals("down " + Keysym.SHIFT_L, sink.events.get(0));
        assertTrue(sink.events.contains("down " + (int) 'A'));
    }

    @Test
    public void lockedAndExternalShiftMatchTheRenderedCaseAndOutput() {
        final Sink sink = new Sink();
        final FullKeyboard k = keyboard(sink);
        tap(k, 0, "Shift", 0);
        tap(k, 0, "Shift", 100);
        tap(k, 0, "a", 250);
        assertEquals("A", display(k, "a"));
        assertTrue(sink.events.contains("down " + (int) 'A'));
        tap(k, 0, "Shift", 1000);
        assertEquals("a", display(k, "a"));
        k.setExternalShiftHeld(true);
        assertEquals("A", display(k, "a"));
        sink.events.clear();
        tap(k, 0, "a", 1300);
        assertEquals("down " + (int) 'A', sink.events.getFirst());
        k.setExternalShiftHeld(false);
        assertEquals("a", display(k, "a"));
    }

    @Test
    public void splitLayoutHasStaggeredRowsAndNumberPageWithoutLanguageSwitch() {
        final Sink sink = new Sink();
        final FullKeyboard k = keyboard(sink);
        assertTrue(centre(k, "a")[0] > centre(k, "q")[0]);
        assertTrue(centre(k, "p")[0] > centre(k, "l")[0]);
        assertTrue(k.keys().stream().noneMatch(b -> b.key().label().equals("中/英")));
        assertEquals(2, k.keys().stream().filter(b -> b.key().label().equals("Space")).count());
        final var rightSpace = k.keys().stream().filter(b -> b.key().label().equals("Space"))
                .reduce((left, right) -> right).orElseThrow();
        assertTrue(rightSpace.centreX() < centre(k, ",")[0]);
        assertTrue(centre(k, ",")[0] < centre(k, ".")[0]);
        tap(k, 0, "123", 0);
        assertTrue(sink.events.isEmpty());
        tap(k, 0, "1", 200);
        assertEquals("down " + (int) '1', sink.events.getFirst());
        tap(k, 0, "ABC", 400);
        assertEquals("q", display(k, "q"));
        final var symbols = k.keys().stream().filter(b -> b.key().label().equals("符号"))
                .findFirst().orElseThrow();
        assertTrue(centre(k, "Ctrl")[0] < symbols.centreX());
        assertEquals(centre(k, "Ctrl")[1], centre(k, "Win")[1], 0.001f);
        assertEquals(centre(k, "Win")[1], centre(k, "Alt")[1], 0.001f);
        assertTrue(centre(k, "Ctrl")[0] < centre(k, "Win")[0]);
        assertTrue(centre(k, "Win")[0] < centre(k, "Alt")[0]);
        sink.events.clear();
        tap(k, 0, "符号", 600);
        assertTrue(sink.events.isEmpty());
        tap(k, 0, "+", 800);
        assertEquals("down " + (int) '+', sink.events.getFirst());
        tap(k, 0, "ABC", 1000);
        assertEquals("q", display(k, "q"));
    }

    @Test
    public void splitKeypadFillsTheOuterEdgesAndScalesBothDimensions() {
        final FullKeyboard k = keyboard(new Sink());
        final var q = k.keys().stream().filter(b -> b.key().label().equals("q")).findFirst().orElseThrow();
        final var tab = k.keys().stream().filter(b -> b.key().label().equals("Tab")).findFirst().orElseThrow();
        final var p = k.keys().stream().filter(b -> b.key().label().equals("p")).findFirst().orElseThrow();
        final float previousGap = 1400 * 0.18f;
        final float previousHalf = (1400 - previousGap) / 2f - 1400 * 0.042f;
        assertEquals(1400 * 0.09f, k.gapPx(), 0.001f);
        assertEquals(0f, tab.left(), 0.001f);
        assertEquals(q.left(), tab.right(), 0.001f);
        assertEquals(q.top(), tab.top(), 0.001f);
        assertEquals(1400f, p.right(), 0.001f);
        assertTrue(q.width() > (1400 - previousGap) / 2f / 5.6f);
        assertEquals(q.width() / (previousHalf / 5.6f), q.height() / 100f, 0.001f);
        assertTrue(k.claimTouch(0, 1, q.centreY(), 0));
        k.claimEnded(0, 1, q.centreY(), 50);
        assertTrue(k.claimTouch(0, 1399, p.centreY(), 100));
    }

    @Test
    public void splitGapIsNotClaimedAndSwipeUpSendsSmallPrint() {
        final Sink sink = new Sink();
        final FullKeyboard k = keyboard(sink);
        // Centre of the surface at keyboard height is the thumb gap.
        float gapY = 0;
        for (FullKeyboard.Bounds b : k.keys()) {
            gapY = Math.max(gapY, b.centreY());
        }
        assertFalse(k.claimTouch(0, 700, gapY, 0));
        // Swipe up off q sends 1; a plain tap still sends q.
        final float[] q = centre(k, "q");
        assertTrue(k.claimTouch(0, q[0], q[1], 0));
        k.claimMoved(0, q[0], q[1] - 80, 50);
        assertTrue(sink.events.isEmpty());
        k.claimEnded(0, q[0], q[1] - 80, 100);
        assertEquals("down " + (int) '1', sink.events.get(0));
        sink.events.clear();
        tap(k, 0, "q", 200);
        assertEquals("down " + (int) 'q', sink.events.get(0));
        // Swipe up off a sends ~.
        sink.events.clear();
        final float[] a = centre(k, "a");
        assertTrue(k.claimTouch(0, a[0], a[1], 400));
        k.claimEnded(0, a[0], a[1] - 80, 500);
        assertEquals("down " + (int) '~', sink.events.get(0));
    }

    @Test
    public void aboveKeyboardIsNotClaimedAndHidingReleasesModifiers() {
        final Sink sink = new Sink();
        final FullKeyboard k = keyboard(sink);
        assertFalse(k.claimTouch(0, 700, 100, 0));
        tap(k, 0, "Ctrl", 0);
        k.setVisible(false);
        assertEquals("up " + (KeySink.ID_FULL_KEYBOARD + indexOf(k, "Ctrl")),
                sink.events.get(sink.events.size() - 1));
    }
}
