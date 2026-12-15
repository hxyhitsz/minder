package com.example.helloworld;

import android.content.Context;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 统一的「正在处理」组件：转圈 + 一句话。
 *
 * 全 App 只有这一种等待态：Agent 页的「正在转录 / 正在整理」、任务追问的「思考中」、
 * 题目看板的「批改中」都用它，只是文案和配色不同。文案可以就地改，不用重建视图。
 */
public class LiveStatus extends LinearLayout {

    private final Loading spinner;
    private final TextView label;

    public LiveStatus(Context c) {
        this(c, "思考中");
    }

    public LiveStatus(Context c, String text) {
        super(c);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(Ui.dp(c, 12), Ui.dp(c, 9), Ui.dp(c, 12), Ui.dp(c, 9));
        setBackground(Ui.round(c, 14, 0xFF1B2422, 0xFF2A3A38));

        spinner = new Loading(c, 0xFF8FD9A8);
        addView(spinner, new LinearLayout.LayoutParams(Ui.dp(c, 15), Ui.dp(c, 15)));

        label = Ui.tv(c, text, 11.5f, Ui.DIM);
        label.setPadding(Ui.dp(c, 8), 0, 0, 0);
        addView(label);
    }

    /** 换文案，比如「正在转录」→「正在整理」。 */
    public LiveStatus text(String text) {
        label.setText(text);
        return this;
    }

    /** 换转圈颜色和文字颜色。 */
    public LiveStatus tint(int spinnerColor, int textColor) {
        spinner.setColor(spinnerColor);
        label.setTextColor(textColor);
        return this;
    }
}
