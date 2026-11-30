package com.herc.clsnews.rag;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

final class Vecs {

    private Vecs() {
    }

    // 固定小端：SQLite 的 BLOB 只管字节，不约定序。换机器/换 JVM 都要能读回同一组数
    static byte[] encode(float[] v) {
        ByteBuffer buf = ByteBuffer.allocate(v.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float x : v) {
            buf.putFloat(x);
        }
        return buf.array();
    }

    static float[] decode(byte[] raw) {
        if (raw == null || raw.length % 4 != 0) {
            return new float[0];
        }
        float[] out = new float[raw.length / 4];
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out);
        return out;
    }

    static double dot(float[] a, float[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) {
            s += (double) a[i] * b[i];
        }
        return s;
    }
}
