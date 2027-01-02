# Kernel interface compatibility

The active kernel determines what KernelPilot can discover. Driver
configuration, permissions, SELinux and vendor policy can affect reads
and writes even on devices with the same SoC. Controls require an
appropriate interface and an authorized root shell.

## CPU controls

The CPU provider supports cpufreq policies and older per-CPU layouts.
CPU frequency values use kHz. Available lists, residency counters
and hotplug controls depend on the driver. KernelPilot loads readable
tunables from the active governor's per-policy or global directory.
Qualcomm core control is available when the kernel exposes its attributes.

On Exynos, the monitor follows each cpufreq policy, including both middle
groups on ten-core devices. CPU temperature selection recognizes LITTLE,
MID, MID0, MID1, MIDL, MIDH and BIG. G3D is a GPU sensor. When Android
blocks a thermal directory listing, the reader checks thermal zones 0
through 63 and keeps the ones with readable names.

## Storage, VM and common controls

Storage tuning uses the block queue ABI. Scheduler-specific values
belong to the active I/O scheduler. Memory controls use VM sysctls
and zram. TCP congestion control and miscellaneous settings are
discovered where the running kernel exposes them. The backend
leaves action nodes and unrecognized read handlers out of general
automatic value loading. The vendor `/proc/sys/vm/kcompressd` entry in
Memory requires an explicit read because its read handler can reboot
affected devices.

Kernel settings → Memory → Flush memory and the Flush RAM home screen
widget run the same one-time root action. After confirmation, KernelPilot
stops background user apps in the current profile, including apps running
services, and removes their Recents cards even if their processes have
already exited. It skips system apps, visible apps, the launcher, enabled
keyboards, KernelPilot, and apps sharing their UIDs. Save your work first.
Playback and downloads can stop, and unsaved changes can be lost. Android
can restart apps later.

The panel counts processes and cards that disappear from Android’s lists.
Devices that restrict these checks can show unconfirmed results.

If `/proc/sys/vm/drop_caches` is writable, KernelPilot also runs `sync` and
writes `3` once to release clean page cache and reclaimable slab objects
such as dentries and inodes. This can slow subsequent reads until caches
refill. The panel shows the change in available RAM using the dashboard’s
estimate. This value can stay flat or fall because it already includes
reclaimable memory and other apps may allocate RAM during cleanup.

## Scheduler and Android cgroups

Scheduler discovery covers standard kernel sysctls, supported scheduler
debugfs attributes and vendor interfaces, including WALT parameters.
Availability depends on the running scheduler and its registered
handlers. WALT parameters can appear through scheduler sysctls, WALT
sysctls or vendor modules.

Android CPU sets, schedtune and utilization-clamp controls depend on
the kernel's cgroup layout. Scheduler and VM settings load readable
values during discovery. KernelPilot skips Metis parameters because
Rothko's task and UID list getters can overrun a kernel buffer.
Diagnostic and action nodes also stay out of automatic discovery.

## DRAM and interconnect

Qualcomm bus DCVS and vendor devfreq devices can expose DDR, LLCC and
L3 domains. Aggregate domain votes, programmable bounds and hardware
limits are separate. Client governors and bandwidth-monitor settings
depend on the voter. The provider normalizes frequency votes from the
driver's units. Legacy bandwidth devices report MB/s.

Exynos and Tensor MIF drivers can expose a measured memory-controller
clock in kHz and separate floor and ceiling requests. KernelPilot can
use a supported memory devfreq device as a fallback.

MediaTek DVFSRC and DRAMC interfaces can expose live transfer rates in
MT/s. Devfreq minimums and vendor OPP floors send requests. Some
firmware OPP interfaces are write-only. Live rate reporting is separate
from the requested OPP.

## GPU clocks and controls

Qualcomm KGSL uses exposed devfreq bounds, native minimum clocks or
power-level indices with a matching frequency table. Standard devfreq
and KGSL `gpuclk` report Hz. Native `*_clock_mhz` attributes use MHz.
The driver can expose its maximum frequency and GMU constraints
separately from the configurable frequency limits.

