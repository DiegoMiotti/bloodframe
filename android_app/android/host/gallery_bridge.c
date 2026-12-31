// Minimal C23 JNI command bridge from Blood to MainActivity.onBloodCommand(int, byte[]).
#include <jni.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>

static pthread_mutex_t g_bridge_lock = PTHREAD_MUTEX_INITIALIZER;
static JavaVM *g_bridge_vm = NULL;
static jobject g_bridge_activity = NULL;
static jmethodID g_on_command_mid = NULL;

static void JNICALL bridge_native_attach(JNIEnv *env, jclass cls, jobject activity) {
    (void)cls;
    pthread_mutex_lock(&g_bridge_lock);
    if (g_bridge_activity != NULL) {
        (*env)->DeleteGlobalRef(env, g_bridge_activity);
        g_bridge_activity = NULL;
        g_on_command_mid = NULL;
    }
    if (activity != NULL) {
        g_bridge_activity = (*env)->NewGlobalRef(env, activity);
        if (g_bridge_activity != NULL) {
            jclass act_cls = (*env)->GetObjectClass(env, activity);
            if (act_cls != NULL) {
                g_on_command_mid = (*env)->GetMethodID(env, act_cls, "onBloodCommand", "(I[B)V");
                (*env)->DeleteLocalRef(env, act_cls);
            }
            if (g_on_command_mid == NULL) {
                if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                (*env)->DeleteGlobalRef(env, g_bridge_activity);
                g_bridge_activity = NULL;
            }
        }
    }
    pthread_mutex_unlock(&g_bridge_lock);
}

static void JNICALL bridge_native_detach(JNIEnv *env, jclass cls) {
    (void)cls;
    pthread_mutex_lock(&g_bridge_lock);
    if (g_bridge_activity != NULL) {
        (*env)->DeleteGlobalRef(env, g_bridge_activity);
        g_bridge_activity = NULL;
        g_on_command_mid = NULL;
    }
    pthread_mutex_unlock(&g_bridge_lock);
}

__attribute__((visibility("default"))) int32_t bloodframe_register_bridge(uint64_t java_vm) {
    JavaVM *vm = (JavaVM *)(uintptr_t)java_vm;
    if (vm == NULL) return JNI_ERR;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || env == NULL) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, "com/bloodframe/gallery/MainActivity");
    if (cls == NULL) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        return JNI_ERR;
    }
    const JNINativeMethod methods[] = {
        {"nativeAttachActivity", "(Lcom/bloodframe/gallery/MainActivity;)V", (void *)bridge_native_attach},
        {"nativeDetachActivity", "()V", (void *)bridge_native_detach},
    };
    jint rc = (*env)->RegisterNatives(env, cls, methods, sizeof(methods) / sizeof(methods[0]));
    (*env)->DeleteLocalRef(env, cls);
    if (rc != JNI_OK) return JNI_ERR;
    pthread_mutex_lock(&g_bridge_lock);
    g_bridge_vm = vm;
    pthread_mutex_unlock(&g_bridge_lock);
    return JNI_OK;
}

__attribute__((visibility("default"))) void bloodframe_send_command(
    int32_t code,
    const uint8_t *data,
    size_t len
) {
    pthread_mutex_lock(&g_bridge_lock);
    JavaVM *vm = g_bridge_vm;
    jobject activity = g_bridge_activity;
    jmethodID mid = g_on_command_mid;
    if (vm == NULL || activity == NULL || mid == NULL) {
        pthread_mutex_unlock(&g_bridge_lock);
        return;
    }
    JNIEnv *env = NULL;
    bool attached = false;
    jint env_rc = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6);
    if (env_rc == JNI_EDETACHED) {
        if ((*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) {
            pthread_mutex_unlock(&g_bridge_lock);
            return;
        }
        attached = true;
    } else if (env_rc != JNI_OK || env == NULL) {
        pthread_mutex_unlock(&g_bridge_lock);
        return;
    }

    jobject local_act = (*env)->NewLocalRef(env, activity);
    pthread_mutex_unlock(&g_bridge_lock);
    if (local_act == NULL) {
        if (attached) (*vm)->DetachCurrentThread(vm);
        return;
    }

    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (arr != NULL) {
        if (len > 0 && data != NULL) {
            (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)data);
        }
        (*env)->CallVoidMethod(env, local_act, mid, (jint)code, arr);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, arr);
    }
    (*env)->DeleteLocalRef(env, local_act);
    if (attached) (*vm)->DetachCurrentThread(vm);
}
