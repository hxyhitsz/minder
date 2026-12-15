package com.example.helloworld;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 统一的 App 内轻提示：顶部下滑的小卡片，替代系统 Toast。
 * 参考 TastyToast / StyleableToast 的观感，但零依赖、跟随本 App 的深色配色。
 */
public class Notify {

    public static final int INFO = 0, OK = 1, WARN = 2;

    private static final Handler H = new Handler(Looper.getMainLooper());
    private static View current;

    public static void show(Activity a, String text) {
        show(a, text, INFO);
    }

    public static void show(Activity a, String text, int kind) {
        if (a == null || a.isFinishing() || a.isDestroyed()
                || text == null || text.trim().isEmpty()) return;
        try {
            final ViewGroup root = a.findViewById(android.R.id.content);
            if (root == null) return;
            dismiss();

            LinearLayout card = new LinearLayout(a);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            int bg, accent, dot;
            if (kind == OK) {
                bg = 0xFF14251C;
                accent = 0xFF5FD08A;
                dot = 0xFF5FD08A;
            } else if (kind == WARN) {
                bg = 0xFF2A1B1E;
                accent = 0xFFE5677A;
                dot = 0xFFE5677A;
            } else {
                bg = 0xFF161C26;
                accent = 0xFF9FC0F5;
                dot = 0xFF9FC0F5;
            }
            GradientDrawable g = new GradientDrawable();
            g.setColor(bg);
            g.setCornerRadius(Ui.dp(a, 14));
            g.setStroke(Ui.dp(a, 1), accent & 0x66FFFFFF | 0x33000000);
            card.setBackground(g);
            card.setPadding(Ui.dp(a, 14), Ui.dp(a, 11), Ui.dp(a, 14), Ui.dp(a, 11));
            card.setElevation(Ui.dp(a, 8));

            View dotView = new View(a);
            GradientDrawable dg = new GradientDrawable();
            dg.setColor(dot);
            dg.setCornerRadius(Ui.dp(a, 4));
            dotView.setBackground(dg);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(Ui.dp(a, 7), Ui.dp(a, 7));
            dlp.setMarginEnd(Ui.dp(a, 10));
            card.addView(dotView, dlp);

            TextView t = new TextView(a);
            t.setText(text);
            t.setTextSize(12.5f);
            t.setTextColor(0xFFE4E9F1);
            t.setMaxLines(3);
            card.addView(t, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            int topInset = 0;
            try {
                android.view.View dv = a.getWindow().getDecorView();
                android.view.WindowInsets wi = dv.getRootWindowInsets();
                if (wi != null) topInset = wi.getInsets(
                        android.view.WindowInsets.Type.statusBars()).top;
                if (topInset == 0) {
                    int res = a.getResources().getIdentifier("status_bar_height", "dimen", "android");
                    if (res > 0) topInset = a.getResources().getDimensionPixelSize(res);
                }
            } catch (Throwable ignored) {
            }
            lp.setMargins(Ui.dp(a, 14), topInset + Ui.dp(a, 8), Ui.dp(a, 14), 0);
            lp.gravity = Gravity.TOP;
            root.addView(card, lp);

            current = card;
            card.setTranslationY(-Ui.dp(a, 60));
            card.setAlpha(0f);
            card.animate().translationY(0).alpha(1f).setDuration(220).start();
            card.setOnClickListener(v -> dismiss());

            H.postDelayed(Notify::dismiss, 2800);
        } catch (Exception ignored) {
        }
    }

    private static void dismiss() {
        final View v = current;
        current = null;
        if (v == null) return;
        try {
            v.animate().translationY(-Ui.dp(v.getContext(), 60)).alpha(0f)
                    .setDuration(180)
                    .withEndAction(() -> {
                        try {
                            ((ViewGroup) v.getParent()).removeView(v);
                        } catch (Exception ignored) {
                        }
                    }).start();
        } catch (Exception ignored) {
        }
    }
}
