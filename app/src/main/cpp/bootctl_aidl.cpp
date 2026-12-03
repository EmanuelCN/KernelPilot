#include <dlfcn.h>
#include <unistd.h>

#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace {

// Standard BSD sysexits codes matching AOSP system/extras/bootctl/bootctl.cpp.
constexpr int kExOk = 0;
constexpr int kExUsage = 64;
constexpr int kExUnavailable = 69;
constexpr int kExSoftware = 70;

// Frozen @VintfStability AIDL android.hardware.boot.IBootControl V1 transaction codes
// (FIRST_CALL_TRANSACTION = 1).
constexpr uint32_t kFirstCallTransaction = 1;
constexpr uint32_t kTxGetActiveBootSlot = kFirstCallTransaction + 0;
constexpr uint32_t kTxGetCurrentSlot = kFirstCallTransaction + 1;
constexpr uint32_t kTxGetNumberSlots = kFirstCallTransaction + 2;
constexpr uint32_t kTxGetSnapshotMergeStatus = kFirstCallTransaction + 3;
constexpr uint32_t kTxIsSlotBootable = kFirstCallTransaction + 5;
constexpr uint32_t kTxIsSlotMarkedSuccessful = kFirstCallTransaction + 6;
constexpr uint32_t kTxSetActiveBootSlot = kFirstCallTransaction + 8;

constexpr const char* kDescriptor = "android.hardware.boot.IBootControl";
constexpr const char* kInstance = "android.hardware.boot.IBootControl/default";

struct AIBinder;
struct AIBinder_Class;
struct AParcel;
struct AStatus;

using binder_status_t = int32_t;
using binder_exception_t = int32_t;
using transaction_code_t = uint32_t;
using binder_flags_t = uint32_t;

using FnOnCreate = void* (*)(void*);
using FnOnDestroy = void (*)(void*);
using FnOnTransact = binder_status_t (*)(AIBinder*, transaction_code_t, const AParcel*, AParcel*);

using FnIsDeclared = bool (*)(const char*);
using FnCheckService = AIBinder* (*)(const char*);
using FnWaitForService = AIBinder* (*)(const char*);
using FnGetService = AIBinder* (*)(const char*);
using FnClassDefine = AIBinder_Class* (*)(const char*, FnOnCreate, FnOnDestroy, FnOnTransact);
using FnAssociateClass = bool (*)(AIBinder*, const AIBinder_Class*);
using FnPrepareTransaction = binder_status_t (*)(AIBinder*, AParcel**);
using FnTransact = binder_status_t (*)(AIBinder*, transaction_code_t, AParcel**, AParcel**, binder_flags_t);
using FnDecStrong = void (*)(AIBinder*);
using FnParcelDelete = void (*)(AParcel*);
using FnParcelWriteInt32 = binder_status_t (*)(AParcel*, int32_t);
using FnParcelReadInt32 = binder_status_t (*)(const AParcel*, int32_t*);
using FnParcelReadBool = binder_status_t (*)(const AParcel*, bool*);
using FnParcelReadStatusHeader = binder_status_t (*)(const AParcel*, AStatus**);
using FnStatusIsOk = bool (*)(const AStatus*);
using FnStatusGetExceptionCode = binder_exception_t (*)(const AStatus*);
using FnStatusGetServiceSpecificError = int32_t (*)(const AStatus*);
using FnStatusGetStatus = binder_status_t (*)(const AStatus*);
using FnStatusGetMessage = const char* (*)(const AStatus*);
using FnStatusDelete = void (*)(AStatus*);

constexpr binder_status_t kStatusOk = 0;
constexpr binder_status_t kStatusUnknownTransaction = -2;

struct BinderApi {
    void* handle = nullptr;
    FnIsDeclared isDeclared = nullptr;
    FnCheckService checkService = nullptr;
    FnWaitForService waitForService = nullptr;
    FnGetService getService = nullptr;
    FnClassDefine classDefine = nullptr;
    FnAssociateClass associateClass = nullptr;
    FnPrepareTransaction prepareTransaction = nullptr;
    FnTransact transact = nullptr;
    FnDecStrong decStrong = nullptr;
    FnParcelDelete parcelDelete = nullptr;
    FnParcelWriteInt32 parcelWriteInt32 = nullptr;
    FnParcelReadInt32 parcelReadInt32 = nullptr;
    FnParcelReadBool parcelReadBool = nullptr;
    FnParcelReadStatusHeader parcelReadStatusHeader = nullptr;
    FnStatusIsOk statusIsOk = nullptr;
    FnStatusGetExceptionCode statusGetExceptionCode = nullptr;
    FnStatusGetServiceSpecificError statusGetServiceSpecificError = nullptr;
    FnStatusGetStatus statusGetStatus = nullptr;
    FnStatusGetMessage statusGetMessage = nullptr;
    FnStatusDelete statusDelete = nullptr;

    template <typename T>
    static bool load(void* lib, const char* name, T& out) {
        out = reinterpret_cast<T>(dlsym(lib, name));
        return out != nullptr;
    }

