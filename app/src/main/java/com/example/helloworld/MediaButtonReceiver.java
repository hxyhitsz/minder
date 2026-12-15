package com.example.helloworld;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * Receives ACTION_MEDIA_BUTTON broadcasts from the system when this app is the
 * registered media button receiver, and forwards them to AudioService.
 */
public class MediaButtonReceiver extends BroadcastReceiver {
    private static final String TAG = "MediaButtonReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_MEDIA_BUTTON.equals(intent.getAction())) return;
        Log.d(TAG, "received ACTION_MEDIA_BUTTON");
        // Forward the whole intent (with EXTRA_KEY_EVENT) to the service so the
        // active MediaSession.Callback handles it through the normal path.
        Intent svc = new Intent(intent);
        svc.setClass(context, AudioService.class);
        svc.setAction(AudioService.ACTION_MEDIA_BUTTON_RECEIVED);
        // 服务在监听时已经是前台服务：普通 startService 合法且不会触发
        // Android 12+ 的后台启动前台服务限制。服务没在跑时才退回 startForegroundService。
        try {
            context.startService(svc);
        } catch (Exception e) {
            Log.w(TAG, "startService failed, fallback to startForegroundService", e);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svc);
                }
            } catch (Exception ignored) {
            }
        }
    }
}
