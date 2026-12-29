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

import android.graphics.Bitmap
import android.graphics.Rect

/**
 * The picture for a screenshot that the user takes.
 *
 * @property bitmap the picture, windows that forbid screenshots are black unless the user wants to
 *   see them without a question
 * @property protectedBitmap the same with these windows visible. It may only be used after
 *   [ProtectedScreenshots.confirm]. Null if there is nothing to ask for.
 */
class UserCapture(val bitmap: Bitmap, val protectedBitmap: Bitmap? = null)

interface ImageCapture {

    fun captureDisplay(displayId: Int, crop: Rect? = null): Bitmap?

    /**
     * Takes the picture for a screenshot of the user.
     *
     * @param displayId which display
     * @return the picture, null if that failed
     */
    fun captureForUser(displayId: Int): UserCapture? =
        captureDisplay(displayId)?.let { UserCapture(it) }

    suspend fun captureTask(taskId: Int): Bitmap?
}
