package vn.p606.media.disc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;

/**
 * Pure-Java streaming FLAC Lossless encoder (44.1 kHz, 2 channels, 16-bit PCM).
 * Supports Fixed LPC orders 0..4, Mid-Side stereo decorrelation, Rice residual coding,
 * CRC-8 frame headers, CRC-16 frame footers, and final MD5 checksum patching.
 */
public class FlacStreamEncoder {
    private static final int SAMPLE_RATE = 44100;
    private static final int CHANNELS = 2;
    private static final int BITS_PER_SAMPLE = 16;
    private static final int BLOCK_SIZE = 4096;

    private final OutputStream out;
    private final long totalSamplesExpected;
    private final MessageDigest md5;
    private final int[] leftBuf = new int[BLOCK_SIZE];
    private final int[] rightBuf = new int[BLOCK_SIZE];

    private int bufferedSamples = 0;
    private long frameNumber = 0;
    private long totalSamplesWritten = 0;
    private int minFrameSize = Integer.MAX_VALUE;
    private int maxFrameSize = 0;

    public FlacStreamEncoder(OutputStream out, long totalSamplesExpected) throws IOException {
        this.out = out;
        this.totalSamplesExpected = totalSamplesExpected;
        try {
            this.md5 = MessageDigest.getInstance("MD5");
        } catch (Exception e) {
            throw new IOException("MD5 unavailable", e);
        }
        writeHeader();
    }

    private void writeHeader() throws IOException {
        out.write(new byte[]{'f', 'L', 'a', 'C'});
        // Metadata block header: last-metadata-block=1 (0x80) | type=0 (STREAMINFO), length=34
        out.write(new byte[]{(byte) 0x80, 0x00, 0x00, 0x22});
        out.write(buildStreamInfo(0, 0, totalSamplesExpected, new byte[16]));
    }

    private byte[] buildStreamInfo(int minFrm, int maxFrm, long totalSamples, byte[] md5Bytes) {
        byte[] si = new byte[34];
        // min/max block size = 4096
        si[0] = (byte) (BLOCK_SIZE >> 8);
        si[1] = (byte) (BLOCK_SIZE & 0xFF);
        si[2] = (byte) (BLOCK_SIZE >> 8);
        si[3] = (byte) (BLOCK_SIZE & 0xFF);
        // min/max frame size (24-bit each)
        si[4] = (byte) ((minFrm >> 16) & 0xFF);
        si[5] = (byte) ((minFrm >> 8) & 0xFF);
        si[6] = (byte) (minFrm & 0xFF);
        si[7] = (byte) ((maxFrm >> 16) & 0xFF);
        si[8] = (byte) ((maxFrm >> 8) & 0xFF);
        si[9] = (byte) (maxFrm & 0xFF);
        // sample rate (20 bits) | channels-1 (3 bits) | bps-1 (5 bits) | total samples (36 bits)
        long packed = ((long) SAMPLE_RATE << 44)
                | ((long) (CHANNELS - 1) << 41)
                | ((long) (BITS_PER_SAMPLE - 1) << 36)
                | (totalSamples & 0xFFFFFFFFFL);
        for (int i = 0; i < 8; i++) {
            si[10 + i] = (byte) ((packed >>> (56 - i * 8)) & 0xFF);
        }
        System.arraycopy(md5Bytes, 0, si, 18, 16);
        return si;
    }

    public void writePcm(byte[] pcm, int offset, int length) throws IOException {
        md5.update(pcm, offset, length);
        int end = offset + length;
        for (int i = offset; i + 3 < end; i += 4) {
            short l = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            short r = (short) ((pcm[i + 2] & 0xFF) | (pcm[i + 3] << 8));
            leftBuf[bufferedSamples] = l;
            rightBuf[bufferedSamples] = r;
            bufferedSamples++;
            if (bufferedSamples == BLOCK_SIZE) {
                encodeFrame(BLOCK_SIZE);
                bufferedSamples = 0;
            }
        }
    }

    public byte[] finish() throws IOException {
        if (bufferedSamples > 0) {
            encodeFrame(bufferedSamples);
            bufferedSamples = 0;
        }
        out.flush();
        byte[] digest = md5.digest();
        int minF = minFrameSize == Integer.MAX_VALUE ? 0 : minFrameSize;
        return buildStreamInfo(minF, maxFrameSize, totalSamplesWritten, digest);
    }

