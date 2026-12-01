#!/system/bin/sh
# Debug-only kernel fixture: a static Snapdragon 8 Gen 2 style /sys and /proc tree with the
# readings from the reference screenshots. Debug builds read it instead of the real kernel when
# files/fixture/sys exists (see AppGraph). Nothing here is ever written to a real kernel node.
#
#   adb push dashboard-sm8550.sh /data/local/tmp/
#   adb shell run-as io.github.kernelpilot.debug sh /data/local/tmp/dashboard-sm8550.sh
#   adb shell run-as io.github.kernelpilot.debug rm -r files/fixture   # back to the real kernel
set -e
R=${1:-files/fixture}
rm -rf "$R"
w() { mkdir -p "$R${1%/*}"; printf '%s\n' "$2" > "$R$1"; }

C=/sys/devices/system/cpu
w $C/possible 0-7
w $C/present 0-7
w $C/online 0-7
cur="556800 556800 556800 614400 614400 614400 614400 595200"
i=0
for f in $cur; do
  w $C/cpu$i/online 1
  w $C/cpu$i/cpufreq/scaling_cur_freq $f
  i=$((i + 1))
done
policy() { # policy cpus min max avail
  P=$C/cpufreq/policy$1
  w $P/related_cpus "$2"; w $P/affected_cpus "$2"
  w $P/cpuinfo_min_freq $3; w $P/cpuinfo_max_freq $4
  w $P/scaling_min_freq $3; w $P/scaling_max_freq $4
  w $P/scaling_available_frequencies "$5"
  w $P/scaling_governor schedutil
  w $P/scaling_available_governors "schedutil performance powersave"
  set -- $2; w $P/scaling_cur_freq $(echo $cur | cut -d' ' -f$(($1 + 1)))
}
policy 0 "0 1 2" 307200 2016000 "307200 556800 1017600 1497600 2016000"
policy 3 "3 4 5 6" 499200 2803200 "499200 614400 1209600 1996800 2803200"
policy 7 "7" 595200 3187200 "595200 1305600 2246400 3187200"
w /proc/stat "cpu  1000 0 500 20000 10 0 5 0 0 0
cpu0 125 0 62 2500 1 0 1 0 0 0
cpu1 125 0 62 2500 1 0 1 0 0 0
cpu2 125 0 62 2500 1 0 1 0 0 0
cpu3 125 0 62 2500 1 0 1 0 0 0
cpu4 125 0 62 2500 1 0 1 0 0 0
cpu5 125 0 62 2500 1 0 1 0 0 0
cpu6 125 0 62 2500 1 0 1 0 0 0
cpu7 125 0 62 2500 1 0 1 0 0 0"

G=/sys/class/kgsl/kgsl-3d0
w $G/gpuclk 220000000
w $G/max_gpuclk 680000000
w $G/gpu_busy_percentage "12 %"
w $G/gpu_available_frequencies "680000000 615000000 550000000 475000000 401000000 348000000 295000000 220000000 124000000"
w $G/devfreq/governor msm-adreno-tz
w $G/devfreq/available_governors "msm-adreno-tz performance powersave"
w $G/devfreq/cur_freq 220000000
w $G/devfreq/min_freq 124000000
w $G/devfreq/max_freq 680000000
w $G/devfreq/available_frequencies "124000000 220000000 295000000 348000000 401000000 475000000 550000000 615000000 680000000"

w /proc/meminfo "MemTotal:        7549744 kB
MemFree:          402116 kB
MemAvailable:    2516580 kB
Buffers:            2048 kB
Cached:          2201036 kB
SwapCached:        51200 kB
SwapTotal:       3670012 kB
SwapFree:        1677716 kB"
w /proc/swaps "Filename				Type		Size		Used		Priority
/dev/block/zram0                        partition	3670012		1992296		-2"
w /sys/block/zram0/mm_stat "2040111104 612032512 640000000 0 700000000 1200 0 30000 1200"
w /sys/block/zram0/disksize 3758108672
w /sys/block/zram0/comp_algorithm "lzo [lz4] zstd"

B=$C/bus_dcvs
dcvs() { # name cur hwmax avail
  w $B/$1/cur_freq $2; w $B/$1/hw_max_freq $3; w $B/$1/hw_min_freq ${4%% *}
  w $B/$1/available_frequencies "$4"; w $B/$1/max_freq $3; w $B/$1/min_freq ${4%% *}
}
dcvs DDR 768000 4224000 "547000 768000 1555000 2092000 3196000 4224000"
dcvs LLCC 300000 1066000 "300000 466000 600000 806000 933000 1066000"
dcvs L3 1152000 1804800 "300000 729600 1152000 1497600 1804800"

P=/sys/class/power_supply/battery
w $P/type Battery
w $P/capacity 80
w $P/charge_full_design 5000000
w $P/charge_full 3950000

w /proc/version "Linux version 5.15.225-N0kernel (builder@kernelpilot) (Android (13289611, +pgo, +bolt, +lto, +mlgo, based on r563880c) clang version 21.0.0 (https://android.googlesource.com/toolchain/llvm-project 5e96669f06077099aa41290cdb4c5e6fa0f59349), LLD 21.0.0) #1 SMP PREEMPT Wed Nov 25 01:36:39 UTC 2026"
w /sys/module/wireguard/version 1.0.20220627
echo "fixture written to $R"
