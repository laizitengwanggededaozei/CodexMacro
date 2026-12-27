package com.patchself.codexmacro.ui

import android.view.KeyEvent
import android.view.Window
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState

/**
 * Escape cancels this temporary controller state even while a finger is held.
 * A Compose preview-key modifier only receives events on its focused path,
 * and a focus request issued after opening is not synchronous with key dispatch.
 * Intercept at the existing Activity window instead, without stealing focus.
 */
@Composable
internal fun CrossEscape(cross: BorrowedJoystick) {
    val window = LocalActivity.current?.window ?: return
    val currentCross by rememberUpdatedState(cross)
    DisposableEffect(window) {
        val original = window.callback
        if (original == null) {
            onDispose {}
        } else {
            val interceptor = CrossEscapeCallback(original) { currentCross }
            window.callback = interceptor
            onDispose {
                // Respect a later owner's callback; don't overwrite its installation.
                if (window.callback === interceptor) window.callback = original
            }
        }
    }
}

/** Delegation is intentionally limited to the Escape press that closes an open cross. */
internal class CrossEscapeCallback(
    private val original: Window.Callback,
    private val cross: () -> BorrowedJoystick,
) : Window.Callback by original {
    private var capturedEscape = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                // A fresh down also clears stale capture if prior key-up was lost
                // when the window changed focus.
                if (event.repeatCount == 0) {
                    val current = cross()
                    capturedEscape = current.open
                    if (capturedEscape) current.close()
                }
                if (capturedEscape) return true
            } else if (event.action == KeyEvent.ACTION_UP && capturedEscape) {
                capturedEscape = false
                return true
            }
        }
        return original.dispatchKeyEvent(event)
    }
}
