package com.navassist.hardware

import android.view.KeyEvent
import com.navassist.data.settings.VolumeGestureMode

/**
 * Pure, deterministic double-press hardware volume button detector with repeat suppression
 * and activation debouncing. Works cleanly at the foreground Activity key-dispatch level across
 * Android API 26–35+ without requiring invasive Accessibility Services or breaking normal
 * single-press system volume adjustments.
 */
class VolumeButtonGestureDetector(
    private val doublePressWindowMs: Long = 450L,
    private val activationCooldownMs: Long = 1_800L,
    private val onActivate: () -> Unit
) {
    private var lastTapKeyCode: Int = -1
    private var lastTapTimeMs: Long = 0L
    private var lastTriggeredMs: Long = 0L
    private var suppressNextUpKeyCode: Int = -1

    fun onAndroidKeyEvent(
        event: KeyEvent,
        enabled: Boolean,
        mode: VolumeGestureMode,
        isSessionBusy: Boolean
    ): Boolean {
        return handleKeyEvent(
            keyCode = event.keyCode,
            action = event.action,
            repeatCount = event.repeatCount,
            eventTimeMs = event.eventTime,
            enabled = enabled,
            mode = mode,
            isSessionBusy = isSessionBusy
        )
    }

    fun handleKeyEvent(
        keyCode: Int,
        action: Int,
        repeatCount: Int,
        eventTimeMs: Long,
        enabled: Boolean,
        mode: VolumeGestureMode,
        isSessionBusy: Boolean
    ): Boolean {
        if (!enabled) return false
        if (!matchesConfiguredKey(keyCode, mode)) return false

        if (action == KeyEvent.ACTION_UP) {
            if (suppressNextUpKeyCode == keyCode) {
                suppressNextUpKeyCode = -1
                return true
            }
            return false
        }

        if (action != KeyEvent.ACTION_DOWN) return false

        // Long-press repeats are normal continuous volume adjustment, never double-press
        if (repeatCount > 0) {
            lastTapKeyCode = -1
            lastTapTimeMs = 0L
            return false
        }

        // Prevent repeated or simultaneous activation within cooldown window
        if (lastTriggeredMs > 0L && (eventTimeMs - lastTriggeredMs) in 0L..activationCooldownMs) {
            suppressNextUpKeyCode = keyCode
            return true
        }

        val elapsedSinceLastTap = eventTimeMs - lastTapTimeMs
        val isSecondTap = keyCode == lastTapKeyCode && elapsedSinceLastTap in 1L..doublePressWindowMs

        return if (isSecondTap) {
            lastTapKeyCode = -1
            lastTapTimeMs = 0L
            if (isSessionBusy) {
                suppressNextUpKeyCode = keyCode
                true
            } else {
                lastTriggeredMs = eventTimeMs
                suppressNextUpKeyCode = keyCode
                onActivate()
                true
            }
        } else {
            // First press: pass through immediately so normal single-press volume controls work cleanly
            lastTapKeyCode = keyCode
            lastTapTimeMs = eventTimeMs
            false
        }
    }

    private fun matchesConfiguredKey(keyCode: Int, mode: VolumeGestureMode): Boolean {
        return when (mode) {
            VolumeGestureMode.BOTH_VOLUME_KEYS ->
                keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
            VolumeGestureMode.VOLUME_DOWN_DOUBLE ->
                keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
            VolumeGestureMode.VOLUME_UP_DOUBLE ->
                keyCode == KeyEvent.KEYCODE_VOLUME_UP
        }
    }
}
