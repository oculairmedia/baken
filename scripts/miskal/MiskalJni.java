package ca.oculair.baken.data.voice.plugin;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

final class MiskalJni {
    private native long load(String weights, String vocab);
    private native String decode(long handle, short[] samples);
    private native void release(long handle);

    /** 32-bit float PCM as the 16-bit samples the app hands over. */
    private static short[] read(String path) throws Exception {
        ByteBuffer pcm = ByteBuffer.wrap(Files.readAllBytes(Path.of(path))).order(ByteOrder.LITTLE_ENDIAN);
        short[] samples = new short[pcm.remaining() / Float.BYTES];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short)Math.round(Math.max(-1f, Math.min(1f, pcm.getFloat())) * 32767);
        }
        return samples;
    }

    public static void main(String[] args) throws Exception {
        System.loadLibrary("miskal");
        MiskalJni api = new MiskalJni();
        long handle = api.load("miskal-en.fry", "spm-en-1024-v1.model");
        if (handle == 0) throw new AssertionError("load");
        try {
            if (api.decode(handle, new short[32000]) == null) throw new AssertionError("silence");
            for (String path : args) api.transcribe(handle, path);
        } finally {
            api.release(handle);
        }
    }

    private void transcribe(long handle, String path) throws Exception {
        String words = decode(handle, read(path));
        if (words == null || words.isBlank()) throw new AssertionError(path);
        System.out.println(words);
    }
}
