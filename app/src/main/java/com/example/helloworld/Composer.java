package com.example.helloworld;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * 全局统一的"跟 Agent 说话"输入条：图片输入 + 长按录音 + 右侧发送。
 * 首页、任务对话、笔记追问、ChatActivity 都复用它。
 */
public class Composer {

    public static final int REQ_COMPOSER_IMAGE = 6001;
    private static WeakReference<Composer> pendingPicker;

    public interface Host {
        void onSubmit(String text);
        void onRecordStart();
        void onRecordStop(boolean send);
        default void onSubmitImage(String text, Uri imageUri) {
            onSubmit(text);
        }
    }

    public final LinearLayout bar;
    public final EditText input;
    public final TextView sendBtn;
    public final TextView imgBtn;

    private final Activity activity;
    private final Host host;
    private final LinearLayout previewRow;
    private final ImageView previewThumb;
    private final TextView previewName;
    private Uri selectedImage;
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

        bar = Ui.col(activity);
        LinearLayout.LayoutParams bp = Ui.matchWrap();
        bp.setMargins(0, Ui.dp(activity, 6), 0, Ui.dp(activity, 12));
        bar.setLayoutParams(bp);

        // 图片预览条（选图后浮现在输入胶囊正上方）
        previewRow = Ui.row(activity);
        previewRow.setGravity(Gravity.CENTER_VERTICAL);
        previewRow.setBackground(Ui.round(activity, 14, 0xFF151920, Ui.STROKE));
        previewRow.setPadding(Ui.dp(activity, 8), Ui.dp(activity, 6), Ui.dp(activity, 10), Ui.dp(activity, 6));
        previewRow.setVisibility(View.GONE);

        previewThumb = new ImageView(activity);
        previewThumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        previewThumb.setBackground(Ui.round(activity, 8, 0xFF1E2430));
        previewThumb.setClipToOutline(true);
        previewRow.addView(previewThumb, Ui.lp(Ui.dp(activity, 40), Ui.dp(activity, 40)));

        previewName = Ui.tv(activity, "已选图片", 11.5f, Ui.BODY);
        previewName.setPadding(Ui.dp(activity, 10), 0, Ui.dp(activity, 6), 0);
        previewRow.addView(previewName, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        previewThumb.setOnClickListener(v -> showFullImage());
        previewName.setOnClickListener(v -> showFullImage());

        TextView clearImg = Ui.tv(activity, "×", 16, Ui.DIM);
        clearImg.setPadding(Ui.dp(activity, 8), Ui.dp(activity, 4), Ui.dp(activity, 4), Ui.dp(activity, 4));
        clearImg.setOnClickListener(v -> clearImage());
        previewRow.addView(clearImg);

        LinearLayout.LayoutParams prp = Ui.matchWrap();
        prp.setMargins(0, 0, 0, Ui.dp(activity, 6));
        bar.addView(previewRow, prp);

        LinearLayout pill = Ui.row(activity);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(Ui.round(activity, 24, 0xF2151920, Ui.STROKE));
        pill.setPadding(Ui.dp(activity, 8), Ui.dp(activity, 4), Ui.dp(activity, 6), Ui.dp(activity, 4));

        imgBtn = Ui.tv(activity, "＋", 17, 0xFF9AA3B2);
        imgBtn.setGravity(Gravity.CENTER);
        imgBtn.setBackground(Ui.circle(activity, 0xFF222834));
        imgBtn.setOnClickListener(v -> pickImage());
        LinearLayout.LayoutParams ilp = Ui.lp(Ui.dp(activity, 34), Ui.dp(activity, 34));
        ilp.setMarginEnd(Ui.dp(activity, 8));
        pill.addView(imgBtn, ilp);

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
        pill.addView(input, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        sendBtn = Ui.tv(activity, "↑", 19, 0xFF7B8290);
        sendBtn.setGravity(Gravity.CENTER);
        sendBtn.setBackground(Ui.circle(activity, 0xFF2A313D));
        sendBtn.setOnClickListener(v -> submit());
        pill.addView(sendBtn, Ui.lp(Ui.dp(activity, 46), Ui.dp(activity, 46)));
        bar.addView(pill, Ui.matchWrap());

        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                refreshSendButton();
            }
        });

        setupHoldToTalk();
    }

    private void refreshSendButton() {
        boolean has = input.getText().toString().trim().length() > 0 || selectedImage != null;
        sendBtn.setBackground(Ui.circle(activity, has ? Ui.ACCENT : 0xFF2A313D));
        sendBtn.setTextColor(has ? 0xFF0B0D10 : 0xFF7B8290);
    }

    private void pickImage() {
        pendingPicker = new WeakReference<>(this);
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        try {
            activity.startActivityForResult(i, REQ_COMPOSER_IMAGE);
        } catch (Exception e) {
            Notify.show(activity, "打不开相册：" + e.getMessage());
        }
    }

    public static boolean handleActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_COMPOSER_IMAGE) return false;
        Composer c = pendingPicker == null ? null : pendingPicker.get();
        pendingPicker = null;
        if (c != null && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            c.attachImage(data.getData());
        }
        return true;
    }

    public void attachImage(Uri uri) {
        this.selectedImage = uri;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 8;
            try (InputStream is = activity.getContentResolver().openInputStream(uri)) {
                Bitmap bm = BitmapFactory.decodeStream(is, null, opts);
                if (bm != null) previewThumb.setImageBitmap(bm);
            }
        } catch (Exception ignored) {
        }
        previewName.setText("已选图片 · 点发送进行识别/对话");
        previewRow.setVisibility(View.VISIBLE);
        refreshSendButton();
    }

    public void clearImage() {
        selectedImage = null;
        previewThumb.setImageDrawable(null);
        previewRow.setVisibility(View.GONE);
        refreshSendButton();
    }

    /** 点击已选图片缩略图时，全屏暗色灯箱放大预览原图。 */
    private void showFullImage() {
        if (selectedImage == null) return;
        final android.app.Dialog dlg = new android.app.Dialog(activity,
                android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        FrameLayout root = new FrameLayout(activity);
        root.setBackgroundColor(0xEE0B0D10);

        ImageView full = new ImageView(activity);
        full.setScaleType(ImageView.ScaleType.FIT_CENTER);
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream is = activity.getContentResolver().openInputStream(selectedImage)) {
                if (is != null) BitmapFactory.decodeStream(is, null, bounds);
            }
            int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
            int sample = 1;
            while (maxDim / sample > 2048) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            try (InputStream is = activity.getContentResolver().openInputStream(selectedImage)) {
                Bitmap bm = is == null ? null : BitmapFactory.decodeStream(is, null, opts);
                if (bm != null) full.setImageBitmap(bm);
            }
        } catch (Exception ignored) {
        }
        root.addView(full, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView close = Ui.tv(activity, "×", 22, Ui.TEXT);
        close.setGravity(Gravity.CENTER);
        close.setBackground(Ui.circle(activity, 0x99222834));
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                Ui.dp(activity, 40), Ui.dp(activity, 40));
        clp.gravity = Gravity.TOP | Gravity.END;
        clp.setMargins(0, Ui.dp(activity, 40), Ui.dp(activity, 18), 0);
        root.addView(close, clp);

        root.setOnClickListener(v -> dlg.dismiss());
        close.setOnClickListener(v -> dlg.dismiss());
        dlg.setContentView(root);
        dlg.show();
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
        Uri img = selectedImage;
        if (text.isEmpty() && img == null) return;
        input.setText("");
        if (img != null) {
            clearImage();
            host.onSubmitImage(text, img);
        } else {
            host.onSubmit(text);
        }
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
