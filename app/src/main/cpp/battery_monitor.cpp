#include <jni.h>
#include <cerrno>
#include <fcntl.h>
#include <unistd.h>

// One descriptor per selected gauge, owned by the service's single sensor coroutine.
// Read from offset zero so sysfs obtains a new value even across suspend.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_kernelpilot_monitor_NativeBattery_openNode(JNIEnv* env, jobject, jstring path) {
    const char* name = env->GetStringUTFChars(path, nullptr);
    if (!name) return -ENOMEM;
    int fd;
    do { fd = open(name, O_RDONLY | O_CLOEXEC | O_NONBLOCK); } while (fd < 0 && errno == EINTR);
    const int result = fd < 0 ? -errno : fd;
    env->ReleaseStringUTFChars(path, name);
    return result;
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_kernelpilot_monitor_NativeBattery_readNode(JNIEnv*, jobject, jint fd) {
    char buf[32];
    ssize_t n;
    do { n = pread(fd, buf, sizeof(buf), 0); } while (n < 0 && errno == EINTR);
    if (n < 0) return -errno;
    if (n == 0 || n == sizeof(buf)) return -EIO;
    if (buf[n - 1] == '\n') --n;
    if (!n) return -EINVAL;
    jlong value = 0;
    for (ssize_t i = 0; i < n; ++i) {
        if (buf[i] < '0' || buf[i] > '9') return -EINVAL;
        value = value * 10 + buf[i] - '0';
        if (value > 50000000) return -ERANGE;
    }
    return value;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_kernelpilot_monitor_NativeBattery_closeNode(JNIEnv*, jobject, jint fd) {
    close(fd);
}
