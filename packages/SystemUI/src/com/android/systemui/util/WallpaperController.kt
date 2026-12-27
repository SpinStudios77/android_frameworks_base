/*
 * Copyright (C) 2021 The Android Open Source Project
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

package com.android.systemui.util

import android.app.WallpaperManager
import android.util.Log
import android.view.View
import androidx.core.view.doOnAttach
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.util.settings.SecureSettings
import com.android.systemui.wallpapers.data.repository.WallpaperRepository
import javax.inject.Inject
import kotlin.math.max

private const val TAG = "WallpaperController"

/** Settings.Secure key owned by the launcher's "Wallpaper motion" switch (1 = on, 0 = off). */
private const val WALLPAPER_MOTION_SETTING = "launcher_wallpaper_motion"

/**
 * Controller for wallpaper-related logic.
 *
 * Note: New logic should be added to [WallpaperRepository], not this class.
 */
@SysUISingleton
class WallpaperController
@Inject
constructor(
    private val wallpaperManager: WallpaperManager,
    private val wallpaperRepository: WallpaperRepository,
    private val secureSettings: SecureSettings,
) {

    var rootView: View? = null
        set(value) {
            field = value
            wallpaperRepository.rootView = value
            // After a start, the home screen isn't there yet to ask for the right size
            value?.doOnAttach { setNotificationShadeZoom(0f) }
        }

    private var notificationShadeZoomOut: Float = 0f
    private var unfoldTransitionZoomOut: Float = 0f

    private val shouldUseDefaultUnfoldTransition: Boolean
        get() = wallpaperRepository.wallpaperInfo.value?.shouldUseDefaultUnfoldTransition() ?: true

    /**
     * Zooms the wallpaper out while the notification shade opens.
     *
     * @param zoomOut zoom amount from 0 (none) to 1 (full); always 1 while the launcher's
     *   "Wallpaper motion" switch is off. 0 is the enlarged wallpaper that it normally zooms out
     *   from, 1 its real size, as the launcher asks for then.
     */
    fun setNotificationShadeZoom(zoomOut: Float) {
        notificationShadeZoomOut = if (isWallpaperMotionEnabled()) zoomOut else 1f
        updateZoom()
    }

    /**
     * @return false when the user turned off wallpaper motion in the launcher settings; true when
     *   it is on or was never set.
     */
    private fun isWallpaperMotionEnabled(): Boolean =
        secureSettings.getInt(WALLPAPER_MOTION_SETTING, 1) != 0

    fun setUnfoldTransitionZoom(zoomOut: Float) {
        if (shouldUseDefaultUnfoldTransition) {
            unfoldTransitionZoomOut = zoomOut
            updateZoom()
        }
    }

    private fun updateZoom() {
        setWallpaperZoom(max(notificationShadeZoomOut, unfoldTransitionZoomOut))
    }

    private fun setWallpaperZoom(zoomOut: Float) {
        try {
            rootView?.let { root ->
                if (root.isAttachedToWindow && root.windowToken != null) {
                    wallpaperManager.setWallpaperZoomOut(root.windowToken, zoomOut)
                } else {
                    Log.i(TAG, "Won't set zoom. Window not attached $root")
                }
            }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Can't set zoom. Window is gone: ${rootView?.windowToken}", e)
        }
    }
}
