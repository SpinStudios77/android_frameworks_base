/*
 * Copyright (C) 2019 The Android Open Source Project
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
 * limitations under the License
 */

package com.android.systemui.statusbar.phone

import android.annotation.IntDef
import android.content.pm.PackageManager
import android.content.res.Resources
import android.hardware.biometrics.BiometricSourceType
import android.os.Looper
import android.provider.Settings
import com.android.app.tracing.ListenersTracing.forEachTraced
import com.android.app.tracing.coroutines.launchTraced as launch
import com.android.systemui.Dumpable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.dump.DumpManager
import com.android.systemui.keyguard.domain.interactor.KeyguardTransitionInteractor
import com.android.systemui.keyguard.shared.model.KeyguardState
import com.android.systemui.media.controls.domain.pipeline.MediaDataManager
import com.android.systemui.media.controls.shared.model.MediaData
import com.android.systemui.plugins.statusbar.StatusBarStateController
import com.android.systemui.res.R
import com.android.systemui.shade.domain.interactor.ShadeInteractor
import com.android.systemui.statusbar.NotificationLockscreenUserManager
import com.android.systemui.statusbar.StatusBarState
import com.android.systemui.statusbar.notification.stack.StackScrollAlgorithm
import com.android.systemui.statusbar.policy.DevicePostureController
import com.android.systemui.statusbar.policy.DevicePostureController.DEVICE_POSTURE_UNKNOWN
import com.android.systemui.statusbar.policy.DevicePostureController.DevicePostureInt
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.tuner.TunerService
import com.google.common.collect.Sets
import dagger.Lazy
import java.io.PrintWriter
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@SysUISingleton
class KeyguardBypassController
@Inject
constructor(
    @Main resources: Resources,
    packageManager: PackageManager,
    @Application private val applicationScope: CoroutineScope,
    tunerService: TunerService,
    private val statusBarStateController: StatusBarStateController,
    lockscreenUserManager: NotificationLockscreenUserManager,
    private val keyguardStateController: KeyguardStateController,
    private val shadeInteractorLazy: Lazy<ShadeInteractor>,
    devicePostureController: DevicePostureController,
    private val keyguardTransitionInteractor: KeyguardTransitionInteractor,
    dumpManager: DumpManager,
    private val mediaDataManagerLazy: Lazy<MediaDataManager>,
) : Dumpable, StackScrollAlgorithm.BypassController {

    @BypassOverride private val bypassOverride: Int
    private var hasFaceFeature: Boolean
    @DevicePostureInt private val configFaceAuthSupportedPosture: Int
    @DevicePostureInt private var postureState: Int = DEVICE_POSTURE_UNKNOWN
    private var pendingUnlock: PendingUnlock? = null
    private val listeners = Sets.newConcurrentHashSet<OnBypassStateChangedListener>()
    private val faceAuthEnabledChangedCallback =
        object : KeyguardStateController.Callback {
            override fun onFaceEnrolledChanged() = notifyListeners()
        }

    @IntDef(FACE_UNLOCK_BYPASS_NO_OVERRIDE, FACE_UNLOCK_BYPASS_ALWAYS, FACE_UNLOCK_BYPASS_NEVER)
    @Retention(AnnotationRetention.SOURCE)
    private annotation class BypassOverride

    /**
     * Pending unlock info:
     *
     * The pending unlock type which is set if the bypass was blocked when it happened.
     *
     * Whether the pending unlock type is strong biometric or non-strong biometric (i.e. weak or
     * convenience).
     */
    private data class PendingUnlock(
        val pendingUnlockType: BiometricSourceType,
        val isStrongBiometric: Boolean,
    )

    lateinit var unlockController: BiometricUnlockController
    var isPulseExpanding = false

    /** delegates to [bypassEnabled] but conforms to [StackScrollAlgorithm.BypassController] */
    override fun isBypassEnabled() = bypassEnabled

    /** Media pipeline, set by [listenForActiveMediaChange] once SystemUI has started. */
    private var mediaDataManager: MediaDataManager? = null

    /**
     * Whether a media player is active (playing, or paused but not timed out yet), as last seen.
     */
    @Volatile private var hasActiveMedia = false

    /** The [hasActiveMedia] value the bypass listeners were last told about (main thread). */
    private var notifiedActiveMedia = false

    /** Whether the user allows media controls on the lock screen (Show media on lock screen). */
    @Volatile private var mediaOnLockscreenAllowed = true

    /** Whether the lock screen is set to show notifications (Show notifications on lock screen). */
    @Volatile private var lockscreenNotificationsShown = true

    /** The "skip lock screen" face unlock setting (FACE_UNLOCK_DISMISSES_KEYGUARD). */
    private var bypassSetting: Boolean = false
        set(value) {
            field = value
            notifyListeners()
        }

    /**
     * If a recognised face dismisses the lock screen ("skip lock screen") for the current user,
     * also while a media player is showing on it. Drives the unlock decisions ([canBypass],
     * [onBiometricAuthenticated], BiometricUnlockController).
     */
    val faceUnlockDismissesKeyguard: Boolean
        get() {
            val enabled =
                when (bypassOverride) {
                    FACE_UNLOCK_BYPASS_ALWAYS -> true
                    FACE_UNLOCK_BYPASS_NEVER -> false
                    else -> bypassSetting
                }
            return enabled &&
                keyguardStateController.isFaceEnrolledAndEnabled &&
                isPostureAllowedForFaceAuth()
        }

    /**
     * Whether the lock screen uses the bypass layout: notifications collapsed into the icon row,
     * no media player, heads-up notifications shown on the lock screen instead. AOSP ties it to
     * face unlock skipping the lock screen; here it is only used when the lock screen has nothing
     * to show: it isn't set to show notifications, and no media player is active (or allowed) on
     * it. Otherwise the lock screen keeps its normal layout (notification cards, media player)
     * until a recognised face dismisses it, the way a fingerprint does (see
     * [faceUnlockDismissesKeyguard]).
     */
    val bypassEnabled: Boolean
        get() =
            faceUnlockDismissesKeyguard &&
                !lockscreenNotificationsShown &&
                !(isMediaActive() && mediaOnLockscreenAllowed)

    var bouncerShowing: Boolean = false
    var launchingAffordance: Boolean = false
    var qsExpanded = false

    init {
        bypassOverride = resources.getInteger(R.integer.config_face_unlock_bypass_override)
        configFaceAuthSupportedPosture =
            resources.getInteger(R.integer.config_face_auth_supported_posture)
        hasFaceFeature = packageManager.hasSystemFeature(PackageManager.FEATURE_FACE)
        if (hasFaceFeature) {
            if (configFaceAuthSupportedPosture != DEVICE_POSTURE_UNKNOWN) {
                devicePostureController.addCallback { posture ->
                    if (postureState != posture) {
                        postureState = posture
                        notifyListeners()
                    }
                }
            }
            dumpManager.registerNormalDumpable("KeyguardBypassController", this)
            statusBarStateController.addCallback(
                object : StatusBarStateController.StateListener {
                    override fun onStateChanged(newState: Int) {
                        if (newState != StatusBarState.KEYGUARD) {
                            pendingUnlock = null
                        }
                    }
                }
            )
            val dismissByDefault =
                if (
                    resources.getBoolean(
                        com.android.internal.R.bool.config_faceAuthDismissesKeyguard
                    )
                )
                    1
                else 0
            tunerService.addTunable(
                { key, _ -> bypassSetting = tunerService.getValue(key, dismissByDefault) != 0 },
                Settings.Secure.FACE_UNLOCK_DISMISSES_KEYGUARD,
            )
            tunerService.addTunable(
                { key, _ ->
                    lockscreenNotificationsShown = tunerService.getValue(key, 1) != 0
                    notifyListeners()
                },
                Settings.Secure.LOCK_SCREEN_SHOW_NOTIFICATIONS,
            )
            tunerService.addTunable(
                { key, _ ->
                    mediaOnLockscreenAllowed = tunerService.getValue(key, 1) != 0
                    notifyListeners()
                },
                Settings.Secure.MEDIA_CONTROLS_LOCK_SCREEN,
            )
            lockscreenUserManager.addUserChangedListener(
                object : NotificationLockscreenUserManager.UserChangedListener {
                    override fun onUserChanged(userId: Int) {
                        pendingUnlock = null
                    }
                }
            )
        }
    }

    fun listenForQsExpandedChange() =
        applicationScope.launch("listenForQsExpandedChange") {
            shadeInteractorLazy
                .get()
                .qsExpansion
                .map { it > 0f }
                .distinctUntilChanged()
                .collect { isQsExpanded ->
                    val changed = qsExpanded != isQsExpanded
                    qsExpanded = isQsExpanded
                    if (changed && !isQsExpanded) {
                        maybePerformPendingUnlock()
                    }
                }
        }

    /**
     * Follows the media players so that the bypass layout, which has no room for one, isn't used
     * while one is active (see [bypassEnabled]).
     * Called once at startup, after the dependency graph is built: the media pipeline is resolved
     * lazily so this controller doesn't pull it in while being constructed.
     */
    fun listenForActiveMediaChange() {
        if (!hasFaceFeature) {
            return
        }
        val manager = mediaDataManagerLazy.get()
        mediaDataManager = manager

        /** Re-reads whether a player is active and tells the listeners when it changed. */
        fun update() {
            val active = manager.hasActiveMedia()
            hasActiveMedia = active
            if (active != notifiedActiveMedia) {
                notifiedActiveMedia = active
                notifyListeners()
            }
        }
        manager.addListener(
            object : MediaDataManager.Listener {
                /**
                 * A player was added or changed (also when it times out and turns inactive).
                 *
                 * @param key player key  @param oldKey previous key, if it changed
                 * @param data player data  @param immediately whether the UI updates at once
                 */
                override fun onMediaDataLoaded(
                    key: String,
                    oldKey: String?,
                    data: MediaData,
                    immediately: Boolean,
                ) = update()

                /**
                 * A player was removed.
                 *
                 * @param key player key  @param userInitiated whether the user dismissed it
                 */
                override fun onMediaDataRemoved(key: String, userInitiated: Boolean) = update()
            }
        )
        update()
    }

    /**
     * Whether a media player is active. On the main thread it asks the media pipeline directly,
     * so a media UI reacting to a new player before this controller's own listener already sees
     * the normal layout; other threads get the last value seen.
     *
     * @return true while a media player is active
     */
    private fun isMediaActive(): Boolean {
        val manager = mediaDataManager ?: return false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hasActiveMedia = manager.hasActiveMedia()
        }
        return hasActiveMedia
    }

    private fun notifyListeners() =
        listeners.forEachTraced("KeyguardBypassController") {
            it.onBypassStateChanged(bypassEnabled)
        }

    /**
     * Notify that the biometric unlock has happened.
     *
     * @return false if we can not wake and unlock right now
     */
    fun onBiometricAuthenticated(
        biometricSourceType: BiometricSourceType,
        isStrongBiometric: Boolean,
    ): Boolean {
        if (biometricSourceType == BiometricSourceType.FACE && faceUnlockDismissesKeyguard) {
            val can = canBypass()
            if (!can && (isPulseExpanding || qsExpanded)) {
                pendingUnlock = PendingUnlock(biometricSourceType, isStrongBiometric)
            }
            return can
        }
        return true
    }

    fun maybePerformPendingUnlock() {
        if (pendingUnlock != null) {
            if (
                onBiometricAuthenticated(
                    pendingUnlock!!.pendingUnlockType,
                    pendingUnlock!!.isStrongBiometric,
                )
            ) {
                unlockController.startWakeAndUnlock(
                    pendingUnlock!!.pendingUnlockType,
                    pendingUnlock!!.isStrongBiometric,
                )
                pendingUnlock = null
            }
        }
    }

    /** If keyguard can be dismissed because of bypass (a recognised face, right now). */
    fun canBypass(): Boolean {
        if (faceUnlockDismissesKeyguard) {
            return when {
                bouncerShowing -> true
                keyguardTransitionInteractor.getCurrentState() == KeyguardState.ALTERNATE_BOUNCER ->
                    true
                statusBarStateController.state != StatusBarState.KEYGUARD -> false
                launchingAffordance -> false
                isPulseExpanding || qsExpanded -> false
                else -> true
            }
        }
        return false
    }

    fun onStartedGoingToSleep() {
        pendingUnlock = null
    }

    fun isPostureAllowedForFaceAuth(): Boolean {
        return when (configFaceAuthSupportedPosture) {
            DEVICE_POSTURE_UNKNOWN -> true
            else -> (postureState == configFaceAuthSupportedPosture)
        }
    }

    override fun dump(pw: PrintWriter, args: Array<out String>) {
        pw.println("KeyguardBypassController:")
        if (pendingUnlock != null) {
            pw.println("  mPendingUnlock.pendingUnlockType: ${pendingUnlock!!.pendingUnlockType}")
            pw.println("  mPendingUnlock.isStrongBiometric: ${pendingUnlock!!.isStrongBiometric}")
        } else {
            pw.println("  mPendingUnlock: $pendingUnlock")
        }
        pw.println("  bypassEnabled: $bypassEnabled")
        pw.println("  faceUnlockDismissesKeyguard: $faceUnlockDismissesKeyguard")
        pw.println("  lockscreenNotificationsShown: $lockscreenNotificationsShown")
        pw.println("  canBypass: ${canBypass()}")
        pw.println("  bouncerShowing: $bouncerShowing")
        pw.println(
            "  altBouncerShowing:" +
                " ${keyguardTransitionInteractor.getCurrentState() == KeyguardState.ALTERNATE_BOUNCER}"
        )
        pw.println("  isPulseExpanding: $isPulseExpanding")
        pw.println("  launchingAffordance: $launchingAffordance")
        pw.println("  qSExpanded: $qsExpanded")
        pw.println("  hasFaceFeature: $hasFaceFeature")
        pw.println("  postureState: $postureState")
        pw.println("  hasActiveMedia: $hasActiveMedia")
        pw.println("  mediaOnLockscreenAllowed: $mediaOnLockscreenAllowed")
    }

    /** Registers a listener for bypass state changes. */
    fun registerOnBypassStateChangedListener(listener: OnBypassStateChangedListener) {
        val start = listeners.isEmpty()
        listeners.add(listener)
        if (start) {
            keyguardStateController.addCallback(faceAuthEnabledChangedCallback)
        }
    }

    /**
     * Unregisters a listener for bypass state changes, previous registered with
     * [registerOnBypassStateChangedListener]
     */
    fun unregisterOnBypassStateChangedListener(listener: OnBypassStateChangedListener) {
        listeners.remove(listener)
        if (listeners.isEmpty()) {
            keyguardStateController.removeCallback(faceAuthEnabledChangedCallback)
        }
    }

    /** Listener for bypass state change events. */
    interface OnBypassStateChangedListener {
        /** Invoked when bypass becomes enabled or disabled. */
        fun onBypassStateChanged(isEnabled: Boolean)
    }

    companion object {
        private const val FACE_UNLOCK_BYPASS_NO_OVERRIDE = 0
        private const val FACE_UNLOCK_BYPASS_ALWAYS = 1
        private const val FACE_UNLOCK_BYPASS_NEVER = 2
    }
}
