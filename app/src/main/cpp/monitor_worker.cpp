#if !defined(__aarch64__) && !defined(KERNELPILOT_MONITOR_TEST)
// Keep the managed APK installable on Android devices without an ARM64 ABI.
int main() { return 1; }
#else

#include <arpa/inet.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include <array>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <string_view>
#include <string>
#include <vector>

namespace {
constexpr int kPlans = 32;
constexpr int kMaxPaths = 128;
constexpr int kMaxPathBytes = 512;
constexpr int kIdleMs = 10000;
constexpr uint32_t kHello = 0x4b504d01;
constexpr uint32_t kEnd = UINT32_MAX;
constexpr uint32_t kFailed = UINT32_MAX - 1;
constexpr uint32_t kOverflow = UINT32_MAX - 2;
constexpr size_t kMaxValueBytes = 1024 * 1024;

bool transfer(int fd, void* data, size_t size, bool output) {
    auto* bytes = static_cast<char*>(data);
    while (size != 0) {
        const auto n = output ? write(fd, bytes, size) : read(fd, bytes, size);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        bytes += n;
        size -= n;
    }
    return true;
}

bool receive(uint32_t& word) {
    if (!transfer(STDIN_FILENO, &word, sizeof(word), false)) return false;
    word = ntohl(word);
    return true;
}

bool send(uint32_t word) {
    word = htonl(word);
    return transfer(STDOUT_FILENO, &word, sizeof(word), true);
}

uint64_t monotonicNs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return uint64_t(ts.tv_sec) * 1000000000 + ts.tv_nsec;
}

bool policyClockAlias(std::string_view path) {
    constexpr std::string_view prefix = "/sys/devices/system/cpu/cpu";
    constexpr std::string_view suffix = "/cpufreq/scaling_cur_freq";
    if (path.size() <= prefix.size() + suffix.size() ||
        path.substr(0, prefix.size()) != prefix ||
        path.substr(path.size() - suffix.size()) != suffix) return false;
    const auto id = path.substr(prefix.size(), path.size() - prefix.size() - suffix.size());
    return id.find_first_not_of("0123456789") == std::string_view::npos;
}

struct ClockValue {
    dev_t device;
    ino_t inode;
    size_t size;
    std::array<char, 32> data;
};

struct Node {
    std::string path;
    bool clockAlias = false;
    int fd = -1;
    void close() {
        if (fd >= 0) ::close(fd);
        fd = -1;
    }

    bool persistent() const {
        // These proc entries have a boot-long lifetime and generate fresh state at offset zero.
        // Reopening everything else also handles hotplug and symlink retargeting every sample.
        return path == "/proc/stat" || path == "/proc/meminfo" ||
               path == "/proc/swaps" || path == "/proc/diskstats";
    }

    bool open(struct stat& info) {
        if (fd >= 0 && lseek(fd, 0, SEEK_SET) == 0) return true;
        close();
        if (!clockAlias && (stat(path.c_str(), &info) != 0 || !S_ISREG(info.st_mode))) return false;
        fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NONBLOCK);
        if (fd < 0) return false;
        if (clockAlias && (fstat(fd, &info) != 0 || !S_ISREG(info.st_mode))) {
            close();
            return false;
        }
        return true;
    }
};

bool registerPlan(std::vector<Node>& plan) {
    uint32_t count;
    if (!receive(count) || count == 0 || count > kMaxPaths || !plan.empty()) return false;
    plan.resize(count);
    for (auto& node : plan) {
        uint32_t size;
        if (!receive(size) || size == 0 || size > kMaxPathBytes) return false;
        node.path.resize(size);
        if (!transfer(STDIN_FILENO, node.path.data(), size, false) ||
            node.path.find('\0') != std::string::npos ||
            node.path.find("/../") != std::string::npos ||
            node.path.compare(node.path.size() > 3 ? node.path.size() - 3 : 0, 3, "/..") == 0 ||
            (node.path.compare(0, 5, "/sys/") != 0 && node.path.compare(0, 6, "/proc/") != 0)) return false;
        node.clockAlias = policyClockAlias(node.path);
    }
    return true;
}

