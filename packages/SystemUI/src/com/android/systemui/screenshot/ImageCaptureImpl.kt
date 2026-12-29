/*
 * Copyright (C) 2022 The Android Open Source Project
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

package com.android.systemui.screenshot

import android.app.IActivityTaskManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.IWindowManager
import android.window.ScreenCapture.ScreenCaptureParams
import android.window.ScreenCaptureInternal
import android.window.ScreenCaptureInternal.CaptureArgs
import android.window.TaskSnapshotManager
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

private const val TAG = "ImageCaptureImpl"

@SysUISingleton
open class ImageCaptureImpl
@Inject
constructor(
    private val protectedScreenshots: ProtectedScreenshots,
    private val windowManager: IWindowManager,
    private val atmService: IActivityTaskManager,
    @Background private val bgContext: CoroutineDispatcher,
) : ImageCapture {

    override fun captureDisplay(displayId: Int, crop: Rect?): Bitmap? =
        capture(displayId, crop, protectedScreenshots.mode() == ProtectedScreenshots.Mode.SHOW)
            ?.asBitmap()

    override fun captureForUser(displayId: Int): UserCapture? {
        val mode = protectedScreenshots.mode()
        val buffer =
            capture(displayId, null, mode != ProtectedScreenshots.Mode.HIDE) ?: return null
        val picture = buffer.asBitmap() ?: return null
        if (mode != ProtectedScreenshots.Mode.ASK || !buffer.containsSecureLayers()) {
            return UserCapture(picture)
        }
        val redacted = capture(displayId, null, false)?.asBitmap() ?: return null
        return UserCapture(redacted, picture)
    }

    /**
     * @param displayId which display
     * @param crop part of the display, null for all of it
     * @param showProtected whether windows with FLAG_SECURE are visible. DRM-protected videos stay
     *   black in any case.
     * @return the picture, null if that failed
     */
    private fun capture(displayId: Int, crop: Rect?, showProtected: Boolean) =
        ScreenCaptureInternal.createSyncCaptureListener().let { listener ->
            val captureArgs =
                CaptureArgs.Builder()
                    .setSourceCrop(crop)
                    .setSecureContentPolicy(
                        if (showProtected) ScreenCaptureParams.SECURE_CONTENT_POLICY_CAPTURE
                        else ScreenCaptureParams.SECURE_CONTENT_POLICY_REDACT
                    )
                    .build()
            windowManager.captureDisplay(displayId, captureArgs, listener)
            listener.getBuffer()
        }

    override suspend fun captureTask(taskId: Int): Bitmap? {
        val snapshot =
            withContext(bgContext) {
                if (com.android.window.flags.Flags.reduceTaskSnapshotMemoryUsage()) {
                    TaskSnapshotManager.getInstance()
                        .takeTaskSnapshot(taskId, false /* updateCache */)
                } else {
                    atmService.takeTaskSnapshot(taskId, false /* updateCache */)
                }
            } ?: return null
        if (com.android.window.flags.Flags.reduceTaskSnapshotMemoryUsage()) {
            return snapshot.wrapToBitmap()
        } else {
            return Bitmap.wrapHardwareBuffer(snapshot.hardwareBuffer, snapshot.colorSpace)
        }
    }
}
