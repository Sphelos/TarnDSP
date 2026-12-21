package me.timschneeberger.rootlessjamesdsp.utils

import android.animation.LayoutTransition
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator

object UiMotion {
    val EASE_OUT = PathInterpolator(0.23f, 1f, 0.32f, 1f)
    const val DURATION_FAST = 150L
    const val DURATION_STANDARD = 180L

    fun attachPressScale(view: View, pressedScale: Float = 0.97f) {
        view.setOnTouchListener { touchedView, event ->
            val targetScale = when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!touchedView.isEnabled) return@setOnTouchListener false
                    pressedScale
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL,
                MotionEvent.ACTION_OUTSIDE,
                -> 1f
                else -> return@setOnTouchListener false
            }
            touchedView.animate().cancel()
            touchedView.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .setDuration(if (targetScale == 1f) DURATION_FAST else 110L)
                .setInterpolator(EASE_OUT)
                .start()
            false
        }
    }

    fun configureLayoutTransition(transition: LayoutTransition) {
        transition.setDuration(DURATION_STANDARD)
        listOf(
            LayoutTransition.CHANGING,
            LayoutTransition.CHANGE_APPEARING,
            LayoutTransition.CHANGE_DISAPPEARING,
            LayoutTransition.APPEARING,
            LayoutTransition.DISAPPEARING,
        ).forEach { transition.setInterpolator(it, EASE_OUT) }
    }
}
