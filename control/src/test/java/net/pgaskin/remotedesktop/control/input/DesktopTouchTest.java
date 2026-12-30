// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

import net.pgaskin.remotedesktop.control.harness.FakeScheduler;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class DesktopTouchTest {
    private static final class Fixture implements DesktopTouch.Target, MouseSink {
        boolean mouseOnly, recordTaps, relativeFallback, consumeTap;
        final Config config = Config.improved(1);
        final FakeScheduler scheduler = new FakeScheduler();
        final List<String> events = new ArrayList<>();
        final DesktopTouch touch = new DesktopTouch(config,
                new GestureRecognizer(config, this, null, scheduler),
                this, this, scheduler, 8, 500);
        final TouchRouter router = new TouchRouter(touch);

        @Override public boolean isDirect() { return !relativeFallback; }
        @Override public boolean movesPointer() { return mouseOnly; }

        @Override
        public void movePointer(float dx, float dy) {
            events.add("move " + dx + " " + dy);
        }
        @Override public boolean tapControl(float x, float y) { return consumeTap; }

        @Override
        public void desktopTapped() {
            if (recordTaps) {
                events.add("desktop tapped");
            }
        }

        @Override
        public boolean pointAt(float x, float y, boolean clamp) {
            events.add(mouseOnly ? "point at cursor" : "point " + x + " " + y);
            return true;
        }

        @Override
        public void transform(float oldX, float oldY, float x, float y, float factor) {
            events.add("transform " + oldX + " " + oldY + " " + x + " " + y + " " + factor);
        }

        @Override public void mouseMove(float x, float y) {}
        @Override public void mouseDown(int mask) { events.add("down " + mask); }
        @Override public void mouseUp(int mask) { events.add("up " + mask); }

        void frame(TouchFrame.Action action, int index, float... positions) {
            final TouchFrame frame = new TouchFrame();
            frame.set(action, index, scheduler.now());
            for (int i = 0; i < positions.length; i += 2) {
                frame.add(i / 2, positions[i], positions[i + 1]);
            }
            router.handle(frame);
        }
    }

    @Test
    public void localMouseOnlyReachesControlsThatClaimTheClick() {
        final Fixture f = new Fixture();
        f.router.addClaim(new TouchRouter.Claim() {
            @Override public boolean claimTouch(int id, float x, float y, long t) {
                return x < 100;
            }
            @Override public void claimMoved(int id, float x, float y, long t) {
                f.events.add("control drag");
            }
            @Override public void claimEnded(int id, float x, float y, long t) {
                f.events.add("control release");
            }
            @Override public void claimCancelled(long t) {}
        });
        final TouchFrame frame = new TouchFrame();
        frame.set(TouchFrame.Action.DOWN, 0, 0);
        frame.add(0, 150, 50);
        assertEquals(false, f.router.handle(frame, true));
        frame.set(TouchFrame.Action.DOWN, 0, 1);
        frame.add(0, 50, 50);
        assertEquals(true, f.router.handle(frame, true));
        frame.set(TouchFrame.Action.MOVE, 0, 2);
        frame.add(0, 150, 50);
        f.router.handle(frame, true);
        frame.set(TouchFrame.Action.UP, 0, 3);
        frame.add(0, 150, 50);
        f.router.handle(frame, true);
        assertEquals(List.of("control drag", "control release"), f.events);
    }

    @Test
    public void tapAndDragUseDesktopCoordinatesAndReleaseTheButton() {
        final Fixture f = new Fixture();
        f.frame(TouchFrame.Action.DOWN, 0, 80, 90);
        f.frame(TouchFrame.Action.UP, 0, 80, 90);
        f.frame(TouchFrame.Action.DOWN, 0, 50, 60);
        f.frame(TouchFrame.Action.MOVE, 0, 100, 110);
        f.router.cancel(1);
        f.scheduler.advance(1000);

        final int left = Button.LEFT.mask();
        assertEquals(List.of("point 80.0 90.0", "down " + left, "up " + left,
                "point 50.0 60.0", "down " + left, "point 100.0 110.0", "up " + left), f.events);
    }

    @Test
    public void desktopTapNotifiesAfterClickAcrossInputModes() {
        final int left = Button.LEFT.mask();
        final Fixture f = new Fixture();
        f.recordTaps = true;

        f.frame(TouchFrame.Action.DOWN, 0, 50, 60);
        f.frame(TouchFrame.Action.UP, 0, 50, 60);
        assertEquals(List.of("point 50.0 60.0", "down " + left, "up " + left, "desktop tapped"), f.events);

        f.events.clear();
        f.consumeTap = true;
        f.frame(TouchFrame.Action.DOWN, 0, 50, 60);
        f.frame(TouchFrame.Action.UP, 0, 50, 60);
        assertEquals(List.of(), f.events);

        f.relativeFallback = true;
        f.frame(TouchFrame.Action.DOWN, 0, 50, 60);
        f.frame(TouchFrame.Action.UP, 0, 50, 60);
        assertEquals(List.of("down " + left, "desktop tapped"), f.events);
    }

    @Test
    public void mouseModeClicksAtTheCursorAndDragDoesNotClick() {
        final Fixture f = new Fixture();
        f.mouseOnly = true;
        f.frame(TouchFrame.Action.DOWN, 0, 40, 50);
        f.frame(TouchFrame.Action.MOVE, 0, 65, 80);
        f.frame(TouchFrame.Action.UP, 0, 70, 80);
        f.frame(TouchFrame.Action.DOWN, 0, 200, 100);
        f.frame(TouchFrame.Action.UP, 0, 200, 100);

        f.frame(TouchFrame.Action.DOWN, 0, 200, 100);
        f.scheduler.advance(600);
        f.frame(TouchFrame.Action.MOVE, 0, 220, 100);
        f.frame(TouchFrame.Action.UP, 0, 220, 100);

        final int left = Button.LEFT.mask(), right = Button.RIGHT.mask();
        assertEquals(List.of("move 25.0 30.0", "move 5.0 0.0",
                "point at cursor", "down " + left, "up " + left,
                "point at cursor", "down " + right, "up " + right, "move 20.0 0.0"), f.events);
    }

    @Test
    public void panIgnoresSpacingChangesAndTheNextGestureCanPinch() {
        final Fixture f = new Fixture();
        f.mouseOnly = true;
        f.frame(TouchFrame.Action.DOWN, 0, 50, 50);
        f.frame(TouchFrame.Action.DOWN, 1, 50, 50, 150, 50);
        f.frame(TouchFrame.Action.MOVE, 0, 70, 80, 170, 80);
        f.frame(TouchFrame.Action.MOVE, 0, 25, 100, 225, 100);
        f.frame(TouchFrame.Action.UP, 1, 25, 100, 225, 100);
        f.frame(TouchFrame.Action.UP, 0, 25, 100);

        f.frame(TouchFrame.Action.DOWN, 0, 50, 50);
        f.frame(TouchFrame.Action.DOWN, 1, 50, 50, 150, 50);
        f.frame(TouchFrame.Action.MOVE, 0, 25, 50, 175, 50);
        f.frame(TouchFrame.Action.UP, 1, 25, 50, 175, 50);
        f.frame(TouchFrame.Action.UP, 0, 25, 50);

        assertEquals(List.of("transform 100.0 50.0 120.0 80.0 1.0",
                "transform 120.0 80.0 125.0 100.0 1.0",
                "transform 100.0 50.0 100.0 50.0 1.5"), f.events);
    }

    @Test
    public void verticalSwipePansEvenWhenTouchesNormallyMoveThePointer() {
        final Fixture f = new Fixture();
        f.mouseOnly = true;
        f.frame(TouchFrame.Action.DOWN, 0, 50, 50);
        f.frame(TouchFrame.Action.DOWN, 1, 50, 50, 150, 50);
        f.frame(TouchFrame.Action.MOVE, 0, 50, 70, 150, 70);
        f.frame(TouchFrame.Action.MOVE, 0, 25, 90, 175, 90);
        f.frame(TouchFrame.Action.MOVE, 0, 25, 70, 175, 70);
        f.frame(TouchFrame.Action.UP, 1, 25, 70, 175, 70);
        f.frame(TouchFrame.Action.UP, 0, 25, 70);

        assertEquals(List.of("transform 100.0 50.0 100.0 70.0 1.0",
                "transform 100.0 70.0 100.0 90.0 1.0",
                "transform 100.0 90.0 100.0 70.0 1.0"), f.events);
    }

    @Test
    public void threeFingerSwipeScrollsOnBothAxesAndStopsWhenAFingerLifts() {
        final Fixture f = new Fixture();
        f.config.wheelStepPx = 20;
        f.config.naturalScrolling = false;
        f.frame(TouchFrame.Action.DOWN, 0, 50, 50);
        f.frame(TouchFrame.Action.DOWN, 1, 50, 50, 150, 50);
        f.frame(TouchFrame.Action.DOWN, 2, 50, 50, 150, 50, 250, 50);
        f.frame(TouchFrame.Action.MOVE, 0, 70, 70, 170, 70, 270, 70);
        f.frame(TouchFrame.Action.MOVE, 0, 50, 50, 150, 50, 250, 50);
        f.frame(TouchFrame.Action.UP, 2, 50, 50, 150, 50, 250, 50);
        f.frame(TouchFrame.Action.MOVE, 0, 70, 70, 170, 70);
        f.frame(TouchFrame.Action.UP, 1, 70, 70, 170, 70);
        f.frame(TouchFrame.Action.UP, 0, 70, 70);

        final int down = Button.WHEEL_DOWN.mask(), right = Button.WHEEL_RIGHT.mask();
        final int up = Button.WHEEL_UP.mask(), left = Button.WHEEL_LEFT.mask();
        assertEquals(List.of("down " + down, "up " + down, "down " + right, "up " + right,
                "down " + up, "up " + up, "down " + left, "up " + left), f.events);
    }

    @Test
    public void twoFingerTapCancelsLongPressAndRightClicksAtMidpoint() {
        final Fixture f = new Fixture();
        f.frame(TouchFrame.Action.DOWN, 0, 50, 50);
        f.frame(TouchFrame.Action.DOWN, 1, 50, 50, 150, 50);
        f.scheduler.advance(600);
        f.frame(TouchFrame.Action.UP, 1, 50, 50, 150, 50);
        f.frame(TouchFrame.Action.UP, 0, 50, 50);

        final int right = Button.RIGHT.mask();
        assertEquals(List.of("point 100.0 50.0", "down " + right, "up " + right), f.events);
    }
}
