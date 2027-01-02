package io.github.kernelpilot

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Messenger
import android.os.Parcel
import io.github.kernelpilot.monitor.FpsSource
import io.github.kernelpilot.monitor.MonitorStartIpc
import io.github.kernelpilot.monitor.recording.FrameBatch
import io.github.kernelpilot.monitor.recording.FrameSegment
import io.github.kernelpilot.monitor.recording.RecordedFrame
import io.github.kernelpilot.monitor.recording.RecordingEnd
import io.github.kernelpilot.monitor.recording.RecordingStore
import io.github.kernelpilot.monitor.recording.RecordingTarget
import io.github.kernelpilot.monitor.recording.SECOND_NS
import io.github.kernelpilot.monitor.recording.TelemetryPoint
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.math.abs

/** On-device coverage for SQLite transactions, restart recovery, graph reads, and deletion. */
class RecordingsInstrumentation : Instrumentation() {
    private var verifyMonitoring = false
    private var verifyMonitorStart = false
    private var verifySettingsBackup = false

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        verifyMonitoring = arguments?.getString("monitoring") == "true"
        verifyMonitorStart = arguments?.getString("monitorStart") == "true"
        verifySettingsBackup = arguments?.getString("settingsBackup") == "true"
        start()
    }

    override fun onStart() {
        val name = "recording-test-${UUID.randomUUID()}.db"
        val result = Bundle()
        try {
            if (verifyMonitorStart) {
                exerciseMonitorStart()
                result.putString("stream", "\nMonitor start callback survived framework-only unparceling.\n")
            } else if (verifySettingsBackup) {
                exerciseSettingsBackup(targetContext)
                result.putString("stream", "\nNon-root restore, legacy migration and all-store round trip passed.\n")
            } else {
                exercise(name)
                val monitoring = if (verifyMonitoring) exerciseMonitoring() else ""
                result.putString("stream", "\nRecording persistence and interrupted-session recovery passed.\n" + monitoring)
            }
            finish(Activity.RESULT_OK, result)
        } catch (e: Exception) {
            result.putString("stream", "\n${e.stackTraceToString()}")
            finish(Activity.RESULT_CANCELED, result)
        } finally {
            targetContext.deleteDatabase(name)
        }
    }

    private fun exerciseMonitorStart() = runBlocking {
        check(Build.VERSION.SDK_INT >= 34) { "Monitor start reporting requires Android 14 or newer" }
        val reply = CompletableDeferred<Int>()
        val request = Intent()
        MonitorStartIpc.attach(request) { reply.complete(it) }
        val parcel = Parcel.obtain()
        try {
            request.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            val received = Intent.CREATOR.createFromParcel(parcel)
            received.setExtrasClassLoader(Messenger::class.java.classLoader)
            MonitorStartIpc.report(received, MonitorStartIpc.ACCESS_DENIED)
            check(withTimeout(2_000) { reply.await() } == MonitorStartIpc.ACCESS_DENIED)
        } finally {
            parcel.recycle()
        }
    }

    private fun exerciseMonitoring(): String = runBlocking {
        runOnMainSync { initGraph(targetContext) }
        check(graph.priv.ensure()) { "Root access is required for the monitoring check" }
        val cpu = withTimeout(5_000) { graph.monitor.overlayCpu(frequency = true, load = true).first() }
        check(cpu.cores.any { it.online && it.freqKhz != null }) { "No online CPU clock was sampled" }
        val memory = withTimeout(5_000) { graph.monitor.memoryReadings.first() }
        check(memory.totalKb != null && memory.availKb != null) { "No memory sample was returned" }

        val fps = FpsSource(graph.priv)
        val rates = withTimeout(10_000) {
            List(5) {
                val value = fps.sample()
                delay(fps.nextDelayMs(1000, 0f))
                value
            }
        }
        check(rates.any { it != null } && rates.filterNotNull().all { it.isFinite() && it >= 0f }) {
            "The device returned no usable presentation measurement"
        }
        "Monitoring passed on the live kernel. Presentation samples: $rates\n"
    }

    private fun exercise(name: String) {
        val app = RecordingTarget("example.game", "Game")
        val duration = 2 * SECOND_NS
        val store = RecordingStore(targetContext, name)
        val first = store.begin(app, 42, "Fixture", 10, 20,
            cpuClusterNames = mapOf("0,1,2" to "Little"),
            clockStepsKhz = mapOf("freq.cluster.0,1,2" to listOf(400_000L, 800_000L)))
        val frames = List(120) { index ->
            RecordedFrame(index * (SECOND_NS / 60), if (index == 0) null else SECOND_NS / 60)
        }
        val battery = listOf(0L, SECOND_NS, duration).map {
            TelemetryPoint(it, mapOf(
                "battery.power" to 3.0, "battery.level" to 80.0,
                "battery.current" to -750.0, "battery.voltage" to 4.0,
                "temp.cpu" to 42.5, "temp.battery" to 29.0,
            ))
        }
        store.append(first, listOf(
            FrameBatch(FrameSegment(0, SECOND_NS), frames.filter { it.timeNs < SECOND_NS }),
            FrameBatch(FrameSegment(SECOND_NS, duration), frames.filter { it.timeNs >= SECOND_NS }),
        ), "Fixture", battery)
        check(store.history().isEmpty())
        store.finish(first, duration, RecordingEnd.SAVED, "Fixture", mapOf("freq.gpu" to listOf(180_000L, 400_000L)))
        val unfinished = store.begin(app, 43, "Fixture", 10, 20)
        store.append(unfinished, listOf(FrameBatch(FrameSegment(0, SECOND_NS), frames.take(60))), "Fixture", emptyList())
        store.close()

        RecordingStore(targetContext, name).use { recovered ->
            val history = recovered.history()
            check(history.map { it.id } == listOf(unfinished, first))
            check(history.first().end == RecordingEnd.PROCESS_ENDED)
            check(history.first().durationNs == SECOND_NS)
            val summary = history.last()
            check(summary.target == app && summary.end == RecordingEnd.SAVED)
            check(summary.startMonotonicNs == 10L && summary.startBootTimeNs == 20L)
            check(summary.cpuClusterNames == mapOf("0,1,2" to "Little"))
            check(summary.clockStepsKhz.keys == setOf("freq.cluster.0,1,2", "freq.gpu"))
            check(summary.frames.averageFps == 60.0 && summary.frames.count == 120L)
            check(summary.frames.minFps == 59 && summary.frames.maxFps == 61)
            check(summary.frames.low1?.let { abs(it - 60.0) < .001 } == true && summary.frames.low01 == null)
            check(summary.frames.low1Fps?.let { abs(it - 60.0) < .001 } == true && summary.frames.low01Fps == null)
            check(summary.power.joules == 6.0 && summary.energyPerFrameMj == 50.0)
            check(summary.averages["temp.cpu"] == 42.5 && summary.peaks["temp.battery"] == 29.0)
            val plots = recovered.details(summary, 0, 2000)
            check(plots.keys == setOf("fps", "ft", "battery.power", "temp.cpu", "temp.battery"))
            check(recovered.distribution(first).counts.sum() == 119L)
            recovered.delete(first)
            check(recovered.history().single().id == unfinished)
            check(recovered.distribution(first).counts.sum() == 0L)

            // Verify 1% low averages the slowest 1% of intervals and never exceeds average FPS even when <1% stutter.
            val stuttered = recovered.begin(app, 44, "Fixture", 10, 20)
            val stutteredFrames = ArrayList<RecordedFrame>(201)
            var t = 0L
            val frameStep = SECOND_NS / 120
            for (i in 0 until 201) {
                val dt = when (i) {
                    0 -> null
                    100 -> 250_000_000L
                    else -> frameStep
                }
                if (dt != null) t += dt
                stutteredFrames += RecordedFrame(t, dt)
            }
            val stutterDuration = t + frameStep
            recovered.append(stuttered, listOf(FrameBatch(FrameSegment(0, stutterDuration), stutteredFrames)), "Fixture", emptyList())
            recovered.finish(stuttered, stutterDuration, RecordingEnd.SAVED, "Fixture")
            val stutterSummary = recovered.history().first { it.id == stuttered }
            val avg = checkNotNull(stutterSummary.frames.averageFps)
            val low1 = checkNotNull(stutterSummary.frames.low1)
            // P99 stays at ~8.33ms (~120 FPS > avg), while true 1% low (slowest 2 of 200 intervals) is ~7.7 FPS < avg.
            check(stutterSummary.frames.p99Ms!! < 9.0 && low1 < avg && low1 < 15.0) {
                "Expected low1 < avg < 120, got avg=$avg low1=$low1 p99Ms=${stutterSummary.frames.p99Ms}"
            }
        }
    }
}
