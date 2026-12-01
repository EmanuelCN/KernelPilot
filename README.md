# KernelPilot

KernelPilot is an Android kernel manager and system monitor for Android
7.0 (API 24) and later. Its dashboard and live views show available
CPU, GPU, memory, storage, thermal and power readings.

- Tune supported clocks, governors, I/O, memory and scheduler settings.
  Save eligible settings for guarded application after boot.
- Manage kernel modules where supported by the running kernel.
- Apply per-app profiles through the optional Accessibility service.
- Run saved shell scripts directly or from Quick Settings tiles.
- Back up, restore and flash supported boot partitions and images,
  including dedicated recovery where present. The flasher supports
  compatible AnyKernel3 packages.
- Track battery sessions, app drain and wakelocks where Android or
  the kernel supplies the necessary data.
- Display selected telemetry over other apps through PerfMon, or
  record per-app frame timing and hardware telemetry for analysis and
  comparison.

Basic readings are available without root. A compatible `su` provider
enables protected telemetry and kernel tuning. Partition operations
require root. Detailed Android battery statistics can also work with
the app's documented ADB grants. PerfMon requires overlay permission.
Per-app performance recording requires root.

Kernel interfaces vary with the installed kernel and vendor. Adapters
cover Qualcomm, MediaTek, Samsung Exynos, Google Tensor and compatible
standard Linux interfaces.

Install a signed release APK, or follow the [build and installation
guide][build] to build a debug or release APK. See the [kernel interface
reference][kernel] for compatibility details and the [third-party
notices][license] for licenses and attribution.

[build]: docs/BUILD.md
[kernel]: docs/KERNEL_COMPATIBILITY.md
[license]: docs/THIRD_PARTY.md
