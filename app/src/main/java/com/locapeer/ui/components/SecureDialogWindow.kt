package com.locapeer.ui.components

import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider

/**
 * Applies FLAG_SECURE to the dialog window this composable is shown in.
 *
 * [android.view.Window.addFlags] on the Activity window does not cover a Dialog, which has its
 * own window. Any dialog that displays a secret - the restored private key above all - must call
 * this so screenshots and screen recordings cannot capture it.
 */
@Composable
fun SecureDialogWindow() {
    val view = LocalView.current
    SideEffect {
        (view.parent as? DialogWindowProvider)?.window
            ?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}
