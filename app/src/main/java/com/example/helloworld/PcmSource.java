package com.example.helloworld;

/**
 * 统一的 PCM 数据源。
 *
 * 录音管线（{@link AudioService}）原本直接绑死 {@link android.media.AudioRecord}，
 * 为了接 BLE 麦克风（Chain Captain），把它抽成这个接口：手机麦 / 蓝牙 SCO / BLE 都实现它，
 * 后面的 VAD、静音自动停、WAV 写入一行都不用改。
 *
 * 约定：一律 16kHz、单声道、16bit 小端。
 */
interface PcmSource {

    /**
     * 阻塞读取一批采样。
     *
     * @param buf 输出缓冲
     * @return 实际读到的采样数；{@code <= 0} 表示数据源结束或出错
     */
    int read(short[] buf);

    /** 释放资源。必须幂等。 */
    void close();

    /** 包一层 AudioRecord，让老路径原样工作。 */
    final class AudioRecordSource implements PcmSource {
        private final android.media.AudioRecord rec;

        AudioRecordSource(android.media.AudioRecord rec) {
            this.rec = rec;
        }

        @Override
        public int read(short[] buf) {
            return rec.read(buf, 0, buf.length);
        }

        @Override
        public void close() {
            // AudioRecord 的 stop/release 仍由 AudioService 负责（要保证顺序），这里不重复释放
        }
    }
}
