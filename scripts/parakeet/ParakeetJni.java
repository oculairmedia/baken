package ca.oculair.baken.data.voice.plugin;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

final class ParakeetJni {
    private native long load(String[] paths);
    private native String decode(long handle, short[] samples);
    private native void release(long handle);

    /** 32-bit float PCM as the 16-bit samples the app hands over. */
    private static short[] read(String path) throws Exception {
        ByteBuffer pcm = ByteBuffer.wrap(Files.readAllBytes(Path.of(path))).order(ByteOrder.LITTLE_ENDIAN);
        short[] samples = new short[pcm.remaining() / Float.BYTES];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short)Math.max(-32768, Math.min(32767, Math.round(pcm.getFloat() * 32768f)));
        }
        return samples;
    }

    public static void main(String[] args) throws Exception {
        System.loadLibrary("onnxruntime");
        System.loadLibrary("sherpa-onnx-c-api");
        System.loadLibrary("parakeet");
        ParakeetJni api = new ParakeetJni();
        long start = System.nanoTime();
        long handle = api.load(new String[]{"encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"});
        System.out.println("load ms " + (System.nanoTime()-start)/1000000);
        if (handle == 0) throw new AssertionError("load");
        try {
            if (api.decode(handle, new short[32000]) == null) throw new AssertionError("silence");
            for (String path : args) api.transcribe(handle, path);
        } finally {
            api.release(handle);
        }
    }

    private void transcribe(long handle, String path) throws Exception {
        short[] samples = read(path);
        long start = System.nanoTime();
        String words = decode(handle, samples);
        System.out.println(samples.length/16 + " ms decoded in ms " + (System.nanoTime()-start)/1000000);
        if (words == null || words.isBlank()) throw new AssertionError(path);
        System.out.println(words);
    }
}