    bool init() {
        const char* candidates[] = {
            "libbinder_ndk.so",
#if defined(__LP64__)
            "/system/lib64/libbinder_ndk.so",
#else
            "/system/lib/libbinder_ndk.so",
#endif
        };
        for (const char* path : candidates) {
            handle = dlopen(path, RTLD_NOW);
            if (handle != nullptr) break;
        }
        if (handle == nullptr) return false;

        load(handle, "AServiceManager_isDeclared", isDeclared);
        load(handle, "AServiceManager_checkService", checkService);
        load(handle, "AServiceManager_waitForService", waitForService);
        load(handle, "AServiceManager_getService", getService);

        return (checkService != nullptr || waitForService != nullptr || getService != nullptr) &&
            load(handle, "AIBinder_Class_define", classDefine) &&
            load(handle, "AIBinder_associateClass", associateClass) &&
            load(handle, "AIBinder_prepareTransaction", prepareTransaction) &&
            load(handle, "AIBinder_transact", transact) &&
            load(handle, "AIBinder_decStrong", decStrong) &&
            load(handle, "AParcel_delete", parcelDelete) &&
            load(handle, "AParcel_writeInt32", parcelWriteInt32) &&
            load(handle, "AParcel_readInt32", parcelReadInt32) &&
            load(handle, "AParcel_readBool", parcelReadBool) &&
            load(handle, "AParcel_readStatusHeader", parcelReadStatusHeader) &&
            load(handle, "AStatus_isOk", statusIsOk) &&
            load(handle, "AStatus_getExceptionCode", statusGetExceptionCode) &&
            load(handle, "AStatus_getServiceSpecificError", statusGetServiceSpecificError) &&
            load(handle, "AStatus_getStatus", statusGetStatus) &&
            load(handle, "AStatus_getMessage", statusGetMessage) &&
            load(handle, "AStatus_delete", statusDelete);
    }
};

void* dummyOnCreate(void*) { return nullptr; }
void dummyOnDestroy(void*) {}
binder_status_t dummyOnTransact(AIBinder*, transaction_code_t, const AParcel*, AParcel*) {
    return kStatusUnknownTransaction;
}

bool parseSlotArg(const char* raw, int32_t& outSlot) {
    if (raw == nullptr || raw[0] == '\0') return false;
    errno = 0;
    char* end = nullptr;
    const long val = std::strtol(raw, &end, 10);
    if (errno != 0 || end == raw || *end != '\0' || val < 0 || val > 1) return false;
    outSlot = static_cast<int32_t>(val);
    return true;
}

AIBinder* connectBootControl(const BinderApi& api) {
    AIBinder* binder = nullptr;
    if (api.isDeclared != nullptr && api.waitForService != nullptr) {
        if (api.isDeclared(kInstance)) {
            alarm(5);
            binder = api.waitForService(kInstance);
            alarm(0);
            if (binder != nullptr) return binder;
        }
    }
    if (api.checkService != nullptr) {
        binder = api.checkService(kInstance);
        if (binder != nullptr) return binder;
    }
    if (api.isDeclared != nullptr && api.getService != nullptr && api.isDeclared(kInstance)) {
        alarm(5);
        binder = api.getService(kInstance);
        alarm(0);
    }
    return binder;
}

