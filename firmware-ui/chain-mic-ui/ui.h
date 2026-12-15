#pragma once

#include <stdint.h>

#define UI_QUEUE_ROWS 6

/** 队列里的一条（界面只显示最旧的 6 条）。 */
struct QueueRow {
    uint32_t epoch;    /* 0 = 时钟未知 */
    uint32_t frames;   /* 20ms/帧 */
};

/** 界面要显示的东西，全部来自主循环的全局状态。 */
struct UiState {
    bool bleConnected;
    bool streaming;
    uint32_t seconds;   /* 本次录音秒数 */
    int batteryPct;
    uint32_t frames;    /* 已发帧数 */
    uint32_t dropped;   /* 丢帧 */
    bool backlight;
    uint8_t level;      /* 0-100 实时电平 */
    int page;           /* 0=状态 1=转录 2=队列 */
    bool cmdTimeout;    /* 按键事件发出 2 秒但对方没回音 */
    char hint[24];      /* 临时提示（比如"只有 1 台设备"） */
    char target[16];    /* 当前音频送给谁（客户端自报的名字） */
    int peers;          /* 已连接设备数 */

    /* ---- 板端录音队列 ---- */
    bool localRec;      /* 在录但没发出去（无链路或链路刚断） */
    bool clockOk;       /* 手机给过时间 */
    int queueCount;
    int queueSending;   /* 正在补发第几条，-1 = 没在发 */
    uint32_t queueSent; /* 当前这条已发帧数 */
    uint32_t queueTotal;
    QueueRow queue[UI_QUEUE_ROWS];
};

void uiInit(void);

/** 设置状态页（第 2 页）要显示的文本，内部会做换行预处理。 */
void uiSetText(const char *utf8);

/**
 * 按需重绘：对比上一帧状态，只画变化的区域，而且一次调用最多画一块。
 * 主循环每轮都调它即可 —— 全屏重绘要 50ms，会把按键采样卡死。
 */
void uiTick(const UiState &st);

/** 队列内容变了：把队列页标脏。 */
void uiQueueChanged(void);

/** 上一次画的是哪块、耗时多少（-1 表示这轮没画）。 */
int uiLastJob(void);
uint32_t uiLastJobMs(void);
