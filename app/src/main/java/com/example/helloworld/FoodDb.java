package com.example.helloworld;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 常见食材热量表（每 100g 可食部）。
 * 数据参照《中国食物成分表（标准版）》第六版（中国疾控中心营养与健康所，2018）的公开数值，
 * 用于把「菜名 + 克数」换算成热量，减少纯模型估算的误差。
 */
public class FoodDb {

    /** 名称 → {千卡, 蛋白 g, 碳水 g, 脂肪 g}（每 100g） */
    private static final Map<String, double[]> TAB = new LinkedHashMap<>();

    static {
        put("米饭", 116, 2.6, 25.9, 0.3);
        put("白饭", 116, 2.6, 25.9, 0.3);
        put("面条", 110, 4.5, 24.3, 0.4);
        put("馒头", 223, 7.0, 47.0, 1.1);
        put("花卷", 214, 6.4, 45.6, 1.0);
        put("包子", 227, 8.0, 40.0, 4.0);
        put("饺子", 240, 9.0, 30.0, 9.0);
        put("面包", 312, 8.3, 58.6, 5.1);
        put("粥", 46, 1.1, 9.9, 0.3);
        put("油条", 388, 6.9, 51.0, 17.6);
        put("米粉", 108, 2.2, 24.0, 0.2);

        put("鸡蛋", 144, 13.3, 2.8, 8.8);
        put("鸡胸肉", 133, 19.4, 2.5, 5.0);
        put("鸡腿", 181, 16.0, 0.0, 13.0);
        put("鸡肉", 167, 19.3, 1.3, 9.4);
        put("牛肉", 125, 19.9, 2.0, 4.2);
        put("猪肉", 395, 13.2, 2.4, 37.0);
        put("瘦肉", 143, 20.3, 1.5, 6.2);
        put("五花肉", 568, 2.4, 2.4, 59.0);
        put("排骨", 278, 16.7, 0.7, 23.1);
        put("猪蹄", 260, 22.6, 0.0, 18.8);
        put("鱼", 104, 17.6, 0.0, 3.4);
        put("蟹肉", 95, 17.5, 2.3, 2.6);
        put("螃蟹", 95, 17.5, 2.3, 2.6);
        put("年糕", 156, 3.0, 34.0, 0.5);
        put("粉丝", 338, 0.8, 83.7, 0.2);
        put("三文鱼", 139, 17.2, 0.0, 7.8);
        put("虾", 93, 18.6, 2.8, 0.8);
        put("豆腐", 82, 8.1, 4.2, 3.7);
        put("牛奶", 54, 3.0, 3.4, 3.2);
        put("酸奶", 72, 2.5, 9.3, 2.7);
        put("豆浆", 31, 3.0, 1.8, 1.6);
        put("火腿肠", 212, 14.0, 5.0, 15.0);

        put("西兰花", 36, 4.1, 4.3, 0.6);
        put("菠菜", 28, 2.6, 4.5, 0.3);
        put("生菜", 15, 1.3, 2.0, 0.3);
        put("番茄", 20, 0.9, 4.0, 0.2);
        put("西红柿", 20, 0.9, 4.0, 0.2);
        put("黄瓜", 16, 0.8, 2.9, 0.2);
        put("土豆", 81, 2.6, 17.8, 0.2);
        put("红薯", 106, 1.4, 25.2, 0.2);
        put("玉米", 112, 4.0, 22.8, 1.2);
        put("南瓜", 23, 0.7, 5.3, 0.1);
        put("茄子", 23, 1.1, 4.9, 0.2);
        put("青椒", 22, 1.4, 5.4, 0.3);
        put("蘑菇", 20, 2.7, 4.1, 0.1);
        put("豆角", 34, 2.5, 6.7, 0.2);
        put("海带", 13, 1.2, 2.1, 0.1);

        put("苹果", 53, 0.2, 13.5, 0.2);
        put("香蕉", 93, 1.4, 22.0, 0.2);
        put("橙子", 48, 0.8, 11.1, 0.2);
        put("葡萄", 43, 0.5, 10.3, 0.2);
        put("西瓜", 31, 0.5, 7.0, 0.3);
        put("草莓", 32, 1.0, 7.1, 0.2);
        put("牛油果", 161, 2.0, 8.5, 14.7);

        put("花生", 574, 24.8, 21.7, 44.3);
        put("核桃", 646, 14.9, 19.1, 58.8);
        put("薯片", 548, 6.6, 52.9, 34.4);
        put("蛋糕", 347, 6.0, 55.0, 12.0);
        put("巧克力", 586, 4.3, 53.4, 40.1);
        put("冰淇淋", 127, 2.4, 17.3, 5.3);
        put("可乐", 43, 0.0, 10.8, 0.0);
        put("奶茶", 90, 1.0, 15.0, 3.0);
        put("啤酒", 32, 0.4, 3.0, 0.0);

        put("油", 899, 0, 0, 99.9);
        put("橄榄油", 899, 0, 0, 99.9);
        put("糖", 400, 0, 99.9, 0);
    }

