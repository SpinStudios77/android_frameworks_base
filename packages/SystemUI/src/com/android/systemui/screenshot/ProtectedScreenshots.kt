/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.screenshot

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.util.Log
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import java.util.concurrent.Executor
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import lineageos.providers.LineageSettings

private const val TAG = "ProtectedScreenshots"

/**
 * What the user has decided about their own screenshots of windows that forbid them
 * (FLAG_SECURE), and the question for the screen lock before such a screenshot is saved.
 */
@SysUISingleton
class ProtectedScreenshots
@Inject
constructor(
    private val context: Context,
    private val keyguardManager: KeyguardManager,
    @Main private val mainExecutor: Executor,
) {
    /** What happens with windows that forbid screenshots. */
    enum class Mode {
        /** they are black */
        HIDE,
        /** they are visible */
        SHOW,
        /** they are visible after the user has entered the screen lock */
        ASK,
    }

    private var question: CancellationSignal? = null

    /** Whether the question for the screen lock is on the screen. */
    val isAsking: Boolean
        get() = question != null

    /**
     * Without a screen lock, anyone with the phone in their hands could switch this on, so it
     * counts as off then. The same goes for a locked phone.
     *
     * @return what the current user wants
     */
    fun mode(): Mode {
        val user = ActivityManager.getCurrentUser()
        return when {
            !isOn(LineageSettings.Secure.SCREENSHOT_SECURE_WINDOWS, user) -> Mode.HIDE
            !keyguardManager.isDeviceSecure(user) || keyguardManager.isDeviceLocked(user) ->
                Mode.HIDE
            isOn(LineageSettings.Secure.SCREENSHOT_SECURE_WINDOWS_ASK, user) -> Mode.ASK
            else -> Mode.SHOW
        }
    }

    /**
     * Asks for the PIN, pattern or password. Fingerprint and face are not enough here.
     *
     * @return whether the user has entered it, false if they cancelled or the question was closed
     */
    suspend fun confirm(): Boolean = suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        fun finish(confirmed: Boolean) {
            question = null
            if (continuation.isActive) continuation.resume(confirmed)
        }
        val callback =
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) =
                    finish(true)

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    Log.i(TAG, "Not confirmed: $errorCode $errString")
                    finish(false)
                }
            }
        question = signal
        continuation.invokeOnCancellation { signal.cancel() }
        try {
            BiometricPrompt.Builder(context)
                .setTitle(context.getText(com.android.internal.R.string.global_action_screenshot))
                .setUseDefaultSubtitle()
                .setAllowedAuthenticators(Authenticators.DEVICE_CREDENTIAL)
                .setAllowBackgroundAuthentication(true)
                .build()
                .authenticateUser(signal, mainExecutor, callback, ActivityManager.getCurrentUser())
        } catch (e: RuntimeException) {
            Log.e(TAG, "Cannot ask for the screen lock", e)
            finish(false)
        }
    }

    /** Closes the question, which counts as a no. */
    fun cancel() {
        question?.cancel()
    }

    /**
     * @param name a switch in LineageSettings.Secure
     * @param user whose switch
     * @return whether it is on
     */
    private fun isOn(name: String, user: Int): Boolean =
        LineageSettings.Secure.getIntForUser(context.contentResolver, name, 0, user) == 1
}
