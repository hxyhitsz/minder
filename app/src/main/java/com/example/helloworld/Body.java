package com.example.helloworld;

/**
 * 身体数据与减脂目标（来自体测：80.2kg / 体脂 29.5% / 骨骼肌 31.5kg / 36 岁）。
 * 身高先按 175cm 估算，可在设置里改。
 */
public class Body {
    public static double weightKg = 80.2;
    public static double heightCm = 178;
    public static int age = 29;
    public static boolean male = true;
    public static double bodyFatPct = 29.5;
    public static double muscleKg = 31.5;

    /** 体测实测的基础代谢（用户提供 1600）。 */
    public static double bmrMeasured = 1600;

    /** 每天额外运动消耗（约 200）。 */
    public static double exerciseKcal = 200;

    /** 基础代谢：优先用实测值，没有再用 Mifflin-St Jeor 估。 */
    public static double bmr() {
        if (bmrMeasured > 0) return bmrMeasured;
        return 10 * weightKg + 6.25 * heightCm - 5 * age + (male ? 5 : -161);
    }

    /** 每日总消耗 = 基础代谢 + 运动。 */
    public static double tdee() {
        return bmr() + exerciseKcal;
    }

    /** 每日目标 = 总消耗（1800 卡）：先吃够再谈缺口，15% 的减脂缺口由运动补。 */
    public static double targetKcal() {
        return Math.round(tdee());
    }

    /** 碳水 50%。 */
    public static double carbG() {
        return targetKcal() * 0.5 / 4;
    }

    /** 蛋白 30%。 */
    public static double proteinG() {
        return targetKcal() * 0.3 / 4;
    }

    /** 脂肪 20%。 */
    public static double fatG() {
        return targetKcal() * 0.2 / 9;
    }

    public static double bmi() {
        double m = heightCm / 100.0;
        return weightKg / (m * m);
    }
}
