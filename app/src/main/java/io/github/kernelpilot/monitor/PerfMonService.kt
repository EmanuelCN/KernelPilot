package io.github.kernelpilot.monitor

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.res.Configuration
import androidx.datastore.preferences.core.Preferences
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Trace
import android.provider.Settings as AndroidSettings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.graphics.toArgb
import io.github.kernelpilot.BuildConfig
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.Pref
import io.github.kernelpilot.data.RecordingOverlayAppearance
import io.github.kernelpilot.boot.Channels
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.CpuTopology
import io.github.kernelpilot.kernel.GpuNodes
import io.github.kernelpilot.kernel.Ufs
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.OverlayPalette
import io.github.kernelpilot.graph
import io.github.kernelpilot.initGraph
import io.github.kernelpilot.launcherIconAccent
import io.github.kernelpilot.monitor.recording.RecorderStatus
import io.github.kernelpilot.monitor.recording.RecordingEnd
import io.github.kernelpilot.monitor.recording.RecordingPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Draggable always-on-top monitor. Plain Canvas text keeps its own cost negligible. */
class PerfMonService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var perfMonWindow: OverlayWindow? = null
    private var recordingWindow: OverlayWindow? = null
    private lateinit var wm: WindowManager
    private lateinit var notifications: NotificationManager
    private lateinit var appOps: AppOpsManager
    private val interactive = MutableStateFlow(false)
    private var foreground = false
    private val permissionWatcher = AppOpsManager.OnOpChangedListener { _, _ ->
        scope.launch {
            if (!AndroidSettings.canDrawOverlays(this@PerfMonService)) {
                closeRecording(RecordingEnd.SERVICE_ENDED)
                closePerfMon()
                stopSelf()
            }
        }
    }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            interactive.value = intent.action == Intent.ACTION_SCREEN_ON
            if (!interactive.value && recordingWindow != null) graph.recorder.stop(RecordingEnd.SCREEN_OFF)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        initGraph(this)
        Channels.ensure(this)
        notifications = getSystemService(NotificationManager::class.java)
        scope.launch {
            launcherIconAccent.drop(1).collect {
                if (foreground && (recordingWindow != null || perfMonWindow != null)) {
                    val state = recordingWindow?.let { recordingNotificationState(graph.recorder.status.value) }
                    notifications.notify(NOTIFICATION_ID, notification(state))
                }
            }
        }
        interactive.value = getSystemService(PowerManager::class.java).isInteractive
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        wm = getSystemService(WindowManager::class.java)
        appOps = getSystemService(AppOpsManager::class.java)
        appOps.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, permissionWatcher)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> openOverlay(recording = false)
            ACTION_RECORD -> openOverlay(recording = true)
            ACTION_STOP -> closePerfMon()
            ACTION_DISMISS -> {
                closeRecording(RecordingEnd.SAVED)
                if (perfMonWindow != null) notifications.notify(NOTIFICATION_ID, notification(null))
            }
        }
        if (perfMonWindow == null && recordingWindow == null) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun openOverlay(recording: Boolean) {
        if ((if (recording) recordingWindow else perfMonWindow) != null) return
        val initialNotification = if (recording) recordingNotificationState(graph.recorder.status.value) else null
        try {
            if (!foreground) {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(initialNotification),
                    if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
                foreground = true
            }
            if (!AndroidSettings.canDrawOverlays(this)) {
                Toast.makeText(this, R.string.overlay_tile_permission, Toast.LENGTH_SHORT).show()
                return
            }
            val window = show(recording)
            if (recording) {
                recordingWindow = window
                graph.recorder.attach()
                window.scope.launch {
                    graph.recorder.status.map(::recordingNotificationState).distinctUntilChanged().collect {
                        notifications.notify(NOTIFICATION_ID, notification(it))
                    }
                }
            } else {
                perfMonWindow = window
                standaloneRunning.value = true
                observePerfMon(window)
            }
        } catch (e: RuntimeException) {
            Log.w("PerfMonService", "Could not open overlay", e)
            Toast.makeText(this, R.string.overlay_tile_start_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun closePerfMon() {
        perfMonWindow?.close()
        perfMonWindow = null
        standaloneRunning.value = false
    }

    private fun closeRecording(reason: RecordingEnd) {
        val window = recordingWindow ?: return
        window.close()
        recordingWindow = null
        graph.recorder.detach(reason)
    }

    private inner class OverlayWindow(
        val view: OverlayView,
        val scope: CoroutineScope,
        val applyConfiguration: () -> Unit,
        private val layout: Runnable,
    ) {
        fun close() {
            scope.cancel()
            view.removeCallbacks(layout)
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    private data class NotificationState(val phase: RecordingPhase, val app: String?)

    private fun recordingNotificationState(status: RecorderStatus) = NotificationState(status.phase, status.target?.label)

    private val openPerfMon by lazy {
        PendingIntent.getActivity(this, 0, OverlayTile.PERF_MON.menuIntent(this),
            PendingIntent.FLAG_IMMUTABLE)
    }

    private fun notification(state: NotificationState?): Notification {
        val builder = Channels.notification(this, Channels.MONITOR)
            .setContentIntent(openPerfMon)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (state == null) return builder.setContentTitle(getString(R.string.perfmon_running)).build()
        val close = PendingIntent.getService(this, 0, Intent(this, PerfMonService::class.java).setAction(ACTION_DISMISS),
            PendingIntent.FLAG_IMMUTABLE)
        val detail = when (state.phase) {
            RecordingPhase.IDLE -> getString(R.string.recording_notification_ready)
            RecordingPhase.STARTING -> getString(R.string.recording_notification_starting)
            RecordingPhase.RECORDING -> state.app?.let { getString(R.string.recording_notification_active, it) }
            RecordingPhase.SAVING -> getString(R.string.recording_notification_saving)
        }
        return builder.setContentTitle(getString(R.string.recording_overlay_label))
            .setContentText(detail)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(R.drawable.ic_stat_chip, getString(R.string.recording_close_overlay), close)
            .build()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun show(recording: Boolean): OverlayWindow {
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(
            (Settings.perfmonWidthDp.default * resources.displayMetrics.density).toInt(),
            (Settings.perfmonHeightDp.default * resources.displayMetrics.density).toInt(), type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            setTitle(WINDOW_TITLE)
        }
        val v = OverlayView(this)
        val st = graph.settings
        val prefs = graph.settingsSnapshot.value
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        val xPref = if (recording) Settings.recordingX else Settings.perfmonX
        val yPref = if (recording) Settings.recordingY else Settings.perfmonY
        var savedX = prefs?.get(xPref.key) ?: xPref.default
        val savedY = prefs?.get(yPref.key) ?: yPref.default
        var widthDp = widthPreview.value
            ?: prefs?.get(Settings.perfmonWidthDp.key)?.takeIf { it > 0 } ?: Settings.perfmonWidthDp.default
        var heightDp = heightPreview.value
            ?: prefs?.get(Settings.perfmonHeightDp.key)?.takeIf { it > 0 } ?: Settings.perfmonHeightDp.default
        var recordingAppearance = currentRecordingAppearance(prefs)
        var dragging = false
        var moved = false
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var positioned = false
        var scheduled = false
        var bounds = availableBounds(v)
        fun recordingEdgeX() = bounds.width() -
            ((recordingAppearance.widthDp + 8) * resources.displayMetrics.density).toInt()
        var targetX = if (recording && savedX < 0) recordingEdgeX() else savedX
        var targetY = if (recording && savedY < 0) (resources.displayMetrics.density * 8).toInt() else savedY
        val apply = Runnable {
            scheduled = false
            val density = resources.displayMetrics.density
            val width = ((if (recording) recordingAppearance.widthDp else widthDp) * density).toInt().coerceIn(1, bounds.width())
            val height = ((if (recording) recordingAppearance.heightDp else heightDp) * density).toInt().coerceIn(1, bounds.height())
            val x = targetX.coerceIn(0, bounds.width() - width)
            val y = targetY.coerceIn(0, bounds.height() - height)
            if (x != params.x || y != params.y || width != params.width || height != params.height) {
                params.x = x
                params.y = y
                params.width = width
                params.height = height
                if (v.isAttachedToWindow) wm.updateViewLayout(v, params)
            }
        }
        fun scheduleLayout() {
            if (!scheduled) {
                scheduled = true
                v.postOnAnimation(apply)
            }
        }
        val applyConfiguration = {
            bounds = availableBounds(v)
            if (recording && savedX < 0 && !dragging) targetX = recordingEdgeX()
            scheduleLayout()
        }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    positioned = true
                    dragging = true
                    moved = false
                    downX = e.rawX
                    downY = e.rawY
                    startX = params.x
                    startY = params.y
                    targetX = startX
                    targetY = startY
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> if (dragging) {
                    moved = moved || maxOf(kotlin.math.abs(e.rawX - downX), kotlin.math.abs(e.rawY - downY)) >= touchSlop
                    if (moved || !recording) {
                        targetX = startX + (e.rawX - downX).toInt()
                        targetY = startY + (e.rawY - downY).toInt()
                    }
                    if (e.actionMasked == MotionEvent.ACTION_MOVE) scheduleLayout()
                    else {
                        dragging = false
                        v.removeCallbacks(apply)
                        apply.run()
                        targetX = params.x
                        targetY = params.y
                        val x = targetX
                        val y = targetY
                        if (!moved && recording) v.performClick()
                        if (x != startX || y != startY) {
                            savedX = x
                            graph.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                if (recording) st.setRecordingPosition(x, y) else st.setPerfMonPosition(x, y)
                            }
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    targetX = params.x
                    targetY = params.y
                }
            }
            true
        }
        v.perfMonBackgroundOpacity =
            windowOpacity(opacityPreview.value ?: prefs?.get(Settings.perfmonOpacity.key) ?: Settings.perfmonOpacity.default)
        if (recording) {
            v.setOnClickListener { graph.recorder.toggle() }
            v.fpsOnly = recordingAppearance.fpsOnly
            v.recordingBackgroundOpacity = recordingAppearance.opacity
            v.recording = graph.recorder.status.value
        }
        v.isClickable = recording
        v.visibility = if (interactive.value) View.VISIBLE else View.GONE
        apply.run()
        wm.addView(v, params)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope.launch { interactive.collect { visible -> v.visibility = if (visible) View.VISIBLE else View.GONE } }
        scope.launch {
            val (x, y) = st.observe { prefs ->
                (prefs[xPref.key] ?: xPref.default) to (prefs[yPref.key] ?: yPref.default)
            }.first()
            if (!positioned) {
                savedX = x
                targetX = if (recording && x < 0) recordingEdgeX() else x
                targetY = if (recording && y < 0) (resources.displayMetrics.density * 8).toInt() else y
                scheduleLayout()
            }
        }

        if (recording) {
            scope.launch { graph.recorder.status.collect { v.recording = it } }
            scope.launch {
                combine(graph.settingsSnapshot, recordingAppearancePreview) { _, _ ->
                    currentRecordingAppearance(graph.settingsSnapshot.value)
                }.distinctUntilChanged().collect { next ->
                    val resized = next.widthDp != recordingAppearance.widthDp || next.heightDp != recordingAppearance.heightDp
                    recordingAppearance = next
                    v.fpsOnly = next.fpsOnly
                    v.recordingBackgroundOpacity = next.opacity
                    if (resized) {
                        if (savedX < 0 && !dragging) targetX = recordingEdgeX()
                        scheduleLayout()
                    }
                }
            }
        } else {
            scope.launch {
                val size = st.observe { prefs ->
                    (prefs[Settings.perfmonWidthDp.key] ?: Settings.perfmonWidthDp.default).takeIf { it > 0 } to
                        (prefs[Settings.perfmonHeightDp.key] ?: Settings.perfmonHeightDp.default).takeIf { it > 0 }
                }
                combine(size, widthPreview, heightPreview) { (w, h), previewW, previewH ->
                    (previewW ?: w ?: Settings.perfmonWidthDp.default) to
                        (previewH ?: h ?: Settings.perfmonHeightDp.default)
                }.distinctUntilChanged().collect { (w, h) ->
                    widthDp = w
                    heightDp = h
                    scheduleLayout()
                }
            }
            scope.launch {
                combine(st.flow(Settings.perfmonOpacity), opacityPreview) { saved, preview ->
                    windowOpacity(preview ?: saved)
                }.distinctUntilChanged().collect { v.perfMonBackgroundOpacity = it }
            }
        }
        scope.launch {
            st.observe(OverlayPalette::from).distinctUntilChanged().collectLatest { (dynamic, theme) ->
                v.setPalette(dynamic, theme)
            }
        }
        return OverlayWindow(v, scope, applyConfiguration, apply)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observePerfMon(window: OverlayWindow) {
        val scope = window.scope
        val st = graph.settings
        val config = st.observe(::overlayConfig).distinctUntilChanged()
        val visibleConfig = combine(config, interactive) { cfg, on ->
            cfg.takeIf { on }
        }.distinctUntilChanged()
        val cadence = st.flow(Settings.refreshMs).map { it.coerceAtLeast(250) }.distinctUntilChanged()
        val fps = MutableStateFlow<Float?>(null)
        // FPS can require several privileged calls. CPU/GPU/RAM emissions cannot cancel the sample.
        scope.launch {
            combine(visibleConfig.map { it?.fps == true }.distinctUntilChanged(), cadence, graph.priv.state) { enabled, ms, root ->
                ms.takeIf { enabled && root == RootState.GRANTED }
            }.distinctUntilChanged().collectLatest { ms ->
                fps.value = null
                if (ms == null) return@collectLatest
                val source = FpsSource(graph.priv)
                @Suppress("DEPRECATION")
                val displayHz = wm.defaultDisplay.supportedModes.maxOfOrNull { it.refreshRate } ?: 0f
                while (isActive) {
                    val measured = withContext(Dispatchers.Default) { source.sample() }
                    fps.value = measured
                    if (BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()) {
                        Trace.setCounter("PerfMon presentation FPS x100", measured?.let { (it * 100).toLong() } ?: -1)
                    }
                    delay(source.nextDelayMs(ms, displayHz))
                }
            }
        }
        val temperature = visibleConfig.map { it?.temp == true }.distinctUntilChanged()
            .flatMapLatest { if (it) graph.monitor.cpuTemperature else flowOf(null) }
        val battery = combine(visibleConfig.map { Pair(it?.power == true, it?.batteryTemp == true) }
            .distinctUntilChanged(), cadence) { metrics, ms -> metrics to ms }.flatMapLatest { (metrics, ms) ->
                val (power, batteryTemp) = metrics
                if (!power && !batteryTemp) flowOf(null) else flow<BatteryNow?> {
                    while (true) {
                        val sample = withContext(Dispatchers.IO) {
                            BatteryReader.read(this@PerfMonService, includeCurrent = power)
                        }
                        emit(sample)
                        delay(ms)
                    }
                }
            }
        val extras = combine(temperature, battery) { temp, sample ->
            ExtraMetrics(temp, sample?.watts, sample?.tempC)
        }.distinctUntilChanged()
        val cpu = visibleConfig.map { cfg -> cfg?.takeIf { it.cpus }?.let { it.freq to it.load } }
            .distinctUntilChanged()
            .flatMapLatest { options -> if (options == null) flowOf(null) else graph.monitor.overlayCpu(options.first, options.second) }
        val gpu = visibleConfig.map { it?.gpu == true }.distinctUntilChanged()
            .flatMapLatest { if (it) graph.monitor.overlayGpu else flowOf(null) }
        val memory = visibleConfig.map { it?.ram == true }.distinctUntilChanged()
            .flatMapLatest { if (it) graph.monitor.memoryReadings else flowOf(null) }
        val bus = visibleConfig.map { it?.anyBus == true }.distinctUntilChanged()
            .flatMapLatest { if (it) graph.monitor.busCurrentReadings else flowOf(null) }
        val ufs = visibleConfig.map { it?.ufs == true }.distinctUntilChanged()
            .flatMapLatest { if (it) graph.monitor.overlayUfs else flowOf(null) }
        val memoryHw = combine(bus, ufs, ::Pair)
        val hardware = combine(cpu, gpu, memory, ::Triple)
        val rows = combine(visibleConfig, hardware, extras, memoryHw) { cfg, hw, extra, (busSample, ufsSample) ->
            if (cfg == null) emptyList() else render(this@PerfMonService, cfg, hw.first, hw.second, hw.third, extra, busSample, ufsSample,
                if (cfg.cpus && cfg.clusters && (cfg.freq || cfg.load) && hw.first != null)
                    graph.cachedTopology() ?: graph.topology() else null)
        }.distinctUntilChanged()
        val fpsRow = combine(visibleConfig.map { it?.fps == true }.distinctUntilChanged(), fps) { enabled, rate ->
            if (enabled) fpsLine(rate) else null
        }.distinctUntilChanged()
        scope.launch {
            combine(rows, fpsRow) { values, rate -> if (rate == null) values else values + rate }.collect {
                if (interactive.value) window.view.lines = it
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun availableBounds(view: View): Rect {
        if (Build.VERSION.SDK_INT < 30) {
            val frame = Rect()
            if (view.isAttachedToWindow) view.getWindowVisibleDisplayFrame(frame)
            if (!frame.isEmpty) return frame
            return Rect(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        }
        val metrics = wm.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val bounds = metrics.bounds
        return Rect(bounds.left + insets.left, bounds.top + insets.top,
            bounds.right - insets.right, bounds.bottom - insets.bottom)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        perfMonWindow?.applyConfiguration?.invoke()
        recordingWindow?.applyConfiguration?.invoke()
    }

    override fun onDestroy() {
        scope.cancel()
        appOps.stopWatchingMode(permissionWatcher)
        unregisterReceiver(screenReceiver)
        closeRecording(RecordingEnd.SERVICE_ENDED)
        closePerfMon()
        super.onDestroy()
    }

    internal class OverlayView(ctx: Context, private val darkenBackground: Boolean = false) : View(ctx) {
        var perfMonBackgroundOpacity = 1f
            set(value) {
                if (field == value) return
                field = value
                if (recording == null) invalidate()
            }

        var recordingBackgroundOpacity = 1f
            set(value) {
                if (field == value) return
                field = value
                if (recording != null) invalidate()
            }

        var fpsOnly = false
            set(value) {
                if (field == value) return
                field = value
                if (recording != null) invalidate()
            }
        var lines: List<Pair<String, String>> = emptyList()
            set(value) {
                if (field == value) return
                val fitChanged = field.size != value.size ||
                    characters(field) != characters(value)
                field = value
                if (fitChanged) fit()
                invalidate()
            }
        var previewFpsOnlyFraction: Float? = null
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }
        var recording: RecorderStatus? = null
            set(value) {
                if (field == value) return
                if (field?.phase != value?.phase || field?.lastEnd != value?.lastEnd) {
                    contentDescription = when (value?.phase) {
                        RecordingPhase.RECORDING, RecordingPhase.STARTING -> "Stop recording"
                        RecordingPhase.SAVING -> "Saving recording"
                        RecordingPhase.IDLE -> "Start recording"
                        null -> null
                    }
                }
                val previous = field
                field = value
                if (previous?.phase != value?.phase || previous?.lastEnd != value?.lastEnd || previous?.systemPanel != value?.systemPanel ||
                    (!fpsOnly && previous?.elapsedMs?.div(1000) != value?.elapsedMs?.div(1000)) ||
                    previous?.fps?.roundToInt() != value?.fps?.roundToInt()) invalidate()
            }
        private val d get() = resources.displayMetrics.density
        private var columns = 1
        private var rows = 1
        private var padding = 0f
        private val font = Paint.FontMetrics()

        private fun characters(rows: List<Pair<String, String>>): Int =
            rows.maxOfOrNull { (key, reading) -> key.length.coerceAtLeast(6) + reading.length.coerceAtLeast(12) } ?: 18

        private var dynamic = false
        private var theme = "system"
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF191C1B.toInt() }
        private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF7DDBB8.toInt(); textSize = 11 * d; typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) }
        private val value = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 11 * d; typeface = Typeface.MONOSPACE; textAlign = Paint.Align.RIGHT }
        private val rect = RectF()
        private val control = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rate = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        private val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
        private val play = android.graphics.Path()

        fun setPalette(dynamic: Boolean, theme: String) {
            this.dynamic = dynamic
            this.theme = theme
            val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            val dark = theme == "dark" || (theme != "light" && night)
            val colors = if (dynamic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            } else null
            val overlayBackground = colors?.surfaceContainer?.toArgb() ?: 0xFF191C1B.toInt()
            bg.color = if (!darkenBackground) overlayBackground else when {
                colors == null -> ColorUtils.blendARGB(overlayBackground, Color.BLACK, .35f)
                dark -> colors.surfaceContainerLowest.toArgb()
                else -> colors.surfaceDim.toArgb()
            }
            label.color = colors?.primary?.toArgb() ?: 0xFF7DDBB8.toInt()
            value.color = colors?.onSurface?.toArgb() ?: Color.WHITE
            invalidate()
        }

        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            setPalette(dynamic, theme)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            fit()
        }

        private fun fit() {
            if (width <= 0 || height <= 0 || lines.isEmpty()) return
            padding = (minOf(width, height) * 0.06f).coerceIn(3 * d, 12 * d)
            // Measure at a normal font size. At very small sizes Paint's glyph hinting
            // rounds the advance down, which overestimates how much text will fit.
            label.textSize = 100f
            value.textSize = 100f
            val advance = maxOf(label.measureText("MMMM"), value.measureText("MMMM")) / 400f
            val textWidth = (characters(lines) + 1) * advance
            var best = 0f
            columns = 1
            rows = lines.size
            for (candidate in 1..minOf(3, lines.size)) {
                val candidateRows = (lines.size + candidate - 1) / candidate
                val columnWidth = (width - (candidate + 1) * padding) / candidate
                val rowHeight = (height - 2 * padding) / candidateRows
                val size = minOf((columnWidth - 1f) / textWidth, rowHeight / 1.4f)
                // Prefer the simpler single column unless another arrangement adds legibility.
                if (size > best * 1.07f) {
                    best = size
                    columns = candidate
                    rows = candidateRows
                }
            }
            value.textSize = best.coerceIn(1f, 26f * d)
            label.textSize = value.textSize
            value.getFontMetrics(font)
        }

        override fun onDraw(canvas: Canvas) {
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            val state = recording
            val opacity = if (state == null) perfMonBackgroundOpacity else recordingBackgroundOpacity
            val baseRadius = 12 * d
            val radius = previewFpsOnlyFraction?.let { baseRadius + (height / 2f - baseRadius) * it } ?: baseRadius
            bg.alpha = (opacity * 255).roundToInt()
            canvas.drawRoundRect(rect, radius, radius, bg)
            bg.alpha = 255
            if (state != null) {
                drawRecording(canvas, state)
                return
            }
            val rowHeight = (height - 2 * padding) / rows
            val columnWidth = (width - padding) / columns
            lines.forEachIndexed { index, (name, reading) ->
                val left = padding + (index % columns) * columnWidth
                val baseline = padding + (index / columns + 0.5f) * rowHeight - (font.ascent + font.descent) / 2
                canvas.drawText(name, left, baseline, label)
                canvas.drawText(reading, left + columnWidth - padding, baseline, value)
            }
        }
        private fun drawRecording(canvas: Canvas, status: RecorderStatus) {
            val active = status.phase == RecordingPhase.STARTING || status.phase == RecordingPhase.RECORDING
            val saving = status.phase == RecordingPhase.SAVING
            val centerY = height * 0.5f
            val radius = recordingControlRadius(width, height, d)
            val controlX = radius + 8 * d
            val textX = controlX + radius + 7 * d
            val glyph = radius / 3f
            control.color = if (active) 0xFFFFB4A9.toInt() else label.color
            canvas.drawCircle(controlX, centerY, radius, control)
            control.color = bg.color
            if (active) {
                canvas.drawRoundRect(controlX - glyph, centerY - glyph, controlX + glyph, centerY + glyph,
                    glyph * .24f, glyph * .24f, control)
            } else if (saving) {
                for (i in -1..1) canvas.drawCircle(controlX + i * glyph * .8f, centerY, glyph * .25f, control)
            } else {
                play.rewind()
                play.moveTo(controlX - glyph * .65f, centerY - glyph * 1.25f)
                play.lineTo(controlX + glyph * 1.25f, centerY)
                play.lineTo(controlX - glyph * .65f, centerY + glyph * 1.25f)
                play.close()
                canvas.drawPath(play, control)
            }
            val outline = if (Color.luminance(bg.color) < .4f) Color.BLACK else Color.WHITE
            if (recordingBackgroundOpacity < .8f) {
                rate.setShadowLayer(1.2f * d, 0f, .5f * d, outline)
                sub.setShadowLayer(1.2f * d, 0f, .5f * d, outline)
            } else {
                rate.clearShadowLayer()
                sub.clearShadowLayer()
            }
            rate.color = value.color
            rate.textSize = (height * (if (fpsOnly) 0.4f else 0.30f)).coerceAtMost((if (fpsOnly) 24 else 21) * d)
            sub.color = if (active) 0xFFFFB4A9.toInt() else label.color
            sub.textSize = (height * 0.21f).coerceAtMost(14 * d)
            val top = when (status.phase) {
                RecordingPhase.RECORDING -> if (status.systemPanel && !fpsOnly) "Paused"
                    else status.fps?.let { "${it.roundToInt()} FPS" } ?: "— FPS"
                RecordingPhase.STARTING -> "Starting"
                RecordingPhase.SAVING -> "Saving"
                RecordingPhase.IDLE -> if (previewFpsOnlyFraction != null && status.fps != null) {
                    "${status.fps.roundToInt()} FPS"
                } else when (status.lastEnd) {
                    RecordingEnd.SAVED -> "Saved"
                    RecordingEnd.APP_SWITCH -> "App switched"
                    RecordingEnd.FOCUS_UNAVAILABLE -> "No focus"
                    RecordingEnd.ERROR -> "Error"
                    else -> "Ready"
                }
            }
            val available = (width - textX - 7 * d).coerceAtLeast(1f)
            val titleWidth = rate.measureText(top)
            if (titleWidth > available) rate.textSize *= available / titleWidth
            val titleBaseline = if (fpsOnly) centerY - (rate.ascent() + rate.descent()) / 2 else centerY - d
            canvas.drawText(top, textX, titleBaseline, rate)
            if (!fpsOnly) {
                val elapsedSeconds = status.elapsedMs / 1000
                val bottom = if (active) String.format(java.util.Locale.US, "%02d:%02d  REC", elapsedSeconds / 60, elapsedSeconds % 60)
                    else if (saving) "PLEASE WAIT" else "PERF RECORD"
                val subtitleWidth = sub.measureText(bottom)
                if (subtitleWidth > available) sub.textSize *= available / subtitleWidth
                canvas.drawText(bottom, textX, centerY + sub.textSize * 1.25f, sub)
            }
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 40
        private const val ACTION_START = "io.github.kernelpilot.START_PERFMON"
        private const val ACTION_STOP = "io.github.kernelpilot.STOP_PERFMON"
        private const val ACTION_RECORD = "io.github.kernelpilot.RECORD_PERFORMANCE"
        private const val ACTION_DISMISS = "io.github.kernelpilot.DISMISS_RECORDER"
        internal const val WINDOW_TITLE = "KernelPilot PerfMon"
        private val widthPreview = MutableStateFlow<Int?>(null)
        private val heightPreview = MutableStateFlow<Int?>(null)
        private val standaloneRunning = MutableStateFlow(false)
        internal val running = standaloneRunning.asStateFlow()

        private data class Config(
            val cpus: Boolean, val clusters: Boolean, val freq: Boolean, val load: Boolean,
            val gpu: Boolean, val ram: Boolean, val fps: Boolean, val temp: Boolean, val power: Boolean, val fahr: Boolean,
            val batteryTemp: Boolean, val batteryFahr: Boolean, val bus: Boolean,
            val llcc: Boolean, val l3: Boolean, val l3Secondary: Boolean, val intBus: Boolean, val cci: Boolean, val ufs: Boolean,
        ) {
            val anyBus: Boolean get() = bus || llcc || l3 || l3Secondary || intBus || cci
            fun domainEnabled(domain: Bus.ClockDomain): Boolean = when (domain) {
                Bus.ClockDomain.LLCC -> llcc
                Bus.ClockDomain.L3 -> l3
                Bus.ClockDomain.L3_1 -> l3Secondary
                Bus.ClockDomain.INT -> intBus
                Bus.ClockDomain.CCI -> cci
            }
        }

        private data class ExtraMetrics(val temp: Float? = null, val watts: Double? = null, val batteryTemp: Float? = null)

        private fun render(
            context: Context, cfg: Config, c: CpuSample?, g: GpuSample?, m: MemSample?,
            extras: ExtraMetrics, bus: BusSample?, ufs: List<UfsSample>?, topology: CpuTopology?,
        ): List<Pair<String, String>> {
            val out = ArrayList<Pair<String, String>>()
            if (cfg.cpus && c != null) {
                if (!cfg.freq && !cfg.load) {
                    out += "CPU" to Format.percent(c.totalLoad)
                } else if (cfg.clusters) {
                    topology?.clusters?.forEach { cl ->
                        val cores = c.cores.filter { it.cpu in cl.cpus }
                        val f = cores.mapNotNull { it.freqKhz }.maxOrNull()
                        val l = cores.mapNotNull { it.load }.takeIf { it.isNotEmpty() }?.average()?.toFloat()
                        out += cl.name to listOfNotNull(if (cfg.freq) Format.mhzFromKhz(f) else null, if (cfg.load) Format.percent(l) else null).joinToString(" ")
                    }
                } else c.cores.forEach { core ->
                    out += "CPU${core.cpu}" to if (!core.online) "off" else
                        listOfNotNull(if (cfg.freq) Format.shortFreq(core.freqKhz) else null, if (cfg.load) Format.percent(core.load) else null).joinToString(" ")
                }
            }
            if (cfg.gpu && g != null) {
                out += "GPU" to "${Format.gpuClock(g.freqKhz)} ${Format.percent(g.load)}"
            }
            if (bus != null) {
                if (cfg.bus) {
                    val label = bus.name.takeIf { !bus.reportedVote && (it == "MIF" || it == "DRAM controller") }
                        ?: context.getString(R.string.tab_ddr)
                    val reading = when {
                        bus.dataRate != null -> context.getString(R.string.megatransfers_per_second, bus.dataRate)
                        bus.curKhz == null -> null
                        bus.bandwidth -> context.getString(R.string.ddr_mbps, bus.curKhz)
                        else -> Format.mhzFromKhz(bus.curKhz, exact = true)
                    }
                    if (reading != null) out += label to reading
                }
                for ((domain, value) in bus.clocks) {
                    if (!cfg.domainEnabled(domain)) continue
                    val name = when (domain) {
                        Bus.ClockDomain.LLCC -> R.string.dashboard_llcc
                        Bus.ClockDomain.L3 -> R.string.dashboard_l3
                        Bus.ClockDomain.L3_1 -> R.string.dashboard_l3_secondary
                        Bus.ClockDomain.INT -> R.string.internal_bus_clock
                        Bus.ClockDomain.CCI -> R.string.cci_clock
                    }
                    val clockReading = if (domain in bus.bandwidthDomains) context.getString(R.string.ddr_mbps, value)
                        else Format.mhzFromKhz(value, exact = true)
                    out += context.getString(name) to clockReading
                }
            }
            if (cfg.ufs && !ufs.isNullOrEmpty()) {
                ufs.forEach { drive ->
                    val label = if (ufs.size > 1) context.getString(R.string.dashboard_ufs_device, drive.device)
                        else context.getString(R.string.dashboard_ufs)
                    out += label to Format.mhzFromKhz(drive.clockKhz, exact = true)
                }
            }
            if (cfg.ram && m?.totalKb != null && m.availKb != null) out += "RAM" to Format.percent((m.totalKb - m.availKb).toFloat() / m.totalKb * 100)
            if (cfg.temp && extras.temp != null) out += "TEMP" to Format.temperature(extras.temp, cfg.fahr)
            if (cfg.batteryTemp) out += "BAT" to Format.temperature(extras.batteryTemp, cfg.batteryFahr)
            if (cfg.power) out += "PWR" to (extras.watts?.let { String.format(java.util.Locale.US, "%+.2f W", it) } ?: "—")
            return out
        }

        private fun overlayConfig(prefs: Preferences): Config {
            fun <T> value(pref: Pref<T>): T = prefs[pref.key] ?: pref.default
            return Config(value(Settings.perfmonCpus), value(Settings.perfmonClusters), value(Settings.perfmonFreq),
                value(Settings.perfmonLoad), value(Settings.perfmonGpu), value(Settings.perfmonRam),
                value(Settings.perfmonFps), value(Settings.perfmonTemp), value(Settings.perfmonPower),
                value(Settings.fahrenheit), value(Settings.perfmonBatteryTemp), value(Settings.batteryFahrenheit),
                value(Settings.perfmonBus), value(Settings.perfmonLlcc), value(Settings.perfmonL3),
                value(Settings.perfmonL3Secondary), value(Settings.perfmonIntBus), value(Settings.perfmonCci),
                value(Settings.perfmonUfs))
        }

        private fun fpsLine(rate: Float?) = "FPS" to (rate?.let { String.format(java.util.Locale.US, "%.0f", it) } ?: "—")

        internal fun exampleRows(
            context: Context, prefs: Preferences, topology: CpuTopology?, gpu: GpuNodes?, bus: Bus.Nodes?,
            cpuTemperature: Boolean, hasRoot: Boolean, ufsHosts: List<Ufs.Host> = emptyList(),
        ): List<Pair<String, String>> {
            val cfg = overlayConfig(prefs)
            val cpuIds = topology?.possible?.takeIf { it.isNotEmpty() } ?: listOf(0)
            val cores = cpuIds.mapIndexed { i, cpu ->
                CoreSample(cpu, true, topology?.clusterOf(cpu)?.minKhz, 12f + i % 8, Series.EMPTY, Series.EMPTY, null, null)
            }
            val graphics = gpu?.let {
                GpuSample(9f.takeIf { gpu.busy != null }, 220_000L, null, null, Series.EMPTY, null, null, Series.EMPTY)
            }
            val memory = MemSample(8000, 3400, null, null, Series.EMPTY)
            val interconnect = bus?.takeIf { it.hasReadings }?.let { nodes ->
                val current = nodes.hardwareMin ?: if (nodes.isBandwidth) 1024L else 800_000L
                BusSample(nodes.name, current.takeIf { nodes.currentPaths.isNotEmpty() },
                    null, null, nodes.isBandwidth, Series.EMPTY,
                    dataRate = 3200L.takeIf { nodes.dataRatePath != null },
                    clocks = nodes.clocks.associate { clock ->
                        clock.domain to (clock.minKhz ?: if (clock.bandwidth) 1024L else 600_000L)
                    },
                    bandwidthDomains = nodes.clocks.filter { it.bandwidth }.mapTo(mutableSetOf()) { it.domain },
                    reportedVote = nodes.isVote)
            }
            val storage = ufsHosts.filter { it.liveClockPaths.isNotEmpty() }.map { host ->
                UfsSample(host.device, host.hardwareMaxKhz ?: host.hardwareMinKhz ?: 300_000L, host.hardwareMaxKhz, Series.EMPTY)
            }
            val rows = render(context, cfg, CpuSample(cores, 16f, emptyList()), graphics, memory,
                ExtraMetrics(47f.takeIf { cpuTemperature }, -1.43, 32f), interconnect, storage, topology)
            return if (cfg.fps) rows + fpsLine(90f.takeIf { hasRoot }) else rows
        }

        private val opacityPreview = MutableStateFlow<Float?>(null)
        private val recordingAppearancePreview = MutableStateFlow<RecordingOverlayAppearance?>(null)
        internal val opacityDrag = opacityPreview.asStateFlow()
        internal val widthDrag = widthPreview.asStateFlow()
        internal val heightDrag = heightPreview.asStateFlow()

        fun previewSize(width: Boolean, dp: Int) {
            (if (width) widthPreview else heightPreview).value = dp
        }

        fun endSizePreview(width: Boolean, dp: Int? = null) {
            val preview = if (width) widthPreview else heightPreview
            if (dp == null) preview.value = null else preview.compareAndSet(dp, null)
        }


        // The nearest whole percent shown by the slider must agree with both endpoints.
        internal fun windowOpacity(value: Float): Float = when {
            value >= 0.995f -> 1f
            value < 0.005f -> 0f
            else -> value
        }

        fun previewOpacity(value: Float) { opacityPreview.value = value }

        fun endOpacityPreview(value: Float? = null) {
            if (value == null) opacityPreview.value = null else opacityPreview.compareAndSet(value, null)
        }

        internal fun previewRecordingAppearance(appearance: RecordingOverlayAppearance?) {
            recordingAppearancePreview.value = appearance
        }

        private fun currentRecordingAppearance(prefs: Preferences?): RecordingOverlayAppearance {
            val saved = RecordingOverlayAppearance.from(prefs)
            return recordingAppearancePreview.value?.copy(fpsOnly = saved.fpsOnly) ?: saved
        }

        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, PerfMonService::class.java).setAction(ACTION_START))
        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, PerfMonService::class.java).setAction(ACTION_STOP))
        }

        internal fun enableRecordingOverlay(ctx: Context) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, PerfMonService::class.java).setAction(ACTION_RECORD),
        )

        internal fun recordingControlRadius(width: Int, height: Int, density: Float): Float =
            minOf(width * .2f, height * .43f, sqrt(width.toFloat() * height) * .19f, 34f * density)

        internal fun dismissRecorder(ctx: Context) {
            ctx.startService(Intent(ctx, PerfMonService::class.java).setAction(ACTION_DISMISS))
        }
    }
}
