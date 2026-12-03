#include <fcntl.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include <cerrno>
#include <climits>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace {

constexpr const char* kGedProcPath = "/proc/ged";
constexpr unsigned int kGedMagic = 'g';
constexpr unsigned int kGedCmdBoostGpuFreq = 3;

// ABI matches drivers/misc/mediatek/gpu/ged/include/ged_bridge_id.h
// (both 64-bit unlocked_ioctl and 32-bit compat_ioctl / 32-bit kernels).
struct GedBridgePackage {
    uint32_t ui32FunctionID;
    int32_t i32Size;
    void* pvParamIn;
    int32_t i32InBufferSize;
    void* pvParamOut;
    int32_t i32OutBufferSize;
};

struct GedBridgeInBoostGpuFreq {
    int32_t eGPUFreqLevel;
};

struct GedBridgeOutBoostGpuFreq {
    int32_t eError;
};

static_assert(sizeof(GedBridgeInBoostGpuFreq) == 4, "Unexpected GED boost input size");
static_assert(sizeof(GedBridgeOutBoostGpuFreq) == 4, "Unexpected GED boost output size");
static_assert(sizeof(GedBridgePackage) == (sizeof(void*) == 8 ? 40 : 24), "Unexpected GED package size");

bool parseNonNegativeInt32(const char* raw, int32_t& out) {
    if (raw == nullptr || raw[0] == '\0') return false;
    errno = 0;
    char* end = nullptr;
    const long value = std::strtol(raw, &end, 10);
    if (errno != 0 || end == raw || *end != '\0' || value < 0 || value > INT32_MAX) return false;
    out = static_cast<int32_t>(value);
    return true;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc != 3 || std::strcmp(argv[1], "boost-gpu-freq") != 0) {
        std::fprintf(stderr, "Usage: ged_ioctl boost-gpu-freq <level>\n");
        return 64;
    }

    int32_t level = 0;
    if (!parseNonNegativeInt32(argv[2], level)) {
        std::fprintf(stderr, "Invalid GED GPU frequency level\n");
        return 64;
    }

    int fd = ::open(kGedProcPath, O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        fd = ::open(kGedProcPath, O_RDONLY | O_CLOEXEC);
    }
    if (fd < 0) {
        std::fprintf(stderr, "Could not open %s: %s\n", kGedProcPath, std::strerror(errno));
        return 1;
    }

    GedBridgeInBoostGpuFreq in{level};
    GedBridgeOutBoostGpuFreq out{-1};
    const unsigned long req = _IOWR(kGedMagic, kGedCmdBoostGpuFreq, GedBridgePackage);
    GedBridgePackage pkg{};
    pkg.ui32FunctionID = static_cast<uint32_t>(req);
    pkg.i32Size = static_cast<int32_t>(sizeof(pkg));
    pkg.pvParamIn = &in;
    pkg.i32InBufferSize = static_cast<int32_t>(sizeof(in));
    pkg.pvParamOut = &out;
    pkg.i32OutBufferSize = static_cast<int32_t>(sizeof(out));

    const int rc = ::ioctl(fd, req, &pkg);
    const int err = errno;
    ::close(fd);
    if (rc < 0) {
        std::fprintf(stderr, "GED boost ioctl failed: %s\n", std::strerror(err));
        return 1;
    }
    if (out.eError != 0) {
        std::fprintf(stderr, "GED bridge rejected boost request (%d)\n", out.eError);
        return 1;
    }
    return 0;
}
