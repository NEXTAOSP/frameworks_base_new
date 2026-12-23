// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import kotlin.math.abs

/**
 * Zero-dependency critically/under-damped spring scalar integrator for smooth 60/120Hz
 * Canvas animations (line scrolling, scale focus, artwork-to-lyrics handoff, glow alpha).
 */
class LyricSpringValue(
    initialValue: Float = 0f,
    private val stiffness: Float = 260f,
    private val dampingRatio: Float = 0.88f,
) {
    var value: Float = initialValue
        private set
    var target: Float = initialValue
        private set
    private var velocity: Float = 0f

    fun snapTo(v: Float) {
        value = v
        target = v
        velocity = 0f
    }

    fun animateTo(newTarget: Float) {
        target = newTarget
    }

    /** Advances the spring by [dtSeconds]. Returns true if still in motion. */
    fun step(dtSeconds: Float): Boolean {
        val dt = dtSeconds.coerceIn(0.001f, 0.05f)
        val displacement = value - target
        val damping = 2f * dampingRatio * kotlin.math.sqrt(stiffness)
        val accel = -stiffness * displacement - damping * velocity
        velocity += accel * dt
        value += velocity * dt

        if (abs(value - target) < 0.0008f && abs(velocity) < 0.005f) {
            value = target
            velocity = 0f
            return false
        }
        return true
    }

    val isSettled: Boolean
        get() = abs(value - target) < 0.0008f && abs(velocity) < 0.005f
}