Pixel Mali uses vendor scaling attributes where present. Exynos Mali
controls can be split between `/sys/kernel/gpu`, the platform device and
devfreq. KernelPilot reads the frequency column of a voltage table and
uses the control's native units when writing. Legacy kernels can expose
frequency hints and the interactive governor's high-speed clock, load
threshold and delay in governor samples.

Samsung Xclipse can expose clocks and governors under an `sgpu` devfreq
device or its `interface` directory. Load can come from utilization, a
busy/total time pair or DRM `gpu_busy_percent`. Other Mali and PowerVR
implementations can use standard GPU devfreq where available.

MediaTek's instantaneous GED load can read zero between frames. The
monitor samples `gpu_sum_loading` alongside it and checks the change in
time-weighted load over the elapsed interval. When these counters stall
and zero readings persist, GED's `opp_logs` can report active milliseconds
at each frequency. The monitor compares consecutive reports with the same
frequency table and an advancing timestamp. It also checks available
Mali, devfreq, and GED module readings. Reading Mali's
`/proc/mtk_mali/gpu_utilization` advances the driver's sampling window,
so KernelPilot uses its `ACTIVE` field only as a last resort. A clock
change alone cannot establish GPU usage.

MediaTek legacy GPUFREQ accepts fixed clocks in kHz on supported
drivers. GED min and max frequencies use indices and need a compatible
operating-point table and level count. DCS, KPI, FPSGO and FBT controls
require recognized interfaces and readable state.

GPUFREQ v2 fixed-clock requests use OPP indices. Dual-domain interfaces
can expose separate GPU and STACK tables and bounds. An independent
limiter can set a minimum or maximum frequency separately from a fixed
clock.

Samsung's MediaTek GED variant exposes kHz requests with indexed
readback. When `/proc/ged` and `/sys/module/ged/parameters/gpu_bottom_freq`
are present, legacy GED minimum-frequency controls use the independent GED
bottom-frequency floor (`GED_BRIDGE_COMMAND_BOOST_GPU_FREQ`) so vendor
PowerHAL boosts on `custom_boost_gpu_freq` do not reset the user floor while
max and thermal ceilings still apply. Effective limits can differ where the
GPU driver or vendor power policy applies additional votes.

## MediaTek PPM

PPM exposes its manager and individual policy state through vendor
procfs. Only recognized writable policy contracts are exposed. A
policy write resolves the current policy ID and verifies readback
after the request.

## MediaTek EEM

EEM exposes calibration information where the kernel provides readable
bank state. Compatible MT6833 firmware can accept signed offsets on a
per-bank basis. Readback confirms the requested offset. Firmware
determines the effective voltage.

## Xiaomi thermal profiles

Kernel settings → Miscellaneous lists the profiles supplied by the ROM.
When names are unavailable, a compatible selector accepts numeric IDs.
Choose a profile and enable Apply on boot to request it after a restart.
The global boot switch, delay and boot guard apply. Imported boot values
must match a profile advertised by the target ROM.

Per-app profiles → Thermal overrides the current selection while an
assigned app is active. If the boot delay expires during an override,
KernelPilot waits until the override ends to restore the boot selection.
The ROM can still switch profiles independently.

Both paths use the same checked Xiaomi selector as the manual editor.
For a known read-only mode on the kernel attribute owned by root or
the system, the writer restores the original permissions before sending
the profile ID. KernelPilot checks the active ID after writing.

## Monitoring and saved controls

The dashboard and live views use demand-driven samples. Public Android
APIs provide basic battery and uptime readings. Access to CPU counters,
process details, wakeup sources and the kernel log depends on the
running system. The process view rechecks a selected process's start
time before signaling it with root.

Apply-on-boot resolves saved settings against the interfaces available
on the current boot. The boot guard can disable automatic application
after repeated incomplete attempts. Creating
`/data/local/tmp/kernelpilot_noboot` suppresses applying saved settings
at startup.

## Kernel modules

Module information is available where the running kernel exposes it.
Insertion and removal require root and supported kernel commands. The
kernel controls module format, compatibility and signature policy.
Module operations can change the set of discoverable interfaces.

## Charging settings

