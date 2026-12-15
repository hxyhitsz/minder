package com.example.helloworld;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;

/**
 * 统一的"底部详情面板"：固定 2/3 屏高、贴底、无动画、任意位置下拉关闭。
 * 笔记详情、任务详情、以后的任何详情都用它，保证行为一致。
 */
public class UiSheet {

    public final Dialog dialog;
    public final LinearLayout header;    // 顶部固定区（不随 body 滚走）
    public final LinearLayout body;      // 内容区（已包在 ScrollView 里）
    public final LinearLayout actions;   // 底部操作区
    public final LinearLayout footer;     // 内容与操作之间的区域（比如对话）

    private final Activity activity;
    private final DragFrame frame;
    private final LinearLayout card;
    private final ScrollView scroller;
    private final LinearLayout handleZone;
    private boolean isFullscreen;
    private boolean isExpanded;
    private int baseTopInset, baseBotInset;
    /** 面板里有输入框正在输入时，点外面先收键盘而不是关面板。 */
    private java.util.function.BooleanSupplier typing;
    private Runnable blurAction;
    /** 上拉回调：打开一个独立的详情/对话页面 */
    private Runnable pullUpAction;

    private UiSheet(Activity a) {
        this.activity = a;
        dialog = new Dialog(a);

        frame = new DragFrame(a);
        frame.setBackgroundColor(0x99000000);   // 遮罩：点这里收起面板
        frame.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        card = Ui.col(a);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C212B);
        float r = Ui.dp(a, 22);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        bg.setStroke(Ui.dp(a, 1), 0xFF303845);
        card.setBackground(bg);
        card.setPadding(Ui.dp(a, 18), Ui.dp(a, 8), Ui.dp(a, 18), Ui.dp(a, 18));

