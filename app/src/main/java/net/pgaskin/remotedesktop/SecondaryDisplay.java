// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: GPL-3.0-or-later

package net.pgaskin.remotedesktop;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.util.Log;
import android.view.Display;

/**
 * Opening a session on an external display on phones with no desktop mode.
 *
 * <p>DeX and the like move the session window to the monitor themselves.
 * Phones without one (vivo's OriginOS, for example) mirror the phone screen
 * and leave the session there, at the phone's shape. Android itself can
 * still start an activity on a secondary display:
 * {@link ActivityOptions#setLaunchDisplayId} is a public API needing no
 * permission, so the home screen asks for the session there and the phone
 * keeps the connection list.
 *
 * <p>Only presentation displays count. A foldable's cover screen is a
 * secondary display too, and it is never where a session belongs, so a
 * display must be in {@link DisplayManager#DISPLAY_CATEGORY_PRESENTATION}
 * (or carry {@link Display#FLAG_PRESENTATION}) and not be the default one.
 *
 * <p>Whether the request is honoured is the vendor's choice: a mirror-mode
 * ROM may quietly start the activity on the phone screen anyway. That is
 * not detectable at launch time, so the intent carries the display asked
 * for ({@link SessionActivity#EXTRA_TARGET_DISPLAY}) and the session screen
 * compares it with the display it actually landed on.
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
     * Start {@code intent} on {@code display}, or plainly when there is none.
     *
     * <p>The intent itself is unchanged apart from the target-display extra:
     * the document identity {@link SessionActivity#intentFor} sets (action,
     * data, {@code NEW_DOCUMENT}) is what makes a relaunch return to the
     * running session's window, and extras take no part in it. No
     * {@code NEW_TASK} either: a document launch already gets its own task,
     * and on DeX, where the home screen is already on the monitor, asking
     * for that same display is a no-op rather than a second window.
     */
    public static void start(Activity from, Intent intent, Display display) {
        if (display == null) {
            from.startActivity(intent);
            return;
        }
        intent.putExtra(SessionActivity.EXTRA_TARGET_DISPLAY, display.getDisplayId());
        final Bundle options = ActivityOptions.makeBasic()
                .setLaunchDisplayId(display.getDisplayId())
                .toBundle();
        Log.i(TAG, "launching session on display " + display.getDisplayId());
        from.startActivity(intent, options);
    }

    /** The display this activity's window is on, or the default display. */
    public static int currentId(Activity activity) {
        final Display d = activity.getDisplay();
        return d != null ? d.getDisplayId() : Display.DEFAULT_DISPLAY;
    }
}
