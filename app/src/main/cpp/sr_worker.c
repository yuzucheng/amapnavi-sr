#define _GNU_SOURCE
#include <jni.h>
#include <sched.h>

// Only the private perception executor calls this. Never move the app or a shared pool.
JNIEXPORT jboolean JNICALL
Java_com_carrot_amapnavi_SrVision_preferEfficiencyCores(JNIEnv *env, jobject self) {
    cpu_set_t allowed, target;
    if (sched_getaffinity(0, sizeof(allowed), &allowed) != 0) return JNI_FALSE;
    CPU_ZERO(&target);
    int n = 0;
    for (int i=0; i<4; ++i) {
        if (CPU_ISSET(i, &allowed)) { CPU_SET(i, &target); ++n; }
    }
    return n >= 2 && sched_setaffinity(0, sizeof(target), &target) == 0;
}
