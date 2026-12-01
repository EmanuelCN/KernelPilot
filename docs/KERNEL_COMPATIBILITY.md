# Kernel interface compatibility

The active kernel determines what KernelPilot can discover. Driver
configuration, permissions, SELinux and vendor policy can affect reads
and writes even on devices with the same SoC. Controls require an
appropriate interface and an authorized root shell.

## CPU controls

The CPU provider supports cpufreq policies and older per-CPU layouts.
CPU frequency values use kHz. Available lists, residency counters
and hotplug controls depend on the driver. Governor tunables belong
to the active governor and can be per-policy or global. Qualcomm
core control is available when the kernel exposes its attributes.

## Storage, VM and common controls

Storage tuning uses the block queue ABI. Scheduler-specific values
belong to the active I/O scheduler. Memory controls use VM sysctls
and zram. TCP congestion control and miscellaneous settings are
discovered where the running kernel exposes them. The backend
leaves action nodes and unrecognized read handlers out of automatic
value loading.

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
