// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: GPL-3.0-or-later

package net.pgaskin.remotedesktop;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;

import net.pgaskin.remotedesktop.session.SessionView;

/**
 * The phone-side input surface while the desktop is in a Presentation on an
 * external display ({@link SecondaryDisplay}).
 *
 * <p>The Presentation window cannot be relied on for input: verified on a
 * vivo X Fold5, the Bluetooth mouse and keyboard stay on the phone display
 * and never reach it, whatever focus the window claims. So this view fills
 * the phone screen instead and forwards everything to the desktop view:
 * pointer capture for the mouse in remote mode (relative deltas, the same
 * path the desktop view uses in its own window), generic motion (hover and
 * wheel) and touch with coordinates scaled from this screen to the
 * monitor's, so the phone doubles as a touchpad. Keyboard events arrive at
 * the activity and are forwarded there.
 *
 * <p>Ctrl+Alt still switches between remote and local: the gesture is
 * recognised by the desktop view from the forwarded keys, and its listener
 * calls {@link #syncCapture} here. Local releases pointer capture and stops
 * forwarding, so the system pointer is free on the phone and the remote
 * cursor stays parked; the keyboard keeps reaching the desktop, which is
 * how Ctrl+Alt switches back.
 */
// No (Context, AttributeSet) constructor: the target is a constructor
// argument, as with SessionView.
@SuppressLint("ViewConstructor")
public final class InputCaptureView extends View {

    private final SessionView target;

    public InputCaptureView(Context ctx, SessionView target) {
        super(ctx);
        this.target = target;
        setBackgroundColor(0xff000000);
        setFocusable(true);
        setFocusableInTouchMode(true);
        // The floating mouse and full keyboard are drawn here, on the
        // phone, while the desktop is on the monitor; their touches are
        // claimed by the desktop view's router after the scaling below,
        // and pointers outside them keep driving the desktop directly.
        target.setPhoneWidgetsListener(this::invalidate);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        target.setPhoneSurfaceSize(w, h);
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        target.drawPhoneWidgets(c);
    }

    /**
     * Never a text editor: this surface forwards a physical mouse,
     * keyboard and touch to the desktop on the monitor, and the phone
     * IME must not rise over it. (The default is already false; stated
     * because focusable-in-touch-mode is what an editor looks like.)
     */
    @Override
    public boolean onCheckIsTextEditor() {
        return false;
    }

    /**
     * Pointer capture exactly when the desktop view would ask for it in its
     * own window: the setting on, remote mode, this window focused. Called
     * on focus gain, on the Ctrl+Alt switch, and when settings return.
     */
    public void syncCapture() {
        setPointerIcon(target.cursorLocal() ? null
                : PointerIcon.getSystemIcon(getContext(), PointerIcon.TYPE_NULL));
        if (target.config().mouseCapture && !target.cursorLocal()
                && hasWindowFocus() && isFocused()) {
            requestPointerCapture();
        } else if (hasPointerCapture()) {
            releasePointerCapture();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (hasWindowFocus) {
            requestFocus();
            syncCapture();
        }
    }

    @Override
    public void onPointerCaptureChange(boolean hasCapture) {
        super.onPointerCaptureChange(hasCapture);
        // The desktop view cancels held mouse buttons when capture ends, so
        // the far end is not left holding one.
        target.onPointerCaptureChange(hasCapture);
    }

    /** A captured mouse: the coordinates are already relative deltas. */
    @Override
    public boolean onCapturedPointerEvent(MotionEvent ev) {
        if (target.cursorLocal()) {
            return true;
        }
        return target.onCapturedPointerEvent(ev);
    }

    /** An uncaptured mouse: hovering, and its wheel. */
    @Override
    public boolean onGenericMotionEvent(MotionEvent ev) {
        if (target.cursorLocal()) {
            return super.onGenericMotionEvent(ev);
        }
        return forward(ev, target::onGenericMotionEvent);
    }

    @Override
    @SuppressLint("ClickableViewAccessibility")
    public boolean onTouchEvent(MotionEvent ev) {
        if (target.cursorLocal()) {
            return false;
        }
        return forward(ev, target::onTouchEvent);
    }

    private interface Sink {
        boolean onEvent(MotionEvent ev);
    }

    /**
     * Forward with coordinates scaled from this screen to the desktop
     * view's, so absolute positions (hover, touch) land in the coordinate
     * space the input stack was sized for. Wheel axes are not positions and
     * pass through untouched.
     */
    private boolean forward(MotionEvent ev, Sink sink) {
        final int w = getWidth(), h = getHeight();
        final int tw = target.getWidth(), th = target.getHeight();
        if (w <= 0 || h <= 0 || tw <= 0 || th <= 0 || (w == tw && h == th)) {
            return sink.onEvent(ev);
        }
        final MotionEvent copy = MotionEvent.obtain(ev);
        final Matrix m = new Matrix();
        m.setScale((float) tw / w, (float) th / h);
        copy.transform(m);
        final boolean handled = sink.onEvent(copy);
        copy.recycle();
        return handled;
    }
}
