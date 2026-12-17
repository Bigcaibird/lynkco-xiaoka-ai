package com.cardesk.xiaoka.ai;

import android.graphics.Bitmap;
import android.graphics.Color;
import java.nio.charset.StandardCharsets;

/**
 * Compact, zero-dependency ISO/IEC 18004 QR Code encoder (Byte mode, EC Level L, Versions 1..4, Mask 0).
 * Supports URLs up to 78 UTF-8 bytes (more than enough for http://192.168.xxx.xxx:18920).
 */
public final class MiniQrEncoder {

    // Capacity (data bytes) for EC Level L, Versions 1..4
    private static final int[] DATA_CODEWORDS = {0, 19, 34, 55, 80};
    private static final int[] EC_CODEWORDS   = {0,  7, 10, 15, 20};
    private static final int[] ALIGN_POS      = {0,  0, 18, 22, 26};
    // Precomputed 15-bit Format Info for EC Level L (01) + Mask 0 (000) -> 0x77C4
    private static final int FORMAT_INFO_L_M0 = 0x77C4;

    public static Bitmap encodeToBitmap(String text, int pixelSize) {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        int ver = pickVersion(raw.length);
        int size = 17 + 4 * ver;
        byte[] codewords = buildCodewords(raw, ver);

        boolean[][] modules = new boolean[size][size];
        boolean[][] isFunc = new boolean[size][size];

        drawFinder(modules, isFunc, 0, 0);
        drawFinder(modules, isFunc, size - 7, 0);
        drawFinder(modules, isFunc, 0, size - 7);
        if (ver >= 2) {
            drawAlignment(modules, isFunc, ALIGN_POS[ver], ALIGN_POS[ver]);
        }
        drawTiming(modules, isFunc, size);
        // Dark module
        modules[size - 8][8] = true;
        isFunc[size - 8][8] = true;
        // Reserve format info cells
        reserveFormat(isFunc, size);
        // Place data bits in zigzag
        placeDataBits(modules, isFunc, codewords, size);
        // Apply Mask 0: (r + c) % 2 == 0 on non-function modules
        for (int r = 0; r < size; r++) {
            for (int c = 0; c < size; c++) {
                if (!isFunc[r][c] && ((r + c) & 1) == 0) {
                    modules[r][c] = !modules[r][c];
                }
            }
        }
        // Write format info bits
        writeFormatBits(modules, size, FORMAT_INFO_L_M0);

        int quiet = 3;
        int totalModules = size + quiet * 2;
        int scale = Math.max(1, pixelSize / totalModules);
        int bmpSize = totalModules * scale;
        Bitmap bmp = Bitmap.createBitmap(bmpSize, bmpSize, Bitmap.Config.RGB_565);
        int[] pixels = new int[bmpSize * bmpSize];
        for (int y = 0; y < bmpSize; y++) {
            int mr = (y / scale) - quiet;
            for (int x = 0; x < bmpSize; x++) {
                int mc = (x / scale) - quiet;
                boolean dark = (mr >= 0 && mr < size && mc >= 0 && mc < size) && modules[mr][mc];
                pixels[y * bmpSize + x] = dark ? Color.BLACK : Color.WHITE;
            }
        }
        bmp.setPixels(pixels, 0, bmpSize, 0, 0, bmpSize, bmpSize);
        return bmp;
    }

    private static int pickVersion(int byteLen) {
        // Need 4 bits mode + 8 bits len + 8*byteLen + 4 bits terminator -> byteLen + 2 bytes
        for (int v = 1; v <= 4; v++) {
            if (byteLen + 2 <= DATA_CODEWORDS[v]) {
                return v;
            }
        }
        return 4;
    }

    private static byte[] buildCodewords(byte[] raw, int ver) {
        int dataCap = DATA_CODEWORDS[ver];
        int ecLen = EC_CODEWORDS[ver];
        int maxPayload = Math.min(raw.length, dataCap - 2);

        BitBuf bb = new BitBuf();
        bb.append(0b0100, 4);        // Byte mode
        bb.append(maxPayload, 8);    // Length (versions 1..9 use 8 bits)
        for (int i = 0; i < maxPayload; i++) {
            bb.append(raw[i] & 0xFF, 8);
        }
        int remBits = dataCap * 8 - bb.bitLen;
        bb.append(0, Math.min(4, remBits));
        while ((bb.bitLen & 7) != 0) {
            bb.append(0, 1);
        }
        int padIdx = 0;
        while (bb.bitLen < dataCap * 8) {
            bb.append((padIdx++ & 1) == 0 ? 0xEC : 0x11, 8);
        }

        byte[] data = bb.toBytes(dataCap);
        byte[] ec = rsCompute(data, ecLen);
        byte[] all = new byte[dataCap + ecLen];
        System.arraycopy(data, 0, all, 0, dataCap);
        System.arraycopy(ec, 0, all, dataCap, ecLen);
        return all;
    }