bool readPlan(std::vector<Node>& plan, uint64_t deadline, std::array<char, 16384>& buffer) {
    std::array<ClockValue, kMaxPaths> clockValues;
    size_t clocks = 0;
    for (size_t i = 0; i < plan.size(); ++i) {
        if (monotonicNs() >= deadline) break;
        // Report the node before a syscall can block, even if it is the first open or seek.
        if (!send(i)) return false;
        uint8_t decision;
        if (!transfer(STDIN_FILENO, &decision, sizeof(decision), false)) return false;
        if (decision == 0) break;
        if (decision == 2) continue;
        if (decision != 1) return false;
        if (monotonicNs() >= deadline) {
            if (!send(kFailed)) return false;
            break;
        }
        auto& node = plan[i];
        struct stat info{};
        if (!node.open(info)) {
            if (!send(kFailed)) return false;
            continue;
        }
        // CPU aliases are equivalent only when they resolve to the same sysfs inode
        // in this transaction. Never combine independent policy clocks or vendor counters.
        ClockValue* clock = nullptr;
        if (node.clockAlias) {
            for (size_t j = 0; j < clocks; ++j) {
                if (clockValues[j].device == info.st_dev && clockValues[j].inode == info.st_ino) {
                    clock = &clockValues[j];
                    break;
                }
            }
        }
        if (clock != nullptr) {
            node.close();
            if (!send(clock->size) || !transfer(STDOUT_FILENO, clock->data.data(), clock->size, true) ||
                !send(0)) return false;
            continue;
        }
        auto& saved = clockValues[clocks];
        uint32_t status = 0;
        size_t size = 0;
        for (;;) {
            const auto n = read(node.fd, buffer.data(), buffer.size());
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) {
                if (n < 0) status = kFailed;
                break;
            }
            if (node.clockAlias && size + n <= saved.data.size()) {
                std::memcpy(saved.data.data() + size, buffer.data(), n);
            }
            size += n;
            if (size > kMaxValueBytes) {
                status = kOverflow;
                break;
            }
            if (!send(n) || !transfer(STDOUT_FILENO, buffer.data(), n, true)) return false;
        }
        if (node.clockAlias && status == 0 && size > 0 && size <= saved.data.size()) {
            saved.device = info.st_dev;
            saved.inode = info.st_ino;
            saved.size = size;
            ++clocks;
        }
        if (status != 0 || !node.persistent()) node.close();
        if (!send(status)) return false;
    }
    return send(kEnd);
}

// One discovery command, using the same per-file records as KernelIo.rootRead.
// This never shares the monitor's file descriptors or its request queue.
int readSettings(int count, char** paths, bool bounded, bool noLinks) {
    std::array<char, 16384> buffer;
    for (int i = 0; i < count; ++i) {
        const char* path = paths[i];
        const std::string_view name(path);
        if ((name.compare(0, 5, "/sys/") && name.compare(0, 6, "/proc/") &&
             name.compare(0, 5, "/dev/")) || name.find("/../") != name.npos) continue;
        struct stat info{};
        if ((noLinks ? lstat(path, &info) : stat(path, &info)) != 0 || !S_ISREG(info.st_mode)) continue;
        // Flush the path before entering the driver so timeout attribution still works.
        std::string header = "\x1e" + std::string(path) + "\x1f" +
                             (access(path, W_OK) == 0 ? "W" : "R") + "\x1f\n";
        if (!transfer(STDOUT_FILENO, header.data(), header.size(), true)) return 1;
        const int fd = open(path, O_RDONLY | O_CLOEXEC | (noLinks ? O_NOFOLLOW : 0));
        bool failed = fd < 0;
        if (!failed) {
            size_t remaining = bounded ? 4097 : SIZE_MAX;
            while (remaining) {
                const auto n = read(fd, buffer.data(), remaining < buffer.size() ? remaining : buffer.size());
                if (n < 0 && errno == EINTR) continue;
                if (n <= 0) {
                    failed = n < 0;
                    break;
                }
                if (!transfer(STDOUT_FILENO, buffer.data(), n, true)) {
                    close(fd);
                    return 1;
                }
                remaining -= n;
            }
            close(fd);
        }
        char error = '\x15';
        if (failed && !transfer(STDOUT_FILENO, &error, 1, true)) return 1;
        char end[] = "\n\x1d\n";
        if (!transfer(STDOUT_FILENO, end, sizeof(end) - 1, true)) return 1;
    }
    return 0;
}
}  // namespace

int main(int argc, char** argv) {
    if (geteuid() != 0) return 1;
    if (argc >= 5 && std::string_view(argv[1]) == "--settings") {
        return readSettings(argc - 4, argv + 4, argv[2][0] == '1', argv[3][0] == '1');
    }
    if (!send(kHello)) return 1;
    std::array<std::vector<Node>, kPlans> plans;
    std::array<char, 16384> buffer;
    pollfd input{STDIN_FILENO, POLLIN, 0};
    for (;;) {
        const int ready = poll(&input, 1, kIdleMs);
        if (ready < 0 && errno == EINTR) continue;
        if (ready <= 0 || !(input.revents & POLLIN)) return 0;

        uint32_t command, id;
        if (!receive(command) || !receive(id) || id >= plans.size()) return 1;
        switch (command) {
            case 1:
                if (!registerPlan(plans[id])) return 1;
                break;
            case 2: {
                uint32_t high, low;
                if (!receive(high) || !receive(low) || plans[id].empty() ||
                    !readPlan(plans[id], (uint64_t(high) << 32) | low, buffer)) return 1;
                break;
            }
            case 3:
                for (auto& node : plans[id]) node.close();
                plans[id].clear();
                break;
            default:
                return 1;
        }
    }
}

#endif
