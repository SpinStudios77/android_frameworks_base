/*
 * Copyright (C) 2023 The Android Open Source Project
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

import android.content.Context
import android.os.UserHandle
import com.android.systemui.bouncer.shared.constants.PinBouncerConstants
import com.android.systemui.res.R
import lineageos.providers.LineageSettings
import kotlin.random.Random

class PinShapeAdapter {
    private val context: Context
    var shapes: MutableList<Int> = ArrayList()
    val random = Random(System.currentTimeMillis())

    constructor(context: Context) {
        this.context = context
        val availableShapes = context.resources.obtainTypedArray(PinBouncerConstants.pinShapes)

        for (i in 0 until availableShapes.length()) {
            val shape = availableShapes.getResourceId(i, 0)
            shapes.add(shape)
        }

        shapes.shuffle()
        availableShapes.recycle()
    }

    /**
     * The picture for a digit that was entered.
     *
     * @param pos position of the digit
     * @return a round dot if the user wants that, otherwise one of the shapes
     */
    fun getShape(pos: Int): Int {
        return if (useRoundDots()) R.drawable.pin_dot_round_avd else shapes[pos.mod(shapes.size)]
    }

    /** @return whether the current user has chosen round dots in the settings of the screen lock */
    private fun useRoundDots(): Boolean =
        LineageSettings.System.getIntForUser(
            context.contentResolver,
            LineageSettings.System.LOCKSCREEN_PIN_ROUND_DOTS,
            0,
            UserHandle.USER_CURRENT,
        ) == 1
}
