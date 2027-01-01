#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include "c-api.h"

#define JNI(name) Java_ca_oculair_baken_data_voice_plugin_ParakeetJni_##name

typedef const SherpaOnnxOfflineRecognizer *Recognizer;

JNIEXPORT jlong JNICALL JNI(load)(JNIEnv *env, jobject self, jobjectArray files) {
    const char *paths[4] = {0};
    jstring names[4];
    Recognizer model = NULL;
    int i = 0;
    if ((*env)->GetArrayLength(env, files) != 4) return 0;
    for (; i < 4; ++i) {
        names[i] = (*env)->GetObjectArrayElement(env, files, i);
        if (!names[i]) break;
        paths[i] = (*env)->GetStringUTFChars(env, names[i], NULL);
        if (!paths[i]) break;
    }
    if (i == 4) {
        SherpaOnnxOfflineRecognizerConfig config = {0};
        config.feat_config.sample_rate = 16000;
        config.feat_config.feature_dim = 80;
        config.model_config.transducer.encoder = paths[0];
        config.model_config.transducer.decoder = paths[1];
        config.model_config.transducer.joiner = paths[2];
        config.model_config.tokens = paths[3];
        config.model_config.model_type = "nemo_transducer";
        config.model_config.num_threads = 4;
        config.model_config.provider = "cpu";
        config.decoding_method = "greedy_search";
        model = SherpaOnnxCreateOfflineRecognizer(&config);
    }
    while (i > 0) {
        --i;
        (*env)->ReleaseStringUTFChars(env, names[i], paths[i]);
    }
    return (intptr_t)model;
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
    Recognizer model = (Recognizer)(intptr_t)handle;
    const SherpaOnnxOfflineStream *stream = SherpaOnnxCreateOfflineStream(model);
    if (stream) SherpaOnnxAcceptWaveformOffline(stream, 16000, audio, n);
    free(audio);
    if (!stream) return NULL;
    SherpaOnnxDecodeOfflineStream(model, stream);
    const SherpaOnnxOfflineRecognizerResult *result = SherpaOnnxGetOfflineStreamResult(stream);
    jstring words = result && result->text ? (*env)->NewStringUTF(env, result->text) : NULL;
    if (result) SherpaOnnxDestroyOfflineRecognizerResult(result);
    SherpaOnnxDestroyOfflineStream(stream);
    return words;
}

JNIEXPORT void JNICALL JNI(release)(JNIEnv *env, jobject self, jlong handle) {
    SherpaOnnxDestroyOfflineRecognizer((Recognizer)(intptr_t)handle);
}