    private static byte[] rsCompute(byte[] data, int ecLen) {
        int[] gen = new int[ecLen + 1];
        gen[0] = 1;
        int root = 1;
        for (int i = 0; i < ecLen; i++) {
            for (int j = i + 1; j >= 1; j--) {
                gen[j] = gen[j] ^ gfMul(gen[j - 1], root);
            }
            root = gfMul(root, 2);
        }
        int[] rem = new int[ecLen];
        for (byte b : data) {
            int factor = (b & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, ecLen - 1);
            rem[ecLen - 1] = 0;
            for (int j = 0; j < ecLen; j++) {
                rem[j] ^= gfMul(gen[j + 1], factor);
            }
        }
        byte[] out = new byte[ecLen];
        for (int i = 0; i < ecLen; i++) out[i] = (byte) rem[i];
        return out;
    }

    private static int gfMul(int a, int b) {
        int res = 0;
        for (int i = 0; i < 8; i++) {
            if ((b & 1) != 0) res ^= a;
            boolean hi = (a & 0x80) != 0;
            a = (a << 1) & 0xFF;
            if (hi) a ^= 0x1D; // x^8 + x^4 + x^3 + x^2 + 1 (0x11D)
            b >>>= 1;
        }
        return res;
    }

    private static void drawFinder(boolean[][] m, boolean[][] f, int top, int left) {
        int n = m.length;
        for (int dr = -1; dr <= 7; dr++) {
            for (int dc = -1; dc <= 7; dc++) {
                int r = top + dr, c = left + dc;
                if (r < 0 || r >= n || c < 0 || c >= n) continue;
                boolean dark = (dr >= 0 && dr <= 6 && dc >= 0 && dc <= 6)
                        && (dr == 0 || dr == 6 || dc == 0 || dc == 6
                        || (dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4));
                m[r][c] = dark;
                f[r][c] = true;
            }
        }
    }

    private static void drawAlignment(boolean[][] m, boolean[][] f, int cr, int cc) {
        for (int dr = -2; dr <= 2; dr++) {
            for (int dc = -2; dc <= 2; dc++) {
                int dist = Math.max(Math.abs(dr), Math.abs(dc));
                m[cr + dr][cc + dc] = (dist != 1);
                f[cr + dr][cc + dc] = true;
            }
        }
    }

    private static void drawTiming(boolean[][] m, boolean[][] f, int n) {
        for (int i = 8; i < n - 8; i++) {
            boolean dark = (i % 2 == 0);
            if (!f[6][i]) { m[6][i] = dark; f[6][i] = true; }
            if (!f[i][6]) { m[i][6] = dark; f[i][6] = true; }
        }
    }

    private static void reserveFormat(boolean[][] f, int n) {
        for (int i = 0; i <= 8; i++) {
            f[8][i] = true;
            f[i][8] = true;
        }
        for (int i = n - 8; i < n; i++) {
            f[8][i] = true;
            f[i][8] = true;
        }
    }

    private static void writeFormatBits(boolean[][] m, int n, int bits) {
        for (int i = 0; i <= 5; i++) m[i][8] = ((bits >>> i) & 1) != 0;
        m[7][8] = ((bits >>> 6) & 1) != 0;
        m[8][8] = ((bits >>> 7) & 1) != 0;
        m[8][7] = ((bits >>> 8) & 1) != 0;
        for (int i = 9; i < 15; i++) m[8][14 - i] = ((bits >>> i) & 1) != 0;

        for (int i = 0; i < 8; i++) m[8][n - 1 - i] = ((bits >>> i) & 1) != 0;
        for (int i = 8; i < 15; i++) m[n - 15 + i][8] = ((bits >>> i) & 1) != 0;
    }

    private static void placeDataBits(boolean[][] m, boolean[][] f, byte[] cw, int n) {
        int bitIdx = 0;
        int totalBits = cw.length * 8;
        boolean upward = true;
        for (int right = n - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < n; vert++) {
                int r = upward ? (n - 1 - vert) : vert;
                for (int j = 0; j < 2; j++) {
                    int c = right - j;
                    if (!f[r][c]) {
                        boolean dark = false;
                        if (bitIdx < totalBits) {
                            dark = ((cw[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1) != 0;
                        }
                        m[r][c] = dark;
                        bitIdx++;
                    }
                }
            }
            upward = !upward;
        }
    }

    private static final class BitBuf {
        private final byte[] buf = new byte[128];
        int bitLen = 0;

        void append(int val, int bits) {
            for (int i = bits - 1; i >= 0; i--) {
                if (((val >>> i) & 1) != 0) {
                    buf[bitLen >>> 3] |= (byte) (1 << (7 - (bitLen & 7)));
                }
                bitLen++;
            }
        }

        byte[] toBytes(int len) {
            byte[] out = new byte[len];
            System.arraycopy(buf, 0, out, 0, len);
            return out;
        }
    }
}
