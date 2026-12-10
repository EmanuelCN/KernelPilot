package io.github.kernelpilot.ui.theme

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.MotionDurationScale
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

internal class SystemMotionScale(private val resolver: ContentResolver) :
    MotionDurationScale, DefaultLifecycleObserver {
    override var scaleFactor by mutableFloatStateOf(readScale())
        private set

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            scaleFactor = readScale()
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        scaleFactor = readScale()
    }

    override fun onStop(owner: LifecycleOwner) {
        resolver.unregisterContentObserver(observer)
    }

    private fun readScale() = appAnimationScale(
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f),
    )
}

internal fun appAnimationScale(systemScale: Float): Float = when {
    !systemScale.isFinite() || systemScale < 0f -> 1f
    systemScale == 0f || systemScale >= 0.5f -> systemScale
    // Keep distinct fractional speeds while allowing several frames for short transitions.
    else -> 0.25f + 0.5f * systemScale
}