    private static void put(String name, double kcal, double p, double c, double f) {
        TAB.put(name, new double[]{kcal, p, c, f});
    }

    /** 常见菜名 → 食材的别名。 */
    private static final Map<String, String> ALIAS = new LinkedHashMap<>();
    static {
        ALIAS.put("手撕鸡", "鸡胸肉");
        ALIAS.put("鸡胸", "鸡胸肉");
        ALIAS.put("鸡腿饭", "鸡腿");
        ALIAS.put("沙县", "鸡腿");
        ALIAS.put("加鸡腿", "鸡腿");
        ALIAS.put("牛肉饭", "牛肉");
        ALIAS.put("烧饼", "馒头");
        ALIAS.put("雪糕", "冰淇淋");
        ALIAS.put("奶茶", "奶茶");
        ALIAS.put("鸡蛋", "鸡蛋");
        ALIAS.put("蛋", "鸡蛋");
        ALIAS.put("馒头", "馒头");
        ALIAS.put("花卷", "花卷");
        ALIAS.put("卤猪蹄", "猪蹄");
        ALIAS.put("猪蹄", "猪蹄");
        ALIAS.put("米饭", "米饭");
        ALIAS.put("白饭", "米饭");
        ALIAS.put("面", "面条");
        ALIAS.put("粥", "粥");
    }

    /** 精确或包含匹配，返回每 100g 的四元组；找不到返回 null。 */
    public static double[] find(String name) {
        if (name == null || name.trim().isEmpty()) return null;
        String n = name.trim();
        double[] exact = TAB.get(n);
        if (exact != null) return exact;

        // 别名：手撕鸡 → 鸡胸肉
        for (Map.Entry<String, String> a : ALIAS.entrySet()) {
            if (n.contains(a.getKey())) {
                double[] v = TAB.get(a.getValue());
                if (v != null) return v;
            }
        }
        // 包含匹配：单字键（油/糖/蛋/面/鱼）只在完全相等时才用，
        // 否则「油脂酱汁」会被当成纯食用油（899 kcal/100g），整条热量全歪。
        for (Map.Entry<String, double[]> e : TAB.entrySet()) {
            String k = e.getKey();
            if (k.length() < 2 && n.length() > 1) continue;
            if (n.contains(k) || k.contains(n)) return e.getValue();
        }
        return null;
    }

    /** 通用兜底：按「中餐混合」比例（碳 50% / 蛋白 25% / 脂肪 25%）估算。 */
    private static final double[] GENERIC = {200, 12.5, 25, 5.5};

    private static double[] findOrGeneric(String name) {
        double[] v = find(name);
        return v != null ? v : GENERIC;
    }

    /** 按克数算热量；找不到返回 -1。 */
    public static double kcal(String name, double gram) {
        double[] v = find(name);
        if (v == null || gram <= 0) return -1;
        return v[0] * gram / 100.0;
    }

    /**
     * 没有食材明细时的兜底：按 label 里出现的食材 + 总热量反推三大营养素。
     * 用食物库的比例（蛋白/碳水/脂肪的供能占比）估算。
     */
    public static double[] guessMacros(String label, double totalKcal) {
        if (label == null || totalKcal <= 0) return null;
        double[] v = findOrGeneric(label);
        double kcalPer100 = v[0];
        if (kcalPer100 <= 0) return null;
        double gram = totalKcal / kcalPer100 * 100;     // 由热量反推克数
        return new double[]{v[1] * gram / 100, v[2] * gram / 100, v[3] * gram / 100};
    }

    /** 按克数算三大营养素 {蛋白, 碳水, 脂肪}；找不到返回 null。 */
    public static double[] macros(String name, double gram) {
        double[] v = find(name);
        if (v == null || gram <= 0) return null;
        return new double[]{v[1] * gram / 100.0, v[2] * gram / 100.0, v[3] * gram / 100.0};
    }
}
