package ru.miacomsoft.mysnapbridge360170.pairing;

import com.nikon.LsSec.jniLsSec;

/** Thin wrapper around the original Nikon LSS security JNI library. */
public final class LssAuth {
    private static final jniLsSec SEC = new jniLsSec();
    private static final byte[] CTX_C = new byte[8];
    private static final byte[] CTX_D = new byte[8];
    private static final byte[] CTX_E = new byte[8];
    private static final byte[] CTX_F = new byte[40];
    private static final long[] CTX_G = new long[18];
    private static final long[] CTX_H = new long[1024];
    private static final int[] CTX_I = new int[1];

    private LssAuth() {
    }

    public static void init() {
        SEC.init((int) System.currentTimeMillis(), false);
    }

    public static int stage1(byte[] clientNonce) {
        return SEC.Stage1st(clientNonce);
    }

    public static int stage3(byte[] serverNonce, byte[] clientNonce, byte[] serverId, byte[] clientAuthRes) {
        return SEC.Stage3rd(serverNonce, clientNonce, serverId, clientAuthRes);
    }

    public static int generateKey(byte[] serverId, byte[] clientId) {
        return SEC.GenerateKey(serverId, clientId, false);
    }

    public static void saveContext() {
        SEC.GetContextData(CTX_C, CTX_D, CTX_E, CTX_F, CTX_G, CTX_H, CTX_I, false);
    }

    public static void restoreContext() {
        SEC.SetContextData(CTX_C, CTX_D, CTX_E, CTX_F, CTX_G, CTX_H, CTX_I[0], false);
    }

    public static int decipher(byte[] input, byte[] output) {
        return SEC.Decipher(input, output, (char) output.length, false);
    }
}
