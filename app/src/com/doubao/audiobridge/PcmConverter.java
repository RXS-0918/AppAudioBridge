package com.doubao.audiobridge;

import android.media.AudioFormat;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Converts decoded PCM (16-bit or float, arbitrary sample rate / channel count)
 * into 48 kHz stereo PCM16 frames of 20 ms (3840 bytes) for InjectMain.
 * 支持两种输出：有界队列（历史直播式）或直接写入 OutputStream（离线预解码缓存，速度更快）。
 */
final class PcmConverter {
    static final int OUT_RATE = 48000;
    static final int FRAME_BYTES = 3840; // 20 ms PCM16 stereo @ 48 kHz

    interface StopCheck {
        boolean isStopped();
    }

    private final ArrayBlockingQueue<byte[]> queue;
    private final OutputStream directOut;
    private final StopCheck stop;
    private volatile Throwable sinkError;

    private int inRate = 0;
    private int inChannels = 0;
    private int encoding = AudioFormat.ENCODING_PCM_16BIT;
    private long stepQ = 1L << 32; // 16.32 fixed point: inputFrames per outputFrame

    private short[] inBuf = new short[16384]; // 交错 short 样本（帧数 * 2）
    private int inFrames = 0;                 // 当前缓冲中的输入帧数
    private long posQ = 0;

    private final byte[] outFrame = new byte[FRAME_BYTES];
    private int outPos = 0;
    private long framesEmitted = 0;

    PcmConverter(ArrayBlockingQueue<byte[]> queue, StopCheck stop) {
        this.queue = queue;
        this.directOut = null;
        this.stop = stop;
    }

    /** 离线预解码用：每凑满 20ms 一帧直接写进 out，不经过队列和额外线程。 */
    PcmConverter(OutputStream out, StopCheck stop) {
        this.queue = null;
        this.directOut = out;
        this.stop = stop;
    }

    void configure(int sampleRate, int channels, int pcmEncoding) {
        if (sampleRate <= 0 || channels <= 0) return;
        if (sampleRate == inRate && channels == inChannels && pcmEncoding == encoding) return;
        inRate = sampleRate;
        inChannels = channels;
        encoding = pcmEncoding;
        stepQ = ((long) inRate << 32) / OUT_RATE;
        inFrames = 0;
        posQ = 0;
        outPos = 0;
    }

    long getFramesEmitted() {
        return framesEmitted;
    }

    Throwable getSinkError() {
        return sinkError;
    }

    boolean isStopped() {
        return stop.isStopped() || sinkError != null;
    }

    /**
     * Feeds decoded PCM from a MediaCodec output buffer. Data is read from data.position()
     * for size bytes, using absolute little-endian indexing; the caller's position/limit
     * should cover exactly [offset, offset + size).
     */
    void feed(ByteBuffer data, int size) throws InterruptedException {
        if (inRate <= 0 || inChannels <= 0 || size <= 0 || isStopped()) return;
        final int bps = (encoding == AudioFormat.ENCODING_PCM_FLOAT) ? 4 : 2;
        final int frameBytes = bps * inChannels;
        final int frames = size / frameBytes;
        if (frames <= 0) return;

        int needShorts = (inFrames + frames) * 2;
        if (inBuf.length < needShorts) {
            int cap = Math.max(needShorts, inBuf.length * 2);
            short[] grown = new short[cap];
            System.arraycopy(inBuf, 0, grown, 0, inFrames * 2);
            inBuf = grown;
        }

        final int baseOffset = data.position();
        final short[] buf = inBuf;
        int dst = inFrames * 2;

        if (encoding != AudioFormat.ENCODING_PCM_FLOAT && inChannels == 2) {
            data.order(ByteOrder.LITTLE_ENDIAN);
            java.nio.ShortBuffer sb = data.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            int sbPos = sb.position();
            for (int f = 0; f < frames; f++) {
                int p = sbPos + f * 2;
                buf[dst++] = sb.get(p);
                buf[dst++] = sb.get(p + 1);
            }
        } else if (encoding != AudioFormat.ENCODING_PCM_FLOAT && inChannels == 1) {
            data.order(ByteOrder.LITTLE_ENDIAN);
            java.nio.ShortBuffer sb = data.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            int sbPos = sb.position();
            for (int f = 0; f < frames; f++) {
                short s = sb.get(sbPos + f);
                buf[dst++] = s;
                buf[dst++] = s;
            }
        } else {
            data.order(ByteOrder.LITTLE_ENDIAN);
            for (int f = 0; f < frames; f++) {
                int off = baseOffset + f * frameBytes;
                if (inChannels == 1) {
                    short s = readSample(data, off);
                    buf[dst++] = s;
                    buf[dst++] = s;
                } else {
                    buf[dst++] = readSample(data, off);
                    buf[dst++] = readSample(data, off + bps);
                }
            }
        }
        inFrames += frames;
        resample();
    }

    private short readSample(ByteBuffer data, int offset) {
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            float v = data.getFloat(offset);
            if (v > 1f) v = 1f;
            if (v < -1f) v = -1f;
            int i = Math.round(v * 32767f);
            if (i > 32767) i = 32767;
            if (i < -32768) i = -32768;
            return (short) i;
        }
        return data.getShort(offset);
    }

    /** 16.32 定点线性插值重采样，比逐样本 double+Math.round 快很多。 */
    private void resample() throws InterruptedException {
        final short[] buf = inBuf;
        final long step = stepQ;
        long q = posQ;
        int frames = inFrames;
        while (!isStopped() && ((int) (q >> 32)) + 1 < frames) {
            int i0 = (int) (q >> 32);
            long frac = q & 0xFFFFFFFFL;
            int base = i0 * 2;
            int a0 = buf[base];
            int a1 = buf[base + 1];
            int b0 = buf[base + 2];
            int b1 = buf[base + 3];
            int l = a0 + (int) ((((long) (b0 - a0)) * frac + (1L << 31)) >> 32);
            int r = a1 + (int) ((((long) (b1 - a1)) * frac + (1L << 31)) >> 32);
            if (l > 32767) l = 32767; else if (l < -32768) l = -32768;
            if (r > 32767) r = 32767; else if (r < -32768) r = -32768;
            outFrame[outPos++] = (byte) l;
            outFrame[outPos++] = (byte) (l >> 8);
            outFrame[outPos++] = (byte) r;
            outFrame[outPos++] = (byte) (r >> 8);
            if (outPos >= FRAME_BYTES) {
                outPos = 0;
                if (!enqueueFrame()) { frames = 0; posQ = 0; inFrames = 0; return; }
            }
            q += step;
        }
        int drop = (int) (q >> 32);
        if (drop > 0) {
            int remain = frames - drop;
            if (remain > 0) {
                System.arraycopy(buf, drop * 2, buf, 0, remain * 2);
                inFrames = remain;
                posQ = q - (((long) drop) << 32);
            } else {
                inFrames = 0;
                posQ = 0;
            }
        } else {
            posQ = q;
        }
    }

    private boolean enqueueFrame() throws InterruptedException {
        if (isStopped()) return false;
        if (directOut != null) {
            try {
                directOut.write(outFrame, 0, FRAME_BYTES);
                framesEmitted++;
                return true;
            } catch (IOException e) {
                sinkError = e;
                return false;
            }
        }
        byte[] copy = new byte[FRAME_BYTES];
        System.arraycopy(outFrame, 0, copy, 0, FRAME_BYTES);
        while (!isStopped()) {
            if (queue.offer(copy, 80, TimeUnit.MILLISECONDS)) {
                framesEmitted++;
                return true;
            }
        }
        return false;
    }
}
