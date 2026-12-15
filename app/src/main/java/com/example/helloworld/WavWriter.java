package com.example.helloworld;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Minimal PCM WAV writer: header first, PCM frames appended, sizes patched on close.
 */
class WavWriter {
    private final RandomAccessFile file;
    private final int sampleRate;
    private final int channels;
    private final int bitsPerSample;
    private long dataBytes = 0;
    /** 复用的写缓冲（short[] -> little-endian bytes），避免每 128ms 分配一次。 */
    private final byte[] pcmBuffer = new byte[8192];

    WavWriter(File out, int sampleRate, int channels, int bitsPerSample) throws IOException {
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.bitsPerSample = bitsPerSample;
        this.file = new RandomAccessFile(out, "rw");
        this.file.setLength(0);
        writeHeader(0);
    }

    private void writeHeader(int dataSize) throws IOException {
        int byteRate = sampleRate * channels * bitsPerSample / 8;
        int blockAlign = channels * bitsPerSample / 8;
        byte[] h = new byte[44];
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes("US-ASCII"));
        b.putInt(36 + dataSize);
        b.put("WAVE".getBytes("US-ASCII"));
        b.put("fmt ".getBytes("US-ASCII"));
        b.putInt(16);
        b.putShort((short) 1);
        b.putShort((short) channels);
        b.putInt(sampleRate);
        b.putInt(byteRate);
        b.putShort((short) blockAlign);
        b.putShort((short) bitsPerSample);
        b.put("data".getBytes("US-ASCII"));
        b.putInt(dataSize);
        file.seek(0);
        file.write(h);
        file.seek(44);
    }

    void write(short[] samples, int count) throws IOException {
        if (count <= 0) return;
        int offset = 0;
        while (offset < count) {
            int chunk = Math.min(count - offset, pcmBuffer.length / 2);
            for (int i = 0; i < chunk; i++) {
                short v = samples[offset + i];
                pcmBuffer[2 * i] = (byte) v;
                pcmBuffer[2 * i + 1] = (byte) (v >> 8);
            }
            file.write(pcmBuffer, 0, chunk * 2);
            offset += chunk;
        }
        dataBytes += count * 2L;
    }

    void close() throws IOException {
        try {
            file.seek(4);
            file.write(intLe((int) (36 + dataBytes)));
            file.seek(40);
            file.write(intLe((int) dataBytes));
        } finally {
            file.close();
        }
    }

    private static byte[] intLe(int v) {
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array();
    }
}
