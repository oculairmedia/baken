package ca.oculair.baken.data.voice.plugin;

import java.nio.charset.StandardCharsets;

/** Linux smoke test for the production JNI stream and callback cancellation path. */
final class NeuNative {
    native long open(byte[] root, boolean nora);
    native boolean speak(long handle, byte[] text, NeuNative sink);
    native void release(long handle);
    native void blockSockets();
    private long start;
    private int chunks;
    private boolean cancel;

    public boolean accept(short[] samples) {
        if (samples.length == 0) throw new AssertionError();
        if (++chunks == 1) System.out.println("first chunk ms: " + (System.nanoTime() - start) / 1e6);
        return !cancel;
    }

    void test(String path, boolean nora) {
        long handle = open(path.getBytes(StandardCharsets.UTF_8), nora);
        if (handle == 0) throw new AssertionError("load failed");
        try {
            byte[] sentence = "Welcome back. How can I help you today?".getBytes(StandardCharsets.UTF_8);
            for (boolean stop : new boolean[]{true, false}) {
                cancel = stop;
                chunks = 0;
                start = System.nanoTime();
                boolean success = speak(handle, sentence, this);
                if (stop ? chunks != 1 : !success || chunks < 2) throw new AssertionError("stream");
            }
        } finally {
            release(handle);
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) {
            System.loadLibrary("neutts");
            System.loadLibrary("neutts_bridge");
            if (new NeuNative().open("missing".getBytes(StandardCharsets.UTF_8), false) != 0) throw new AssertionError();
            return;
        }
        System.loadLibrary("neutts_test");
        NeuNative port = new NeuNative();
        port.blockSockets();
        System.loadLibrary("neutts_bridge");
        port.test(args[0], false);
        port.test(args[0], true);
    }
}