    public static void patchStreamInfo(RandomAccessFile raf, byte[] streamInfo) throws IOException {
        raf.seek(8);
        raf.write(streamInfo);
    }

    private void encodeFrame(int n) throws IOException {
        int[] mid = new int[n];
        int[] side = new int[n];
        long lrEnergy = 0, msEnergy = 0;
        for (int i = 0; i < n; i++) {
            int l = leftBuf[i];
            int r = rightBuf[i];
            mid[i] = (l + r) >> 1;
            side[i] = l - r;
            if (i > 0) {
                lrEnergy += Math.abs(l - leftBuf[i - 1]) + Math.abs(r - rightBuf[i - 1]);
                msEnergy += Math.abs(mid[i] - mid[i - 1]) + Math.abs(side[i] - side[i - 1]);
            }
        }
        boolean useMidSide = (msEnergy < lrEnergy);

        BitBuf bb = new BitBuf();
        // Sync code (14 bits: 0x3FFE) + reserved(0) + blocking strategy(0=fixed)
        bb.writeBits(0xFFF8, 16);
        // Block size code (4 bits) + sample rate code (4 bits: 9 = 44.1kHz)
        int bsCode = (n == 4096) ? 12 : 7; // 12=4096, 7=read 16-bit (n-1) at end of header
        bb.writeBits((bsCode << 4) | 0x09, 8);
        // Channel assignment (4 bits: 1=L/R, 10=Mid-Side) + sample size (3 bits: 4=16-bit) + reserved(0)
        int chAssign = useMidSide ? 10 : 1;
        bb.writeBits((chAssign << 4) | (4 << 1), 8);
        // UTF-8 coded frame number
        writeUtf8(bb, frameNumber++);
        if (bsCode == 7) {
            bb.writeBits(n - 1, 16);
        }
        // CRC-8 of frame header
        byte[] hdrBytes = bb.toByteArray();
        bb.writeBits(crc8(hdrBytes, hdrBytes.length), 8);

        if (useMidSide) {
            encodeSubframe(bb, mid, n, BITS_PER_SAMPLE);
            encodeSubframe(bb, side, n, BITS_PER_SAMPLE + 1);
        } else {
            encodeSubframe(bb, leftBuf, n, BITS_PER_SAMPLE);
            encodeSubframe(bb, rightBuf, n, BITS_PER_SAMPLE);
        }

        bb.alignToByte();
        byte[] frameNoCrc = bb.toByteArray();
        int crc16 = crc16(frameNoCrc, frameNoCrc.length);
        out.write(frameNoCrc);
        out.write((crc16 >> 8) & 0xFF);
        out.write(crc16 & 0xFF);

        int fSize = frameNoCrc.length + 2;
        if (fSize < minFrameSize) minFrameSize = fSize;
        if (fSize > maxFrameSize) maxFrameSize = fSize;
        totalSamplesWritten += n;
    }

