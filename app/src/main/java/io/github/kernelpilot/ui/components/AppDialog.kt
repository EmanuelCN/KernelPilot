package io.github.kernelpilot.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import io.github.kernelpilot.R
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.LocalSystemRemovesAnimations

@Composable
fun AppDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
) {
    val windowAnimation = when {
        LocalSystemRemovesAnimations.current -> 0
        LocalReducedMotion.current -> R.style.KernelPilotDialogFade
        else -> R.style.KernelPilotDialogMotion
    }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            SideEffect {
                // The window manager runs the exit even when the dialog leaves composition.
                if (window != null && window.attributes.windowAnimations != windowAnimation) {
                    window.setWindowAnimations(windowAnimation)
                }
            }
            confirmButton()
        },
        dismissButton = dismissButton,
        icon = icon,
        title = title,
        text = text,
    )
}
