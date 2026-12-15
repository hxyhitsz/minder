package com.example.helloworld;

import android.app.Activity;

import android.view.View;

/**
 * 统一的看板栈：3D 堆叠翻页 + 右侧胶囊指示器 + 位置记忆。
 *
 * 容器与动效由 Compose 的 {@link DeckView} 负责，板子内容仍然是原来的 Java View，
 * 通过 AndroidView 挂进去，所以 {@link ProblemBoard} / {@link TodoBoard} 一行没改。
 */
public class BoardStack {

    private final Activity c;
    private final String prefKey;
    private final DeckView deck;

    public BoardStack(Activity c, String prefKey) {
        this.c = c;
        this.prefKey = prefKey;
        deck = new DeckView(c);
        deck.setIndexListener(idx -> c.getSharedPreferences("ui", Activity.MODE_PRIVATE)
                .edit().putInt(prefKey, idx).apply());
    }

    public View view() {
        return deck;
    }

    public DeckView deck() {
        return deck;
    }

    public int count() {
        return deck.cardCount();
    }

    /** 塞一块板进去；不可左右消。 */
    public void addBoard(View card) {
        deck.addCard(new DeckCard(card, false, null));
    }

    /** 塞一块板进去；dismissible=true 时右滑完成、左滑延后。 */
    public void addBoard(View card, Object tag, boolean dismissible) {
        deck.addCard(new DeckCard(card, dismissible, tag));
    }

    /** 右滑「完成」交给调用方处理，返回 true 表示这块板就地移除。 */
    public void setOnCardSwipe(DeckCardSwipe l) {
        deck.setCardSwipeListener(l);
    }

    /** 当前板不可消时，左右拖动按换页处理。 */
    public void setOnTabSwipe(DeckIntSink l) {
        deck.setTabSwipeListener(l);
    }

    /** 清空所有板，用来就地重建（不换视图，避免旧栈残留叠在一起）。 */
    public void clear() {
        deck.clearCards();
    }

    /** 所有板加完之后调一次：恢复上次停在哪一块。 */
    public void finish() {
        deck.show(c.getSharedPreferences("ui", Activity.MODE_PRIVATE).getInt(prefKey, 0), false);
        deck.playEnterSpring();
    }

    /** 带动画跳到某块板。 */
    public void jumpTo(int i) {
        deck.show(i, true);
    }

    /** 直接切到某块板，不带动画（调试入口用）。 */
    public void showNow(int i) {
        deck.show(i, false);
    }
}