    private void encodeSubframe(BitBuf bb, int[] samples, int n, int bps) {
        // Choose best Fixed LPC order 0..4
        int bestOrder = 0;
        long bestSum = Long.MAX_VALUE;
        int maxOrder = Math.min(4, n);
        int[] residuals = new int[n];
        int[] bestRes = new int[n];

        for (int order = 0; order <= maxOrder; order++) {
            long sum = 0;
            for (int i = order; i < n; i++) {
                int pred;
                switch (order) {
                    case 1: pred = samples[i - 1]; break;
                    case 2: pred = 2 * samples[i - 1] - samples[i - 2]; break;
                    case 3: pred = 3 * samples[i - 1] - 3 * samples[i - 2] + samples[i - 3]; break;
                    case 4: pred = 4 * samples[i - 1] - 6 * samples[i - 2] + 4 * samples[i - 3] - samples[i - 4]; break;
                    default: pred = 0; break;
                }
                int r = samples[i] - pred;
                residuals[i] = r;
                sum += Math.abs(r);
            }
            if (sum < bestSum) {
                bestSum = sum;
                bestOrder = order;
                System.arraycopy(residuals, 0, bestRes, 0, n);
            }
        }

        // Subframe header: zero(1) + type(6: 8 + bestOrder = FIXED) + wasted(0)
        bb.writeBits((8 + bestOrder) << 1, 8);
        // Warm-up samples
        for (int i = 0; i < bestOrder; i++) {
            bb.writeSignedBits(samples[i], bps);
        }

        // Residual coding: Rice2 (01), partition order 0 (1 partition)
        int resCount = n - bestOrder;
        int riceParam = 0;
        if (resCount > 0) {
            double avg = (double) bestSum / resCount;
            while (riceParam < 14 && (1 << riceParam) < avg) riceParam++;
        }
        // Check if any residual exceeds safe unary bound with this riceParam
        int maxAbs = 0;
        for (int i = bestOrder; i < n; i++) {
            int a = Math.abs(bestRes[i]);
            if (a > maxAbs) maxAbs = a;
        }
        while (riceParam < 30 && ((maxAbs << 1) >>> riceParam) > 512) riceParam++;

        bb.writeBits(1, 2); // RICE2 (5-bit param)
        bb.writeBits(0, 4); // partition order 0
        bb.writeBits(riceParam, 5);

        for (int i = bestOrder; i < n; i++) {
            int v = bestRes[i];
            int unsigned = (v >= 0) ? (v << 1) : ((-v << 1) - 1);
            int q = unsigned >>> riceParam;
            int rem = unsigned & ((1 << riceParam) - 1);
            for (int z = 0; z < q; z++) bb.writeBits(0, 1);
            bb.writeBits(1, 1);
            if (riceParam > 0) bb.writeBits(rem, riceParam);
        }
    }

    private static void writeUtf8(BitBuf bb, long val) {
        if (val < 0x80) {
            bb.writeBits((int) val, 8);
        } else if (val < 0x800) {
            bb.writeBits((int) (0xC0 | (val >> 6)), 8);
            bb.writeBits((int) (0x80 | (val & 0x3F)), 8);
        } else if (val < 0x10000) {
            bb.writeBits((int) (0xE0 | (val >> 12)), 8);
            bb.writeBits((int) (0x80 | ((val >> 6) & 0x3F)), 8);
            bb.writeBits((int) (0x80 | (val & 0x3F)), 8);
        } else {
            bb.writeBits((int) (0xF0 | (val >> 18)), 8);
            bb.writeBits((int) (0x80 | ((val >> 12) & 0x3F)), 8);
            bb.writeBits((int) (0x80 | ((val >> 6) & 0x3F)), 8);
            bb.writeBits((int) (0x80 | (val & 0x3F)), 8);
        }
    }

    private static int crc8(byte[] data, int len) {
        int crc = 0;
        for (int i = 0; i < len; i++) {
            crc ^= (data[i] & 0xFF);
            for (int b = 0; b < 8; b++) {
                crc = ((crc & 0x80) != 0) ? ((crc << 1) ^ 0x07) : (crc << 1);
                crc &= 0xFF;
            }
        }
        return crc;
    }

    private static int crc16(byte[] data, int len) {
        int crc = 0;
        for (int i = 0; i < len; i++) {
            crc ^= ((data[i] & 0xFF) << 8);
            for (int b = 0; b < 8; b++) {
                crc = ((crc & 0x8000) != 0) ? ((crc << 1) ^ 0x8005) : (crc << 1);
                crc &= 0xFFFF;
            }
        }
        return crc;
    }

    private static class BitBuf {
        private final ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
        private int cur = 0;
        private int bits = 0;

        void writeBits(int val, int count) {
            for (int i = count - 1; i >= 0; i--) {
                cur = (cur << 1) | ((val >>> i) & 1);
                bits++;
                if (bits == 8) {
                    bos.write(cur);
                    cur = 0;
                    bits = 0;
                }
            }
        }

        void writeSignedBits(int val, int count) {
            writeBits(val & ((1 << count) - 1), count);
        }

        void alignToByte() {
            if (bits > 0) {
                bos.write(cur << (8 - bits));
                cur = 0;
                bits = 0;
            }
        }

        byte[] toByteArray() {
            return bos.toByteArray();
        }
    }
}
