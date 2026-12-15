#include <jni.h>
#include <cerrno>
#include <cmath>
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

namespace {
// Owned by each tracker. No process-global streams, native allocations or pointers.
enum Field {
    OnPercent, OffPercent, Full, StartLevel, LastLevel, LastCharge, OnCharge, OffCharge, Fine,
    StartCharge, LastDropOn, LastCurrent, ActiveIntegral, ActiveMs, IdleMs,
    PendingCharge, PendingOn, FirstPointCorrection, CoarseActive, ChargePerLevel, Count
};
}

// Return 1 for measured charge, 2 for a split of a coarse level change, 0
// while learning resolution, or -1 on a discontinuity. Charge is in uAh.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_kernelpilot_monitor_NativeBattery_advance(
        JNIEnv* env, jobject, jdoubleArray state, jlong charge, jlong full,
        jfloat level, jdouble onShare, jlong elapsedMs, jint currentUa, jlong awakeMs,
        jdouble lateShare) {
    if (env->GetArrayLength(state) != Count || charge <= 0 || charge > 50000000 ||
        !(level >= 0 && level <= 100) || elapsedMs < 0) return -1;
    double s[Count];
    env->GetDoubleArrayRegion(state, 0, Count, s);
    s[CoarseActive] = 0;
    bool useLevel = false;
    if (s[Full] == 0) {
        // The reader validates charge_full against the counter's reporting
        // scale. A level-derived estimate is too sensitive to rounding near zero.
        double capacity = full;
        if (capacity < 100000 || capacity > 50000000) {
            if (level < 10) return -1;
            capacity = 100.0 * charge / level;
        }
        if (capacity < 100000 || capacity > 50000000) return -1;
        s[Full] = capacity;
        s[ChargePerLevel] = 1.0;
        s[StartLevel] = level;
        s[StartCharge] = charge;
    } else {
        const double delta = s[LastCharge] - charge;
        const double step = 100.0 * delta / s[Full];
        // Allow batched gauge updates, but reject resets, reversed counters and
        // sustained divergence from the framework's net percentage.
        const double catchUp = 100.0 * s[PendingCharge] / s[Full];
        if (std::abs(step) > 1.25 + elapsedMs / 12000.0 + (step > 0 ? catchUp : 0)) return -1;
        const double net = std::fmax(0.0, s[StartCharge] - charge);
        const double loss = 100.0 * net / s[Full];
        const double levelLoss = s[StartLevel] - level - s[FirstPointCorrection];
        const double lag = levelLoss - loss;
        // Usable capacity can differ from charge_full by several percent.
        // Bound cumulative drift separately from the per-sample reset test.
        const double tolerance = 1.25 + 0.06 * std::abs(levelLoss);
        if (lag < -tolerance) return -1;
        const double drop = s[LastLevel] - level;
        // Estimate the pending units from settled level changes. Do not
        // assign accumulated capacity drift to a later screen transition.
        const double expected = levelLoss * s[ChargePerLevel];
        const double outstanding = expected * s[Full] / 100.0 - (s[OnCharge] + s[OffCharge]);
        if (drop > 0 && delta >= 0 && outstanding > 0 &&
            (lateShare >= 0 || (delta == 0 && expected - loss >= 0.95 * s[ChargePerLevel]))) {
            // The level arrived first. Keep the original counter baseline so
            // its eventual update replaces the provisional level loss, even
            // when the gauge catches up in several smaller steps after wake.
            // Preserve the split if another level arrives before the first
            // one is settled. Only the new part belongs to this interval.
            const double owner = lateShare >= 0 ? lateShare : onShare;
            const double prior = std::fmin(s[PendingCharge], outstanding);
            s[PendingOn] = (prior * s[PendingOn] + (outstanding - prior) * owner) / outstanding;
            s[PendingCharge] = outstanding;
        } else if (drop < 0 || delta < 0) {
            s[PendingCharge] = 0;
        }
        // A stalled counter can span several level broadcasts. Use the
        // level while it trails, without rebasing on the stale reading.
        // Waiting for a delayed reading does not erase evidence of fine
        // resolution. A single large update can settle the whole backlog.
        useLevel = lag > tolerance;
        if (step > 0 && step < 0.95 && drop == 0) s[Fine] = 1;
        if (!s[Fine]) {
            // Coarse gauges can move in lockstep with the Android level. Integrate
            // only calibrated, closely spaced screen-on samples. Never extrapolate
            // an instantaneous current across suspend or an unobserved interval.
            if (onShare > 0 && elapsedMs > 0) {
                if (onShare < 1 || elapsedMs > 10000 || awakeMs + 100 < elapsedMs ||
                    s[LastCurrent] >= 0 || currentUa >= 0) {
                    s[ActiveIntegral] = -1;
                } else if (s[ActiveIntegral] >= 0) {
                    s[ActiveIntegral] -= (s[LastCurrent] + currentUa) * 0.5 * elapsedMs;
                    s[ActiveMs] += elapsedMs;
                }
            } else if (onShare == 0) {
                s[IdleMs] += elapsedMs;
            }
            // The first sample after sleep may cover several percent even
            // on a fine gauge. Close only the current integration window.
            // Keep the full charge delta in case a later sample confirms it.
            if (drop != 0) {
                const double active = 100.0 * s[ActiveIntegral] / (3600000.0 * s[Full]);
                if (!useLevel && !s[PendingCharge] && step >= 0.95 && s[ActiveMs] >= 10000 &&
                    s[IdleMs] > 0 && active > 0 && active < drop && std::abs(step - drop) <= 0.25) {
                    s[CoarseActive] = active;
                    onShare = std::fmin(1.0, active / step);
                }
                s[ActiveIntegral] = 0;
                s[ActiveMs] = 0;
                s[IdleMs] = 0;
            }
        }
        // Correct rebounds against the last consuming state first. Repeated
        // down/up/down movements can never exceed the net charge removed.
        const double change = net - s[OnCharge] - s[OffCharge];
        if (change > 0) {
            const double late = std::fmin(change, s[PendingCharge]);
            s[PendingCharge] -= late;
            if (s[PendingCharge] < 0.5) s[PendingCharge] = 0;
            s[LastDropOn] = late == 0 ? onShare :
                (late * s[PendingOn] + (change - late) * onShare) / change;
        }
        const double on = s[OnCharge] + change * s[LastDropOn];
        s[OnCharge] = std::fmin(net, std::fmax(0.0, on));
        s[OffCharge] = net - s[OnCharge];
        s[OnPercent] = 100.0 * s[OnCharge] / s[Full];
        s[OffPercent] = 100.0 * s[OffCharge] / s[Full];
    }
    s[LastCharge] = charge;
    s[LastCurrent] = currentUa;
    s[LastLevel] = level;
    env->SetDoubleArrayRegion(state, 0, Count, s);
    if (s[CoarseActive] > 0) return 2;
    return s[Fine] && !s[PendingCharge] && !useLevel ? 1 : 0;
}
