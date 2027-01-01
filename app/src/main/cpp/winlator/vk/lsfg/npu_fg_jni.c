#include <jni.h>
#include <stdbool.h>

#include "npu_fg.h"

JNIEXPORT void JNICALL
Java_com_winlator_cmod_runtime_display_NpuFgBridge_nativeConfigure(JNIEnv* env, jclass clazz,
                                                                   jstring skel, jstring params,
                                                                   jstring dll) {
    (void)clazz;
    const char* skel_c = skel ? (*env)->GetStringUTFChars(env, skel, NULL) : NULL;
    const char* params_c = params ? (*env)->GetStringUTFChars(env, params, NULL) : NULL;
    const char* dll_c = dll ? (*env)->GetStringUTFChars(env, dll, NULL) : NULL;
    npu_fg_configure(skel_c, params_c, dll_c);
    if (skel_c) (*env)->ReleaseStringUTFChars(env, skel, skel_c);
    if (params_c) (*env)->ReleaseStringUTFChars(env, params, params_c);
    if (dll_c) (*env)->ReleaseStringUTFChars(env, dll, dll_c);
}

JNIEXPORT void JNICALL
Java_com_winlator_cmod_runtime_display_NpuFgBridge_nativeSetEnabled(JNIEnv* env, jclass clazz,
                                                                    jboolean enabled) {
    (void)env;
    (void)clazz;
    npu_fg_set_enabled(enabled == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_winlator_cmod_runtime_display_NpuFgBridge_nativeSetXrMode(JNIEnv* env, jclass clazz,
                                                                   jboolean isXr) {
    (void)env;
    (void)clazz;
    npu_fg_set_xr_mode(isXr == JNI_TRUE);
}

JNIEXPORT jboolean JNICALL
Java_com_winlator_cmod_runtime_display_NpuFgBridge_nativeActive(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    return npu_fg_output_ready() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_winlator_cmod_runtime_display_NpuFgBridge_nativeStatus(JNIEnv* env, jclass clazz) {
    (void)clazz;
    char buf[192];
    npu_fg_status_copy(buf, sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jfloat JNICALL
Java_com_winlator_cmod_runtime_display_NpuFgBridge_nativeLastNpuMs(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    return npu_fg_last_npu_ms();
}

JNIEXPORT jfloat JNICALL
Java_com_winlator_cmod_runtime_display_NpuFgBridge_nativeLastGpuMs(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    return npu_fg_last_gpu_ms();
}

JNIEXPORT jboolean JNICALL
Java_com_winlator_cmod_runtime_display_NpuFgBridge_nativeGpuMsMeasured(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    return npu_fg_gpu_ms_measured() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_winlator_cmod_runtime_display_NpuFgBridge_nativeEnabled(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    return npu_fg_enabled() ? JNI_TRUE : JNI_FALSE;
}
