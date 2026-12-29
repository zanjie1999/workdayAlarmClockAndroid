package com.zyyme.workdayalarmclock

import android.animation.Animator
import android.os.Build
import android.view.ViewPropertyAnimator

/**
 * 动画小工具
 * withEndAction 是 API 16 才有的，minSdk 14，低版本用 setListener 兜底。
 * 语义对齐 withEndAction：动画被 cancel 时不执行。
 */
internal fun ViewPropertyAnimator.endActionCompat(action: () -> Unit): ViewPropertyAnimator {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
        return withEndAction { action() }
    }
    var cancelled = false
    setListener(object : Animator.AnimatorListener {
        override fun onAnimationStart(animation: Animator) {}
        override fun onAnimationCancel(animation: Animator) {
            cancelled = true
        }

        override fun onAnimationRepeat(animation: Animator) {}

        override fun onAnimationEnd(animation: Animator) {
            if (!cancelled) action()
        }
    })
    return this
}
