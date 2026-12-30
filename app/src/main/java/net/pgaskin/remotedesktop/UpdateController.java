// SPDX-License-Identifier: GPL-3.0-or-later
package net.pgaskin.remotedesktop;

import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.LinearLayout;
import android.widget.Toast;
import androidx.activity.ComponentActivity;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;

import com.google.android.material.progressindicator.LinearProgressIndicator;

final class UpdateController {
    // All state transitions run on the main thread.
    private static boolean downloading;
    private static Check pendingCheck;

    static void check(ComponentActivity activity, boolean manual) {
        final long lastCheck = activity.getSharedPreferences("updates", 0).getLong("lastCheck", 0);
        final long age = System.currentTimeMillis() - lastCheck;
        if (!manual && age >= 0 && age < 86400000L) return;
        if (downloading) {
            if (manual) toast(activity, R.string.update_busy);
            return;
        }
        if (pendingCheck != null) {
            // Opening Settings during the startup check reuses the same request.
            if (manual) pendingCheck.attach(activity, true);
            return;
        }
        final Check check = new Check();
        pendingCheck = check;
        check.attach(activity, manual);
        check.worker.start();
    }

    private static final class Check {
        private ComponentActivity activity;
        private boolean manual;
        private AlertDialog progress;
        private final LifecycleEventObserver lifecycle = (owner, event) -> {
            if (event == Lifecycle.Event.ON_DESTROY) cancel();
        };
        private final Thread worker = new Thread(() -> {
            AppUpdate update;
            try {
                update = AppUpdate.latest();
            } catch (Exception e) {
                update = null;
            }
            final AppUpdate result = update;
            new Handler(Looper.getMainLooper()).post(() -> finish(result));
        }, "update-check");

        void attach(ComponentActivity host, boolean requested) {
            if (activity == host && manual == requested) return;
            detach();
            activity = host;
            manual = requested;
            activity.getLifecycle().addObserver(lifecycle);
            if (manual) {
                final var builder = Dialogs.builder(activity);
                final var context = builder.getContext();
                final int padding = Dialogs.padding(activity);
                final LinearLayout content = new LinearLayout(context);
                content.setPadding(padding, Dialogs.dp(context, 20), padding, Dialogs.dp(context, 12));
                final LinearProgressIndicator indicator = new LinearProgressIndicator(context);
                indicator.setIndeterminate(true);
                content.addView(indicator, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                progress = builder.setTitle(R.string.update_checking)
                        .setView(content)
                        .setNegativeButton(android.R.string.cancel, (dialog, button) -> cancel())
                        .create();
                progress.setCanceledOnTouchOutside(false);
                progress.setOnCancelListener(dialog -> cancel());
                progress.show();
            }
        }

        private void detach() {
            if (activity != null) {
                activity.getLifecycle().removeObserver(lifecycle);
                activity = null;
            }
            if (progress != null) {
                progress.dismiss();
                progress = null;
            }
        }

        private void cancel() {
            if (pendingCheck != this) return;
            pendingCheck = null;
            detach();
            worker.interrupt();
        }

        private void finish(AppUpdate update) {
            // A cancelled request must never replace the dialog for a retry.
            if (pendingCheck != this) return;
            pendingCheck = null;
            final ComponentActivity host = activity;
            detach();
            if (!visible(host)) return;
            if (update == null) {
                if (manual) toast(host, R.string.update_failed);
                return;
            }
            host.getSharedPreferences("updates", 0).edit()
                    .putLong("lastCheck", System.currentTimeMillis()).apply();
            if (update.code <= BuildConfig.VERSION_CODE) {
                if (manual) toast(host, R.string.update_current);
                return;
            }
            final AlertDialog offer = Dialogs.builder(host)
                    .setTitle(R.string.update_available)
                    .setMessage(host.getString(R.string.update_offer, update.tag))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.update_action,
                            (dialog, button) -> download(host, update))
                    .create();
            offer.setCanceledOnTouchOutside(false);
            final LifecycleEventObserver dismissOnDestroy = (owner, event) -> {
                if (event == Lifecycle.Event.ON_DESTROY) offer.dismiss();
            };
            host.getLifecycle().addObserver(dismissOnDestroy);
            offer.setOnDismissListener(dialog -> host.getLifecycle().removeObserver(dismissOnDestroy));
            offer.show();
        }
    }

    private static boolean visible(ComponentActivity activity) {
        return !activity.isFinishing() && activity.getLifecycle().getCurrentState()
                .isAtLeast(Lifecycle.State.RESUMED);
    }

    private static void download(ComponentActivity activity, AppUpdate update) {
        if (downloading) return;
        downloading = true;
        AlertDialog progress = Dialogs.builder(activity)
                .setTitle(R.string.update_install)
                .setMessage(update.tag)
                .setNegativeButton(android.R.string.cancel, (dialog, button) -> dialog.cancel())
                .create();
        progress.setCanceledOnTouchOutside(false);
        progress.show();
        Thread worker = new Thread(() -> {
            Intent install = null;
            try {
                java.io.File file = update.download(activity, text ->
                        activity.runOnUiThread(() -> progress.setMessage(text)));
                Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".files", file);
                install = new Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
                // All sources failed or the user cancelled.
            }
            Intent result = install;
            activity.runOnUiThread(() -> {
                downloading = false;
                if (!progress.isShowing()) return;
                progress.dismiss();
                if (!visible(activity)) return;
                if (result == null) toast(activity, R.string.update_failed);
                else install(activity, result);
            });
        }, "update-download");
        progress.setOnCancelListener(dialog -> worker.interrupt());
        LifecycleEventObserver observer = (owner, event) -> {
            if (event == Lifecycle.Event.ON_DESTROY) progress.cancel();
        };
        activity.getLifecycle().addObserver(observer);
        progress.setOnDismissListener(dialog -> activity.getLifecycle().removeObserver(observer));
        worker.start();
    }

    private static void install(ComponentActivity activity, Intent apk) {
        try {
            if (activity.getPackageManager().canRequestPackageInstalls()) {
                activity.startActivity(apk);
                return;
            }
            activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName())));
            activity.getLifecycle().addObserver(new LifecycleEventObserver() {
                private boolean paused;

                @Override public void onStateChanged(androidx.lifecycle.LifecycleOwner owner, Lifecycle.Event event) {
                    if (event == Lifecycle.Event.ON_PAUSE) paused = true;
                    if (paused && event == Lifecycle.Event.ON_RESUME) {
                        owner.getLifecycle().removeObserver(this);
                        if (activity.getPackageManager().canRequestPackageInstalls()) install(activity, apk);
                        else toast(activity, R.string.update_permission);
                    }
                }
            });
        } catch (RuntimeException e) {
            toast(activity, R.string.update_permission);
        }
    }

    private static void toast(ComponentActivity activity, int message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }
}
