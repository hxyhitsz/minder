package com.example.helloworld;

import android.app.Activity;
import android.graphics.Insets;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;

/**
 * 全面屏适配：把 content 让出状态栏 / 手势条，并设置状态栏图标明暗。
 *
 * targetSdk 36 在 Android 15+ 上强制 edge-to-edge，页面内容会画到状态栏下面，
 * 所以要自己把 systemBars 的 inset 加到根布局的 padding 上。
 */
public final class SystemBars {

    private SystemBars() {
    }

    /**
     * @param lightIcons true = 深色图标（浅色背景）；false = 浅色图标（深色背景）
     */
    public interface OnInsets {
        void onInsets(int top, int bottom);
    }

    public static void apply(Activity activity, View root, boolean lightIcons) {
        apply(activity, root, lightIcons, null);
    }

    /**
     * @param onInsets 非空时由调用方自己决定 padding（SystemBars 不再改 padding）
     */
    public static void apply(Activity activity, View root, boolean lightIcons, OnInsets onInsets) {
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, ins) -> {
                Insets bars = ins.getInsets(WindowInsets.Type.systemBars());
                // 键盘弹出时要把底部让出来，否则输入框会被键盘盖住（edge-to-edge 下
                // adjustResize 不再自动生效，只能自己吃 IME inset）
                Insets ime = ins.getInsets(WindowInsets.Type.ime());
                int bottom = Math.max(bars.bottom, ime.bottom);
                if (onInsets != null) {
                    onInsets.onInsets(bars.top, bottom);
                } else {
                    v.setPadding(v.getPaddingLeft(), bars.top, v.getPaddingRight(), bottom);
                }
                return ins;
            });
            WindowInsetsController ctrl = activity.getWindow().getInsetsController();
            if (ctrl != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                ctrl.setSystemBarsAppearance(lightIcons ? mask : 0, mask);
            }
        }
    }
}
