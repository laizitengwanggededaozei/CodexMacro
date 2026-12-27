package com.patchself.codexmacro.ui.components

import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalView

internal val LocalControllerHaptics = staticCompositionLocalOf {
    ControllerHapticGate({ false }, { 0L }, {})
}

/** Keep one gate across pointer gestures; its allow state changes even while held. */
@Composable
internal fun ControllerHaptics(enabled: Boolean, quiet: Boolean, liveAllowed: () -> Boolean, content: @Composable () -> Unit) {
    val view = LocalView.current
    val allowed = rememberUpdatedState(enabled && !quiet)
    val currentLiveAllowed = rememberUpdatedState(liveAllowed)
    val gate = remember(view) {
        ControllerHapticGate({ allowed.value && currentLiveAllowed.value() }, SystemClock::uptimeMillis) { cue ->
            val semantic = when (cue) {
                HapticCue.Key -> HapticFeedbackConstants.KEYBOARD_TAP
                HapticCue.DialClick -> HapticFeedbackConstants.VIRTUAL_KEY
                HapticCue.Detent -> if (Build.VERSION.SDK_INT >= 34)
                    HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else HapticFeedbackConstants.CLOCK_TICK
                HapticCue.StickEntry -> if (Build.VERSION.SDK_INT >= 34)
                    HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK
            }
            // No VIBRATE permission, amplitude/waveforms or FLAG_IGNORE_GLOBAL_SETTING.
            view.performHapticFeedback(semantic)
        }
    }
    CompositionLocalProvider(LocalControllerHaptics provides gate, content = content)
}
