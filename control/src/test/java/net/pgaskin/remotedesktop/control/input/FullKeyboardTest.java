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

    private static void tap(FullKeyboard k, int id, String label, long t) {
        final float[] p = centre(k, label);
        assertTrue(k.claimTouch(id, p[0], p[1], t));
        k.claimEnded(id, p[0], p[1], t + 50);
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
        tap(k, 0, "Shift", 0);
        assertEquals(List.of("down " + Keysym.SHIFT_L), sink.events);
        tap(k, 0, "a", 200);
        assertTrue(sink.events.contains("down " + (int) 'a'));
        // Shift released after the letter it armed for.
        assertEquals("up " + (KeySink.ID_FULL_KEYBOARD + indexOf(k, "Shift")),
                sink.events.get(sink.events.size() - 1));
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
        assertTrue(sink.events.contains("down " + (int) 'a'));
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
        k.claimEnded(0, q[0], q[1] - 80, 100);
        assertEquals("down " + (int) '1', sink.events.get(0));
        sink.events.clear();
        tap(k, 0, "q", 200);
        assertEquals("down " + (int) 'q', sink.events.get(0));
        // Swipe up off a sends ~.
        sink.events.clear();
        final float[] a = centre(k, "a");
        assertTrue(k.claimTouch(0, a[0], a[1], 400));
        k.claimMoved(0, a[0], a[1] - 80, 450);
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
