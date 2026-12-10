/*
 * Copyright (C) 2023 The LibreMobileOS Foundation
 * Copyright (C) 2026 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.keyguard

import android.animation.ObjectAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.util.SparseArray
import android.util.TypedValue
import android.view.View
import android.view.ViewTreeObserver.OnPreDrawListener
import android.widget.FrameLayout

import com.android.app.animation.Interpolators
import com.android.systemui.res.R
import com.android.systemui.statusbar.KeyguardAffordanceView

/**
 * Lock screen face unlock indicator: a face while scanning, an unlocked face on success, and a
 * red face that shakes when the face isn't recognized.
 *
 * Based on LibreMobileOS's FaceIconView; the empty lottie animations were dropped, so the static
 * icons are always used.
 */
class FaceIconView(
    context: Context, attrs: AttributeSet?
) : FrameLayout(context, attrs) {

    private val iconView = IconView(context)

    init {
        addView(iconView)
    }

    /**
     * Sets the tint used for the scanning and success icons.
     *
     * @param color the color to use (the wallpaper accent text color)
     */
    fun updateColor(color: Int) {
        iconView.updateColor(color)
    }

    /**
     * Shows the icon for a face unlock state.
     *
     * @param newState one of [STATE_FACE_SCANNING], [STATE_FACE_FAILED], [STATE_FACE_SUCCESS]
     */
    fun updateState(newState: Int) {
        iconView.updateState(newState)
    }

    /**
     * Shows or hides the icon (it pops in when shown).
     *
     * @param visible whether the icon should be visible
     * @return true if the visibility changed
     */
    fun updateVisibility(visible: Boolean): Boolean {
        return iconView.updateVisibility(visible)
    }

    /**
     * Plays the "face not recognized" feedback: a short shake and an accessibility announcement.
     */
    fun playFailedFeedback() {
        iconView.playFailedFeedback()
    }

    /** The icon itself; draws the state icon, tinted with the accent or the error color. */
    class IconView(context: Context) : KeyguardAffordanceView(context) {

        private var iconColor = 0
        private val failedColor = context.getColor(R.color.biometric_dialog_error)
        private var state = 0
        private var preDrawRegistered = false
        private val drawableCache = SparseArray<Drawable>()

        private val onPreDrawListener: OnPreDrawListener = object : OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                viewTreeObserver.removeOnPreDrawListener(this)
                preDrawRegistered = false
                val newState = state
                setImageDrawable(getIcon(newState), false)
                applyTint(newState)
                if (newState == STATE_FACE_SCANNING) {
                    announceForAccessibility(
                        resources.getString(R.string.accessibility_scanning_face)
                    )
                }
                return true
            }
        }

        override fun onConfigurationChanged(newConfig: Configuration?) {
            super.onConfigurationChanged(newConfig)
            drawableCache.clear()
        }

        /**
         * Sets the tint for the scanning and success states.
         *
         * @param iconColor the new tint color
         */
        fun updateColor(iconColor: Int) {
            if (this.iconColor == iconColor) {
                return
            }
            drawableCache.clear()
            this.iconColor = iconColor
            applyTint(state)
        }

        /**
         * Switches to a new state; the drawable is swapped right before the next draw.
         *
         * @param newState one of the STATE_ constants
         */
        fun updateState(newState: Int) {
            state = newState
            if (!preDrawRegistered) {
                preDrawRegistered = true
                viewTreeObserver.addOnPreDrawListener(onPreDrawListener)
            }
        }

        /**
         * Shows or hides the icon, scaling it in when it appears.
         *
         * @param visible whether the icon should be visible
         * @return true if the visibility changed
         */
        fun updateVisibility(visible: Boolean): Boolean {
            val wasVisible = visibility == VISIBLE
            if (visible == wasVisible) {
                return false
            }
            visibility = if (visible) VISIBLE else INVISIBLE
            animate().cancel()
            if (visible) {
                scaleX = 0f
                scaleY = 0f
                animate()
                    .setInterpolator(Interpolators.LINEAR_OUT_SLOW_IN)
                    .scaleX(1f)
                    .scaleY(1f)
                    .withLayer()
                    .setDuration(233)
                    .start()
            }
            return true
        }

        /**
         * Shakes the icon sideways and announces that the face wasn't recognized.
         */
        fun playFailedFeedback() {
            val amplitude = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 6f, resources.displayMetrics
            )
            ObjectAnimator.ofFloat(
                this, View.TRANSLATION_X,
                0f, amplitude, -amplitude, amplitude * 0.66f, -amplitude * 0.66f,
                amplitude * 0.33f, -amplitude * 0.33f, 0f
            ).apply {
                duration = 450
                start()
            }
            announceForAccessibility(resources.getString(R.string.keyguard_face_failed))
        }

        /**
         * Tints the icon: the error color when the face wasn't recognized, else the accent color.
         *
         * @param forState the state the icon shows
         */
        private fun applyTint(forState: Int) {
            imageTintList = when {
                forState == STATE_FACE_FAILED -> ColorStateList.valueOf(failedColor)
                // No accent color yet: keep the drawable's own color rather than transparent.
                iconColor == 0 -> null
                else -> ColorStateList.valueOf(iconColor)
            }
        }

        /**
         * Returns the (cached) drawable for a state.
         *
         * @param newState one of the STATE_ constants
         * @return the drawable to show
         */
        private fun getIcon(newState: Int): Drawable {
            val iconRes = getIconForState(newState)
            if (!drawableCache.contains(iconRes)) {
                drawableCache.put(iconRes, context.getDrawable(iconRes))
            }
            return drawableCache[iconRes]
        }

        /**
         * Maps a state to its drawable resource.
         *
         * @param state one of the STATE_ constants
         * @return the drawable resource id
         */
        private fun getIconForState(state: Int): Int {
            return when (state) {
                STATE_FACE_SCANNING -> R.drawable.ic_face
                STATE_FACE_FAILED -> R.drawable.ic_face
                STATE_FACE_SUCCESS -> R.drawable.ic_face_unlocked
                else -> throw IllegalArgumentException()
            }
        }
    }

    companion object {
        const val STATE_FACE_SCANNING = 1
        const val STATE_FACE_FAILED = 2
        const val STATE_FACE_SUCCESS = 3
    }
}
