// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Draggable controls over the desktop. The edge layout collapses to a handle.
 * The floating layout keeps its shortcut row visible.
 *
 * <p>The two are alternatives to each other and never meet (the regions are a
 * classification of <em>taps</em> inside the gesture layer, and this claims
 * pointers before the gesture layer sees them), so nothing arbitrates between
 * them and a host may run either, or both. What they do is the same, because
 * both hand the host a name and the host has one place it answers them.
 *
 * <p>This class is the <em>model</em> and draws nothing: the view asks for
 * {@link #items()} and {@link #grip()} and paints them.
 *
 * <p><b>The edge layout starts collapsed</b> to a small handle, centred on
 * where the column would sit ({@link #handle()}): {@link #visible()} is whether
 * the toolbar exists at all, {@link #expanded()} whether the column is out.
 * A tap on the handle expands it, and it collapses again after
 * {@link Config#toolbarAutoHideMs} with nothing touching it, so the column is
 * a thing summoned rather than a thing permanently over the picture. While
 * collapsed only the handle claims a pointer; everything the column would
 * have covered belongs to the desktop again.
 *
 * <p><b>It does not inset the desktop.</b> The picture runs underneath and the
 * pointer can reach the pixels behind it, which is the floating info bar's
 * bargain and the reason a drawer is expected to fade it as the pointer nears.
 * What that costs is the left edge's bump scroll wherever the column has been
 * dragged to, which is the second reason it moves.
 */
public final class Toolbar implements TouchRouter.Claim {

    /**
     * One button. {@code name} is the host's word (this package says nothing
     * about what any of them mean, as it says nothing about what a tap region
     * means), and {@code icon} names a glyph the renderer may know.
     */
    public record Item(String name, String icon) {
    }

    public interface Listener {
        void toolbarChanged();

        /** A button was released on the item it started on. */
        void toolbarAction(String name);

        /**
         * The column was dragged and let go of, at this fraction of the band it
         * may occupy. Called on the release rather than on every move, since
         * what a host does with it is write it down.
         */
        default void toolbarMoved(float fraction) {
        }

        default void toolbarMoved(float x, float y) {
            toolbarMoved(y);
        }
    }

    /** One target, in view pixels; {@code item} is null for the grip. */
    public record Bounds(Item item, float left, float top, float right, float bottom) {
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
    private final Scheduler scheduler;
    private final boolean floating;
    private Listener listener;

    private List<Item> defs = List.of();
    private final List<Bounds> items = new ArrayList<>();
    private final Set<String> active = new LinkedHashSet<>();
    private Bounds grip;
    private Bounds handle;

    private int viewW, viewH;
    private float insetLeft, insetTop, insetRight, insetBottom;
    private boolean visible;
    private boolean expanded;

    /** Where the column sits in the band it may occupy, 0 at the top. */
    private float fraction = 0.35f;
    private float fractionX = 0.5f;

    private static final int NONE = Integer.MIN_VALUE;

    private int activeId = NONE;
    private Item activeItem;
    private boolean dragging;
    private boolean pressingHandle;
    private float pressX, pressY, pressLeft, pressTop;
    private long spare;         // extra fingers: claimed so they cannot reach the pad, then ignored

    /**
     * Collapses an expanded column nobody is touching. Armed by every touch on
     * the column (and by expanding), so the delay runs from the last activity
     * rather than from when it came out; a finger still down when it fires
     * keeps the column, and its release re-arms it.
     */
    private final Runnable autoHide = () -> {
        if (expanded && visible && !touched()) {
            setExpanded(false);
        }
    };

    public Toolbar(Config cfg, Scheduler scheduler) {
        this(cfg, scheduler, false);
    }

    public Toolbar(Config cfg, Scheduler scheduler, boolean floating) {
        this.cfg = cfg;
        this.scheduler = scheduler;
        this.floating = floating;
        if (floating) {
            fraction = 0.5f;
        }
    }

    public boolean floating() {
        return floating;
    }

    /**
     * Information, keyboard and mouse from the tap regions, plus the floating
     * mouse and full keyboard, in the order a column of them reads; what each
     * one does is up to the host. Deliberately no disconnect: ending the
     * session is the host's back gesture, panel and tap region, not a button
     * a mis-aimed tap on this column can reach.
     */
    public static List<Item> standard() {
        return List.of(
                new Item(TapRegions.INFORMATION, "info"),
                new Item(TapRegions.KEYBOARD, "keyboard"),
                new Item(TapRegions.MOUSE, "mouse"),
                new Item(TapRegions.FLOATING_MOUSE, "floating_mouse"),
                new Item(TapRegions.FULL_KEYBOARD, "full_keyboard"),
                new Item(TapRegions.SWITCH_WINDOW, "switch_window"));
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    /**
     * Which buttons there are. A shorter list is how a session that cannot do
     * something offers fewer buttons rather than greyed ones.
     */
    public void setItems(List<Item> defs) {
        if (this.defs.equals(defs)) {
            return;   // a press under the finger is not to be cancelled for nothing
        }
        this.defs = List.copyOf(defs);
        release();
        layout();
        changed();
    }

    public void setViewSize(int w, int h) {
        if (w == viewW && h == viewH) {
            return;
        }
        viewW = w;
        viewH = h;
        layout();
        changed();
    }

    /**
     * What the column may not sit in: the left edge's own inset, whatever is at
     * the top of the window, and whatever covers the bottom of it (in practice
     * the extension keyboard, which is drawn over the desktop rather than an
     * inset of it).
     */
    public void setInsets(float left, float top, float bottom) {
        setInsets(left, top, 0, bottom);
    }

    public void setInsets(float left, float top, float right, float bottom) {
        if (left == insetLeft && top == insetTop && right == insetRight && bottom == insetBottom) {
            return;
        }
        insetLeft = left;
        insetTop = top;
        insetRight = right;
        insetBottom = bottom;
        layout();
        changed();
    }

    public boolean visible() {
        return visible;
    }

    /**
     * Whether the toolbar exists at all. A visibility change closes the expanded controls.
     */
    public void setVisible(boolean v) {
        if (visible == v) {
            return;
        }
        visible = v;
        expanded = false;
        scheduler.removeCallbacks(autoHide);
        release();
        layout();
        changed();
    }

    /** Whether the column is out, rather than collapsed to its handle. */
    public boolean expanded() {
        return expanded;
    }

    /**
     * Expand or collapse the column. Expanding counts as activity, so the
     * auto-hide delay runs from here; collapsing lets go of any pointer on it.
     * A host calls this to start a surface collapsed (a move to an external
     * display, say) — the handle's own tap is the usual way out.
     */
    public void setExpanded(boolean e) {
        if (expanded == e) {
            if (e) {
                noteActivity();
            }
            return;
        }
        expanded = e;
        if (expanded) {
            noteActivity();
        } else {
            scheduler.removeCallbacks(autoHide);
            release();
        }
        layout();
        changed();
    }

    /** Something touched the column: the auto-hide delay starts over. */
    private void noteActivity() {
        if (floating || !expanded || !visible) {
            return;
        }
        scheduler.removeCallbacks(autoHide);
        scheduler.postDelayed(autoHide, cfg.toolbarAutoHideMs);
    }

    /**
     * Mark a button as showing something that is on right now (the keyboard is
     * up, the mouse overlay is out), so that it can be drawn the way the info
     * bar draws an armed modifier. Which of them have a state at all is up to
     * the host, as their names are.
     */
    public void setActive(String name, boolean on) {
        if (on ? active.add(name) : active.remove(name)) {
            changed();
        }
    }

    public boolean active(Item item) {
        return item != null && active.contains(item.name());
    }

    /** Where the column sits, for a host that remembers it between sessions. */
    public float position() {
        return fraction;
    }

    public void setPosition(float f) {
        fraction = clamp(f, 0, 1);
        layout();
        changed();
    }

    public void setPosition(float x, float y) {
        fractionX = clamp(x, 0, 1);
        setPosition(y);
    }

    // ---- what the view draws ----------------------------------------------

    public List<Bounds> items() {
        return items;
    }

    /** The grip under the buttons, for dragging the column up and down. */
    public Bounds grip() {
        return grip;
    }

    /**
     * The collapsed toolbar: a sliver on the left edge centred on the column,
     * or null while there is nothing to collapse to (no size, no items). Laid
     * out whether expanded or not, so a host can hand its box to the system
     * gesture exclusion exactly while it is the only thing on screen.
     */
    public Bounds handle() {
        return handle;
    }

    /** A finger is on the handle right now, for drawing it pressed. */
    public boolean handlePressed() {
        return pressingHandle;
    }

    /** The item under a finger right now, for drawing it pressed. */
    public Item pressedItem() {
        return dragging ? null : activeItem;
    }

    /** True while a finger is on the column, dragging it or not. */
    public boolean touched() {
        return activeId != NONE;
    }

    public boolean dragging() {
        return dragging;
    }

    public float left() {
        return floating ? insetLeft + fractionX * horizontalBand() : insetLeft;
    }

    public float right() {
        return left() + (floating ? defs.size() * floatingButtonWidth() : cfg.toolbarButtonPx);
    }

    public float top() {
        return insetTop + fraction * band();
    }

    public float bottom() {
        return top() + height();
    }

    /** The whole column, buttons and grip. Zero while there is nothing in it. */
    public float height() {
        if (defs.isEmpty()) {
            return 0;
        }
        return floating ? Math.min(cfg.toolbarButtonPx, Math.max(0, viewH - insetTop - insetBottom))
                : defs.size() * cfg.toolbarButtonPx + cfg.toolbarGripPx;
    }

    // ---- layout ------------------------------------------------------------

    /** How much room there is to move the column in, which may be none. */
    private float band() {
        return Math.max(0, viewH - insetTop - insetBottom - height());
    }

    private float floatingButtonWidth() {
        return defs.isEmpty() ? 0 : Math.min(cfg.toolbarButtonPx,
                Math.max(0, viewW - insetLeft - insetRight) / defs.size());
    }

    private float horizontalBand() {
        return Math.max(0, viewW - insetLeft - insetRight - defs.size() * floatingButtonWidth());
    }

    private void layoutFloating() {
        final float width = floatingButtonWidth();
        final float left = left(), top = top(), bottom = bottom();
        for (int i = 0; i < defs.size(); i++) {
            final float x = left + i * width;
            items.add(new Bounds(defs.get(i), x, top, x + width, bottom));
        }
    }

    private void layout() {
        items.clear();
        grip = null;
        handle = null;
        if (viewW <= 0 || viewH <= 0 || defs.isEmpty()) {
            return;
        }
        if (floating) {
            layoutFloating();
            return;
        }
        final float l = left(), r = right();
        float y = top();
        for (Item d : defs) {
            items.add(new Bounds(d, l, y, r, y + cfg.toolbarButtonPx));
            y += cfg.toolbarButtonPx;
        }
        grip = new Bounds(null, l, y, r, y + cfg.toolbarGripPx);
        // Centred on the column it summons, so expanding grows around the
        // finger that asked; clamped into the band the column itself keeps
        // clear of, for a short list dragged to either end.
        final float handleH = cfg.toolbarHandleHeightPx;
        final float centreY = top() + height() / 2.0f;
        final float handleTop = clamp(centreY - handleH / 2.0f, insetTop,
                Math.max(insetTop, viewH - insetBottom - handleH));
        handle = new Bounds(null, l, handleTop,
                l + cfg.toolbarHandleWidthPx, handleTop + handleH);
    }

    // ---- TouchRouter.Claim -------------------------------------------------

    @Override
    public boolean claimTouch(int id, float x, float y, long t) {
        if (!visible || defs.isEmpty()) {
            return false;
        }
        if (!floating && !expanded) {
            // Collapsed, the handle is the whole widget: a touch anywhere the
            // column would have covered is the desktop's, unclaimed.
            if (handle == null || !handle.contains(x, y)) {
                return false;
            }
            if (activeId != NONE) {
                spare |= bit(id);
                return true;
            }
            activeId = id;
            activeItem = null;
            dragging = false;
            pressingHandle = true;
            pressY = y;
            changed();
            return true;
        }
        if (x < left() || x >= right() || y < top() || y >= bottom()) {
            return false;
        }
        if (activeId != NONE) {
            // A second finger on the column: claimed so it cannot reach the
            // touchpad behind it, and then ignored.
            spare |= bit(id);
            noteActivity();
            return true;
        }
        noteActivity();
        activeId = id;
        activeItem = itemAt(x, y);
        // The grip is a hint rather than a requirement (a pointer that lands on
        // a button and travels drags too, see claimMoved), but one that lands
        // on the grip is dragging from the first pixel, since there is nothing
        // else it could be doing.
        dragging = activeItem == null;
        pressX = x;
        pressY = y;
        pressLeft = left();
        pressTop = top();
        changed();
        return true;
    }

    @Override
    public void claimMoved(int id, float x, float y, long t) {
        if (id != activeId || pressingHandle) {
            // The handle is a tap, not a drag: where the finger lifts decides.
            return;
        }
        noteActivity();
        final float dx = x - pressX, dy = y - pressY;
        final float distance = floating ? (float) Math.hypot(dx, dy) : Math.abs(dy);
        if (!dragging && distance > cfg.toolbarDragSlopPx) {
            dragging = true;
            activeItem = null;  // it is a drag now, and the button does not fire
        }
        if (dragging) {
            final float b = band();
            if (b > 0) {
                fraction = clamp((pressTop + dy - insetTop) / b, 0, 1);
            }
            if (floating && horizontalBand() > 0) {
                fractionX = clamp((pressLeft + dx - insetLeft) / horizontalBand(), 0, 1);
            }
            layout();
            changed();
        }
    }

    @Override
    public void claimEnded(int id, float x, float y, long t) {
        if (spare != 0 && (spare & bit(id)) != 0) {
            spare &= ~bit(id);
            return;
        }
        if (id != activeId) {
            return;
        }
        final Item item = activeItem;
        final boolean wasDragging = dragging;
        final boolean wasHandle = pressingHandle;
        activeId = NONE;
        activeItem = null;
        dragging = false;
        pressingHandle = false;

        if (wasHandle) {
            // A tap on the handle summons the column, on the same
            // lift-where-you-landed rule as a button: sliding off it is how
            // the summon is abandoned.
            if (handle != null && handle.contains(x, y)) {
                setExpanded(true);
            } else {
                changed();
            }
            return;
        }
        noteActivity();
        if (wasDragging) {
            if (listener != null) {
                if (floating) {
                    listener.toolbarMoved(fractionX, fraction);
                } else {
                    listener.toolbarMoved(fraction);
                }
            }
        } else if (item != null && item == itemAt(x, y) && listener != null) {
            // Still on the button it started on, which is the extension row's
            // rule and an ordinary click's: lifting somewhere else is how a
            // mis-aimed button is abandoned.
            listener.toolbarAction(item.name());
        }
        changed();
    }

    @Override
    public void claimCancelled(long t) {
        release();
        changed();
    }

    private void release() {
        activeId = NONE;
        activeItem = null;
        dragging = false;
        pressingHandle = false;
        spare = 0;
    }

    private Item itemAt(float x, float y) {
        for (Bounds b : items) {
            if (b.contains(x, y)) {
                return b.item();
            }
        }
        return null;
    }

    private static long bit(int id) {
        return id >= 0 && id < 64 ? 1L << id : 0;
    }

    private void changed() {
        if (listener != null) {
            listener.toolbarChanged();
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
