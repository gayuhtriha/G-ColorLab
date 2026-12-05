package com.example.engine

import android.view.KeyEvent

/**
 * Coordinates physical volume button shutter interception strictly while [LockedIspCameraScreen]
 * is mounted in the foreground. Outside the camera screen, [activeCallback] is null and system
 * audio volume keys operate normally.
 */
object VolumeShutterController {

    const val ACTION_OPEN_LOCKED_CAMERA = "com.example.action.OPEN_LOCKED_CAMERA"
    const val ACTION_OPEN_DARKROOM = "com.example.action.OPEN_DARKROOM"

    @Volatile
    private var activeCallback: (() -> Unit)? = null

    fun register(onShutterTrigger: () -> Unit) {
        activeCallback = onShutterTrigger
    }

    fun unregister() {
        activeCallback = null
    }

    fun isActive(): Boolean = activeCallback != null

    /**
     * Returns true when a physical volume key event was consumed as a camera shutter press
     * (preventing the OS volume slider from popping up or changing media/ring volume).
     */
    fun handleKeyEvent(event: KeyEvent): Boolean {
        val trigger = activeCallback ?: return false
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_UP) {
            return false
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            trigger.invoke()
        }
        return true
    }
}
