// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** The floating virtual mouse: pad, buttons, wheel, drag, and claim scope. */
public class FloatingMouseTest {

    private static final class Sink implements MouseSink {
        final List<String> events = new ArrayList<>();

        @Override
        public void mouseMove(float dx, float dy) {
            events.add("move " + dx + "," + dy);
        }

        @Override
        public void mouseDown(int mask) {
            events.add("down " + Button.maskName(mask));
        }

        @Override
        public void mouseUp(int mask) {
            events.add("up " + Button.maskName(mask));
        }
    }

    private static FloatingMouse mouse(Sink sink) {
        final FloatingMouse m = new FloatingMouse(Config.improved(2f), sink);
        m.setSurfaceSize(1200, 2400, 1f, 1f);
        m.setPosition(0.5f, 0.5f);
        m.setVisible(true);
        return m;
    }

    private static float[] centre(FloatingMouse m, FloatingMouse.Part p) {
        final FloatingMouse.Bounds b = m.bounds(p);
        return new float[]{b.centreX(), b.centreY()};
    }

    @Test
    public void padDragMovesAndPadTapClicksLeft() {
        final Sink sink = new Sink();
        final FloatingMouse m = mouse(sink);
        final float[] pad = centre(m, FloatingMouse.Part.PAD);
        assertTrue(m.claimTouch(0, pad[0], pad[1], 0));
        m.claimMoved(0, pad[0] + 50, pad[1] + 25, 50);
        m.claimEnded(0, pad[0] + 50, pad[1] + 25, 100);
        assertEquals(List.of("move 80.0,40.0"), sink.events);

        sink.events.clear();
        assertTrue(m.claimTouch(0, pad[0], pad[1], 1000));
        m.claimEnded(0, pad[0], pad[1], 1100);
        assertEquals(List.of("down LEFT", "up LEFT"), sink.events);
    }

    @Test
    public void twoFingerPadTapClicksRight() {
        final Sink sink = new Sink();
        final FloatingMouse m = mouse(sink);
        final float[] pad = centre(m, FloatingMouse.Part.PAD);
        assertTrue(m.claimTouch(0, pad[0], pad[1], 0));
        assertTrue(m.claimTouch(1, pad[0] + 40, pad[1], 50));
        m.claimEnded(0, pad[0], pad[1], 120);
        m.claimEnded(1, pad[0] + 40, pad[1], 140);
        assertEquals(List.of("down RIGHT", "up RIGHT"), sink.events);
    }

    @Test
    public void buttonsHoldAndOutsideIsNotClaimed() {
        final Sink sink = new Sink();
        final FloatingMouse m = mouse(sink);
        assertFalse(m.claimTouch(9, 10, 10, 0));
        final float[] left = centre(m, FloatingMouse.Part.LEFT);
        assertTrue(m.claimTouch(0, left[0], left[1], 0));
        assertEquals(Button.LEFT.mask(), m.heldMask());
        m.claimEnded(0, left[0], left[1], 500);
        assertEquals(List.of("down LEFT", "up LEFT"), sink.events);
    }

    @Test
    public void wheelStripScrollsByTravel() {
        final Sink sink = new Sink();
        final FloatingMouse m = mouse(sink);
        final float[] wheel = centre(m, FloatingMouse.Part.WHEEL);
        assertTrue(m.claimTouch(0, wheel[0], wheel[1], 0));
        m.claimMoved(0, wheel[0], wheel[1] + 20, 50);
        m.claimEnded(0, wheel[0], wheel[1] + 20, 100);
        assertTrue(sink.events.contains("down WHEEL_DOWN"));
    }

    @Test
    public void wheelTapIsMiddleClickAndCornersAreOutsideTheSilhouette() {
        final Sink sink = new Sink();
        final FloatingMouse m = mouse(sink);
        final float[] wheel = centre(m, FloatingMouse.Part.WHEEL);
        assertTrue(m.claimTouch(0, wheel[0], wheel[1], 0));
        m.claimEnded(0, wheel[0], wheel[1], 100);
        assertEquals(List.of("down MIDDLE", "up MIDDLE"), sink.events);
        // The top corners are outside the mouse outline: not claimed, so
        // the desktop keeps those touches.
        assertFalse(m.insideShape(m.windowLeft() + 2, m.windowTop() + 2));
        assertFalse(m.claimTouch(1, m.windowLeft() + 2, m.windowTop() + 2, 0));
        assertTrue(m.insideShape(wheel[0], wheel[1]));
    }

    @Test
    public void handleDragsWindowAndReportsPosition() {
        final Sink sink = new Sink();
        final FloatingMouse m = mouse(sink);
        final float[] moved = new float[2];
        m.setListener(new FloatingMouse.Listener() {
            @Override
            public void floatingMouseChanged() {
            }

            @Override
            public void floatingMouseMoved(float x, float y) {
                moved[0] = x;
                moved[1] = y;
            }
        });
        final float[] handle = centre(m, FloatingMouse.Part.HANDLE);
        final float beforeX = m.windowLeft();
        assertTrue(m.claimTouch(0, handle[0] - 100, handle[1], 0));
        m.claimMoved(0, handle[0] - 40, handle[1] + 60, 50);
        m.claimEnded(0, handle[0] - 40, handle[1] + 60, 100);
        assertEquals(beforeX + 60, m.windowLeft(), 0.01f);
        assertTrue(moved[0] > 0.5f);
    }

    @Test
    public void touchScaleMapsMonitorCoordsToPhoneSurface() {
        final Sink sink = new Sink();
        final FloatingMouse m = new FloatingMouse(Config.improved(2f), sink);
        // Phone 1200x2400, desktop view 3440x1440: touches arrive scaled.
        m.setSurfaceSize(1200, 2400, 3440f / 1200f, 1440f / 2400f);
        m.setPosition(0.5f, 0.5f);
        m.setVisible(true);
        final float[] pad = centre(m, FloatingMouse.Part.PAD);
        assertTrue(m.claimTouch(0, pad[0] * 3440f / 1200f, pad[1] * 1440f / 2400f, 0));
        m.claimEnded(0, pad[0] * 3440f / 1200f, pad[1] * 1440f / 2400f, 100);
        assertEquals(List.of("down LEFT", "up LEFT"), sink.events);
    }
}
