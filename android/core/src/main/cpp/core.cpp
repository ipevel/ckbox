#include <dlfcn.h>
#include <jni.h>
#include <malloc.h>
#include <sys/mman.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#ifndef M_PURGE
#define M_PURGE (-101)
#endif
#ifndef M_PURGE_ALL
#define M_PURGE_ALL (-104)
#endif

extern "C"
JNIEXPORT void JNICALL
Java_com_ckbox_app_core_Core_purgeMemory(JNIEnv *, jobject, jboolean all) {
    using MalloptFn = int (*)(int, int);
    static const auto mallopt_fn = reinterpret_cast<MalloptFn>(dlsym(RTLD_DEFAULT, "mallopt"));
    if (!mallopt_fn) {
        return;
    }
    if (all && mallopt_fn(M_PURGE_ALL, 0) == 1) {
        return;
    }
    mallopt_fn(M_PURGE, 0);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_ckbox_app_core_Core_releaseCodePages(JNIEnv *, jobject) {
    FILE *maps = fopen("/proc/self/maps", "re");
    if (!maps) {
        return;
    }
    char *line = nullptr;
    size_t capacity = 0;
    ssize_t length;
    while ((length = getline(&line, &capacity, maps)) > 0) {
        if (line[length - 1] == '\n') {
            line[--length] = '\0';
        }
        unsigned long start;
        unsigned long end;
        unsigned long inode;
        char perms[5];
        if (sscanf(line, "%lx-%lx %4s %*s %*s %lu", &start, &end, perms, &inode) != 4) continue;
        if (strcmp(perms, "r-xp") != 0 || inode == 0) continue;
        const char *path = strchr(line, '/');
        if (!path) continue;
        if (strncmp(path, "/dev/", 5) == 0 || strncmp(path, "/memfd:", 7) == 0) continue;
        const size_t suffix = strlen(" (deleted)");
        const size_t pathLength = strlen(path);
        if (pathLength >= suffix && strcmp(path + pathLength - suffix, " (deleted)") == 0) continue;
        madvise(reinterpret_cast<void *>(start), end - start, MADV_DONTNEED);
    }
    free(line);
    fclose(maps);
}

#ifdef LIBCLASH
#include <cstring>
#include "jni_helper.h"
#include "libmeta.h"

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_ckbox_app_core_Core_startTun(JNIEnv *env, jobject, const jint fd, jobject cb) {
    const auto interface = new_global(cb);
    return startTUN(fd, interface) ? JNI_TRUE : JNI_FALSE;
}

extern "C"
JNIEXPORT void JNICALL
Java_com_ckbox_app_core_Core_stopTun(JNIEnv *) {
    stopTun();
}

extern "C"
JNIEXPORT void JNICALL
Java_com_ckbox_app_core_Core_suspend(JNIEnv *, jobject, jint suspended) {
    suspend(suspended);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_ckbox_app_core_Core_setScreenState(JNIEnv *, jobject, jint on) {
    setScreenState(on);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_ckbox_app_core_Core_networkChanged(JNIEnv *, jobject) {
    networkChanged();
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_ckbox_app_core_Core_getTraffic(JNIEnv *env, jobject) {
    char *traffic = getTraffic();
    const auto result = new_string(traffic != nullptr ? traffic : "");
    freeCString(traffic);
    return result;
}


static jmethodID m_tun_interface_protect;
static jmethodID m_tun_interface_resolve_process;


static void release_jni_object_impl(void *obj) {
    ATTACH_JNI();
    del_global(static_cast<jobject>(obj));
}

static void call_tun_interface_protect_impl(void *tun_interface, const int fd) {
    if (tun_interface == nullptr) return;
    ATTACH_JNI();
    env->CallVoidMethod(static_cast<jobject>(tun_interface),
                        m_tun_interface_protect,
                        fd);
    jni_catch_exception(env);
}

static const char *
call_tun_interface_resolve_process_impl(void *tun_interface, int protocol,
                                        const char *source,
                                        const char *target,
                                        const int uid) {
    if (tun_interface == nullptr) return strdup("");
    ATTACH_JNI();
    if (env->PushLocalFrame(8) < 0) {
        return strdup("");
    }
    const auto src_str = new_string(source != nullptr ? source : "");
    const auto dst_str = new_string(target != nullptr ? target : "");
    const auto packageName = reinterpret_cast<jstring>(env->CallObjectMethod(static_cast<jobject>(tun_interface),
                                                                       m_tun_interface_resolve_process,
                                                                       protocol,
                                                                       src_str,
                                                                       dst_str,
                                                                       uid));
    jni_catch_exception(env);
    const auto result = get_string(packageName);
    env->PopLocalFrame(nullptr);
    return result;
}

extern "C"
JNIEXPORT jint JNICALL
JNI_OnLoad(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }

    initialize_jni(vm, env);

    const auto c_tun_interface = find_class("com/ckbox/app/core/TunInterface");

    m_tun_interface_protect = find_method(c_tun_interface, "protect", "(I)V");
    m_tun_interface_resolve_process = find_method(c_tun_interface, "resolverProcess",
                                                  "(ILjava/lang/String;Ljava/lang/String;I)Ljava/lang/String;");

    registerCallbacks(&call_tun_interface_protect_impl,
                      &call_tun_interface_resolve_process_impl,
                      &release_jni_object_impl);
    return JNI_VERSION_1_6;
}
#endif
