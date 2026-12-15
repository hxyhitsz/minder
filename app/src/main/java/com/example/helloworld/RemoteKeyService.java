package com.example.helloworld;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 板子 G5 键 → 短视频翻页。
 *
 * 为什么必须是无障碍服务：Android 不给普通 App 注入触摸事件的能力。
 * 唯一合法入口是 {@link AccessibilityService#dispatchGesture}，它产生的是
 * 系统级手势，前台 App 收到的和手指滑动完全一样，抖音无法区分来源。
 *
 * 这个类只做三件事：
 *   1. 保存实例——板子事件在 AudioService 里，拿不到这里的对象引用
 *   2. 判断前台是不是抖音（不是就不动，否则在微信里按一下也滑）
 *   3. 画一条竖直滑动手势并派发
 *
 * 约束（都是系统给的，绕不过）：
 *   - 锁屏状态下没有前台窗口，滑了也没用
 *   - 上一个手势没结束时再次派发会返回 false，所以要限速
 */
public class RemoteKeyService extends AccessibilityService {
    private static final String TAG = "RemoteKey";

    /** 短视频 / 信息流类包名。全屏上下滑就是切视频，信息流里就是翻一屏。
     *  分页器（Reels / Shorts / 抖音推荐）松手吸附，一定是一条；
     *  信息流（主页、瀑布流）是普通滚动，会带惯性。两者都只是"往上滑一次"，不需要 app 配合。 */
    private static final Set<String> VIDEO_PACKAGES = new HashSet<>(Arrays.asList(
            "com.ss.android.ugc.aweme",       // 抖音
            "com.ss.android.ugc.aweme.lite",  // 抖音极速版
            "com.ss.android.ugc.live",        // 抖音火山版
            "com.zhiliaoapp.musically",       // TikTok
            "com.instagram.android",          // Instagram（Reels / 主页）
            "com.google.android.youtube",     // YouTube（Shorts / 首页）
            "com.smile.gifmaker",             // 快手
            "tv.danmaku.bili",                // B 站
            "com.xingin.xhs"));               // 小红书

    /** 连滑太快会被播放器吞掉（手势还没结算完就来了下一条）。 */
    private static final long MIN_GAP_MS = 350;
    /** 一次滑动的时长，太短会被当成 fling 甩过去，太长手感拖沓。 */
    private static final long SWIPE_MS = 120;

    private static volatile RemoteKeyService sInstance;
    private long lastSwipeAt;

    @Override
    protected void onServiceConnected() {
        sInstance = this;
        Log.i(TAG, "无障碍服务已连接");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        /* 只为拿前台包名，不需要常驻监听事件 */
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        sInstance = null;
        Log.i(TAG, "无障碍服务已断开");
        return super.onUnbind(intent);
    }

    /** 用户有没有在设置里打开这个服务。 */
    public static boolean isEnabled() {
        return sInstance != null;
    }

    /**
     * 上/下滑一次。
     *
     * @param next true = 上滑（下一个视频），false = 下滑（上一个视频）
     * @return 手势真的派出去了才 true
     */
    public static boolean swipe(boolean next) {
        RemoteKeyService s = sInstance;
        if (s == null) {
            Log.w(TAG, "无障碍服务没开，忽略翻页请求");
            return false;
        }
        return s.doSwipe(next);
    }

    private boolean doSwipe(boolean next) {
        long now = SystemClock.uptimeMillis();
        if (now - lastSwipeAt < MIN_GAP_MS) return false;

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            CharSequence pkg = root.getPackageName();
            if (pkg == null || !VIDEO_PACKAGES.contains(pkg.toString())) {
                Log.i(TAG, "前台是 " + pkg + "，不是短视频，忽略");
                return false;
            }
        }

        DisplayMetrics dm = getResources().getDisplayMetrics();
        float x = dm.widthPixels * 0.5f;
        /* 抖音全屏视频，上滑 = 下一个。起止点留出安全边距，
         * 别从屏幕最底/最顶起手，那会碰到系统手势区。 */
        float y0 = next ? dm.heightPixels * 0.72f : dm.heightPixels * 0.28f;
        float y1 = next ? dm.heightPixels * 0.28f : dm.heightPixels * 0.72f;

        Path p = new Path();
        p.moveTo(x, y0);
        p.lineTo(x, y1);

        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, SWIPE_MS))
                .build();

        boolean ok = dispatchGesture(g, null, null);
        if (ok) lastSwipeAt = now;
        Log.i(TAG, (next ? "上滑" : "下滑") + (ok ? " 已派发" : " 被拒（上一个还没结束）"));
        return ok;
    }
}