int transactAndCheck(
    const BinderApi& api,
    AIBinder* binder,
    uint32_t txCode,
    bool hasSlotArg,
    int32_t slotArg,
    AParcel*& outParcel,
    const char* opName
) {
    AParcel* inParcel = nullptr;
    binder_status_t st = api.prepareTransaction(binder, &inParcel);
    if (st != kStatusOk || inParcel == nullptr) {
        std::fprintf(stderr, "Error preparing %s transaction (%d)\n", opName, st);
        return kExSoftware;
    }
    if (hasSlotArg) {
        st = api.parcelWriteInt32(inParcel, slotArg);
        if (st != kStatusOk) {
            api.parcelDelete(inParcel);
            std::fprintf(stderr, "Error writing %s argument (%d)\n", opName, st);
            return kExSoftware;
        }
    }
    st = api.transact(binder, txCode, &inParcel, &outParcel, 0);
    if (st != kStatusOk || outParcel == nullptr) {
        if (outParcel != nullptr) {
            api.parcelDelete(outParcel);
            outParcel = nullptr;
        }
        std::fprintf(stderr, "Error calling %s (binder status %d)\n", opName, st);
        return kExSoftware;
    }
    AStatus* aStatus = nullptr;
    st = api.parcelReadStatusHeader(outParcel, &aStatus);
    if (st != kStatusOk || aStatus == nullptr) {
        api.parcelDelete(outParcel);
        outParcel = nullptr;
        std::fprintf(stderr, "Error reading %s status header (%d)\n", opName, st);
        return kExSoftware;
    }
    if (!api.statusIsOk(aStatus)) {
        const auto ex = api.statusGetExceptionCode(aStatus);
        const auto svc = api.statusGetServiceSpecificError(aStatus);
        const auto low = api.statusGetStatus(aStatus);
        const char* msg = api.statusGetMessage(aStatus);
        if (msg != nullptr && msg[0] != '\0') {
            std::fprintf(stderr, "Error calling %s: %s (ex=%d, err=%d, status=%d)\n", opName, msg, ex, svc, low);
        } else {
            std::fprintf(stderr, "Error calling %s (ex=%d, err=%d, status=%d)\n", opName, ex, svc, low);
        }
        api.statusDelete(aStatus);
        api.parcelDelete(outParcel);
        outParcel = nullptr;
        return kExSoftware;
    }
    api.statusDelete(aStatus);
    return kExOk;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "Usage: bootctl_aidl <command> [slot]\n");
        return kExUsage;
    }

    const char* cmd = argv[1];
    uint32_t txCode = 0;
    enum class ResultKind { INT, BOOL, MERGE, VOID };
    ResultKind kind = ResultKind::INT;
    bool needsSlot = false;

    if (std::strcmp(cmd, "get-number-slots") == 0) {
        txCode = kTxGetNumberSlots;
        kind = ResultKind::INT;
    } else if (std::strcmp(cmd, "get-current-slot") == 0) {
        txCode = kTxGetCurrentSlot;
        kind = ResultKind::INT;
    } else if (std::strcmp(cmd, "get-active-boot-slot") == 0) {
        txCode = kTxGetActiveBootSlot;
        kind = ResultKind::INT;
    } else if (std::strcmp(cmd, "get-snapshot-merge-status") == 0) {
        txCode = kTxGetSnapshotMergeStatus;
        kind = ResultKind::MERGE;
    } else if (std::strcmp(cmd, "is-slot-bootable") == 0) {
        txCode = kTxIsSlotBootable;
        kind = ResultKind::BOOL;
        needsSlot = true;
    } else if (std::strcmp(cmd, "is-slot-marked-successful") == 0) {
        txCode = kTxIsSlotMarkedSuccessful;
        kind = ResultKind::BOOL;
        needsSlot = true;
    } else if (std::strcmp(cmd, "set-active-boot-slot") == 0) {
        txCode = kTxSetActiveBootSlot;
        kind = ResultKind::VOID;
        needsSlot = true;
    } else {
        std::fprintf(stderr, "Unknown command: %s\n", cmd);
        return kExUsage;
    }

    int32_t slot = 0;
    if (needsSlot) {
        if (argc < 3 || !parseSlotArg(argv[2], slot)) {
            std::fprintf(stderr, "Invalid slot\n");
            return kExUsage;
        }
    }

    BinderApi api;
    if (!api.init()) {
        std::fprintf(stderr, "libbinder_ndk.so unavailable\n");
        return kExUnavailable;
    }

    AIBinder* binder = connectBootControl(api);
    if (binder == nullptr) {
        std::fprintf(stderr, "AIDL Boot Control HAL (%s) unavailable\n", kInstance);
        return kExUnavailable;
    }

    AIBinder_Class* clazz = api.classDefine(kDescriptor, dummyOnCreate, dummyOnDestroy, dummyOnTransact);
    if (clazz == nullptr || !api.associateClass(binder, clazz)) {
        api.decStrong(binder);
        std::fprintf(stderr, "Failed to associate %s binder class\n", kDescriptor);
        return kExSoftware;
    }

    AParcel* outParcel = nullptr;
    const int txRc = transactAndCheck(api, binder, txCode, needsSlot, slot, outParcel, cmd);
    api.decStrong(binder);
    if (txRc != kExOk) return txRc;

    int exitCode = kExOk;
    switch (kind) {
        case ResultKind::INT: {
            int32_t value = 0;
            if (api.parcelReadInt32(outParcel, &value) != kStatusOk) {
                std::fprintf(stderr, "Error reading %s integer result\n", cmd);
                exitCode = kExSoftware;
            } else {
                std::printf("%d\n", value);
            }
            break;
        }
        case ResultKind::BOOL: {
            bool flag = false;
            if (api.parcelReadBool(outParcel, &flag) != kStatusOk) {
                std::fprintf(stderr, "Error reading %s boolean result\n", cmd);
                exitCode = kExSoftware;
            } else if (flag) {
                std::printf("1\n");
                exitCode = kExOk;
            } else {
                // Match AOSP bootctl.cpp: print 0 and return EX_SOFTWARE with empty stderr.
                std::printf("0\n");
                exitCode = kExSoftware;
            }
            break;
        }
        case ResultKind::MERGE: {
            int32_t value = 0;
            if (api.parcelReadInt32(outParcel, &value) != kStatusOk) {
                std::fprintf(stderr, "Error reading %s merge status\n", cmd);
                exitCode = kExSoftware;
            } else {
                switch (value) {
                    case 0: std::printf("none\n"); break;
                    case 1: std::printf("unknown\n"); break;
                    case 2: std::printf("snapshotted\n"); break;
                    case 3: std::printf("merging\n"); break;
                    case 4: std::printf("cancelled\n"); break;
                    default:
                        std::fprintf(stderr, "Unknown merge status (%d)\n", value);
                        exitCode = kExSoftware;
                        break;
                }
            }
            break;
        }
        case ResultKind::VOID:
            break;
    }

    api.parcelDelete(outParcel);
    return exitCode;
}
