package ca.oculair.baken.data.voice.plugin;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

final class MiskalJni {
    private native long load(String weights, String vocab);
    private native String decode(long handle, short[] samples);
    private native void release(long handle);

    public static void main(String[] args) throws Exception {
        System.loadLibrary("miskal");
        MiskalJni api = new MiskalJni();
        long handle = api.load("miskal-en.fry", "spm-en-1024-v1.model");
        if (handle == 0) throw new AssertionError("load");
        try {
            if (api.decode(handle, new short[32000]) == null) throw new AssertionError("silence");
            for (String path : args) {
                ByteBuffer pcm = ByteBuffer.wrap(Files.readAllBytes(Path.of(path))).order(ByteOrder.LITTLE_ENDIAN);
                short[] shorts = new short[pcm.remaining() / Float.BYTES];
                for (int i = 0; i < shorts.length; i++) {
                    shorts[i] = (short)Math.round(Math.max(-1f, Math.min(1f, pcm.getFloat())) * 32767);
                }
                String words = api.decode(handle, shorts);
                if (words == null || words.isBlank()) throw new AssertionError(path);
                System.out.println(words);
            }
        } finally {
            api.release(handle);
        }
    }
}
