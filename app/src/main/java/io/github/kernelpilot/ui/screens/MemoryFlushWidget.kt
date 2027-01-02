package io.github.kernelpilot.ui.screens

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.appearance
import io.github.kernelpilot.effectiveAppearance
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.MemoryFlush
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.theme.KernelTheme
import io.github.kernelpilot.ui.theme.SystemMotionScale

class MemoryFlushWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val intent = Intent(context, MemoryFlushActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val click = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        manager.updateAppWidget(ids, RemoteViews(context.packageName, R.layout.memory_flush_widget).apply {
            setOnClickPendingIntent(R.id.widget_memory, click)
        })
    }
}

class MemoryFlushActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val motion = SystemMotionScale(contentResolver)
        lifecycle.addObserver(motion)
        setContent {
            val preferences by graph.settingsSnapshot.collectAsStateWithLifecycle()
            val appearance = preferences?.appearance() ?: return@setContent
            val flush = graph.memoryFlush
            val running by flush.busy.collectAsStateWithLifecycle()
            val report by flush.report.collectAsStateWithLifecycle()
            // Restoring this dialog only observes a run. Only confirmation starts one.
            var submitted by rememberSaveable { mutableStateOf(running) }
            KernelTheme(
                appearance.theme.effectiveAppearance(), appearance.dynamic, appearance.accent,
                wallpaperRevision = 0, reduceAppMotion = appearance.reduceMotion,
                systemRemovesAnimations = motion.scaleFactor == 0f,
            ) {
                val latest = report
                if (!running && (!submitted || latest == null)) {
                    ConfirmMemoryCleanup(onDismiss = ::finish, onConfirm = {
                        submitted = true
                        flush.request(graph.scope)
                    })
                } else {
                    AppDialog(
                        onDismissRequest = ::finish,
                        title = { Text(stringResource(if (running) R.string.flush_memory_running else R.string.flush_memory)) },
                        text = {
                            when {
                                running -> LinearProgressIndicator()
                                latest?.cache == MemoryFlush.Cache.NO_ROOT -> Text(stringResource(R.string.root_required_message))
                                latest != null -> Column { MemoryCleanupReport(latest) }
                            }
                        },
                        confirmButton = {
                            Button(onClick = ::finish) {
                                Text(stringResource(if (running) R.string.hide_flush_progress else R.string.done))
                            }
                        },
                    )
                }
            }
        }
    }
}
