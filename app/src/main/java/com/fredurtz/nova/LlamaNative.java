package com.fredurtz.nova;

public class LlamaNative {
    static {
        System.loadLibrary("llama_jni");
    }

    public interface TokenCallback {
        void onTokenBytes(byte[] bytes);
    }

    public static native void nativeInit();
    public static native boolean nativeLoad(String path, int nCtx, int nThreads);
    public static native int nativeGenerate(
            String[] roles,
            String[] contents,
            int maxTokens,
            float temp,
            float topP,
            int topK,
            float minP,
            float repPenalty,
            TokenCallback callback
    );
    public static native void nativeStop();
    public static native void nativeFree();
}

