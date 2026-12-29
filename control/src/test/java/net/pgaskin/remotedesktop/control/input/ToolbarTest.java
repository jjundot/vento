// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import net.pgaskin.remotedesktop.control.harness.FakeScheduler;
import net.pgaskin.remotedesktop.control.harness.Harness;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * The toolbar: six buttons and a grip on the left edge of the harness's
 * 2400×1080 view at density 2.625, so a button is 115.5 px (44 dp) square, the
 * grip is 63 px (24 dp), and the whole column is 288 dp. It starts collapsed
 * to a 12×64 dp handle, so most tests expand it first ({@link #bar()}); the
 * collapsed ones use {@link #collapsed()}.
 */
public class ToolbarTest {

    /** The toolbar expanded, as a tap on its handle leaves it. */
    private static Harness bar() {
        final Harness h = collapsed();
        h.toolbar.setExpanded(true);
        return h;
    }

    /** The toolbar as a session starts it: visible, collapsed to the handle. */
    private static Harness collapsed() {
        return Harness.improved().withToolbar().reset();
    }

    /** The middle of the {@code i}th button. */
    private static float[] button(Harness h, int i) {
        final Toolbar.Bounds b = h.toolbar.items().get(i);
        return new float[]{b.centreX(), b.centreY()};
    }

    @Test
    public void floatingShortcutsStayVisibleAndDragInBothDirections() {
        final FakeScheduler clock = new FakeScheduler();
        final Toolbar toolbar = new Toolbar(Config.improved(1), clock, true);
        toolbar.setViewSize(400, 600);
        toolbar.setItems(List.of(new Toolbar.Item("mouse", "mouse"),
                new Toolbar.Item("keyboard", "keyboard"), new Toolbar.Item("menu", "menu")));
        toolbar.setVisible(true);
        final List<String> actions = new ArrayList<>();
        final List<Float> saved = new ArrayList<>();
        toolbar.setListener(new Toolbar.Listener() {
            @Override public void toolbarChanged() {}

            @Override public void toolbarAction(String name) {
                actions.add(name);
            }

            @Override public void toolbarMoved(float x, float y) {
                saved.add(x);
                saved.add(y);
            }
        });

        assertEquals(3, toolbar.items().size());
        assertEquals(200f, toolbar.items().get(1).centreX(), 0.001f);
        assertEquals(300f, toolbar.items().get(1).centreY(), 0.001f);
        assertTrue(toolbar.claimTouch(0, 200, 300, 0));
        toolbar.claimMoved(0, 250, 230, 0);
        toolbar.claimEnded(0, 250, 230, 0);
        assertTrue(actions.isEmpty());
        assertEquals(2, saved.size());
        assertEquals(250f, toolbar.items().get(1).centreX(), 0.001f);
        assertEquals(230f, toolbar.items().get(1).centreY(), 0.001f);

        final Toolbar.Bounds menu = toolbar.items().get(2);
        assertTrue(toolbar.claimTouch(0, menu.centreX(), menu.centreY(), 1));
        toolbar.claimEnded(0, menu.centreX(), menu.centreY(), 1);
        assertEquals(List.of("menu"), actions);
        clock.advance(60_000);
        assertFalse(toolbar.expanded());
        assertEquals(3, toolbar.items().size());
        assertEquals(250f, toolbar.items().get(1).centreX(), 0.001f);
    }

    @Test
    public void bottomDockUsesOnlyTheCurrentBottomInset() {
        final Toolbar toolbar = new Toolbar(Config.improved(1), new FakeScheduler(), true);
        toolbar.setItems(List.of(new Toolbar.Item("menu", "menu")));
        toolbar.setViewSize(400, 600);
        toolbar.setPosition(0.5f, 1f);

        assertEquals(600f, toolbar.bottom(), 0.001f);
        toolbar.setInsets(0, 0, 0, 120);
        assertEquals(480f, toolbar.bottom(), 0.001f);
        toolbar.setInsets(0, 0, 0, 0);
        assertEquals(600f, toolbar.bottom(), 0.001f);
    }

    // ---- the buttons -------------------------------------------------------

    @Test
    public void theColumnIsSixButtonsAndAGripOnTheLeftEdge() {
        final Harness h = bar();
        assertEquals(6, h.toolbar.items().size());
        assertEquals(0f, h.toolbar.left(), 0.01f);
        assertEquals(h.cfg.dp(44), h.toolbar.right(), 0.01f);
        assertEquals(h.cfg.dp(288), h.toolbar.bottom() - h.toolbar.top(), 0.01f);
        for (int i = 0; i < 6; i++) {
            final Toolbar.Bounds b = h.toolbar.items().get(i);
            assertEquals(h.cfg.dp(44), b.height(), 0.01f);
            assertEquals(h.cfg.dp(44), b.width(), 0.01f);
        }
        final Toolbar.Bounds grip = h.toolbar.grip();
        assertNotNull(grip);
        assertEquals("the grip is under the buttons",
                h.toolbar.items().get(5).bottom(), grip.top(), 0.01f);
    }

    /**
     * No disconnect button: ending the session belongs to the host's back
     * gesture, panel and tap region, not to a tap on this column.
     */
    @Test
    public void theStandardColumnHasNoDisconnect() {
        assertEquals(
                List.of(TapRegions.INFORMATION, TapRegions.KEYBOARD, TapRegions.MOUSE,
                        TapRegions.FLOATING_MOUSE, TapRegions.FULL_KEYBOARD,
                        TapRegions.SWITCH_WINDOW),
                Toolbar.standard().stream().map(Toolbar.Item::name).toList());
    }

    /**
     * A button fires on release, as the extension row's keys do: a press that
     * turns out to be a drag has to be able to change its mind.
     */
    @Test
    public void aButtonFiresOnRelease() {
        final Harness h = bar();
        final float[] p = button(h, 0);
        h.down(0, p[0], p[1]);
        assertEquals(List.of(), h.toolbarTaps);
        h.up(0);
        assertEquals(List.of("toolbar information"), h.toolbarTaps);
    }

    /** ... and only if the lift is still on the button it started on. */
    @Test
    public void aLiftSomewhereElseAbandonsThePress() {
        final Harness h = bar();
        final float[] a = button(h, 0);
        final float[] b = button(h, 1);
        h.down(0, a[0], a[1]);
        h.up(0, b[0], b[1]);
        assertEquals(List.of(), h.toolbarTaps);
    }

    /** A pointer on the column never reaches the gesture layer behind it. */
    @Test
    public void aTouchOnTheColumnIsClaimed() {
        final Harness h = bar();
        final float[] p = button(h, 1);
        h.down(0, p[0], p[1]).up(0);
        assertEquals(List.of(), h.mouse);
        assertEquals(List.of("toolbar keyboard"), h.toolbarTaps);
    }

    /** Beside it is the desktop, and a tap there is a click as it always was. */
    @Test
    public void aTouchBesideTheColumnIsNot() {
        final Harness h = bar();
        final float[] p = button(h, 0);
        h.down(0, h.toolbar.right() + 10, p[1]).up(0);
        assertEquals(List.of(), h.toolbarTaps);
        assertFalse(h.mouse.isEmpty());
    }

    /** A second finger on it is claimed so it cannot reach the pad, then ignored. */
    @Test
    public void aSecondFingerIsClaimedAndIgnored() {
        final Harness h = bar();
        final float[] a = button(h, 0);
        final float[] b = button(h, 1);
        h.down(0, a[0], a[1]);
        h.down(1, b[0], b[1]);
        h.up(1);
        h.up(0);
        assertEquals(List.of("toolbar information"), h.toolbarTaps);
        assertEquals(List.of(), h.mouse);
    }

    @Test
    public void aCancelLetsGoOfEverything() {
        final Harness h = bar();
        final float[] p = button(h, 0);
        h.down(0, p[0], p[1]);
        h.cancel();
        assertFalse(h.toolbar.touched());
        assertNull(h.toolbar.pressedItem());
        assertEquals(List.of(), h.toolbarTaps);
    }

    // ---- the drag ----------------------------------------------------------

    /**
     * The grip is a hint rather than a requirement: a pointer that lands on a
     * button and travels drags the column too, and gives up on the button.
     */
    @Test
    public void aDragPastTheSlopAbandonsThePressAndMovesTheColumn() {
        final Harness h = bar();
        final float[] p = button(h, 0);
        final float was = h.toolbar.top();
        h.down(0, p[0], p[1]);
        h.move(0, p[0], p[1] + h.cfg.toolbarDragSlopPx + 5);
        assertTrue(h.toolbar.dragging());
        assertNull(h.toolbar.pressedItem());
        h.move(0, p[0], p[1] + 200);
        h.up(0, p[0], p[1] + 200);
        assertEquals(was + 200, h.toolbar.top(), 1.0f);
        assertEquals("the move is reported, the button is not",
                1, h.toolbarTaps.size());
        assertTrue(h.toolbarTaps.get(0).startsWith("toolbar moved"));
    }

    /** Inside the slop it is still a press. */
    @Test
    public void aTwitchIsStillAPress() {
        final Harness h = bar();
        final float[] p = button(h, 0);
        h.down(0, p[0], p[1]);
        h.move(0, p[0], p[1] + h.cfg.toolbarDragSlopPx - 1);
        h.up(0, p[0], p[1] + h.cfg.toolbarDragSlopPx - 1);
        assertEquals(List.of("toolbar information"), h.toolbarTaps);
    }

    /** A pointer on the grip is dragging from the first pixel. */
    @Test
    public void aTouchOnTheGripDragsAtOnce() {
        final Harness h = bar();
        final Toolbar.Bounds g = h.toolbar.grip();
        h.down(0, g.centreX(), g.centreY());
        assertTrue(h.toolbar.dragging());
        h.up(0);
        assertEquals(1, h.toolbarTaps.size());
    }

    @Test
    public void theColumnClampsAtBothEndsOfItsBand() {
        final Harness h = bar();
        final Toolbar.Bounds g = h.toolbar.grip();
        h.down(0, g.centreX(), g.centreY());
        h.move(0, g.centreX(), -5000);
        assertEquals(0f, h.toolbar.top(), 0.01f);
        assertEquals(0f, h.toolbar.position(), 0.001f);
        h.move(0, g.centreX(), 5000);
        assertEquals(h.viewH, h.toolbar.bottom(), 0.01f);
        assertEquals(1f, h.toolbar.position(), 0.001f);
        h.up(0);
    }

    /**
     * The band it may be dragged in is bounded by what the keyboard
     * <em>occupies</em>, since the two are both drawn over the desktop and the
     * column must not end up under the key row.
     */
    @Test
    public void theKeyboardTakesTheBottomOfTheBand() {
        final Harness h = bar();
        // 100 dp, not 200: six buttons and a grip are 244 dp, and the band
        // left by a 200 dp keyboard on this 1080 px view is shorter than the
        // column, which then clamps to the top instead of the band's bottom.
        final float keyboard = h.cfg.dp(100);
        h.toolbar.setInsets(0, 0, keyboard);
        h.toolbar.setPosition(1f);
        assertEquals(h.viewH - keyboard, h.toolbar.bottom(), 0.01f);
    }

    /** The position is a fraction of that band, so a rotation keeps it sensible. */
    @Test
    public void thePositionRoundTripsThroughItsFraction() {
        final Harness h = bar();
        h.toolbar.setPosition(0.25f);
        final float top = h.toolbar.top();
        h.toolbar.setViewSize(h.viewH, h.viewW);   // a rotation
        h.toolbar.setViewSize(h.viewW, h.viewH);
        assertEquals(0.25f, h.toolbar.position(), 0.001f);
        assertEquals(top, h.toolbar.top(), 0.01f);
    }

    /** A band with no room in it puts the column at the top rather than nowhere. */
    @Test
    public void aBandWithNoRoomClampsToTheTop() {
        final Harness h = bar();
        h.toolbar.setInsets(0, 0, h.viewH);
        h.toolbar.setPosition(1f);
        assertEquals(0f, h.toolbar.top(), 0.01f);
    }

    // ---- the item list is the caller's -------------------------------------

    /**
     * A shorter list is how a view-only session offers information alone rather
     * than greyed buttons, and a single item checks that nothing assumes six.
     */
    @Test
    public void aListOfOneWorks() {
        final Harness h = Harness.improved()
                .withToolbar(List.of(new Toolbar.Item("information", "info"))).reset();
        h.toolbar.setExpanded(true);
        assertEquals(1, h.toolbar.items().size());
        assertEquals(h.cfg.dp(44) + h.cfg.dp(24),
                h.toolbar.bottom() - h.toolbar.top(), 0.01f);
        final float[] p = button(h, 0);
        h.down(0, p[0], p[1]).up(0);
        assertEquals(List.of("toolbar information"), h.toolbarTaps);
    }

    /** Hidden, it claims nothing: the touch belongs to the desktop again. */
    @Test
    public void aHiddenColumnClaimsNothing() {
        final Harness h = bar();
        final float[] p = button(h, 0);
        final Toolbar.Bounds handle = h.toolbar.handle();
        h.toolbar.setVisible(false);
        h.down(0, p[0], p[1]).up(0);
        assertEquals(List.of(), h.toolbarTaps);
        assertFalse(h.mouse.isEmpty());
        h.reset();
        h.down(0, handle.centreX(), handle.centreY()).up(0);
        assertEquals("nor does its handle", List.of(), h.toolbarTaps);
        assertFalse(h.mouse.isEmpty());
        assertFalse(h.toolbar.expanded());
    }

    // ---- collapsed to the handle -------------------------------------------

    /** Visible but collapsed: a 12×64 dp handle centred on the column. */
    @Test
    public void itStartsCollapsedToAHandleOnTheLeftEdge() {
        final Harness h = collapsed();
        assertTrue(h.toolbar.visible());
        assertFalse(h.toolbar.expanded());
        final Toolbar.Bounds handle = h.toolbar.handle();
        assertNotNull(handle);
        assertEquals(0f, handle.left(), 0.01f);
        assertEquals(h.cfg.dp(12), handle.width(), 0.01f);
        assertEquals(h.cfg.dp(64), handle.height(), 0.01f);
        assertEquals("centred on the column it summons",
                (h.toolbar.top() + h.toolbar.bottom()) / 2f, handle.centreY(), 0.01f);
    }

    /** A tap on the handle expands the column, and clicks nothing behind it. */
    @Test
    public void tappingTheHandleExpandsTheColumn() {
        final Harness h = collapsed();
        final Toolbar.Bounds handle = h.toolbar.handle();
        h.down(0, handle.centreX(), handle.centreY());
        assertTrue(h.toolbar.handlePressed());
        assertFalse(h.toolbar.expanded());
        h.up(0);
        assertTrue(h.toolbar.expanded());
        assertEquals(List.of(), h.toolbarTaps);
        assertEquals(List.of(), h.mouse);
    }

    /** Sliding off the handle before lifting abandons the summon. */
    @Test
    public void aLiftOffTheHandleAbandonsTheSummon() {
        final Harness h = collapsed();
        final Toolbar.Bounds handle = h.toolbar.handle();
        h.down(0, handle.centreX(), handle.centreY());
        h.up(0, handle.right() + 50, handle.centreY());
        assertFalse(h.toolbar.expanded());
        assertEquals(List.of(), h.mouse);
    }

    /**
     * Collapsed, only the handle claims: where the column would have covered
     * is desktop again, beside the handle and above it alike.
     */
    @Test
    public void aCollapsedColumnClaimsNothingOutsideTheHandle() {
        final Harness h = collapsed();
        final Toolbar.Bounds handle = h.toolbar.handle();
        final float[] p = button(h, 0);
        h.down(0, h.cfg.dp(20), p[1]).up(0);
        assertFalse(h.toolbar.expanded());
        assertEquals(List.of(), h.toolbarTaps);
        assertFalse("the tap reached the desktop", h.mouse.isEmpty());
        h.reset();
        h.down(0, handle.right() + 10, handle.centreY()).up(0);
        assertFalse(h.toolbar.expanded());
        assertFalse(h.mouse.isEmpty());
    }

    /** Expanded and untouched, it collapses again after four seconds. */
    @Test
    public void itAutoHidesAfterFourSecondsIdle() {
        final Harness h = collapsed();
        final Toolbar.Bounds handle = h.toolbar.handle();
        h.down(0, handle.centreX(), handle.centreY()).up(0);
        assertTrue(h.toolbar.expanded());
        h.advance(h.cfg.toolbarAutoHideMs - 1);
        assertTrue(h.toolbar.expanded());
        h.advance(1);
        assertFalse(h.toolbar.expanded());
        assertTrue("still there, as a handle", h.toolbar.visible());
    }

    /** Touching the column — here, pressing a button — restarts the delay. */
    @Test
    public void activityResetsTheAutoHide() {
        final Harness h = bar();
        h.advance(3000);
        final float[] p = button(h, 0);
        h.down(0, p[0], p[1]).up(0);
        assertEquals(List.of("toolbar information"), h.toolbarTaps);
        h.advance(h.cfg.toolbarAutoHideMs - 1);
        assertTrue(h.toolbar.expanded());
        h.advance(1);
        assertFalse(h.toolbar.expanded());
    }

    /** It never collapses from under a finger; the release restarts the delay. */
    @Test
    public void itDoesNotAutoHideUnderAFinger() {
        final Harness h = bar();
        h.advance(3000);
        final float[] p = button(h, 0);
        h.down(0, p[0], p[1]);
        h.advance(h.cfg.toolbarAutoHideMs + 1000);
        assertTrue(h.toolbar.expanded());
        h.up(0);
        assertEquals(List.of("toolbar information"), h.toolbarTaps);
        h.advance(h.cfg.toolbarAutoHideMs);
        assertFalse(h.toolbar.expanded());
    }

    /** Hiding and showing it again starts collapsed, however it was left. */
    @Test
    public void showingItAgainStartsCollapsed() {
        final Harness h = bar();
        h.toolbar.setVisible(false);
        assertFalse(h.toolbar.expanded());
        h.toolbar.setVisible(true);
        assertTrue(h.toolbar.visible());
        assertFalse(h.toolbar.expanded());
        h.advance(h.cfg.toolbarAutoHideMs + 1000);
        assertFalse(h.toolbar.expanded());
    }
}
