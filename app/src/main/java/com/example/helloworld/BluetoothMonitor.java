package com.example.helloworld;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.util.Log;

/** Logs Bluetooth ACL / HFP connect-disconnect events so we can tell whether a headset is attached. */
public class BluetoothMonitor extends BroadcastReceiver {
    private static final String TAG = "BtMonitor";

    /** Last known headset info for the UI, e.g. "小米耳机 (HFP 已连接)". */
    private static volatile String lastDeviceInfo = "未检测到蓝牙耳机";

    public static String getLastDeviceInfo() {
        return lastDeviceInfo;
    }

    /** 由轮询结果直接更新（这台机器的 ACL/HFP 广播不可靠，不能只靠 onReceive）。 */
    public static void setLastDeviceInfo(String info) {
        if (info != null && !info.isEmpty()) lastDeviceInfo = info;
    }

    /**
     * Proactively query currently connected headset (ACL + HFP) at startup, since
     * connect broadcasts sent before our receiver was registered are missed.
     */
    public static void refresh(Context context) {
        EventLogger logger = EventLogger.get(context);
        try {
            if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                logger.log("BT", "缺少BLUETOOTH_CONNECT权限，无法查询蓝牙设备");
                return;
            }
            BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
            if (adapter == null) {
                logger.log("BT", "蓝牙不可用");
                return;
            }
            // List bonded devices; HFP connection is confirmed by ACTION_CONNECTION_STATE_CHANGED.
            for (BluetoothDevice dev : adapter.getBondedDevices()) {
                logger.log("BT", "已配对: " + safeName(dev) + " [" + dev.getAddress() + "]");
            }
            logger.log("BT", "已配对设备数=" + adapter.getBondedDevices().size());

            // Proactively query connected HFP devices via a profile proxy.
            final EventLogger flogger = logger;
            adapter.getProfileProxy(context, new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    try {
                        if (profile == BluetoothProfile.HEADSET) {
                            BluetoothHeadset hs = (BluetoothHeadset) proxy;
                            for (BluetoothDevice dev : hs.getConnectedDevices()) {
                                lastDeviceInfo = safeName(dev) + " (HFP通话音频已连接)";
                                flogger.log("BT", "查询到当前HFP已连接耳机: " + lastDeviceInfo);
                            }
                            if (hs.getConnectedDevices().isEmpty()) {
                                flogger.log("BT", "当前无HFP通话音频连接（耳机可能仅连了A2DP媒体音频，或未连接；录音时会自动尝试SCO）");
                            }
                        }
                    } catch (Exception e) {
                        flogger.log("BT", "HFP代理查询失败: " + e.getMessage());
                    } finally {
                        adapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy);
                    }
                }

                @Override
                public void onServiceDisconnected(int profile) {
                }
            }, BluetoothProfile.HEADSET);
        } catch (Exception e) {
            logger.log("BT", "查询蓝牙设备失败: " + e.getMessage());
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) return;
        EventLogger logger = EventLogger.get(context);

        if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)
                || BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
            BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            String name = safeName(dev);
            String addr = dev == null ? "?" : dev.getAddress();
            boolean connected = BluetoothDevice.ACTION_ACL_CONNECTED.equals(action);
            String msg = (connected ? "蓝牙ACL连接" : "蓝牙ACL断开") + ": " + name + " [" + addr + "]";
            logger.log(TAG, msg);
            Log.d(TAG, msg);
        } else if (BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
            int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
            BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            String name = safeName(dev);
            String stateName = state == BluetoothProfile.STATE_CONNECTED ? "已连接"
                    : state == BluetoothProfile.STATE_DISCONNECTING ? "断开中"
                    : state == BluetoothProfile.STATE_CONNECTING ? "连接中" : "已断开";
            String msg = "耳机HFP通话音频 " + stateName + ": " + name;
            logger.log(TAG, msg);
            Log.d(TAG, msg);
            if (state == BluetoothProfile.STATE_CONNECTED) {
                lastDeviceInfo = name + " (HFP通话音频已连接)";
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                lastDeviceInfo = name + " (HFP已断开，仅媒体音频)";
            }
        } else if (android.bluetooth.BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED.equals(action)) {
            // 0=NOT_PLAYING, 1=PLAYING。A2DP 一旦不是 PLAYING，蓝牙栈会把 AVRCP 播放状态
            // 改成 PAUSE，并对耳机的 PAUSE 键做 "music not playing" 过滤——按键就进不来了。
            int state = intent.getIntExtra(android.bluetooth.BluetoothA2dp.EXTRA_STATE, -1);
            boolean playing = state == android.bluetooth.BluetoothA2dp.STATE_PLAYING;
            logger.log(TAG, "A2DP 播放状态=" + (playing ? "PLAYING" : "NOT_PLAYING(" + state + ")"));
        } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
            BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            int bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE);
            logger.log(TAG, "配对状态变化 " + bond + ": " + safeName(dev));
        }
    }

    private static String safeName(BluetoothDevice dev) {
        if (dev == null) return "未知设备";
        try {
            return dev.getName() == null ? dev.getAddress() : dev.getName();
        } catch (SecurityException e) {
            return dev.getAddress();
        }
    }
}
