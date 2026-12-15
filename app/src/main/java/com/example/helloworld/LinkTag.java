package com.example.helloworld;

/** 收藏链接的分类：按关键词粗分类，够用且不花钱。 */
public class LinkTag {

    public static final String[] ALL = {"全部", "自媒体", "APP", "AI Agent", "个人知识", "其他"};

    /** 收藏页的分类：与 KB/shared 下的话题目录一一对应，外加三个状态筛选。 */
    public static final String[] FILTERS = {"全部", "待读", "已读",
            "AI-Agent", "AI工具", "AI创业", "AI硬件", "AI剪辑",
            "投资", "职场裁员", "人物", "音乐创作", "其他"};

    /** 返回标签，多个用逗号分隔。 */
    public static String of(String text) {
        if (text == null) return "其他";
        String t = text.toLowerCase();
        java.util.LinkedHashSet<String> tags = new java.util.LinkedHashSet<>();

        if (has(t, "抖音", "小红书", "视频号", "公众号", "涨粉", "剪辑", "运营", "博主", "爆款")) {
            tags.add("自媒体");
        }
        if (has(t, "app", "产品", "界面", "ui", "设计", "独立开发", "上架", "flutter", "安卓")) {
            tags.add("APP");
        }
        if (has(t, "agent", "vlm", "vlx", "claude", "gpt", "大模型", "llm", "智能体", "mcp", "prompt")) {
            tags.add("AI Agent");
        }
        if (has(t, "论文", "书", "学习", "笔记", "知识点", "教程", "原理", "公式")) {
            tags.add("个人知识");
        }
        if (tags.isEmpty()) tags.add("其他");
        return String.join(",", tags);
    }

    private static boolean has(String t, String... keys) {
        for (String k : keys) if (t.contains(k)) return true;
        return false;
    }
}
