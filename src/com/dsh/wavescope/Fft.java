package com.dsh.wavescope;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Small allocation-free iterative radix-2 FFT.
 * The transform is done in place on separate real / imaginary arrays.
 * Twiddle factors and the bit-reversal permutation are cached per length so
 * the hot path never computes trigonometry or rebuilds indices.
 */
public final class Fft {

    private static final class Tables {
        final float[] cos;
        final float[] sin;
        final int[] bitRev;

        Tables(int n) {
            int half = n >> 1;
            cos = new float[half];
            sin = new float[half];
            double step = -2.0 * Math.PI / n;
            for (int i = 0; i < half; i++) {
                cos[i] = (float) Math.cos(step * i);
                sin[i] = (float) Math.sin(step * i);
            }
            bitRev = new int[n];
            int j = 0;
            for (int i = 1; i < n; i++) {
                int bit = n >> 1;
                while ((j & bit) != 0) {
                    j ^= bit;
                    bit >>= 1;
                }
                j ^= bit;
                bitRev[i] = j;
            }
        }
    }

    private static final ConcurrentHashMap<Integer, Tables> CACHE = new ConcurrentHashMap<>();

    private Fft() {
    }

    private static Tables tables(int n) {
        Tables t = CACHE.get(n);
        if (t != null) {
            return t;
        }
        t = new Tables(n);
        Tables prev = CACHE.putIfAbsent(n, t);
        return prev != null ? prev : t;
    }

    public static void transform(float[] re, float[] im) {
        final int n = re.length;
        if (n < 2 || (n & (n - 1)) != 0 || im.length != n) {
            throw new IllegalArgumentException("FFT length must be a power of two");
        }

        final Tables t = tables(n);
        final int[] bitRev = t.bitRev;
        final float[] cos = t.cos;
        final float[] sin = t.sin;

        // Bit-reversal permutation.
        for (int i = 1; i < n; i++) {
            int j = bitRev[i];
            if (i < j) {
                float tr = re[i];
                re[i] = re[j];
                re[j] = tr;
                float ti = im[i];
                im[i] = im[j];
                im[j] = ti;
            }
        }

        // Butterfly stages.
        for (int len = 2; len <= n; len <<= 1) {
            int half = len >> 1;
            int step = n / len;
            for (int start = 0; start < n; start += len) {
                int end = start + half;
                for (int k = start, w = 0; k < end; k++, w += step) {
                    int l = k + half;
                    float curRe = cos[w];
                    float curIm = sin[w];
                    float vRe = re[l] * curRe - im[l] * curIm;
                    float vIm = re[l] * curIm + im[l] * curRe;

                    float uRe = re[k];
                    float uIm = im[k];
                    re[k] = uRe + vRe;
                    im[k] = uIm + vIm;
                    re[l] = uRe - vRe;
                    im[l] = uIm - vIm;
                }
            }
        }
    }
}
