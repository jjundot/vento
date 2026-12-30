// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: GPL-3.0-or-later

package net.pgaskin.remotedesktop.session;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Build;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.text.InputType;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.RoundedCorner;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Toast;

import net.pgaskin.remotedesktop.AppSettings;
import net.pgaskin.remotedesktop.R;
import net.pgaskin.remotedesktop.InputSettings;
import net.pgaskin.remotedesktop.backend.Backend;
import net.pgaskin.remotedesktop.backend.Monitor;
import net.pgaskin.remotedesktop.control.CursorController;
import net.pgaskin.remotedesktop.control.Viewport;
import net.pgaskin.remotedesktop.control.input.AndroidScheduler;
import net.pgaskin.remotedesktop.control.input.Button;
import net.pgaskin.remotedesktop.control.input.Config;
import net.pgaskin.remotedesktop.control.input.ExtensionKeyboard;
import net.pgaskin.remotedesktop.control.input.DesktopTouch;
import net.pgaskin.remotedesktop.control.input.FloatingMouse;
import net.pgaskin.remotedesktop.control.input.FullKeyboard;
import net.pgaskin.remotedesktop.control.input.GestureRecognizer;
import net.pgaskin.remotedesktop.control.input.KeySink;
import net.pgaskin.remotedesktop.control.input.Keysym;
import net.pgaskin.remotedesktop.control.input.MouseOverlay;
import net.pgaskin.remotedesktop.control.input.MouseSink;
import net.pgaskin.remotedesktop.control.input.PhysicalKeyboard;
import net.pgaskin.remotedesktop.control.input.PhysicalMouse;
import net.pgaskin.remotedesktop.control.input.RegionSink;
import net.pgaskin.remotedesktop.control.input.TapRegions;
import net.pgaskin.remotedesktop.control.input.Toolbar;
import net.pgaskin.remotedesktop.control.input.TouchRouter;
import net.pgaskin.remotedesktop.control.input.ZoomSink;
import net.pgaskin.remotedesktop.control.ui.Chrome;
import net.pgaskin.remotedesktop.control.ui.TextInput;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The same stack the playground drives, with a real desktop at the far end:
 *
 * <pre>
 *   MotionEvent → TouchRouter → GestureRecognizer → CursorController → Backend
 *                                     │                    │
 *                                     └── ZoomSink ──→ Viewport ←┘
 * </pre>
 *
 * <p>The framebuffer is mirrored into a grid of tiles ({@link Mirror}), of
 * which only changed tiles are re-read and only visible ones are read at all,
 * and drawn through the viewport transform. It is a grid rather than one
 * desktop-sized bitmap because of a measurement: hwui re-uploads a whole bitmap
 * whenever any of it changes, which made the cost of every frame depend on the
 * desktop size.
 */
