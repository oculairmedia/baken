#include <jni.h>
#ifdef _MSC_VER
#include <intrin.h>
static bool supported() {
    int cpu[4];
    __cpuid(cpu, 0);
    if (cpu[0] < 7) return false;
    __cpuid(cpu, 1);
    constexpr int mask = (1 << 27) | (1 << 28) | (1 << 29) | (1 << 12);
    if ((cpu[2] & mask) != mask || (_xgetbv(0) & 6) != 6) return false;
    __cpuidex(cpu, 7, 0);
    return (cpu[1] & 0x120) == 0x120;
}
#else
static bool supported() {
    return __builtin_cpu_supports("avx2") && __builtin_cpu_supports("f16c") &&
           __builtin_cpu_supports("fma") && __builtin_cpu_supports("bmi2");
}
#endif

extern "C" JNIEXPORT jboolean JNICALL Java_ca_oculair_baken_data_voice_plugin_SpeechCpu_supported(JNIEnv *, jobject) {
    return supported();
}
