package com.example.helloworld;

/**
 * IMA ADPCM（4bit）解码器，和固件 {@code firmware/main/adpcm.c} 一一对应。
 *
 * 固件每包都会带上 (pred, index)，所以即使丢包，下一包也能立刻对齐，
 * 不会像流式状态机那样一路花下去。
 */
final class AdpcmDecoder {

    private static final int[] STEP = {
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21,
            23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66,
            73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209,
            230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
            724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
            2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484,
            7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350,
            22385, 24623, 27086, 29794, 32767,
    };

    private static final int[] INDEX_TABLE = {
            -1, -1, -1, -1, 2, 4, 6, 8,
            -1, -1, -1, -1, 2, 4, 6, 8,
    };

    private int pred;
    private int index;

    /** 用包里带的状态重置（每包都做）。 */
    void setState(int pred, int index) {
        this.pred = pred;
        this.index = index < 0 ? 0 : Math.min(index, 88);
    }

    /**
     * 解码。
     *
     * @param in       输入字节（每个字节两个采样，低 4 位在前）
     * @param out      输出采样
     * @return 输出的采样数
     */
    int decode(byte[] in, short[] out) {
        int pred = this.pred;
        int index = this.index;
        final int n = in.length * 2;
        for (int i = 0; i < n; i++) {
            int code = (in[i >> 1] >> ((i & 1) * 4)) & 0x0F;
            int step = STEP[index];
            int diff = step >> 3;
            if ((code & 1) != 0) diff += step >> 2;
            if ((code & 2) != 0) diff += step >> 1;
            if ((code & 4) != 0) diff += step;
            pred += ((code & 8) != 0) ? -diff : diff;
            if (pred > 32767) pred = 32767;
            if (pred < -32768) pred = -32768;
            index += INDEX_TABLE[code];
            if (index < 0) index = 0;
            if (index > 88) index = 88;
            out[i] = (short) pred;
        }
        this.pred = pred;
        this.index = index;
        return n;
    }
}
