// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: GPL-3.0-or-later

package net.pgaskin.remotedesktop;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.util.Log;
import android.view.Display;

/**
 * Opening a session on an external display on phones with no desktop mode.
 *
 * <p>DeX and the like move the session window to the monitor themselves.
 * Phones without one (vivo's OriginOS, for example) mirror the phone screen
 * and leave the session there, at the phone's shape.
 *
 * <p>Asking the system to start the session activity on the monitor
 * ({@code ActivityOptions.setLaunchDisplayId}) does not work on OriginOS:
 * verified on an X Fold5, the external display stops mirroring and goes
 * black while the session window is composited on the phone screen, and
 * {@code Activity.getDisplay()} still reports the target, so the miss is
 * not even detectable that way. A {@link android.app.Presentation} window
 * is the reliable route: it is created by the app directly on the
 * presentation display, no activity launch involved. So the session
 * activity stays on the phone as the control screen and hosts the desktop
 * view in a Presentation on the monitor (see SessionActivity).
 *
 * <p>Only presentation displays count. A foldable's cover screen is a
 * secondary display too, and it is never where a session belongs, so a
 * display must be in {@link DisplayManager#DISPLAY_CATEGORY_PRESENTATION}
 * (or carry {@link Display#FLAG_PRESENTATION}) and not be the default one.
 *
 * <p>The intent carries the display asked for
 * ({@link SessionActivity#EXTRA_TARGET_DISPLAY}); the session screen
 * decides there whether a Presentation is needed (it is not on DeX, where
 * the activity is already on the monitor).
 */
public final class SecondaryDisplay {

    private static final String TAG = "SecondaryDisplay";

    private SecondaryDisplay() {
    }

    /**
     * The external display a session should open on, or null: none attached,
     * or the setting ({@link AppSettings#secondaryDisplay}) is off.
     *
     * <p>The largest presentation display wins, since a monitor and a
     * presentation dongle can both be attached and the session belongs on
     * the one with room for a desktop.
     */
    public static Display external(Context ctx) {
        if (!AppSettings.secondaryDisplay(ctx)) {
            return null;
        }
        final DisplayManager dm = ctx.getSystemService(DisplayManager.class);
        if (dm == null) {
            return null;
        }
        Display best = null;
        long bestArea = -1;
        for (Display d : dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)) {
            if (d.getDisplayId() == Display.DEFAULT_DISPLAY
                    || d.getState() == Display.STATE_OFF) {
                continue;
            }
            final long area = (long) d.getMode().getPhysicalWidth()
                    * d.getMode().getPhysicalHeight();
            if (area > bestArea) {
                best = d;
                bestArea = area;
            }
        }
        if (best != null) {
            Log.i(TAG, "external display " + best.getDisplayId() + " ("
                    + best.getName() + ", " + best.getMode().getPhysicalWidth()
                    + "x" + best.getMode().getPhysicalHeight() + ")");
        }
        return best;
    }

    /**
     * Start {@code intent}, telling it which external display the desktop
     * belongs on. The activity itself always starts normally (on the phone,
     * or on the monitor under DeX); see the class comment for why
     * {@code setLaunchDisplayId} is not used. Extras take no part in the
     * document identity {@link SessionActivity#intentFor} sets, so a
     * relaunch still returns to the running session's window.
     */
    public static void start(Activity from, Intent intent, Display display) {
        if (display != null) {
            intent.putExtra(SessionActivity.EXTRA_TARGET_DISPLAY,
                    display.getDisplayId());
            Log.i(TAG, "session for external display " + display.getDisplayId()
                    + "; displays: " + dump(from));
        }
        from.startActivity(intent);
    }

    /** Every display, for the log: id, name, state, flags, mode size. */
    public static String dump(Context ctx) {
        final DisplayManager dm = ctx.getSystemService(DisplayManager.class);
        if (dm == null) {
            return "no DisplayManager";
        }
        final StringBuilder out = new StringBuilder();
        for (Display d : dm.getDisplays()) {
            if (out.length() > 0) {
                out.append("; ");
            }
            out.append(d.getDisplayId()).append(' ').append(d.getName())
                    .append(" state=").append(d.getState())
                    .append(" flags=0x").append(Integer.toHexString(d.getFlags()))
                    .append(' ').append(d.getMode().getPhysicalWidth())
                    .append('x').append(d.getMode().getPhysicalHeight());
        }
        return out.toString();
    }

    /** The display this activity's window is on, or the default display. */
    public static int currentId(Activity activity) {
        final Display d = activity.getDisplay();
        return d != null ? d.getDisplayId() : Display.DEFAULT_DISPLAY;
    }
}
