#include <jni.h>
#include <neutts.h>
#include <algorithm>
#include <memory>
#include <string>
#include <vector>

#define JNI(name) extern "C" JNIEXPORT auto JNICALL Java_ca_oculair_baken_data_voice_plugin_NeuNative_##name

namespace {
struct Session {
    neutts_model *model = nullptr;
    neutts_voice *voice = nullptr;
    ~Session() {
        if (voice) neutts_voice_close(voice);
        if (model) neutts_model_close(model);
    }
};

std::string bytes(JNIEnv *env, jbyteArray data) {
    std::string s(env->GetArrayLength(data), '\0');
    env->GetByteArrayRegion(data, 0, s.size(), reinterpret_cast<jbyte *>(s.data()));
    return s;
}

struct Sink {
    JNIEnv *env;
    jobject receiver;
    jmethodID send;
};

int emit(const float *samples, size_t count, void *context) {
    auto &sink = *static_cast<Sink *>(context);
    auto env = sink.env;
    auto pcm = env->NewShortArray(count);
    if (!pcm) return 0;
    std::vector<jshort> output(count);
    std::transform(samples, samples + count, output.begin(), [](float x) {
        return static_cast<jshort>(std::clamp(x, -1.f, 1.f) * 32767.f);
    });
    env->SetShortArrayRegion(pcm, 0, count, output.data());
    auto more = env->CallBooleanMethod(sink.receiver, sink.send, pcm);
    env->DeleteLocalRef(pcm);
    return !env->ExceptionCheck() && more;
}
}

JNI(open)(JNIEnv *env, jobject, jbyteArray root, jboolean nora) -> jlong {
    auto dir = bytes(env, root) + "/";
    auto data = dir + "neutts-data";
    auto options = neutts_options_default();
    options.n_threads = 4;
    options.telemetry = 0;
    options.data_dir = data.c_str();
    auto s = std::make_unique<Session>();
    if (neutts_model_open((dir + "neutts-backbone-q8_0.gguf").c_str(),
                          (dir + "neutts-decoder-q8_0.gguf").c_str(), &options, &s->model)) return 0;
    auto transcript = nora ? "The cell is the basic unit of all living things, and all organisms are"
                           : "People look, but no one ever finds it.";
    if (neutts_voice_open(s->model, (dir + (nora ? "nora.mtv" : "arthur.mtv")).c_str(),
                          transcript, "en", &s->voice)) return 0;
    return reinterpret_cast<jlong>(s.release());
}

JNI(speak)(JNIEnv *env, jobject, jlong handle, jbyteArray text, jobject callback) -> jboolean {
    auto s = reinterpret_cast<Session *>(handle);
    Sink sink{env, callback, env->GetMethodID(env->GetObjectClass(callback), "accept", "([S)Z")};
    return sink.send && !neutts_synthesize_stream(s->model, s->voice, bytes(env, text).c_str(),
                                                  "en", 42, emit, &sink, nullptr);
}

JNI(release)(JNIEnv *, jobject, jlong handle) -> void {
    delete reinterpret_cast<Session *>(handle);
}