        // 拖拽条
        handleZone = Ui.row(a);
        handleZone.setGravity(Gravity.CENTER);
        View handle = new View(a);
        handle.setBackground(Ui.round(a, 3, 0xFF424B5A));
        handleZone.addView(handle, Ui.lp(Ui.dp(a, 44), Ui.dp(a, 5)));
        card.addView(handleZone, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(a, 22)));

        header = Ui.col(a);
        header.setVisibility(View.GONE);
        card.addView(header, Ui.matchWrap());

        body = Ui.col(a);
        scroller = new ScrollView(a);
        scroller.setVerticalScrollBarEnabled(false);
        scroller.addView(body);
        card.addView(scroller, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        footer = Ui.col(a);
        footer.setVisibility(View.GONE);
        card.addView(footer);

        actions = Ui.row(a);
        actions.setPadding(0, Ui.dp(a, 12), 0, 0);
        card.addView(actions);

        int screenH = a.getResources().getDisplayMetrics().heightPixels;
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (screenH * 0.66f));
        cardLp.gravity = Gravity.BOTTOM;
        // 面板空白处（非控件）也当作"点外面"，收起
        card.setClickable(true);
        card.setOnClickListener(v -> {
            if (guardKeyboard()) return;
            dialog.dismiss();
        });
        frame.addView(card, cardLp);
        frame.owner = this;
        frame.scroller = scroller;
        frame.card = card;
        frame.dialog = dialog;

        dialog.setContentView(frame);
        dialog.setCanceledOnTouchOutside(true);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            frame.setOnApplyWindowInsetsListener((v, ins) -> {
                android.graphics.Insets bars = ins.getInsets(android.view.WindowInsets.Type.systemBars());
                android.graphics.Insets ime = ins.getInsets(android.view.WindowInsets.Type.ime());
                baseTopInset = bars.top;
                baseBotInset = Math.max(bars.bottom, ime.bottom);
                applyCardPadding();
                return ins;
            });
        }
    }

    private void applyCardPadding() {
        int side = Ui.dp(activity, 18);
        if (isFullscreen || isExpanded) {
            card.setPadding(side, Math.max(Ui.dp(activity, 14), baseTopInset + Ui.dp(activity, 6)),
                    side, Math.max(Ui.dp(activity, 18), baseBotInset + Ui.dp(activity, 8)));
        } else {
            card.setPadding(side, Ui.dp(activity, 8), side,
                    Math.max(Ui.dp(activity, 18), baseBotInset + Ui.dp(activity, 8)));
        }
    }

    /** 抽屉上拉展开到满屏；或从满屏收回到 2/3 高度。 */
    public void expandToFullscreen(boolean expand) {
        if (isFullscreen || isExpanded == expand) return;
        isExpanded = expand;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C212B);
        if (expand) {
            bg.setCornerRadius(0);
        } else {
            float r = Ui.dp(activity, 22);
            bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
            bg.setStroke(Ui.dp(activity, 1), 0xFF303845);
        }
        card.setBackground(bg);
        int screenH = activity.getResources().getDisplayMetrics().heightPixels;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        lp.height = expand ? ViewGroup.LayoutParams.MATCH_PARENT : (int) (screenH * 0.66f);
        lp.gravity = expand ? Gravity.TOP : Gravity.BOTTOM;
        card.setLayoutParams(lp);
        applyCardPadding();
    }

    public static UiSheet create(Activity a) {
        return new UiSheet(a);
    }

    public void setOnPullUp(Runnable r) {
        this.pullUpAction = r;
    }

    /** 注册"正在输入"的判断：为真时点外面只收键盘。 */
    public void setTypingGuard(java.util.function.BooleanSupplier typing, Runnable blur) {
        this.typing = typing;
        this.blurAction = blur;
    }

    private boolean guardKeyboard() {
        if (typing != null && typing.getAsBoolean()) {
            if (blurAction != null) blurAction.run();
            return true;
        }
        return false;
    }

    /** 瞬间滚到底部（不带动画）。 */
    public void scrollToBottom() {
        scroller.post(() -> {
            View c = scroller.getChildAt(0);
            if (c != null) scroller.scrollTo(0, Math.max(0, c.getHeight() - scroller.getHeight()));
        });
    }

    public int getScrollY() {
        return scroller.getScrollY();
    }

    public void scrollToY(final int y) {
        scroller.post(() -> scroller.scrollTo(0, Math.max(0, y)));
    }

    /** 整页模式：方角、去拖拽条、同页面底色、占满全屏、点内容不收起。 */
    public void fullscreen() {
        fullscreen(0xFF0E1116);
    }

    /** 整页模式，可指定页面底色（详情页用深炭黑，避免死黑发刺）。 */
    public void fullscreen(int bgColor) {
        isFullscreen = true;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        card.setBackground(bg);
        handleZone.setVisibility(View.GONE);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
        lp.gravity = Gravity.TOP;
        card.setLayoutParams(lp);
        card.setOnClickListener(null);   // 不再“点内容就收起”
        card.setClickable(false);
        applyCardPadding();
    }

    public void show() {
        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            w.setGravity(Gravity.BOTTOM);
        }
        dialog.setCanceledOnTouchOutside(true);
        dialog.show();
    }

    /** 根容器：在 dispatch 阶段截获下拉手势，所以内容区任何位置都能拖。 */
    static class DragFrame extends FrameLayout {
        UiSheet owner;
        ScrollView scroller;
        View card;
        Dialog dialog;
        float startY;
        boolean dragging;
        boolean draggingUp;
        int startCardH;
        boolean pulledUp;

        DragFrame(Activity a) {
            super(a);
        }

        boolean outside;
        boolean fromHeader;   // 是否从顶部拖拽条/标题区域开始
        /** 内部可滚控件（横向翻周、纵向列表）要求接管手势时不再下拉关面板。 */
        boolean disallow;

        @Override
        public void requestDisallowInterceptTouchEvent(boolean b) {
            disallow = b;
            super.requestDisallowInterceptTouchEvent(b);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startY = ev.getRawY();
                    dragging = false;
                    draggingUp = false;
                    pulledUp = false;
                    disallow = false;
                    startCardH = card == null ? 0 : card.getHeight();
                    outside = card == null || ev.getY() < card.getTop();
                    if (outside) return true;      // 点在遮罩上：吃掉，抬手时关闭
                    float headerBottom = card.getTop()
                            + 96 * getResources().getDisplayMetrics().density;
                    fromHeader = ev.getY() < headerBottom;
                    break;
                case MotionEvent.ACTION_MOVE: {
                    if (owner != null && owner.isFullscreen) break;   // 全屏模式不抢内部滚动手势
                    if (disallow) break;               // 子控件在滚/在翻，别抢手势
                    float dy = ev.getRawY() - startY;
                    boolean atTop = scroller != null && scroller.getScrollY() <= 0;
                    boolean atBottom = scroller == null || !scroller.canScrollVertically(1);
                    if (!dragging && !draggingUp && owner != null && !owner.isExpanded
                            && (fromHeader || atBottom) && dy < -8 * getResources().getDisplayMetrics().density) {
                        if (owner.pullUpAction != null) {
                            pulledUp = true;
                            owner.pullUpAction.run();
                            return true;
                        }
                        draggingUp = true;
                        MotionEvent cancel = MotionEvent.obtain(ev);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        super.dispatchTouchEvent(cancel);
                        cancel.recycle();
                    }
                    if (draggingUp && card != null) {
                        int screenH = getResources().getDisplayMetrics().heightPixels;
                        int baseH = startCardH > 0 ? startCardH : (int) (screenH * 0.66f);
                        int nextH = Math.max(baseH, Math.min(screenH, Math.round(baseH - dy)));
                        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
                        lp.height = nextH;
                        card.setLayoutParams(lp);
                        return true;
                    }
                    if (!dragging && !draggingUp && (fromHeader || atTop) && dy > 8 * getResources().getDisplayMetrics().density) {
                        dragging = true;
                        MotionEvent cancel = MotionEvent.obtain(ev);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        super.dispatchTouchEvent(cancel);
                        cancel.recycle();
                    }
                    if (dragging) {
                        card.setTranslationY(Math.max(0, dy));
                        return true;
                    }
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (outside) {
                        outside = false;
                        if (dialog != null && ev.getActionMasked() == MotionEvent.ACTION_UP) {
                            if (!owner.guardKeyboard()) dialog.dismiss();
                        }
                        return true;
                    }
                    if (draggingUp) {
                        draggingUp = false;
                        int screenH = getResources().getDisplayMetrics().heightPixels;
                        int baseH = (int) (screenH * 0.66f);
                        int curH = card == null ? baseH : card.getHeight();
                        boolean expand = curH > baseH + 48 * getResources().getDisplayMetrics().density;
                        if (owner != null) owner.expandToFullscreen(expand);
                        return true;
                    }
                    if (!dragging) break;
                    dragging = false;
                    float dy = Math.max(0, card.getTranslationY());
                    float threshold = 110 * getResources().getDisplayMetrics().density;
                    if (dy > threshold) {
                        if (owner != null && owner.isExpanded) {
                            owner.expandToFullscreen(false);
                            card.animate().translationY(0).setDuration(150).start();
                        } else {
                            card.animate().translationY(card.getHeight()).setDuration(180)
                                    .withEndAction(() -> {
                                        if (dialog != null) dialog.dismiss();
                                    }).start();
                        }
                    } else {
                        card.animate().translationY(0).setDuration(150).start();
                    }
                    return true;
                }
            }
            return super.dispatchTouchEvent(ev);
        }
    }
}
