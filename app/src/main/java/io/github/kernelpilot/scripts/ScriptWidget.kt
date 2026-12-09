package io.github.kernelpilot.scripts

import android.app.AlertDialog
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.widget.RemoteViews
import androidx.activity.ComponentActivity
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.graph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ScriptWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { update(context, manager, it) }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        preferences(context).edit { ids.forEach { remove(it.toString()) } }
        ids.forEach {
            PendingIntent.getActivity(context, it, runIntent(context, it),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)?.cancel()
        }
    }

    companion object {
        private fun preferences(context: Context) =
            context.getSharedPreferences("script_widgets", Context.MODE_PRIVATE)

        private fun runIntent(context: Context, id: Int) = Intent(context, ScriptWidgetRunActivity::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)

        internal fun filename(context: Context, id: Int) = preferences(context).getString(id.toString(), null)

        internal fun owns(context: Context, id: Int): Boolean =
            AppWidgetManager.getInstance(context).getAppWidgetInfo(id)?.provider == ComponentName(context, ScriptWidget::class.java)

        internal fun assign(context: Context, id: Int, filename: String) {
            preferences(context).edit { putString(id.toString(), filename) }
            update(context, AppWidgetManager.getInstance(context), id)
        }

        internal fun reassign(context: Context, old: String, new: String?) {
            val prefs = preferences(context)
            val ids = prefs.all.mapNotNull { (key, value) -> key.toIntOrNull()?.takeIf { value == old } }
            if (ids.isEmpty()) return
            prefs.edit { ids.forEach { putString(it.toString(), new) } }
            val manager = AppWidgetManager.getInstance(context)
            ids.forEach { update(context, manager, it) }
        }

        private fun update(context: Context, manager: AppWidgetManager, id: Int) {
            val script = filename(context, id)
            val intent = if (script != null) runIntent(context, id)
                else Intent(context, ScriptWidgetConfigActivity::class.java)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            val click = PendingIntent.getActivity(context, id, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val name = script?.removeSuffix(".sh") ?: context.getString(R.string.script_widget_choose)
            manager.updateAppWidget(id, RemoteViews(context.packageName, R.layout.script_widget).apply {
                setTextViewText(R.id.widget_script_name, name)
                setContentDescription(R.id.widget_script, if (script == null) name
                    else context.getString(R.string.script_widget_run, name))
                setOnClickPendingIntent(R.id.widget_script, click)
            })
        }
    }
}

private val Intent.widgetId: Int
    get() = getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)

private fun ComponentActivity.widgetDialog(): AlertDialog.Builder {
    val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    return AlertDialog.Builder(this, if (dark) android.R.style.Theme_Material_Dialog_Alert
        else android.R.style.Theme_Material_Light_Dialog_Alert)
}

class ScriptWidgetConfigActivity : ComponentActivity() {
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.widgetId
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        setResult(RESULT_CANCELED, result)
        if (!ScriptWidget.owns(this, id)) {
            finish()
            return
        }
        lifecycleScope.launch {
            val scripts = withContext(Dispatchers.IO) { graph.scripts.list().map { it.name } }
            val builder = widgetDialog().setTitle(R.string.script_widget_choose)
                .setNegativeButton(R.string.cancel) { _, _ -> finish() }
                .setOnCancelListener { finish() }
            if (scripts.isEmpty()) builder.setMessage(R.string.no_scripts)
            else builder.setItems(scripts.map { it.removeSuffix(".sh") }.toTypedArray()) { _, position ->
                lifecycleScope.launch {
                    if (graph.scripts.assignWidget(id, scripts[position])) setResult(RESULT_OK, result)
                    finish()
                }
            }
            dialog = builder.show()
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }
}

class ScriptWidgetRunActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.widgetId
        val filename = ScriptWidget.filename(this, id)
        if (filename == null || !ScriptWidget.owns(this, id)) {
            finish()
            return
        }
        val run = ViewModelProvider(this)[ScriptWidgetRun::class.java]
        run.start(id, filename, restored = savedInstanceState != null)
        lifecycleScope.launch {
            var dialog: AlertDialog? = null
            try {
                run.result.collect { result ->
                    dialog?.dismiss()
                    val builder = widgetDialog().setTitle(filename.removeSuffix(".sh"))
                    dialog = if (result == null) {
                        builder.setMessage(R.string.script_widget_running).setCancelable(false).show()
                    } else {
                        val output = listOf(result.text, if (result.ok) "" else result.error)
                            .filter(String::isNotBlank).joinToString("\n").takeLast(8_000)
                        builder.setMessage(listOf(getString(R.string.exit_code, result.code), output)
                            .filter(String::isNotBlank).joinToString("\n\n"))
                            .setPositiveButton(R.string.done) { _, _ -> finish() }
                            .setOnCancelListener { finish() }.show()
                    }
                }
            } finally {
                dialog?.dismiss()
            }
        }
    }
}

internal class ScriptWidgetRun : ViewModel() {
    val result = MutableStateFlow<ShellResult?>(null)
    private var started = false

    fun start(id: Int, filename: String, restored: Boolean) {
        if (started) return
        started = true
        viewModelScope.launch {
            result.value = try {
                if (restored) ShellResult(ShellResult.SHELL_EXIT, emptyList(), emptyList())
                else graph.scripts.runWidget(id, filename)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ShellResult(1, emptyList(), listOf(e.message.orEmpty()))
            }
        }
    }
}
