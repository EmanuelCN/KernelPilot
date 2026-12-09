package io.github.kernelpilot.ui.nav

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.github.kernelpilot.MainActivity
import io.github.kernelpilot.R

private const val OPEN_MENU = "io.github.kernelpilot.action.OPEN_MENU"
private const val MENU_ID = "menu_id"

internal fun Intent.homeShortcut(): ShortcutDestination? {
    if (action != OPEN_MENU) return null
    val id = getStringExtra(MENU_ID)
    return floatingShortcuts.firstOrNull { it.id == id }
}

internal fun requestHomeShortcut(context: Context, destination: ShortcutDestination): Boolean {
    val intent = Intent(context, MainActivity::class.java).setAction(OPEN_MENU)
        .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(MENU_ID, destination.id)
    val shortcut = ShortcutInfoCompat.Builder(context, "menu_${destination.id}")
        .setShortLabel(context.getString(destination.title))
        .setLongLabel(destination.label(context.resources))
        .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
        .setIntent(intent)
        .build()
    return try {
        ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
    } catch (_: IllegalStateException) {
        false
    }
}
