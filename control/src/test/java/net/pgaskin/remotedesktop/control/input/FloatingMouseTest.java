// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.pgaskin.remotedesktop.control.harness.FakeScheduler;

import java.util.ArrayList;
import java.util.List;

/**
 * The floating virtual mouse: dragging the body moves body and cursor
 * together with the top-left corner on the arrow, off screen included.
 */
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
        return mouse(sink, new FakeScheduler());
    }

    private static FloatingMouse mouse(Sink sink, FakeScheduler clock) {
        final FloatingMouse m = new FloatingMouse(Config.improved(2f), sink, clock);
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
    public void keyboardResizePreservesTheMouseSize() {
        final FloatingMouse m = mouse(new Sink());
        final float width = m.windowRight() - m.windowLeft();
        final float height = m.windowBottom() - m.windowTop();

        m.setSurfaceSize(1200, 300, 1f, 1f, 2400);
        assertEquals(width, m.windowRight() - m.windowLeft(), 0.01f);
        assertEquals(height, m.windowBottom() - m.windowTop(), 0.01f);

        m.setSurfaceSize(1200, 2400, 1f, 1f, 2400);
        assertEquals(height, m.windowBottom() - m.windowTop(), 0.01f);
    }

    @Test
    public void bodyDragMovesBodyAndCursorTogetherAndTapClicksLeft() {
        final Sink sink = new Sink();
        final FloatingMouse m = mouse(sink);
        final float[] body = centre(m, FloatingMouse.Part.BODY);
        final float beforeX = m.windowLeft(), beforeY = m.windowTop();
        assertTrue(m.claimTouch(0, body[0], body[1], 0));
        m.claimMoved(0, body[0] + 50, body[1] + 25, 50);
        // The body and cursor both travel the same distance as the finger.
        assertEquals(List.of("move 50.0,25.0"), sink.events);
        assertEquals(beforeX + 50, m.windowLeft(), 0.01f);
        assertEquals(beforeY + 25, m.windowTop(), 0.01f);
        m.claimEnded(0, body[0] + 50, body[1] + 25, 100);
        assertEquals(List.of("move 50.0,25.0"), sink.events);

        sink.events.clear();
        final float[] body2 = centre(m, FloatingMouse.Part.BODY);
        assertTrue(m.claimTouch(0, body2[0], body2[1], 1000));
        m.claimEnded(0, body2[0], body2[1], 1100);
        assertEquals(List.of("down LEFT", "up LEFT"), sink.events);
    }

    @Test
    public void bodyDragsOffScreenAndPositionIsNotClamped() {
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
        // Top-left beyond the right/bottom edges: arrow at the far corner,
        // body off screen. Fractions above 1 survive as-is.
        m.setPosition(1.05f, 1.02f);
        assertEquals(1.05f, m.fractionX(), 0.001f);
        assertTrue(m.windowLeft() > 1200);
        assertTrue(m.windowTop() > 2400);
        m.setPosition(-0.1f, -0.05f);
        assertTrue(m.windowLeft() < 0);
        assertTrue(m.windowTop() < 0);

        // Dragging past the edge reports the off-screen fraction for
        // persistence instead of clamping it back inside.
        m.setPosition(0.9f, 0.9f);
        final float[] body = centre(m, FloatingMouse.Part.BODY);
        assertTrue(m.claimTouch(0, body[0], body[1], 0));
        m.claimMoved(0, body[0] + 200, body[1] + 300, 50);
        m.claimEnded(0, body[0] + 200, body[1] + 300, 100);
        assertTrue(m.fractionX() > 1f);
        assertTrue(m.fractionY() > 1f);
        assertEquals(m.fractionX(), moved[0], 0.001f);
        assertEquals(m.fractionY(), moved[1], 0.001f);
    }

    @Test
    public void syncTopLeftAlignsToCursorButNotWhileDragging() {
        final Sink sink = new Sink();
        final FloatingMouse m = mouse(sink);
        assertTrue(m.syncTopLeftTo(1200, 2400));
        assertEquals(1200, m.windowLeft(), 0.01f);
        assertEquals(2400, m.windowTop(), 0.01f);
        assertEquals(1f, m.fractionX(), 0.001f);

        m.setPosition(0.5f, 0.5f);
        final float[] body = centre(m, FloatingMouse.Part.BODY);
        assertTrue(m.claimTouch(0, body[0], body[1], 0));
        m.claimMoved(0, body[0] + 50, body[1], 50);
        assertTrue(m.bodyDragging());
        final float left = m.windowLeft();
        assertFalse(m.syncTopLeftTo(0, 0));
        assertEquals(left, m.windowLeft(), 0.01f);
        m.claimEnded(0, body[0] + 50, body[1], 100);
        assertFalse(m.bodyDragging());
    }

    @Test
    public void bodyLongPressClicksRightAndLiftAddsNothing() {
        final Sink sink = new Sink();
        final FakeScheduler clock = new FakeScheduler();
        final FloatingMouse m = mouse(sink, clock);
        final float[] body = centre(m, FloatingMouse.Part.BODY);
        assertTrue(m.claimTouch(0, body[0], body[1], 0));
        // Jitter under the drag threshold neither moves nor cancels it.
        m.claimMoved(0, body[0] + 4, body[1] + 4, 100);
        clock.advance(499);
        assertEquals(List.of(), sink.events);
        assertFalse(m.longPressRightActive());
        clock.advance(1);
        assertEquals(List.of("down RIGHT", "up RIGHT"), sink.events);
        assertTrue(m.longPressRightActive());
        m.claimEnded(0, body[0] + 4, body[1] + 4, 600);
        assertEquals(List.of("down RIGHT", "up RIGHT"), sink.events);
        assertFalse(m.longPressRightActive());
    }

    @Test
    public void bodyMoveBeforeLongPressCancelsRightAndMoves() {
        final Sink sink = new Sink();
        final FakeScheduler clock = new FakeScheduler();
        final FloatingMouse m = mouse(sink, clock);
        final float[] body = centre(m, FloatingMouse.Part.BODY);
        final float beforeX = m.windowLeft();
        assertTrue(m.claimTouch(0, body[0], body[1], 0));
        m.claimMoved(0, body[0] + 4, body[1] + 4, 100);
        assertEquals(List.of(), sink.events);
        // Crossing the threshold cancels the pending right click and emits
        // the travel accumulated since the finger landed.
        m.claimMoved(0, body[0] + 50, body[1] + 25, 200);
        assertEquals(List.of("move 50.0,25.0"), sink.events);
        assertEquals(beforeX + 50, m.windowLeft(), 0.01f);
        clock.advance(500);
        m.claimEnded(0, body[0] + 50, body[1] + 25, 700);
        assertEquals(List.of("move 50.0,25.0"), sink.events);
        assertFalse(m.longPressRightActive());
    }

    @Test
    public void buttonHoldDragsBodyWithButtonDownAndOutsideIsNotClaimed() {
        final Sink sink = new Sink();
        final FloatingMouse m = mouse(sink);
        assertFalse(m.claimTouch(9, 10, 10, 0));
        final float[] left = centre(m, FloatingMouse.Part.LEFT);
        final float beforeX = m.windowLeft();
        assertTrue(m.claimTouch(0, left[0], left[1], 0));
        assertEquals(Button.LEFT.mask(), m.heldMask());
        // Holding the button and dragging moves body+cursor with it down:
        // a drag-and-drop.
        m.claimMoved(0, left[0] + 50, left[1], 50);
        assertEquals(List.of("down LEFT", "move 50.0,0.0"), sink.events);
        assertEquals(beforeX + 50, m.windowLeft(), 0.01f);
        m.claimEnded(0, left[0] + 50, left[1], 100);
        assertEquals(List.of("down LEFT", "move 50.0,0.0", "up LEFT"), sink.events);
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
    public void wheelThumbFollowsDragClampsAndReturnsToCentre() {
        final FloatingMouse m = mouse(new Sink(), new FakeScheduler());
        final float[] wheel = centre(m, FloatingMouse.Part.WHEEL);
        assertTrue(m.claimTouch(0, wheel[0], wheel[1], 0));
        m.claimMoved(0, wheel[0], wheel[1] + 5, 20);
        assertEquals(5f, m.wheelThumbOffset(), 0.001f);
        m.claimMoved(0, wheel[0], wheel[1] + 150, 40);
        final float max = m.bounds(FloatingMouse.Part.WHEEL).height() / 4f;
        assertEquals(max, m.wheelThumbOffset(), 0.001f);
        m.claimMoved(0, wheel[0], wheel[1] + 144, 60);
        assertEquals(max - 6, m.wheelThumbOffset(), 0.001f);
        m.claimEnded(0, wheel[0], wheel[1] + 144, 80);
        assertEquals(0f, m.wheelThumbOffset(), 0.001f);

        assertTrue(m.claimTouch(1, wheel[0], wheel[1], 100));
        m.claimMoved(1, wheel[0], wheel[1] - 5, 120);
        assertEquals(-5f, m.wheelThumbOffset(), 0.001f);
        m.claimCancelled(140);
        assertEquals(0f, m.wheelThumbOffset(), 0.001f);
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
    public void touchScaleMapsMonitorCoordsToPhoneSurface() {
        final Sink sink = new Sink();
        final FloatingMouse m = new FloatingMouse(Config.improved(2f), sink, new FakeScheduler());
        // Phone 1200x2400, desktop view 3440x1440: touches arrive scaled.
        m.setSurfaceSize(1200, 2400, 3440f / 1200f, 1440f / 2400f);
        m.setPosition(0.5f, 0.5f);
        m.setVisible(true);
        final float[] body = centre(m, FloatingMouse.Part.BODY);
        assertTrue(m.claimTouch(0, body[0] * 3440f / 1200f, body[1] * 1440f / 2400f, 0));
        m.claimEnded(0, body[0] * 3440f / 1200f, body[1] * 1440f / 2400f, 100);
        assertEquals(List.of("down LEFT", "up LEFT"), sink.events);
    }
}
