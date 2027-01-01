#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include "lct.h"

#define JNI(name) Java_ca_oculair_baken_data_voice_plugin_MiskalJni_##name

JNIEXPORT jlong JNICALL JNI(load)(JNIEnv *env, jobject self, jstring weights, jstring vocab) {
    const char *file = (*env)->GetStringUTFChars(env, weights, NULL);
    if (!file) return 0;
    const char *spm = (*env)->GetStringUTFChars(env, vocab, NULL);
    LctHandle *handle = NULL;
    if (spm) {
        handle = lct_load_json(file, spm, "{\"threads\":2,\"beam\":1}");
        (*env)->ReleaseStringUTFChars(env, vocab, spm);
    }
    (*env)->ReleaseStringUTFChars(env, weights, file);
    return (intptr_t)handle;
}

JNIEXPORT jstring JNICALL JNI(decode)(JNIEnv *env, jobject self, jlong handle, jshortArray pcm) {
    jsize n = (*env)->GetArrayLength(env, pcm);
    float *audio = calloc(n, sizeof(float));
    if (!audio) return NULL;
    jshort *samples = (*env)->GetShortArrayElements(env, pcm, NULL);
    if (!samples) {
        free(audio);
        return NULL;
    }
    for (jsize i = 0; i < n; i++) audio[i] = samples[i] / 32768.0f;
    (*env)->ReleaseShortArrayElements(env, pcm, samples, JNI_ABORT);
    char *text = lct_transcribe_pcm((LctHandle *)(intptr_t)handle, audio, n, 16000);
    free(audio);
    if (!text) return NULL;
    jstring words = (*env)->NewStringUTF(env, text);
    lct_free_string(text);
    return words;
}

JNIEXPORT void JNICALL JNI(release)(JNIEnv *env, jobject self, jlong handle) {
    lct_free((LctHandle *)(intptr_t)handle);
}