Battery Monitor → Charging settings checks for readable, writable
interfaces after root access is granted. Rules start off. Active rules
use the monitor service even when battery history recording is off.
Allow it to run in the background. Android can delay or interrupt the
service, so keep the device's own temperature protections enabled.

Smart charging defaults to stopping at 80% and resuming at 75%. On
drivers with a pause switch, a separate temperature rule can hold
charging until the battery stays at least 2 °C below the cutoff for
10 seconds. One-time charge to 100% lifts the level and screen rules until
unplugged. The temperature rule and the driver's own limits still apply.
Pixel drivers with a start/stop pair manage the levels in the kernel.
KernelPilot leaves an existing lower stop level alone.

Pausing stops battery charging. Bypass also lets the charger power the
phone. KernelPilot offers bypass on dedicated bypass drivers and on Sony
drivers with `lrc_charge_disable`, which requests zero battery charging
current while leaving input available. The battery may still help under
heavy load. Samsung slate mode is labeled as a pause because some drivers
cut input power and run the phone on battery instead.

On supported devices, choose Until unplugged for this session or While
the screen is on for an automatic rule. The Quick Settings tile controls
Until unplugged. A successful readback confirms the driver setting.
Actual power flow depends on the device, charger, and load.

Before a change, KernelPilot saves the control, original values and boot
ID locally. It checks the values on restart, retries failed restores and
offers manual recovery in Charging settings. Turn off the rules and
restore charging before removing root, clearing app data or uninstalling.
Automatic rules survive a reboot only with Apply on boot enabled.
Charging controls and recovery data stay out of exported settings.

## Battery monitoring and attribution

The foreground service records up to seven days of local history.
Android supplies available battery current, charge and temperature
readings. Live current and watts use calibration against Android's
charge counter. A kernel gauge can use different units on a series
pack, so the monitor learns its current scale separately. Android's
battery history can extend the local view. Historical interval totals
undo gauge rebounds within each continuous unplugged stretch. Power changes
and recording gaps separate those stretches. History uses recorded
battery levels for total drain. It splits each stretch of consistent
counter readings by the share of charge used in each screen state.
A missing reading or source change preserves earlier splits, elapsed
time and level changes. Measured mAh and energy are unavailable across
incompatible counters and implausible jumps. History needs a reliable
capacity estimate to validate a counter. A selection entirely below
10% can still report time and drain by level.

During discharge the monitor records charge changes for ten seconds
after a boundary, including screen and level changes. Further charge
updates do not extend the window. A missing boundary reading stays
unknown and the next valid reading is kept. A real gap excludes the entire
unobserved interval. The screen-change estimate uses only time inside
the selection. Both history and live timing exclude suspend from
screen-on time when a screen-off event arrives late.

The live session and notification count only unplugged time and net
percentage loss. Gauge rebounds correct the current unplugged interval.
While connected, live current and power can still show battery discharge.
Idle includes both screen-off awake time and deep sleep. Each hourly
rate appears after five minutes in that screen state.

The battery service uses an in-process C++ library with the existing
screen events and sampling schedule. It tries readable battery and BMS
charge counters, including protected nodes when root is already granted.
It reuses the selected file descriptor for direct reads or a separate
persistent shell for privileged reads. Slow current queries do not
block kernel charge sampling. Without a usable node it uses Android's
charge counter. The service remembers the path or Android fallback across
restarts, separately for each kernel, Android build and access tier.
Transient failures back off. Discovery near empty is checked again
at 10%. Counters from different sources are never subtracted.
If a level drop is still pending during a temporary switch,
the service uses the level until the original gauge returns or the next
level starts a fresh measurement on the new source.

Once the counter shows sub-percent movement, the service tracks net
charge loss in µAh for each screen state before the displayed percentage
changes. The counter and charge_full must use a consistent scale. This
works for both cell and pack readings. Near empty the monitor checks
relative agreement too, since an absolute tolerance can mask a factor
of two. Without a matching capacity it can estimate one from remaining
charge at 10% or higher. Otherwise it uses battery level changes.
Over a long discharge the monitor allows for differences between
rated and usable capacity while checking individual steps for resets.
It uses settled level changes to estimate how much charge is still
outstanding without rescaling the actual charge consumed.