// No (Context, AttributeSet) constructor: the view takes its host and backend,
// which an XML attribute cannot provide.
@SuppressLint("ViewConstructor")
public final class SessionView extends View implements ZoomSink, CursorController.Listener,
        CursorController.PointerSink, RegionSink, Backend.Listener, KeySink,
        MouseOverlay.Listener, ExtensionKeyboard.Listener, Toolbar.Listener,
        FloatingMouse.Listener, FullKeyboard.Listener,
        PhysicalMouse.Listener, PhysicalKeyboard.Listener {

    public interface Host {
        /** A tap in the {@code disconnect} region. */
        void disconnectRequested();

        /** A tap in the {@code information} region. */
        void informationRequested();

        /**
         * The connection is established. The activity needs this for itself:
         * credentials entered at a prompt are only known to be correct now,
         * and can be saved.
         */
        void connected();

        /** The connection ended, for any reason. Terminal. */
        void disconnected();

        /**
         * The paste key was pressed and needs confirmation. Run
         * {@code proceed} if confirmed; {@link PasteTyper} decides when to
         * ask.
         *
         * @param heldModifiers the locked ones, "Ctrl + Shift", or empty
         */
        void confirmPaste(int characters, String heldModifiers, Runnable proceed);

        /** The paste key was pressed with an empty clipboard. */
        void nothingToPaste();

        /**
         * The backend's state and detail, as reported: how a session's status
         * is shown is decided by the app, not this view.
         *
         * <p>Reported rather than drawn here because the user may need to
         * <em>act</em> on it (read a failure, reconnect, open the log), which
         * needs real buttons with real touch targets that a canvas lacks.
         */
        void status(Backend.State state, String detail);

        /**
         * What the connection is waiting for while it connects, a line under
         * the status, or null for none: {@link Backend.Listener#status}.
         */
        void statusLine(String text);

        /**
         * The first frame of this session's desktop is on screen.
         *
         * <p>The earliest moment the tap regions can be explained over the
         * desktop: before it there is a black screen, possibly with a password
         * dialog over it.
         */
        void firstFrame();

        /**
         * The session's sound switch changed: offered, withdrawn, toggled, or
         * its sound started or stopped. The switch is on the connection panel,
         * which belongs to the activity and may be open at the time; this view
         * only shows it in the HUD line, which is redrawn every frame anyway.
         */
        void soundChanged();
    }

    /**
     * How often the session is polled for the two things it cannot announce:
     * its monitor layout, and (if this connection follows the window size)
     * whether it accepts a resize.
     */
    private static final long SESSION_POLL_MS = 1000;

    /**
     * Logs pointer moves and cursor shape changes with timestamps, which give
     * the round trip between them: how late a cursor change arrives, and so how
     * far past a boundary the pointer already is when the far end reports it.
     * Silent unless {@code setprop log.tag.HoverLag VERBOSE}. The hover assist
     * threshold was set from these measurements.
     */
    private static final String LAG_TAG = "HoverLag";

    private static final String TAG = "SessionView";

    private final AndroidScheduler scheduler = new AndroidScheduler();
    private final Config cfg;
    private final Viewport viewport;
    private final CursorController cursor;
    private final GestureRecognizer gestures;
    private final TouchRouter router;
    private final TapRegions tapRegions = new TapRegions(TapRegions.standard().regions().stream()
            .filter(region -> !TapRegions.MOUSE.equals(region.name()))
            .toArray(TapRegions.Region[]::new));
    private final MouseOverlay overlay;
    private final FloatingMouse floatingMouse;
    private final FullKeyboard fullKeyboard;
    private final Set<Integer> externalShiftKeys = new HashSet<>();
    private final ExtensionKeyboard keyboard;
    private final Toolbar toolbar;
    private final PhysicalMouse mouse;
    private final PhysicalKeyboard keys;
    private final Chrome chrome;
    private final Backend backend;
    private final SessionClipboard clipboard;
    private final Host host;

    // Helpers for the parts of this screen that are not input routing, backend
    // event forwarding or drawing. The fourth, the HUD, is below with its
    // visibility flag.
    private final SoftInput softInput;
    private final PasteTyper paste;
    private final WindowFollower follower;

    private final boolean subtleHaptics;      // whether the vibrator supports tick primitives

    /**
     * How much of each edge of this window (left, top, right, bottom) is covered
     * by the system bars, the display cutout and the rounded corners. The pan
     * margin is measured from this.
     *
     * <p>Not an inset: the desktop is still drawn there, edge to edge. It is how
     * far in from each edge the picture is unobstructed and clickable, and is
     * only used when the pan margin setting is on.
     *
     * <p>Starts at -1 ("not measured") rather than 0, so that a window whose
     * edges really are all 0 still differs from it, and the first insets are
     * applied.
     */
    private int[] windowEdges = {-1, -1, -1, -1};
    private Insets mouseInsets = Insets.NONE;
    private int toolbarBottomInset;
    private Insets systemGestures = Insets.NONE;
    private Insets mandatoryGestures = Insets.NONE;

    // Volatile because damaged() is called on the protocol thread; the mirror
    // is only replaced on the main thread, which is also where onDraw runs.
    private volatile Mirror mirror;
    private int tileSize; // 0 is Mirror.DEFAULT_TILE

    private Bitmap cursorShape;
    private int cursorHotX, cursorHotY;

    private enum MouseMode {
        TOUCH, MOUSE;

        MouseMode next() {
            return this == TOUCH ? MOUSE : TOUCH;
        }
    }
    private static final String MENU = "menu";
    private static final String SYSTEM_KEYBOARD = "system_keyboard";
    private static final Toolbar.Item MENU_ITEM = new Toolbar.Item(MENU, MENU);
    private SessionMenu sessionMenu;
    private boolean shortcutKeyboardPinned;
    private MouseMode mouseMode;
    private float virtualX, virtualY;
    private boolean virtualMousePlaced;
    private boolean directTouchPosition;
    private boolean touchGestureActive;
    private ValueAnimator pointerReturnAnimator;
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    private float baseScale = 1.0f;
    private boolean placed;
    // Whether the far end has reported its size. Not the same as
    // viewport.desktopWidth() == 0, which is never true: Viewport starts at 1×1
    // so that nothing divides by zero, and placing against that opened every
    // session at maxScale on the desktop's top-left corner.
    private boolean desktopKnown;
    private Backend.State backendState = Backend.State.IDLE;

    /**
     * The far end's monitor layout as of the last poll. Polled rather than
     * announced, as {@link Backend.Facts} explains; kept so the zoom ladder is
     * not rebuilt every second for an unchanged layout.
     */
    private List<Monitor> monitors = List.of();

    // The HUD, off unless enabled in the settings or, for one session, by an
    // intent extra (SessionActivity).
    private final SessionHud hud;
    private boolean hudVisible;

    /**
     * The label of each tap region while the hints are shown, or null. The
     * labels come from the app, because {@code control} only names its regions
     * and does not describe what they do.
     */
    private Map<String, String> regionHints;
    private boolean firstFrameSeen;
    /**
     * The background before the desktop arrives. Once it has, the letterbox
     * around it is black, but an empty window while connecting is an app screen
     * rather than the edges of the remote picture. Black unless the app sets
     * another color.
     */
    private int emptyColor = 0xff000000;
    private String lastRegion = "-";

    /**
     * @param cfg the input stack's settings, which the app builds from its
     *            preferences ({@link InputSettings})
     */
    public SessionView(Context ctx, Backend backend, Host host, Config cfg) {
        super(ctx);
        this.backend = backend;
        mouseMode = backend.viewOnly() ? MouseMode.TOUCH : MouseMode.MOUSE;
        this.host = host;
        this.cfg = cfg;
        viewport = new Viewport(cfg.density);
        cursor = new CursorController(cfg, viewport, this, scheduler);
        cursor.setListener(this);
        gestures = new GestureRecognizer(cfg, cursor, this, scheduler);
        gestures.setRegions(tapRegions, this);
        router = new TouchRouter(new DesktopTouch(cfg, gestures, cursor.newButtonSource(),
                new DesktopTouch.Target() {
                    @Override
                    public boolean isDirect() {
                        return true;
                    }

                    @Override
                    public boolean movesPointer() {
                        return !usesAbsolutePointer() && !backend.viewOnly();
                    }

                    @Override
                    public void movePointer(float dx, float dy) {
                        cursor.mouseMove(dx, dy);
                    }

                    @Override
                    public boolean tapControl(float x, float y) {
                        final TapRegions.Region region = showTouchControls() && AppSettings.regionsShown(ctx)
                                ? tapRegions.hit(x, y, getWidth(), getHeight()) : null;
                        return region != null && regionTapped(region, x, y);
                    }

                    @Override
                    public void desktopTapped() {
                        if (shortcutKeyboardVisible() && !shortcutKeyboardPinned) {
                            setShortcutKeyboardVisible(false);
                        }
                    }

                    @Override
                    public boolean pointAt(float x, float y, boolean clampToDesktop) {
                        if (!desktopKnown || backend.viewOnly()) {
                            return false;
                        }
                        if (!usesAbsolutePointer()) {
                            return true;
                        }
                        final float dx = viewport.toDesktopX(x), dy = viewport.toDesktopY(y);
                        if (!clampToDesktop && (dx < 0 || dy < 0
                                || dx >= viewport.desktopWidth() || dy >= viewport.desktopHeight())) {
                            return false;
                        }
                        directTouchPosition = true;
                        virtualMousePlaced = true;
                        virtualX = Viewport.clamp(dx, 0, viewport.desktopWidth() - 1);
                        virtualY = Viewport.clamp(dy, 0, viewport.desktopHeight() - 1);
                        cursor.pointAt(virtualX, virtualY);
                        return true;
                    }

                    @Override
                    public void transform(float oldX, float oldY, float x, float y, float factor) {
                        if (desktopKnown) {
                            viewport.transform(oldX, oldY, x, y, factor);
                            onCursorChanged();
                        }
                    }
                }, scheduler, ViewConfiguration.get(ctx).getScaledTouchSlop(),
                ViewConfiguration.getLongPressTimeout()));
        // Its own button source, so a tap on the touchpad during an
        // overlay-held drag cannot release what the overlay is holding.
        overlay = new MouseOverlay(cfg, cursor.newButtonSource(), scheduler);
        // Their own button/key sources, for the same reason the overlay has
        // one: a floating-window drag and a touchpad tap must not release
        // each other's buttons, and the full keyboard's modifiers are its own.
        final MouseSink virtualButtons = cursor.newButtonSource();
        floatingMouse = new FloatingMouse(cfg, new MouseSink() {
            @Override
            public void mouseMove(float dx, float dy) {
                if (usesAbsolutePointer()) {
                    moveVirtualPointer(dx, dy);
                } else {
                    virtualButtons.mouseMove(dx, dy);
                }
            }

            @Override
            public void mouseDown(int mask) {
                if (usesAbsolutePointer() && desktopKnown) {
                    cursor.pointAt(virtualX, virtualY);
                }
                virtualButtons.mouseDown(mask);
            }

            @Override
            public void mouseUp(int mask) {
                virtualButtons.mouseUp(mask);
            }
        }, scheduler);
        fullKeyboard = new FullKeyboard(cfg, this, scheduler);
        keyboard = new ExtensionKeyboard(cfg, this, scheduler, keyList(ctx));
        // The three helpers the callbacks below delegate to, built before the
        // overlay and keyboard listeners are set: measuring the row counts as a
        // change to it, and Chrome measures it when attached, so a change
        // notification arrives during this constructor.
        softInput = new SoftInput(this, keyboard, overlay, () -> {
            syncToolbarState();
            applyInsets();
        });
        paste = new PasteTyper(this, scheduler, host::confirmPaste, host::nothingToPaste);
        follower = new WindowFollower(backend);
        overlay.setListener(this);
        floatingMouse.setVisible(mouseMode == MouseMode.MOUSE);
        final float[] floatingPos = AppSettings.floatingMousePosition(ctx);
        floatingMouse.setPosition(floatingPos[0], floatingPos[1]);
        floatingMouse.setListener(this);
        fullKeyboard.setListener(this);
        keyboard.setListener(this);
        toolbar = new Toolbar(cfg, scheduler, true);
        final float[] shortcutsPosition = AppSettings.toolbarPosition(ctx);
        toolbar.setPosition(shortcutsPosition[0], shortcutsPosition[1]);
        // The shortcut bar gets first refusal where it overlaps another widget.
        router.addClaim(toolbar);
        router.addClaim(fullKeyboard);
        router.addClaim(keyboard);
        router.addClaim(floatingMouse);
        router.addClaim(overlay);
        // A third button source, for the same reason the overlay has its own: a
        // mouse holding LEFT while a finger taps the touchpad must not have its
        // button released by the tap's 250 ms click window.
        mouse = new PhysicalMouse(cfg, cursor.newButtonSource());
        mouse.setListener(this);
        keys = new PhysicalKeyboard(this);
        keys.setListener(this);
        chrome = new Chrome(cfg);
        chrome.attach(keyboard);
        // Only now: a change notification asks the chrome for a ripple, and the
        // chrome is created just above.
        toolbar.setListener(this);
        applyControls();
        clipboard = new SessionClipboard(ctx, backend::clipboardToRemote);
        hud = new SessionHud(cfg, backend, clipboard, cursor, viewport, gestures,
                overlay, keyboard, mouse, keys);
        subtleHaptics = canTick(ctx);
        setFocusable(true);
        setFocusableInTouchMode(true);
    }

    public Config config() {
        return cfg;
    }

    /**
     * Apply the current input settings. They are edited on another screen, and
     * a session still connected would otherwise keep the ones it opened with
     * until it reconnected.
     *
     * <p>Copied into the live config rather than replacing it, because every
     * part of the input stack holds <em>this</em> object and reads its fields
     * as needed, so copying the values does nearly all of the work. The rest
     * does not follow from reading a field later: pointer capture is a request
     * to the system rather than a value, and the insets are computed from
     * several settings and cached in the viewport. Both are redone
     * unconditionally rather than based on which settings changed, since such a
     * mapping would be easy to forget to update and nothing would fail.
     *
     * <p>Called between gestures: the settings screen is another activity, so
     * {@code onStop} has already released every touch, key and button this
     * session was holding.
     */
    public void applySettings(Config now) {
        cfg.copyFrom(now);
        syncPointerCapture();
        applyInsets();
    }

    /**
     * The extension row's keys, from the preferences: the single scrolling line
     * or the two-line grouping, either optionally without the two Mac-only
     * modifiers.
     *
     * <p>The filter is here rather than in {@code control}, which knows nothing
     * about platforms: the labels are that package's, but what they mean on the
     * far end is the app's concern.
     */
    private static List<ExtensionKeyboard.Key> keyList(Context ctx) {
        final List<ExtensionKeyboard.Key> keys = new ArrayList<>(AppSettings.twoLineKeys(ctx)
                ? ExtensionKeyboard.twoLineKeys()
                : ExtensionKeyboard.standardKeys());
        if (!AppSettings.macKeys(ctx)) {
            keys.removeIf(k -> "Option".equals(k.label()) || "CMD".equals(k.label()));
        }
        return keys;
    }

    /**
     * Apply the key list from the current preferences. Separate from
     * {@link #applySettings}, which covers the input stack's own preferences.
     *
     * <p>Only when it differs: replacing the keys releases every modifier held
     * at the far end, so doing it after merely opening and closing the settings
     * would drop a chord the user had armed.
     */
    public void applyKeyList() {
        final List<ExtensionKeyboard.Key> want = keyList(getContext());
        if (want.equals(keyboard.allKeys())) {
            return;
        }
        keyboard.setKeys(want);
        applyInsets();
        invalidate();
    }

    public void setHudVisible(boolean show) {
        hudVisible = show;
        invalidate();
    }

    /** @see #emptyColor */
    public void setEmptyColor(int argb) {
        emptyColor = argb;
        invalidate();
    }

    /** Show the tap regions with these labels, or {@code null} to stop. */
    public void setRegionHints(Map<String, String> labels) {
        regionHints = labels;
        invalidate();
    }

    /**
     * Override {@link Mirror#DEFAULT_TILE} for this session, so tile sizes can
     * be tested from the command line without rebuilding.
     */
    public void setTileSize(int px) {
        tileSize = px;
    }

    // ---- Backend.Listener --------------------------------------------------

    @Override
    public void state(Backend.State state, String detail) {
        if (state == Backend.State.CONNECTED && backendState != Backend.State.CONNECTED) {
            host.connected();
        }
        final boolean wasClosed = backendState == Backend.State.CLOSED;
        backendState = state;
        host.status(state, detail);
        if (state == Backend.State.CLOSED && !wasClosed) {
            host.disconnected();
        }
        // A connection saved as view-only starts that way rather than being
        // switched to it, and a screen re-attaching to one has to catch up.
        if (state == Backend.State.CONNECTED) {
            optionsChanged();
        }
        invalidate();
    }

    @Override
    public void desktopSize(int width, int height) {
        if (mirror != null && mirror.desktopWidth() == width && mirror.desktopHeight() == height) {
            return;
        }
        if (mirror != null) {
            mirror.release();
        }
        // Every tile starts dirty, so damage sent before the size was known
        // does not need to be replayed.
        mirror = new Mirror(width, height,
                tileSize > 0 ? tileSize : Mirror.DEFAULT_TILE);
        final boolean wasFitted = directViewWasFitted();
        viewport.setDesktopSize(width, height);
        desktopKnown = true;
        place(wasFitted);
        frameEnd();
    }

    @Override
    public void damaged(int x, int y, int width, int height) {
        final Mirror m = mirror;
        if (m != null) {
            m.damaged(x, y, width, height);
        }
    }

    @Override
    public void frameEnd() {
        postInvalidateOnAnimation();
    }

    @Override
    public void cursor(Bitmap shape, int hotX, int hotY) {
        if (shape != cursorShape) {
            if (Log.isLoggable(LAG_TAG, Log.VERBOSE)) {
                Log.v(LAG_TAG, "cursor " + SystemClock.uptimeMillis()
                        + (shape == null ? " hidden" : " " + shape.getWidth() + "x" + shape.getHeight()));
            }
            // A reference comparison, which works because CursorCache returns
            // the same bitmap for a shape it has seen before, so a pointer
            // crossing between two known shapes is two changes without
            // comparing pixels.
            gestures.remoteCursorChanged(SystemClock.uptimeMillis());
        }
        cursorShape = shape;
        cursorHotX = hotX;
        cursorHotY = hotY;
        invalidate();
    }

    /**
     * The far end has taken over the cursor, or given it back. In relative
     * mode the controller stops integrating deltas into a position, and no
     * cursor is drawn here, since its position is unknown and the far end draws
     * it into the picture.
     */
    @Override
    public void pointerMode(boolean relative) {
        if (cursor.isRelative() == relative) {
            return;
        }
        cancelTouches(SystemClock.uptimeMillis());
        gestures.cancelAll(SystemClock.uptimeMillis());
        cursor.setRelative(relative);
        gestures.setRelative(relative);
        virtualX = cursor.x();
        virtualY = cursor.y();
        onCursorChanged();
        syncToolbarState();
        invalidate();
    }

    @Override
    public void bell() {
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
    }

    @Override
    public void status(String text) {
        host.statusLine(text);
    }

    @Override
    public void soundSwitch(int soundSwitch, boolean enabled, boolean playing) {
        host.soundChanged();
    }

    @Override
    public void clipboardFromRemote(String text) {
        clipboard.fromRemote(text);
    }

    /**
     * Called inline on the protocol thread, so it answers from the cache the
     * main thread keeps filled (see {@link SessionClipboard}).
     */
    @Override
    public String clipboardForRemote() {
        return clipboard.forRemote();
    }

    // ---- CursorController.PointerSink --------------------------------------

    @Override
    public void pointerEvent(float x, float y, int buttons) {
        if (Log.isLoggable(LAG_TAG, Log.VERBOSE)) {
            Log.v(LAG_TAG, "pointer " + Math.round(x) + " " + Math.round(y)
                    + " " + SystemClock.uptimeMillis());
        }
        backend.pointer(Math.round(x), Math.round(y), buttons);
    }

    @Override
    public void pointerEventRelative(int dx, int dy, int buttons) {
        backend.pointerRelative(dx, dy, buttons);
    }

    // ---- View -------------------------------------------------------------

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        applyControls();
        syncPointerCapture();
        clipboard.start();
        scheduler.postDelayed(sessionTick, 0);
    }

    @Override
    protected void onDetachedFromWindow() {
        dismissSessionMenu();
        super.onDetachedFromWindow();
        clipboard.stop();
        scheduler.removeCallbacks(sessionTick);
    }

    /**
     * Polls the two things this screen cannot be notified of, on one timer. A
     * monitor layout arrives in a rectangle that may not change the desktop
     * size, so there is no callback for it; and the far end may only accept a
     * resize some time after connecting, so a one-shot request sent too early
     * would never be retried. The connection panel polls the same facts at the
     * same rate.
     */
    private final Runnable sessionTick = new Runnable() {
        @Override
        public void run() {
            // One backend call for both, so they come from the same snapshot.
            final Backend.Facts facts = backend.facts();
            // Compare the layout alone, not the whole snapshot: rebuilding the
            // zoom ladder every second for an unchanged layout would snap the
            // scale during a pinch, and canResize changing does not change the
            // layout.
            if (!facts.monitors().equals(monitors)) {
                monitors = facts.monitors();
                viewport.setFitSizes(fitSizes(monitors));
                Log.i(TAG, "layout: view " + getWidth() + "x" + getHeight()
                        + ", desktop " + facts.desktopWidth() + "x"
                        + facts.desktopHeight() + ", monitors " + monitors
                        + ", scale " + viewport.getScale()
                        + ", origin " + viewport.originX() + "," + viewport.originY());
            }
            if (externalW > 0) {
                requestExternalSize(facts);
            } else {
                follower.tick(activity(), facts.canResize());
            }
            scheduler.postDelayed(this, SESSION_POLL_MS);
        }
    };

    /**
     * One zoom step per distinct monitor <em>size</em>, so two identical
     * monitors give one step rather than two at the same scale. None for a
     * single-monitor desktop.
     */
    private static int[] fitSizes(List<Monitor> monitors) {
        if (monitors.size() < 2) {
            return new int[0];
        }
        final List<Integer> flat = new ArrayList<>();
        for (Monitor m : monitors) {
            boolean seen = false;
            for (int i = 0; i + 1 < flat.size(); i += 2) {
                seen |= flat.get(i) == m.width() && flat.get(i + 1) == m.height();
            }
            if (!seen) {
                flat.add(m.width());
                flat.add(m.height());
            }
        }
        final int[] sizes = new int[flat.size()];
        for (int i = 0; i < sizes.length; i++) {
            sizes[i] = flat.get(i);
        }
        return sizes;
    }

    /**
     * The clipboard is only readable while this window has focus, so a copy
     * made in another app is picked up on return rather than when it happened.
     * The core requests the local clipboard as soon as it gets the focus, so
     * this has to run <em>before</em> {@code Backend.focus(true)}, which is why
     * the activity calls it rather than this view's
     * {@code onWindowFocusChanged}.
     */
    public void refreshClipboard() {
        clipboard.read();
    }

    /**
     * The session has left the screen. Everything held is released first,
     * because it is held at the far end: a finger down when the app is switched
     * away never gets an up event, the click window's button and a locked Ctrl
     * are real state at the far end, and a glide would keep moving the cursor
     * on a desktop that is not being viewed. The original does none of this,
     * which is why switching away from it mid-drag leaves the button down.
     */
    public void suspendInput() {
        dismissSessionMenu();
        paste.cancel();
        final long now = SystemClock.uptimeMillis();
        cancelTouches(now);
        gestures.cancelAll(now);
        keyboard.clearModifiers();
        fullKeyboard.clearModifiers();
        // Not touches, but the same problem: a mouse button or key held when
        // the session leaves the screen never gets its release either.
        mouse.cancel();
        keys.releaseAll();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        final boolean wasFitted = directViewWasFitted();
        viewport.setViewSize(w, h);
        gestures.setViewSize(w, h);
        overlay.setViewSize(w, h);
        keyboard.setViewSize(w, h);
        toolbar.setViewSize(w, h);
        updateSurfaceSize();
        place(wasFitted);
        // On any window size change rather than only orientation changes: a
        // split screen being resized needs the same, and this activity handles
        // its own configuration changes, so it is not recreated.
        // Rescheduling the existing tick rather than starting a second timer,
        // so the request is made in one place.
        if (follower.enabled()) {
            scheduler.removeCallbacks(sessionTick);
            scheduler.postDelayed(sessionTick, WindowFollower.DEBOUNCE_MS);
        }
    }

    /** @see WindowFollower */
    public void setFollowWindow(boolean follow) {
        follower.setEnabled(follow);
    }

    /**
     * The external display this view is hosted on (a Presentation on a
     * monitor, {@code SecondaryDisplay}), or 0x0 in the activity's window.
     * Its physical size, not this view's: the desktop is asked for exactly
     * that, as one monitor.
     */
    private int externalW, externalH;
    private long externalRequestedAt;

    public void setExternalDisplaySize(int w, int h) {
        final boolean wasExternal = externalW > 0;
        externalW = w;
        externalH = h;
        externalRequestedAt = 0;
        // No phone IME while the desktop is on a monitor (see
        // SoftInput.setImeAllowed): this view stops being a text editor,
        // the keyboard toggle goes away, and any keyboard already up is
        // hidden. Back in the phone window the IME is allowed again, but
        // not shown until asked for. restartInput makes the IME re-read
        // onCheckIsTextEditor either way, dropping a connection opened
        // before the move.
        softInput.setImeAllowed(w <= 0);
        fullKeyboard.setBottomInset(w > 0 ? 0 : toolbarBottomInset);
        if ((w > 0) != wasExternal) {
            final InputMethodManager imm = getContext()
                    .getSystemService(InputMethodManager.class);
            if (imm != null) {
                imm.restartInput(this);
            }
            // Close the shortcut menu when moving between surfaces.
            dismissSessionMenu();
            applyControls();
            syncPointerCapture();
            applyInsets();
        }
        place();
        updateSurfaceSize();
        invalidate();
    }

    // The phone-side surface the floating mouse and full keyboard live on:
    // this view itself in the phone window, the capture surface while the
    // desktop is in a Presentation. Touches arrive in this view's
    // coordinates either way (the capture surface scales them), so the
    // models are told the surface size and the scale back to it.
    private int phoneSurfaceW, phoneSurfaceH;

    /** Called by the phone-side capture surface when it is sized. */
    public void setPhoneSurfaceSize(int w, int h) {
        phoneSurfaceW = w;
        phoneSurfaceH = h;
        updateSurfaceSize();
    }

    private void updateSurfaceSize() {
        if (externalW > 0 && phoneSurfaceW > 0 && phoneSurfaceH > 0
                && getWidth() > 0 && getHeight() > 0) {
            final float sx = (float) getWidth() / phoneSurfaceW;
            final float sy = (float) getHeight() / phoneSurfaceH;
            floatingMouse.setSurfaceSize(phoneSurfaceW, phoneSurfaceH, sx, sy);
            fullKeyboard.setSurfaceSize(phoneSurfaceW, phoneSurfaceH, sx, sy);
        } else {
            final Activity hostActivity = activity();
            final int windowHeight = hostActivity == null ? getHeight()
                    : hostActivity.getWindowManager().getCurrentWindowMetrics().getBounds().height();
            floatingMouse.setSurfaceSize(getWidth(), getHeight(), 1f, 1f,
                    Math.max(getHeight(), windowHeight));
            fullKeyboard.setSurfaceSize(getWidth(), getHeight(), 1f, 1f);
        }
    }

    /** Draw the phone-side widgets; called by the capture surface. */
    public void drawPhoneWidgets(Canvas c) {
        drawFloatingMouse(c, 1f, 1f, cfg.dp(10));
        chrome.drawFullKeyboard(c, fullKeyboard);
        if (toolbar.visible() && phoneSurfaceW > 0 && phoneSurfaceH > 0
                && getWidth() > 0 && getHeight() > 0) {
            final int save = c.save();
            c.scale((float) phoneSurfaceW / getWidth(), (float) phoneSurfaceH / getHeight());
            chrome.drawToolbar(c, toolbar, getWidth(), getHeight(), cursor.screenX(), cursor.screenY());
            c.restoreToCount(save);
        }
    }

    public boolean phoneWidgetsVisible() {
        return floatingMouse.visible() || fullKeyboard.visible();
    }

    /**
     * Ask for a single-monitor desktop at the monitor's size, until the far
     * end grants it. Unconditional on the follow-window option: putting the
     * session on the monitor is the request for its shape, and a desktop
     * left at a phone preset (or divided over simulated monitors, which is
     * how a 3440x1440 desktop arrived as two 1720-wide heads, content on
     * the left and a blank desktop on the right) does not fill it. The
     * activity sets the live monitor count to 1 first, so this request is
     * not divided. Retried on the poll rather than once, because display
     * control only opens some time after connecting; throttled, because a
     * granted layout is a reactivation. Not gated on
     * {@link Backend.Facts#canResize}, which is false while the layout has
     * several monitors — the very state this request exists to leave; the
     * backend drops the request itself until it can take one.
     */
    private void requestExternalSize(Backend.Facts facts) {
        if (backendState != Backend.State.CONNECTED
                || (facts.desktopWidth() == externalW
                        && facts.desktopHeight() == externalH
                        && facts.monitors().size() <= 1)) {
            return;
        }
        final long now = SystemClock.uptimeMillis();
        if (now - externalRequestedAt < 2000) {
            return;
        }
        externalRequestedAt = now;
        Log.i(TAG, "requesting desktop " + externalW + "x" + externalH
                + " (now " + facts.desktopWidth() + "x" + facts.desktopHeight()
                + ", monitors " + facts.monitors() + ")");
        backend.requestDesktopSize(externalW, externalH);
    }

    private Activity activity() {
        return getContext() instanceof Activity a ? a : null;
    }

    /**
     * First fit, or a re-fit after a rotation. The remote desktop does not
     * rotate with the phone, so the cursor keeps its desktop position and only
     * the view onto the desktop changes; but the fit-the-desktop minimum scale
     * depends on the aspect ratio, so the scale is re-snapped either way.
     */
    private void place() {
        place(false);
    }

    private void place(boolean refit) {
        if (getWidth() == 0 || !desktopKnown) {
            return;
        }
        stopPointerReturn();
        if (externalW > 0) {
            // On a monitor the whole desktop belongs on screen, fitted: at
            // the requested size that is scale 1 point to point, and while
            // the far end is still at another size (or divided over
            // monitors) it shows all of it rather than a centre crop whose
            // halves look swapped. Pinch zoom still works afterwards; the
            // next size change fits again.
            placed = true;
            final float w = viewport.desktopWidth(), h = viewport.desktopHeight();
            viewport.setFocus(w / 2, h / 2);
            viewport.centreOn(w / 2, h / 2, viewport.minScale());
        } else if (!placed) {
            placed = true;
            final float w = viewport.desktopWidth(), h = viewport.desktopHeight();
            viewport.setFocus(w / 2, h / 2);
            viewport.centreOn(w / 2, h / 2, usesAbsolutePointer()
                    ? viewport.minScale() : viewport.snapScale(1.0f));
            virtualX = w / 2;
            virtualY = h / 2;
            cursor.setPosition(virtualX, virtualY);
        } else if (usesAbsolutePointer() && refit) {
            viewport.centreOn(viewport.desktopWidth() / 2f, viewport.desktopHeight() / 2f,
                    viewport.minScale());
        } else if (usesAbsolutePointer()) {
            viewport.centreOn(viewport.focusX(), viewport.focusY(),
                    Math.max(viewport.getScale(), viewport.minScale()));
        } else {
            viewport.centreOn(cursor.x(), cursor.y(), viewport.snapScale(viewport.getScale()));
        }
        baseScale = viewport.getScale();
        onCursorChanged();
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        // An uncaptured mouse with a button down arrives as touch, and must not
        // reach the gesture layer: its buttons are already unambiguous.
        if (PhysicalMouse.isMouse(ev)) {
            if (cursorLocal && onExternalScreen()) {
                return router.onControlsEvent(ev);
            }
            if (!cursorLocal && mouse.onTouchEvent(ev)) {
                return true;
            }
        }
        final int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            stopPointerReturn();
            touchGestureActive = true;
        }
        final boolean handled = router.onTouchEvent(ev);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            finishTouchGesture();
        }
        return handled;
    }

    private void cancelTouches(long time) {
        touchGestureActive = false;
        stopPointerReturn();
        router.cancel(time);
    }

    private void finishTouchGesture() {
        if (!touchGestureActive) {
            return;
        }
        touchGestureActive = false;
        if (!floatingMouse.visible() || directTouchPosition || !desktopKnown || !usesAbsolutePointer()) {
            return;
        }
        final Viewport.PointerReturn motion = viewport.pointerReturn(virtualX, virtualY);
        if (motion == null) {
            return;
        }
        pointerReturnAnimator = ValueAnimator.ofFloat(0f, 1f);
        pointerReturnAnimator.setDuration(200);
        pointerReturnAnimator.addUpdateListener(animation -> {
            final float progress = (float) animation.getAnimatedValue();
            viewport.applyPointerReturn(motion, progress);
            virtualX = motion.xAt(progress);
            virtualY = motion.yAt(progress);
            if (progress >= 1f) {
                pointerReturnAnimator = null;
                commitPointerReturn();
            } else {
                onCursorChanged();
            }
        });
        pointerReturnAnimator.start();
    }

    private void stopPointerReturn() {
        if (pointerReturnAnimator != null) {
            pointerReturnAnimator.cancel();
            pointerReturnAnimator = null;
            commitPointerReturn();
        }
    }

    private void commitPointerReturn() {
        if (virtualX != cursor.x() || virtualY != cursor.y()) {
            cursor.pointAt(virtualX, virtualY);
        } else {
            onCursorChanged();
        }
    }

    // ---- physical mouse -----------------------------------------------------

    /** An uncaptured mouse: hovering, and its wheel. */
    @Override
    public boolean onGenericMotionEvent(MotionEvent ev) {
        if (cursorLocal) {
            return true;
        }
        return mouse.onGenericMotionEvent(ev) || super.onGenericMotionEvent(ev);
    }

    /** A captured mouse, where the coordinates are already deltas. */
    @Override
    public boolean onCapturedPointerEvent(MotionEvent ev) {
        if (cursorLocal) {
            return true;
        }
        return mouse.onCapturedPointerEvent(ev) || super.onCapturedPointerEvent(ev);
    }

    /** Pointer capture held, here or on the phone-side input surface. */
    private boolean pointerCaptured;

    @Override
    public void onPointerCaptureChange(boolean hasCapture) {
        super.onPointerCaptureChange(hasCapture);
        pointerCaptured = hasCapture;
        if (!hasCapture) {
            // The pointer may have returned to the system with a button down,
            // which the far end would keep holding.
            mouse.cancel();
        }
        invalidate();
    }

    /**
     * Pointer capture on focus gain, and releasing held input on focus loss.
     *
     * <p>Capture is requested on every focus gain rather than once: it ends
     * whenever the window loses focus (a sheet, a dialog, the notification
     * shade), and nothing signals that it can be requested again. Requesting it
     * without a mouse costs nothing.
     */
    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (hasWindowFocus) {
            requestFocus();
            syncPointerCapture();
            softInput.sync();
        } else if (externalW == 0) {
            // Held at the far end, as in suspendInput(). Not in a
            // Presentation: input arrives from the phone, whose focus is
            // the one that matters, and the activity's onStop suspends it.
            mouse.cancel();
            keys.releaseAll();
            ctrlAltArmed = false;
        }
    }

    private void syncPointerCapture() {
        setPointerIcon(!cursorLocal
                ? PointerIcon.getSystemIcon(getContext(), PointerIcon.TYPE_NULL) : null);
        // In a Presentation the phone-side input surface owns capture; this
        // window claiming it would take the mouse away from that surface.
        if (externalW == 0 && cfg.mouseCapture && !cursorLocal
                && hasWindowFocus() && isFocused()) {
            requestPointerCapture();
        } else if (hasPointerCapture()) {
            releasePointerCapture();
        }
    }

    @Override
    public void mouseActivity() {
        invalidate();
    }

    // ---- physical keyboard --------------------------------------------------

    /** Set by the Ctrl+Alt gesture: the cursor belongs to the local desktop. */
    private boolean cursorLocal;
    private boolean externalControls;

    /** Whether the cursor is local; read by the phone-side input surface. */
    public boolean cursorLocal() {
        return cursorLocal;
    }

    public boolean capturesSystemKeyboard() {
        return !onExternalScreen() || !cursorLocal;
    }

    /**
     * Told when the Ctrl+Alt switch flips, so a phone-side input surface
     * (the desktop in a Presentation, input captured on the phone) can
     * take or release pointer capture to match.
     */
    private Runnable cursorModeListener;

    public void setCursorModeListener(Runnable listener) {
        cursorModeListener = listener;
    }

    /** Both Ctrl and Alt are down and nothing else has been pressed since. */
    private boolean ctrlAltArmed;

    /**
     * Every key event the focused session gets. {@link PhysicalKeyboard} refuses
     * the ones this client handles itself (mainly Back, which leaves the
     * session), and those fall through to Android. Here rather than in the
     * activity, which is dispatched first and would also take the keys meant
     * for a sheet open over this screen.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        if (mouseSideButton(ev)) {
            return true;
        }
        final boolean forward = capturesSystemKeyboard();
        captureGesture(ev);
        if (!forward || !capturesSystemKeyboard()) {
            return super.dispatchKeyEvent(ev);
        }
        if (keys.onKeyEvent(ev, this::externalKeyTyped)) {
            return true;
        }
        return super.dispatchKeyEvent(ev);
    }

    /** Release modifiers if the optional accessibility filter is disabled mid-chord. */
    public void releaseHardwareKeys() {
        keys.releaseAll();
    }

    /**
     * A mouse's side buttons can arrive as Back/Forward key events instead
     * of motion button state. Back is reserved (it leaves this screen), so a
     * mouse Back would raise the disconnect prompt; route both to the far
     * end as the X1/X2 buttons they are.
     *
     * <p>Which events are a mouse's is the hard part: the source is not
     * reliable evidence. A Bluetooth mouse with a keyboard profile (and at
     * least one vivo ROM) delivers its side buttons with a keyboard source,
     * which the original mouse-source-only test dropped on the floor — the
     * buttons did nothing at all in secondary-display mode. So, in order:
     * a mouse source is a mouse; a device that reports mouse sources is a
     * mouse whatever this event claims; Forward is taken from anyone,
     * since no keyboard sends it; and Back from an unknown or virtual
     * device while pointer capture is held is a side button, capture being
     * the state that says the mouse belongs to the far end. Back from a
     * device that is plainly a keyboard keeps its meaning, capture or not.
     * Every candidate is logged with its shape, so one device test says
     * how a given ROM delivers these.
     */
    private boolean mouseSideButton(KeyEvent ev) {
        final int button;
        switch (ev.getKeyCode()) {
            case KeyEvent.KEYCODE_BACK -> button = MotionEvent.BUTTON_BACK;
            case KeyEvent.KEYCODE_FORWARD -> button = MotionEvent.BUTTON_FORWARD;
            default -> {
                return false;
            }
        }
        final InputDevice device = ev.getDevice();
        final int deviceSources = device != null ? device.getSources() : 0;
        // Equality against the whole constant, not a bit test: the class
        // bits are shared (a touchscreen source carries the pointer class
        // bit too) and would pass a plain mask.
        final boolean mouseSource = (ev.getSource() & InputDevice.SOURCE_MOUSE)
                        == InputDevice.SOURCE_MOUSE
                || (ev.getSource() & InputDevice.SOURCE_MOUSE_RELATIVE)
                        == InputDevice.SOURCE_MOUSE_RELATIVE;
        final boolean mouseDevice = (deviceSources & InputDevice.SOURCE_MOUSE)
                        == InputDevice.SOURCE_MOUSE
                || (deviceSources & InputDevice.SOURCE_MOUSE_RELATIVE)
                        == InputDevice.SOURCE_MOUSE_RELATIVE;
        final boolean keyboardDevice = !mouseDevice
                && (deviceSources & InputDevice.SOURCE_KEYBOARD)
                        == InputDevice.SOURCE_KEYBOARD;
        final boolean side = mouseSource || mouseDevice
                || ev.getKeyCode() == KeyEvent.KEYCODE_FORWARD
                || (!keyboardDevice && pointerCaptured && !cursorLocal);
        Log.i(TAG, "side-button candidate: keycode=" + ev.getKeyCode()
                + " action=" + ev.getAction()
                + " repeat=" + ev.getRepeatCount()
                + " source=0x" + Integer.toHexString(ev.getSource())
                + " deviceId=" + ev.getDeviceId()
                + " device=" + (device != null ? device.getName() : "null")
                + " deviceSources=0x" + Integer.toHexString(deviceSources)
                + " captured=" + pointerCaptured
                + " local=" + cursorLocal
                + " -> " + (side ? "X1/X2" : "not a mouse button"));
        if (!side) {
            return false;
        }
        if (cursorLocal) {
            return true; // parked with the rest of the physical mouse
        }
        switch (ev.getAction()) {
            case KeyEvent.ACTION_DOWN -> mouse.keyButton(button, true);
            case KeyEvent.ACTION_UP -> mouse.keyButton(button, false);
            default -> {
            }
        }
        return true;
    }

    /**
     * Ctrl+Alt tapped on its own — both modifiers down, then released with no
     * other key in between — switches the cursor between the remote desktop
     * and the local one. A real Ctrl+Alt+... combination disarms the gesture,
     * so Ctrl+Alt+Del and friends still reach the far end untouched. The
     * held remote keys are released when leaving remote capture.
     */
    private void captureGesture(KeyEvent ev) {
        switch (ev.getKeyCode()) {
            case KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT,
                    KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> {
                if (ev.getAction() == KeyEvent.ACTION_DOWN) {
                    if (ev.getRepeatCount() == 0 && ev.isCtrlPressed() && ev.isAltPressed()) {
                        ctrlAltArmed = true;
                    }
                } else if (ev.getAction() == KeyEvent.ACTION_UP && ctrlAltArmed) {
                    ctrlAltArmed = false;
                    toggleCursor();
                }
            }
            default -> {
                if (ev.getAction() == KeyEvent.ACTION_DOWN) {
                    ctrlAltArmed = false;
                }
            }
        }
    }

    /**
     * Remote: pointer capture on (if the setting allows) and mouse motion
     * drives the remote cursor. Local: capture released and physical-mouse
     * events swallowed at the entry points above, so the local cursor is
     * free for the window chrome and the remote cursor stays parked instead
     * of trailing it as a second cursor. On an external display, switching
     * also controls the touch widgets and physical keyboard forwarding.
     */
    private void toggleCursor() {
        cursorLocal = !cursorLocal;
        if (onExternalScreen()) {
            cancelTouches(SystemClock.uptimeMillis());
            if (!cursorLocal) {
                dismissSessionMenu();
                setShortcutKeyboardVisible(false);
            }
            applyControls();
        }
        if (cursorLocal) {
            mouse.cancel();
            // Anything held at the switch is let go:
            // its release may land on a local window instead, and a stuck
            // modifier at the far end looks like a broken keyboard. The
            // still-held half of the Ctrl+Alt chord is released here too;
            // its physical up is then refused as unheld, as designed.
            keys.releaseAll();
        }
        syncPointerCapture();
        if (cursorModeListener != null) {
            cursorModeListener.run();
        }
        invalidate();
        Toast.makeText(getContext(),
                cursorLocal ? "Cursor: local" : "Cursor: remote",
                Toast.LENGTH_SHORT).show();
    }

    @Override
    public void keyboardActivity() {
        invalidate();
    }

    /**
     * A key from somewhere other than the extension row (the system IME or a
     * physical keyboard). The row is notified so that a one-shot modifier armed
     * on it is consumed and its info bar is updated.
     */
    private void externalKeyTyped(int keysym) {
        keyboard.externalKey(keysym);
        invalidate();
    }

    // ---- ZoomSink ----------------------------------------------------------

    @Override
    public void zoomBegan() {
        baseScale = viewport.getScale();
    }

    @Override
    public void zoomChanged(float factor) {
        viewport.setScale(baseScale * factor);
        if (cfg.recentreCursorOnZoom) {
            cursor.centreCursor(true);
        }
        invalidate();
    }

    /**
     * A pinch also pans, but only when the far end owns the cursor: there is no
     * centre-follow then, so a desktop bigger than the window could not
     * otherwise be navigated. When the cursor is local the view already follows
     * it, and a pan would drag the pointer across the desktop during a gesture
     * meant only for viewing.
     */
    @Override
    public void zoomPanned(float screenDx, float screenDy) {
        if (cursor.isRelative()) {
            viewport.panBy(screenDx, screenDy);
            invalidate();
        }
    }

    @Override
    public void zoomEnded() {
        baseScale = viewport.getScale();
    }

    @Override
    public void scaleCentre(float screenX, float screenY) {
        viewport.setFocus(viewport.toDesktopX(screenX), viewport.toDesktopY(screenY));
    }

    private void setMouseMode(MouseMode mode) {
        if (mouseMode == mode) {
            return;
        }
        final long now = SystemClock.uptimeMillis();
        cancelTouches(now);
        gestures.cancelAll(now);
        if (mouseMode == MouseMode.TOUCH) {
            virtualX = cursor.x();
            virtualY = cursor.y();
        }
        mouseMode = mode;
        floatingMouse.setVisible(mode == MouseMode.MOUSE && showTouchControls());
        syncToolbarState();
        onCursorChanged();
    }

    private void moveVirtualPointer(float dx, float dy) {
        if (!desktopKnown || backend.viewOnly()) {
            return;
        }
        directTouchPosition = false;
        virtualX = viewport.dragPointerX(virtualX, dx);
        virtualY = viewport.dragPointerY(virtualY, dy);
        cursor.pointAt(virtualX, virtualY);
    }

    @Override
    public void onCursorChanged() {
        if (!virtualMousePlaced && placed && desktopKnown && usesAbsolutePointer()
                && floatingMouse.visible() && floatingMouse.windowRight() > floatingMouse.windowLeft()
                && floatingMouse.windowBottom() > floatingMouse.windowTop()) {
            virtualMousePlaced = true;
            viewport.clearPointerSpace();
            virtualX = viewport.initialPointerX(mouseInsets.left,
                    getWidth() - Math.max(mouseInsets.right, viewport.insetRight()),
                    floatingMouse.windowRight() - floatingMouse.windowLeft());
            virtualY = viewport.initialPointerY(mouseInsets.top,
                    getHeight() - Math.max(mouseInsets.bottom, viewport.insetBottom()),
                    floatingMouse.windowBottom() - floatingMouse.windowTop());
            cursor.pointAt(virtualX, virtualY);
            return;
        }
        if (syncFloatingMouseToCursor()) {
            notifyPhoneWidgets();
        }
        invalidate();
    }

    private boolean syncFloatingMouseToCursor() {
        final boolean anchored = desktopKnown && getWidth() > 0 && getHeight() > 0
                && usesAbsolutePointer() && floatingMouse.visible();
        floatingMouse.setAnchored(anchored);
        if (anchored) {
            virtualX = Viewport.clamp(virtualX, 0, viewport.desktopWidth() - 1);
            virtualY = Viewport.clamp(virtualY, 0, viewport.desktopHeight() - 1);
            final float width = floatingMouse.windowRight() - floatingMouse.windowLeft();
            final float height = floatingMouse.windowBottom() - floatingMouse.windowTop();
            final int right = Math.max(mouseInsets.right, viewport.insetRight());
            final int bottom = Math.max(mouseInsets.bottom, viewport.insetBottom());
            if (directTouchPosition) {
                // A direct tap keeps its screen-to-desktop mapping at the edges.
                return floatingMouse.syncTopLeftTo(
                        Viewport.clamp(viewport.toScreenX(virtualX), mouseInsets.left,
                                Math.max(mouseInsets.left, getWidth() - right - width)),
                        Viewport.clamp(viewport.toScreenY(virtualY), mouseInsets.top,
                                Math.max(mouseInsets.top, getHeight() - bottom - height)));
            }
            viewport.reservePointerSpace(virtualX, virtualY,
                    mouseInsets.left, mouseInsets.top,
                    getWidth() - right, getHeight() - bottom, width, height);
            return floatingMouse.syncTopLeftTo(viewport.toScreenX(virtualX),
                    viewport.toScreenY(virtualY));
        }
        viewport.clearPointerSpace();
        if (!floatingMouse.visible() || cursor.isRelative()) {
            return false;
        }
        final float sx = phoneSurfaceW > 0 && getWidth() > 0
                ? (float) getWidth() / phoneSurfaceW : 1f;
        final float sy = phoneSurfaceH > 0 && getHeight() > 0
                ? (float) getHeight() / phoneSurfaceH : 1f;
        return floatingMouse.syncTopLeftTo(cursor.screenX() / sx, cursor.screenY() / sy);
    }

    /**
     * The extension row treats a click like a key: a one-shot modifier armed on
     * it makes Ctrl+click, and has to be released afterwards or the next click
     * would carry it too.
     */
    @Override
    public void onButtonsReleased() {
        keyboard.externalClick();
    }

    // ---- KeySink -----------------------------------------------------------

    /**
     * Passed straight through: {@link KeySink} and {@link Backend} use the same
     * key event model, where a release is tied to its press by the id rather
     * than the keysym ({@code KeySink} §"The key id").
     */
    @Override
    public void keyDown(int keysym, int keyId) {
        backend.keyDown(keysym, keyId);
        if ((keysym == Keysym.SHIFT_L || keysym == Keysym.SHIFT_R)
                && (keyId < KeySink.ID_FULL_KEYBOARD || keyId >= KeySink.ID_TOOLBAR)
                && externalShiftKeys.add(keyId)) {
            syncFullKeyboardShift();
        }
    }

    @Override
    public void keyUp(int keyId) {
        backend.keyUp(keyId);
        if (externalShiftKeys.remove(keyId)) {
            syncFullKeyboardShift();
        }
    }

    private void syncFullKeyboardShift() {
        if (fullKeyboard.setExternalShiftHeld(!externalShiftKeys.isEmpty()) && fullKeyboard.visible()) {
            invalidate();
            notifyPhoneWidgets();
        }
    }

    // ---- system IME ---------------------------------------------------------

    @Override
    public boolean onCheckIsTextEditor() {
        // Not on an external display: no phone IME there (see
        // setExternalDisplaySize). Physical keyboard events are key
        // events, not an input connection, and are unaffected.
        return externalW <= 0;
    }

    /**
     * {@code TYPE_NULL} with no extract UI: there is no text field here, only a
     * remote machine to send keys to, and declaring that makes an IME send key
     * events rather than editing a document.
     *
     * <p>With the private IME preference on, a password field instead.
     * {@code TYPE_NULL} does not stop a keyboard from learning the words,
     * suggesting them, or uploading them to improve itself, and since this
     * field covers the whole remote machine, a password typed into it looks
     * like any other text. Part of it cannot be marked, so all of it is.
     */
    @Override
    public InputConnection onCreateInputConnection(EditorInfo out) {
        if (externalW > 0) {
            return null;
        }
        final boolean privateIme = AppSettings.privateIme(getContext());
        out.inputType = privateIme
                ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_NULL;
        out.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_ACTION_NONE
                | (privateIme ? EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING : 0);
        return new TextInput(this, this, new TextInput.Watcher() {
            @Override
            public void sent(int keysym) {
                externalKeyTyped(keysym);
            }

            @Override
            public void pasteRequested() {
                pasteClipboard();
            }

            @Override
            public Set<Integer> heldModifiers() {
                return keyboard.heldModifiers();
            }
        });
    }

    /**
     * The window's edges, which change on a rotation or a split screen resize,
     * and the system keyboard under the extension row ({@link SoftInput}). Both
     * are checked, then the insets are applied once: checking only the edges
     * would miss IME changes, since neither a rotation nor a split screen
     * moves the IME.
     */
    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        final Insets gestureInsets = insets.getInsets(WindowInsets.Type.systemGestures());
        final Insets mandatoryInsets = insets.getInsets(WindowInsets.Type.mandatorySystemGestures());
        if (!systemGestures.equals(gestureInsets) || !mandatoryGestures.equals(mandatoryInsets)) {
            systemGestures = gestureInsets;
            mandatoryGestures = mandatoryInsets;
            applyGestureExclusion();
        }
        final int[] edges = windowEdges(insets);
        boolean changed = !Arrays.equals(edges, windowEdges);
        windowEdges = edges;
        // The floating mouse uses the visible area. Applying the corner
        // radius along the full edge stops a drag early even at mid-screen.
        final Insets visibleEdges = insets.getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        changed |= !mouseInsets.equals(visibleEdges);
        mouseInsets = visibleEdges;
        final int visibleBottom = visibleEdges.bottom;
        changed |= toolbarBottomInset != visibleBottom;
        toolbarBottomInset = visibleBottom;
        fullKeyboard.setBottomInset(externalW > 0 ? 0 : visibleBottom);
        // Not short-circuiting: the IME is checked whatever the edges did.
        changed |= softInput.imeInsets(insets);
        if (changed) {
            applyInsets();
            invalidate();
        }
        return super.onApplyWindowInsets(insets);
    }

    /**
     * How much of each edge of this window is obstructed. The bars and the
     * cutout are insets; the rounded corners are a radius per corner, and each
     * side takes the larger of its two corners, since a picture that far in
     * from the edge clears the arc at both ends.
     *
     * <p>Ignoring visibility, for the reason
     * {@link WindowFollower#deviceSize} gives: a hidden bar comes back, and
     * limits that changed every time sticky immersive showed one would move the
     * picture with them.
     */
    private static int[] windowEdges(WindowInsets insets) {
        final android.graphics.Insets bars = insets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        final int tl = cornerRadius(insets, RoundedCorner.POSITION_TOP_LEFT);
        final int tr = cornerRadius(insets, RoundedCorner.POSITION_TOP_RIGHT);
        final int br = cornerRadius(insets, RoundedCorner.POSITION_BOTTOM_RIGHT);
        final int bl = cornerRadius(insets, RoundedCorner.POSITION_BOTTOM_LEFT);
        return new int[]{
                Math.max(bars.left, Math.max(tl, bl)),
                Math.max(bars.top, Math.max(tl, tr)),
                Math.max(bars.right, Math.max(tr, br)),
                Math.max(bars.bottom, Math.max(bl, br)),
        };
    }

    /**
     * Zero for a corner this window does not have (a square display, or a
     * split screen half that does not reach it).
     */
    private static int cornerRadius(WindowInsets insets, int position) {
        final RoundedCorner corner = insets.getRoundedCorner(position);
        return corner == null ? 0 : corner.getRadius();
    }

    // ---- MouseOverlay.Listener ---------------------------------------------

    @Override
    public void overlayChanged() {
        // Bump scroll arms for a drag started while the overlay holds a button,
        // as it does inside the 250 ms click window.
        gestures.setExternalButtonHeld(
                ((overlay.heldMask() | floatingMouse.heldMask()) & Button.DRAG_MASK) != 0);
        softInput.overlayChanged();
        invalidate();
    }

    // ---- FloatingMouse / FullKeyboard listeners ------------------------------

    @Override
    public void floatingMouseChanged() {
        syncFloatingMouseToCursor();
        gestures.setExternalButtonHeld(
                ((overlay.heldMask() | floatingMouse.heldMask()) & Button.DRAG_MASK) != 0);
        syncToolbarState();
        invalidate();
        notifyPhoneWidgets();
    }

    @Override
    public void floatingMouseMoved(float fractionX, float fractionY) {
        // Re-align to the arrow first (the viewport may have panned under
        // the drag), then persist where the body actually ended up.
        syncFloatingMouseToCursor();
        AppSettings.setFloatingMousePosition(getContext(),
                floatingMouse.fractionX(), floatingMouse.fractionY());
    }

    @Override
    public void fullKeyboardChanged() {
        syncToolbarState();
        applyInsets();
        invalidate();
        notifyPhoneWidgets();
    }

    /** The capture surface redraws its copy of the phone-side widgets. */
    private Runnable phoneWidgetsListener;

    public void setPhoneWidgetsListener(Runnable listener) {
        phoneWidgetsListener = listener;
    }

    private void notifyPhoneWidgets() {
        if (phoneWidgetsListener != null) {
            phoneWidgetsListener.run();
        }
    }

    // ---- ExtensionKeyboard.Listener ----------------------------------------

    @Override
    public void keyboardChanged() {
        if (keyboard.visible() && fullKeyboard.visible()) {
            // One keyboard at a time: the IME + row, or the full keyboard.
            fullKeyboard.setVisible(false);
        }
        softInput.keyboardChanged();
        chrome.keyboardChanged(keyboard);
        invalidate();
    }

    /**
     * Return the soft keyboard to its letters, as the original does, which
     * makes the two rows feel like one keyboard: a chord is a modifier on the
     * row plus a letter on the IME, and pressing Ctrl while the IME shows
     * symbols would otherwise mean switching back to letters by hand.
     *
     * <p>{@code restartInput} is the only way: there is no API to show the
     * alphabetic page, only one to tell the IME its target has changed, which
     * every IME handles by returning to its default page.
     */
    @Override
    public void modifierPressed(ExtensionKeyboard.Key key) {
        if (externalW > 0 || !AppSettings.modifierResetsIme(getContext())) {
            return;
        }
        final InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (imm != null && imm.isActive(this)) {
            imm.restartInput(this);
        }
    }

    @Override
    public void keyFeedback(ExtensionKeyboard.Feedback what) {
        if (what == ExtensionKeyboard.Feedback.REPEAT && !subtleHaptics) {
            return;
        }
        performHapticFeedback(switch (what) {
            case LOCK -> HapticFeedbackConstants.LONG_PRESS;
            case PRESS -> HapticFeedbackConstants.KEYBOARD_TAP;
            // TEXT_HANDLE_MOVE is the same tick before API 34.
            case REPEAT -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                    ? HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
                    : HapticFeedbackConstants.TEXT_HANDLE_MOVE;
        });
    }

    /**
     * The row's only action key, which types the clipboard rather than sending
     * Ctrl+V ({@link PasteTyper}).
     */
    @Override
    public void keyAction(String name) {
        if (!ExtensionKeyboard.ACTION_PASTE.equals(name)) {
            return;
        }
        pasteClipboard();
    }

    /**
     * Type the clipboard. Called for the row's Paste key, and for an IME's own
     * clipboard key, which asks the editor to paste rather than committing text
     * ({@link TextInput#performContextMenuAction}).
     */
    private void pasteClipboard() {
        clipboard.read();
        paste.paste(clipboard.current(), PasteTyper.lockedModifiers(keyboard));
    }

    private static boolean canTick(Context ctx) {
        final VibratorManager vm = ctx.getSystemService(VibratorManager.class);
        if (vm == null) {
            return false;
        }
        final Vibrator v = vm.getDefaultVibrator();
        return v != null && v.hasVibrator()
                && v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK);
    }

    /** Keep the shortcut bar reachable above the keyboard drawn over the desktop. */
    private void applyInsets() {
        stopPointerReturn();
        final int right = (int) overlay.insetRightPx();
        int keyboardBottom = Math.max((int) Math.ceil(keyboard.heightPx()), softInput.imeHeight());
        if (externalW <= 0) {
            keyboardBottom = Math.max(keyboardBottom, (int) Math.ceil(fullKeyboard.heightPx()));
        }
        final int bottom = (int) overlay.insetBottomPx();
        // Nothing insets the left or the top, so those margins are the full
        // edge size. Set before the insets so that the re-clamp setInsets ends
        // with comes last; a margin that changed alone re-clamps by itself.
        viewport.setPanMargins(panMargin(windowEdges[0], 0), panMargin(windowEdges[1], 0),
                panMargin(windowEdges[2], right), panMargin(windowEdges[3], bottom));
        if (usesAbsolutePointer()) {
            viewport.setInsets(0, 0, right, bottom);
            viewport.centreOn(viewport.focusX(), viewport.focusY(),
                    Math.max(viewport.getScale(), viewport.minScale()));
            onCursorChanged();
        } else {
            cursor.setInsets(0, 0, right, bottom);
        }
        toolbar.setInsets(windowEdges[0], windowEdges[1], Math.max(windowEdges[2], right),
                Math.max(toolbarBottomInset, Math.max(bottom, keyboardBottom)));
        applyGestureExclusion();
        baseScale = viewport.getScale();
        invalidate();
    }

    /**
     * How far in from one window edge a pan may bring the desktop's edge: the
     * two settings added together, so either alone gives a margin.
     *
     * <p>The edge's obstructed size, if that setting is on, minus the inset
     * already clearing it, since the extension keyboard sits on the navigation
     * bar and the desktop above the keyboard is already clear of the bar. Plus
     * the fixed margin, if set, which is for comfort rather than obstruction and
     * so is not reduced by an inset.
     */
    private int panMargin(int edge, int inset) {
        return (cfg.panMarginInsets ? Math.max(edge - inset, 0) : 0) + (int) cfg.panMarginPx;
    }

    private boolean directViewWasFitted() {
        return usesAbsolutePointer() && placed
                && Math.abs(viewport.getScale() - viewport.minScale()) < 0.001f;
    }

    private boolean usesAbsolutePointer() {
        return !onExternalScreen() && !cursor.isRelative();
    }

    private boolean onExternalScreen() {
        final Display display = getDisplay();
        return externalW > 0 || (display != null && display.getDisplayId() != Display.DEFAULT_DISPLAY);
    }

    private boolean showTouchControls() {
        return !onExternalScreen() || cursorLocal;
    }

    // ---- RegionSink --------------------------------------------------------

    @Override
    public boolean regionTapped(TapRegions.Region region, float x, float y) {
        lastRegion = region.name();
        return controlAction(region.name());
    }

    /**
     * The action for a tap region or toolbar button, in one place so that both
     * do the same thing.
     *
     * @return whether it was handled. The two input actions do not exist on a
     * view-only session: they are refused rather than consumed, so a tap in
     * their region is passed on as a click and visibly does nothing, like a tap
     * anywhere else on a view-only desktop ({@code TapRegions} §"the handler
     * decides"). The toolbar ignores the result, since it does not offer those
     * two.
     */
    private boolean controlAction(String name) {
        switch (name) {
            case TapRegions.DISCONNECT -> host.disconnectRequested();
            case TapRegions.INFORMATION -> host.informationRequested();
            case TapRegions.KEYBOARD -> {
                if (backend.viewOnly() || externalW > 0) {
                    return false;
                }
                setShortcutKeyboardVisible(!shortcutKeyboardVisible());
            }
            case TapRegions.FLOATING_MOUSE -> {
                if (backend.viewOnly()) {
                    return false;
                }
                setMouseMode(mouseMode.next());
            }
            case SYSTEM_KEYBOARD -> {
                if (backend.viewOnly() || externalW > 0) {
                    return false;
                }
                fullKeyboard.setVisible(false);
                softInput.toggleKeyboard();
            }
            case TapRegions.SWITCH_WINDOW -> {
                if (backend.viewOnly()) {
                    return false;
                }
                // Win+Tab: Windows task view tiles every window to pick from.
                keyDown(Keysym.SUPER_L, KeySink.ID_TOOLBAR);
                keyDown(Keysym.TAB, KeySink.ID_TOOLBAR + 1);
                keyUp(KeySink.ID_TOOLBAR + 1);
                keyUp(KeySink.ID_TOOLBAR);
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    // ---- Toolbar.Listener --------------------------------------------------

    @Override
    public void toolbarChanged() {
        chrome.toolbarChanged(toolbar);
        applyGestureExclusion();
        invalidate();
        notifyPhoneWidgets();
    }

    @Override
    public void toolbarAction(String name) {
        lastRegion = name;
        if (MENU.equals(name)) {
            showSessionMenu();
            return;
        }
        if (TapRegions.KEYBOARD.equals(name)) {
            cycleShortcutKeyboard();
            return;
        }
        controlAction(name);
    }

    private void showSessionMenu() {
        if (sessionMenu != null || !isAttachedToWindow()) {
            return;
        }
        final List<SessionMenu.Action> actions = new ArrayList<>();
        if (!backend.viewOnly()) {
            actions.add(new SessionMenu.Action(TapRegions.SWITCH_WINDOW, "switch_window",
                    R.string.session_shortcut_switch_window, true));
        }
        actions.add(new SessionMenu.Action(TapRegions.INFORMATION, "info",
                R.string.session_shortcut_info, false));
        if (!backend.viewOnly() && externalW <= 0) {
            actions.add(new SessionMenu.Action(SYSTEM_KEYBOARD, "full_keyboard",
                    R.string.session_shortcut_system_keyboard, false));
        }
        actions.add(new SessionMenu.Action(TapRegions.DISCONNECT, "disconnect",
                R.string.session_disconnect, false));
        final long now = SystemClock.uptimeMillis();
        cancelTouches(now);
        gestures.cancelAll(now);
        sessionMenu = new SessionMenu(getContext(), chrome, actions, this::controlAction);
        sessionMenu.setOnDismissListener(dialog -> {
            if (dialog == sessionMenu) {
                sessionMenu = null;
                toolbar.setActive(MENU, false);
            }
        });
        sessionMenu.show();
        toolbar.setActive(MENU, true);
    }

    private void dismissSessionMenu() {
        if (sessionMenu != null) {
            sessionMenu.dismiss();
            sessionMenu = null;
            toolbar.setActive(MENU, false);
        }
    }

    private void cycleShortcutKeyboard() {
        if (backend.viewOnly()) {
            return;
        }
        if (!shortcutKeyboardVisible()) {
            setShortcutKeyboardVisible(true);
        } else if (!shortcutKeyboardPinned) {
            shortcutKeyboardPinned = true;
            syncToolbarState();
        } else {
            setShortcutKeyboardVisible(false);
        }
    }

    private void setShortcutKeyboardVisible(boolean visible) {
        shortcutKeyboardPinned = false;
        softInput.setKeyboardVisible(false);
        fullKeyboard.setVisible(visible);
    }

    private boolean shortcutKeyboardVisible() {
        return fullKeyboard.visible() || keyboard.visible();
    }

    @Override
    public void toolbarMoved(float x, float y) {
        AppSettings.setToolbarPosition(getContext(), x, y);
    }

    /** Let the desktop receive side-edge touches that Android allows games and apps to claim. */
    private void applyGestureExclusion() {
        final List<Rect> exclusions = new ArrayList<>(3);
        if (toolbar.visible() && !toolbar.items().isEmpty()) {
            exclusions.add(new Rect((int) toolbar.left(), (int) toolbar.top(),
                    (int) Math.ceil(toolbar.right()), (int) Math.ceil(toolbar.bottom())));
        }
        if (externalW == 0 && AppSettings.immersive(getContext())) {
            final int width = getWidth();
            final int top = mandatoryGestures.top;
            final int bottom = getHeight() - Math.max(mandatoryGestures.bottom, softInput.imeHeight());
            if (width > 0 && bottom > top) {
                if (systemGestures.left > mandatoryGestures.left) {
                    exclusions.add(new Rect(mandatoryGestures.left, top,
                            Math.min(width, systemGestures.left), bottom));
                }
                if (systemGestures.right > mandatoryGestures.right) {
                    exclusions.add(new Rect(Math.max(0, width - systemGestures.right), top,
                            width - mandatoryGestures.right, bottom));
                }
            }
        }
        setSystemGestureExclusionRects(exclusions);
    }

    /** Apply the session's shortcut bar and tap region preferences. */
    public void applyControls() {
        final Context ctx = getContext();
        final boolean external = onExternalScreen();
        if (external != externalControls) {
            externalControls = external;
            cursorLocal = false;
        }
        final boolean show = showTouchControls();
        gestures.setRegions(show && AppSettings.regionsShown(ctx) ? tapRegions : null, this);
        toolbar.setVisible(show && AppSettings.toolbarShown(ctx));
        floatingMouse.setVisible(show && mouseMode == MouseMode.MOUSE);
        syncToolbarState();
        applyGestureExclusion();
        invalidate();
    }

    private void syncToolbarState() {
        if (toolbar == null) {
            return; // still constructing; the toolbar syncs when it exists
        }
        final boolean keyboardVisible = shortcutKeyboardVisible();
        if (!keyboardVisible) {
            shortcutKeyboardPinned = false;
        }
        if (backend.viewOnly()) {
            toolbar.setItems(List.of(MENU_ITEM));
        } else {
            final String mouseIcon = mouseMode == MouseMode.TOUCH ? "touchscreen" : "mouse";
            final String keyboardIcon = !keyboardVisible ? "keyboard_hidden"
                    : shortcutKeyboardPinned ? "keyboard_pinned" : "keyboard";
            toolbar.setItems(List.of(new Toolbar.Item(TapRegions.FLOATING_MOUSE, mouseIcon),
                    new Toolbar.Item(TapRegions.KEYBOARD, keyboardIcon), MENU_ITEM));
        }
        toolbar.setActive(TapRegions.KEYBOARD, keyboardVisible);
        toolbar.setActive(TapRegions.FLOATING_MOUSE, floatingMouse.visible());
        toolbar.setActive(TapRegions.FULL_KEYBOARD, fullKeyboard.visible());
    }

    /**
     * A connection option this screen depends on changed. Currently only
     * view-only, which is a control on the connection panel and so can be
     * turned on with the keyboard and the overlay open; both are then hidden
     * ({@link SoftInput#hideAll}).
     */
    public void optionsChanged() {
        if (backend.viewOnly()) {
            dismissSessionMenu();
            softInput.hideAll();
            setMouseMode(MouseMode.TOUCH);
            fullKeyboard.setVisible(false);
        }
        syncToolbarState();
        invalidate();
    }

    // ---- drawing -----------------------------------------------------------

    @Override
    protected void onDraw(Canvas c) {
        c.drawColor(mirror != null ? 0xff000000 : emptyColor);

        if (mirror != null) {
            // Read the visible changed tiles on the drawing thread, because a
            // fetch must never queue behind connection work. Off-screen tiles
            // stay dirty until they are visible.
            mirror.update(backend,
                    viewport.toDesktopX(0), viewport.toDesktopY(0),
                    viewport.toDesktopX(getWidth()), viewport.toDesktopY(getHeight()));
            final int save = c.save();
            c.translate(viewport.originX(), viewport.originY());
            c.scale(viewport.getScale(), viewport.getScale());
            mirror.draw(c, bitmapPaint);
            c.restoreToCount(save);
            drawCursor(c);
            // Here rather than on the backend's frame notification, which is
            // also sent when the desktop size arrives, before there are any
            // pixels.
            if (!firstFrameSeen) {
                firstFrameSeen = true;
                post(host::firstFrame);
            }
        }

        if (overlay.visible()) {
            chrome.drawOverlay(c, overlay);
        }
        if (externalW <= 0) {
            drawFloatingMouse(c, 1f, 1f, onExternalScreen() ? 18f : cfg.dp(10));
            chrome.drawFullKeyboard(c, fullKeyboard);
        } else if (phoneSurfaceW > 0 && phoneSurfaceH > 0) {
            final float sx = (float) getWidth() / phoneSurfaceW;
            final float sy = (float) getHeight() / phoneSurfaceH;
            drawFloatingMouse(c, sx, sy, 18f);
        }
        if (keyboard.visible() && chrome.drawKeyboard(c, keyboard, getWidth(), cursor.screenY())) {
            postInvalidateOnAnimation();
        }
        if (chrome.drawToolbar(c, toolbar, getWidth(), getHeight(),
                cursor.screenX(), cursor.screenY())) {
            postInvalidateOnAnimation();
        }

        // Over the desktop, and under the status panel, which is a separate
        // view above this one.
        if (regionHints != null) {
            chrome.drawRegionHints(c, tapRegions, getWidth(), getHeight(), 1f, regionHints::get);
        }
        if (hudVisible) {
            hud.draw(c, getWidth(), getHeight(), mirror, backendState, lastRegion,
                    softInput.imeHeight(), hasPointerCapture());
            // The rates need a next frame to compare against, and a still
            // desktop produces none.
            postInvalidateOnAnimation();
        }
    }

    private void drawFloatingMouse(Canvas c, float sx, float sy, float arrowSize) {
        if (!floatingMouse.visible() || floatingMouse.windowRight() <= floatingMouse.windowLeft()) {
            return;
        }
        final int save = c.save();
        c.scale(sx, sy);
        chrome.drawFloatingMouse(c, floatingMouse);
        c.restoreToCount(save);
        chrome.drawPointerArrow(c, floatingMouse.windowLeft() * sx,
                floatingMouse.windowTop() * sy, arrowSize);
    }

    private void drawCursor(Canvas c) {
        // Relative-pointer backends provide the cursor in the desktop image.
        if (cursor.isRelative() || cursorLocal) {
            return;
        }
        final boolean external = onExternalScreen();
        final boolean returning = pointerReturnAnimator != null;
        final float x = returning ? viewport.toScreenX(virtualX) : cursor.screenX();
        final float y = returning ? viewport.toScreenY(virtualY) : cursor.screenY();
        // The virtual mouse draws its own arrow when it shares the cursor hotspot.
        if (externalW <= 0 && floatingMouse.visible()
                && Math.abs(x - floatingMouse.windowLeft()) < 1f
                && Math.abs(y - floatingMouse.windowTop()) < 1f) {
            return;
        }
        if (cursorShape != null && !cursorShape.isRecycled()) {
            chrome.drawCursor(c, cursorShape, cursorHotX, cursorHotY, x, y, bitmapPaint,
                    external ? 1f : viewport.getScale());
        } else if (external) {
            chrome.drawPointerArrow(c, x, y, 18f * Viewport.clamp(cfg.cursorScale, 0.25f, 3f));
        } else {
            chrome.drawPointerArrow(c, x, y);
        }
    }

    /** Release the mirror's bitmaps. The backend outlives the view. */
    public void release() {
        stopPointerReturn();
        if (mirror != null) {
            mirror.release();
            mirror = null;
        }
    }
}
