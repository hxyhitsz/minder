#pragma once

#include <stdbool.h>

/*
 * Chain Captain 的三个用户按键（官方 pinmap）：
 *   KEYA = GPIO1（丝印 OK / 中间）
 *   KEYB = GPIO4（PREV / 左）
 *   KEYC = GPIO5（NEXT / 右）
 * 按键接地，按下为低电平。
 */
#define BTN_KEYA 0
#define BTN_KEYB 1
#define BTN_KEYC 2

typedef void (*button_cb_t)(int id);

/** 初始化并起一个 15ms 轮询任务做消抖；回调在任务上下文里执行。 */
void buttons_init(button_cb_t cb);