When Android updates the level first, the corresponding drain is
provisional. Counter updates settle the outstanding loss in its original
screen state. If measured consumption already explains the rounded
level within half a point, the monitor keeps that measurement. After a
long stall, a prompt burst can still settle the outstanding part in the
preceding screen state. The burst can span several updates. Unchanged
readings and timeouts do not restart the estimate. It fades after five
seconds and expires at ten seconds. Ordinary gradual loss stays with
the new state.

A flat counter can refresh just after a screen change, with or without
a level update. The monitor checks how much charge could plausibly have
been used in that interval. Timing estimates use only the uninterrupted
period before the latest switch. A brief wake does not invalidate a
later long idle period. These estimates use existing observations.

The original unplug level stays fixed. A confirmed first fraction
carries over to level-based estimates, including after a source change.
Crossing an integer alone cannot establish the rounding convention.
Once a drop is pending, a small step settles only part of it. A long
first interval may initially show whole percentage points. The monitor
keeps its charge readings to correct that estimate once the counter
shows finer movement.

If a counter becomes unavailable, the service keeps the measured split
and assigns only the remaining loss. If a screen transition sample is
missing between two valid counter readings, the monitor estimates the
split by time in each state. Missing an ordinary idle sample preserves
the calibration window for subsequent screen-on readings.

With a coarse counter, closely spaced calibrated current readings can
estimate the active share of a drop. The monitor waits up to 200 ms
for matching current. An Android fallback preserves the kernel gauge's
learned scale but breaks the integration interval. Current is never
extrapolated through suspend. When no better split is available, a level drop
within five seconds of a screen change is attributed to the preceding
state if that state and level held for at least a minute.

The service saves at screen, power and whole-percentage boundaries and
periodically during monitoring. Restarting keeps saved totals and starts
a fresh interval. Time and drain while the service was stopped are
excluded.

With the monitor enabled, open Battery monitor → Detailed stats →
Charge counter to see the live source, the kernel path when applicable,
and whether drain tracking is continuous or based on battery level.
The smallest observed drop and the count of drops between level changes
come from regular unplugged samples. These observations restart with the
service, a stats reset or a confirmed source change. They show how finely the
counter updates. Absolute accuracy requires an independent reference.

If the notification disappears, capture the monitor state before
reopening the app. The service dump includes poll and publish times,
notification permission, channel importance, and whether Android lists
an active monitor notification. The chargeSource and measuringCharge
fields identify the selected route and whether the counter has shown
sub-percent movement. On Android 11 or later, exit history can
show when and why Android last stopped the battery monitor process.

~~~sh
adb shell dumpsys activity service io.github.kernelpilot/.monitor.MonitorService
adb shell dumpsys activity exit-info io.github.kernelpilot
~~~

Match the exit timestamp to the disappearance and use the entry for
`io.github.kernelpilot:battery_monitor`. The app UI runs in a separate
process. A memory-limit exit, low-memory kill, crash, and user stop
have different causes. If the service is still running, its dump shows
whether Android has restricted the app's background activity and whether
it is exempt from battery optimization. Vendor power settings can apply
additional restrictions. In Battery monitor settings, open Background
battery settings to see the last recorded monitor exit on Android 11 or
later, when available. The same dialog opens the system settings for the
app.

Android history and estimated per-app drain require root or the
`DUMP` and `PACKAGE_USAGE_STATS` ADB grants shown in Battery Usage.
Usage Access alone can supply foreground activity events. Wakelock
coverage depends on the underlying statistics. Android 13 and above
require notification permission to show battery notifications in the
notification drawer.

## PerfMon and display timing

PerfMon uses Android's overlay permission. Display FPS comes from
SurfaceFlinger presentation timestamps where available. Older systems
can use layer latency, HWUI frame stats or supported Qualcomm display
counters. Protected timing sources require root. The configured
display refresh rate is a separate value.

Per-app recording uses target-layer presentation timing or its fallback
and records available hardware data alongside it. The session can
retain gaps when the timing or telemetry source is unavailable.
Recording requires root.
