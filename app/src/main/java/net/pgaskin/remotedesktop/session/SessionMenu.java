// SPDX-License-Identifier: GPL-3.0-or-later

package net.pgaskin.remotedesktop.session;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import net.pgaskin.remotedesktop.R;
import net.pgaskin.remotedesktop.control.ui.Chrome;

import java.util.List;
import java.util.function.Consumer;

final class SessionMenu extends Dialog {
    record Action(String id, String icon, int label, boolean showLabel) {}

    private static final int INK = 0xff202f44;
    private final Context context;
    private final Chrome chrome;

    SessionMenu(Context context, Chrome chrome, List<Action> actions, Consumer<String> onAction) {
        super(context);
        this.context = context;
        this.chrome = chrome;
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        final LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(12), dp(16), dp(16));

        final LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        final View close = icon("menu_close", 21);
        close.setBackground(buttonBackground(0xffdbe4ef, 22));
        close.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        close.setContentDescription(context.getString(R.string.session_shortcut_close));
        close.setFocusable(true);
        close.setOnClickListener(v -> dismiss());
        header.addView(close, new LinearLayout.LayoutParams(dp(44), dp(44)));
        content.addView(header);

        final int columns = actions.size() == 1 ? 1 : 2;
        for (int start = 0; start < actions.size(); start += columns) {
            final LinearLayout row = new LinearLayout(context);
            for (Action action : actions.subList(start, Math.min(start + columns, actions.size()))) {
                final LinearLayout tile = new LinearLayout(context);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER);
                tile.setMinimumHeight(dp(72));
                tile.setPadding(dp(8), dp(8), dp(8), dp(8));
                tile.setBackground(buttonBackground(0xfff8fafd, 14));
                final String label = context.getString(action.label());
                tile.setContentDescription(label);
                if (!action.showLabel()) {
                    tile.setTooltipText(label);
                }
                tile.setFocusable(true);
                tile.setOnClickListener(v -> {
                    dismiss();
                    onAction.accept(action.id());
                });

                tile.addView(icon(action.icon(), 25), new LinearLayout.LayoutParams(dp(32), dp(32)));
                if (action.showLabel()) {
                    final TextView text = new TextView(context);
                    text.setText(label);
                    text.setTextSize(13);
                    text.setTextColor(INK);
                    text.setGravity(Gravity.CENTER);
                    text.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    tile.addView(text);
                }
                final LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1);
                cell.setMargins(dp(4), dp(6), dp(4), dp(2));
                row.addView(tile, cell);
            }
            content.addView(row);
        }

        final ScrollView panel = new ScrollView(context);
        panel.setBackground(rounded(0xffedf2f8, 24));
        panel.setClipToOutline(true);
        panel.addView(content);
        setContentView(panel);
        setCanceledOnTouchOutside(true);

        final Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        final WindowManager.LayoutParams attrs = window.getAttributes();
        attrs.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        attrs.y = dp(22);
        attrs.dimAmount = 0.5f;
        window.setAttributes(attrs);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
    }

    @Override
    protected void onStart() {
        super.onStart();
        final int width = context.getResources().getDisplayMetrics().widthPixels;
        getWindow().setLayout(Math.max(1, Math.min(dp(360), width - dp(32))),
                WindowManager.LayoutParams.WRAP_CONTENT);
    }

    private View icon(String id, int size) {
        final View icon = new View(context) {
            @Override
            protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                final float pixels = dp(size);
                chrome.drawToolbarIcon(canvas, id, (getWidth() - pixels) / 2,
                        (getHeight() - pixels) / 2, pixels, INK);
            }
        };
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return icon;
    }

    private RippleDrawable buttonBackground(int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x30395578), rounded(color, radius), null);
    }

    private GradientDrawable rounded(int color, int radius) {
        final GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
