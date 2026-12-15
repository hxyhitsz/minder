package com.example.helloworld;

import android.app.Activity;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 全局统一的"跟 Agent 说话"输入条：长按录音、右侧发送。
 * 首页、任务对话、笔记追问都复用它。
 */
public class Composer {

    public interface Host {
        void onSubmit(String text);
        void onRecordStart();
        void onRecordStop(boolean send);
    }

    public final LinearLayout bar;
    public final EditText input;
    public final TextView sendBtn;

    private final Activity activity;
    private final Host host;
    /** 浮层挂载点：默认是 Activity 的 content；在 Dialog 里要换成 dialog 的 decorView。 */
    private ViewGroup overlayHost;
    private LinearLayout overlay;
    private TextView timer, hint;
    private final List<View> bars = new ArrayList<>();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Runnable ticker;
    private long startMs;

    /** 切换占位提示（同一条 bar 在不同页面用不同文案）。 */
    public void setHint(String text) {
        input.setHint(text);
    }

    public Composer(Activity activity, String hintText, Host host) {
        this.activity = activity;
        this.host = host;

        bar = Ui.row(activity);
        bar.setBackground(Ui.round(activity, 24, 0xF2151920, Ui.STROKE));
        bar.setPadding(Ui.dp(activity, 16), Ui.dp(activity, 4), Ui.dp(activity, 6), Ui.dp(activity, 4));
        LinearLayout.LayoutParams bp = Ui.matchWrap();
        bp.setMargins(0, Ui.dp(activity, 6), 0, Ui.dp(activity, 12));
        bar.setLayoutParams(bp);

        input = new EditText(activity);
        input.setHint(hintText);
        input.setHintTextColor(Ui.DIM);
        input.setTextColor(Ui.TEXT);
        input.setTextSize(13);
        input.setSingleLine(true);
        input.setBackground(null);
        input.setPadding(0, Ui.dp(activity, 10), 0, Ui.dp(activity, 10));
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        input.setOnEditorActionListener((v, actionId, event) -> {
            submit();
            return true;
        });
        bar.addView(input, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        sendBtn = Ui.tv(activity, "↑", 19, 0xFF7B8290);
        sendBtn.setGravity(Gravity.CENTER);
        sendBtn.setBackground(Ui.circle(activity, 0xFF2A313D));
        sendBtn.setOnClickListener(v -> submit());
        bar.addView(sendBtn, Ui.lp(Ui.dp(activity, 46), Ui.dp(activity, 46)));

        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                boolean has = e.toString().trim().length() > 0;
                sendBtn.setBackground(Ui.circle(activity, has ? Ui.ACCENT : 0xFF2A313D));
                sendBtn.setTextColor(has ? 0xFF0B0D10 : 0xFF7B8290);
            }
        });

        setupHoldToTalk();
    }

    /** 在 Dialog 里使用时，把录音浮层挂到 Dialog 的窗口上。 */
    public void setOverlayHost(ViewGroup parent) {
        this.overlayHost = parent;
    }

    /** 输入框当前是否有焦点（键盘多半开着）。 */
    public boolean isTyping() {
        return input.hasFocus();
    }

    /** 收起键盘并去掉焦点。 */
    public void blur() {
        try {
            input.clearFocus();
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) activity.getSystemService(
                            android.content.Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
        } catch (Exception ignored) {
        }
    }

    private void submit() {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        input.setText("");
        host.onSubmit(text);
    }

    /** 长按输入框 → 浮层录音；上滑 → 松开取消。 */
    private void setupHoldToTalk() {
        final boolean[] holding = {false};
        final boolean[] cancelling = {false};
        final float[] downY = {0};
        final Runnable[] starter = new Runnable[1];
        final float cancelPx = 60 * activity.getResources().getDisplayMetrics().density;

        // 自己接管触摸：短按 = 聚焦弹键盘；长按 = 录音（不弹键盘）
        // 但只在「空输入框且没在打字」时接管 —— 否则会吃掉 EditText 自己的
        // 点按定位光标、长按选择/剪切/粘贴，输入框就不再是文本框了。
        input.setOnTouchListener((v, e) -> {
            // 只有真的有字时才让位：空输入框里没有光标/选区可操作，
            // 长按继续当录音用；有字时点按定位光标、长按选择剪切都归 EditText。
            boolean typing = input.getText().length() > 0;
            if (typing) {
                if (starter[0] != null) v.removeCallbacks(starter[0]);
                return false;          // 交回给 EditText
            }
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    holding[0] = false;
                    cancelling[0] = false;
                    downY[0] = e.getY();
                    if (starter[0] != null) v.removeCallbacks(starter[0]);
                    starter[0] = () -> {
                        holding[0] = true;
                        // 长按录音：别让输入框抢焦点，否则键盘会弹出来
                        hideKeyboard();
                        v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                        showOverlay();
                        host.onRecordStart();
                    };
                    v.postDelayed(starter[0], 320);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (holding[0]) {
                        boolean up = (e.getY() - downY[0]) < -cancelPx;
                        if (up != cancelling[0]) {
                            cancelling[0] = up;
                            if (up) v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                            updateHint(up);
                        }
                        return true;
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (starter[0] != null) v.removeCallbacks(starter[0]);
                    if (holding[0]) {
                        holding[0] = false;
                        hideOverlay();
                        host.onRecordStop(!cancelling[0]);
                    } else {
                        // 短按：聚焦并弹键盘
                        input.requestFocus();
                        showKeyboard();
                    }
                    return true;
            }
            return false;
        });
    }

    private void showKeyboard() {
        try {
            input.postDelayed(() -> {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager) activity.getSystemService(
                                android.content.Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            }, 60);
        } catch (Exception ignored) {
        }
    }

    private void hideKeyboard() {
        try {
            input.clearFocus();
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) activity.getSystemService(
                            android.content.Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
        } catch (Exception ignored) {
        }
    }

    private void showOverlay() {
        if (overlay == null) {
            overlay = Ui.col(activity);
            overlay.setBackground(Ui.round(activity, 18, 0xFF1C212B, 0xFF303845));
            overlay.setPadding(Ui.dp(activity, 18), Ui.dp(activity, 14),
                    Ui.dp(activity, 18), Ui.dp(activity, 12));
            overlay.setGravity(Gravity.CENTER);

            LinearLayout row = Ui.row(activity);
            row.setGravity(Gravity.CENTER);
            for (int i = 0; i < 7; i++) {
                View b = new View(activity);
                b.setBackground(Ui.round(activity, 2, Ui.ACCENT));
                LinearLayout.LayoutParams lp = Ui.lp(Ui.dp(activity, 4), Ui.dp(activity, 10));
                lp.setMarginEnd(Ui.dp(activity, 4));
                row.addView(b, lp);
                bars.add(b);
            }
            overlay.addView(row);

            timer = Ui.tv(activity, "0:00", 13, Ui.TEXT);
            timer.setPadding(0, Ui.dp(activity, 8), 0, 0);
            overlay.addView(timer);

            hint = Ui.tv(activity, "松开发送 · 上滑取消", 10.5f, Ui.DIM);
            hint.setPadding(0, Ui.dp(activity, 4), 0, 0);
            overlay.addView(hint);

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    Ui.dp(activity, 190), ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.bottomMargin = Ui.dp(activity, 170);
            ViewGroup host = overlayHost != null ? overlayHost
                    : (ViewGroup) activity.findViewById(android.R.id.content);
            host.addView(overlay, lp);
        }
        overlay.setVisibility(View.VISIBLE);
        startMs = System.currentTimeMillis();
        startTicker();
    }

    private void updateHint(boolean cancel) {
        if (hint == null) return;
        hint.setText(cancel ? "松开取消" : "松开发送 · 上滑取消");
        hint.setTextColor(cancel ? 0xFFE5484D : Ui.DIM);
        if (timer != null) timer.setTextColor(cancel ? 0xFFE5484D : Ui.TEXT);
    }

    private void startTicker() {
        stopTicker();
        ticker = new Runnable() {
            @Override
            public void run() {
                if (overlay == null || overlay.getVisibility() != View.VISIBLE) return;
                long s = (System.currentTimeMillis() - startMs) / 1000;
                if (timer != null) {
                    timer.setText(String.format(java.util.Locale.CHINA, "%d:%02d", s / 60, s % 60));
                }
                for (View b : bars) {
                    ViewGroup.LayoutParams lp = b.getLayoutParams();
                    lp.height = Ui.dp(activity, 6 + (int) (Math.random() * 22));
                    b.setLayoutParams(lp);
                }
                ui.postDelayed(this, 100);
            }
        };
        ui.post(ticker);
    }

    private void stopTicker() {
        if (ticker != null) ui.removeCallbacks(ticker);
        ticker = null;
    }

    private void hideOverlay() {
        stopTicker();
        if (overlay != null) overlay.setVisibility(View.GONE);
    }
}
