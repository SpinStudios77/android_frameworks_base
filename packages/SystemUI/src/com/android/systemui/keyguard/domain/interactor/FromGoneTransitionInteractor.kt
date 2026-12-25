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
 * limitations under the License
 */

package com.android.systemui.keyguard.domain.interactor

import android.animation.ValueAnimator
import com.android.app.animation.Interpolators
import com.android.app.tracing.coroutines.launchTraced as launch
import com.android.systemui.communal.domain.interactor.CommunalSceneInteractor
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.keyguard.KeyguardWmStateRefactor
import com.android.systemui.keyguard.data.repository.KeyguardTransitionRepository
import com.android.systemui.keyguard.shared.model.KeyguardState
import com.android.systemui.keyguard.shared.model.TransitionModeOnCanceled
import com.android.systemui.power.domain.interactor.PowerInteractor
import com.android.systemui.scene.shared.flag.SceneContainerFlag
import com.android.systemui.util.kotlin.sample
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

@SysUISingleton
class FromGoneTransitionInteractor
@Inject
constructor(
    override val transitionRepository: KeyguardTransitionRepository,
    override val internalTransitionInteractor: InternalKeyguardTransitionInteractor,
    transitionInteractor: KeyguardTransitionInteractor,
    @Background private val scope: CoroutineScope,
    @Background bgDispatcher: CoroutineDispatcher,
    @Main mainDispatcher: CoroutineDispatcher,
    keyguardInteractor: KeyguardInteractor,
    powerInteractor: PowerInteractor,
    private val communalSceneInteractor: CommunalSceneInteractor,
    keyguardOcclusionInteractor: KeyguardOcclusionInteractor,
    private val keyguardShowWhileAwakeInteractor: KeyguardShowWhileAwakeInteractor,
) :
    TransitionInteractor(
        fromState = KeyguardState.GONE,
        transitionInteractor = transitionInteractor,
        mainDispatcher = mainDispatcher,
        bgDispatcher = bgDispatcher,
        powerInteractor = powerInteractor,
        keyguardOcclusionInteractor = keyguardOcclusionInteractor,
        keyguardInteractor = keyguardInteractor,
    ) {

    override fun start() {
        // KeyguardState.GONE does not exist with SceneContainerFlag enabled
        if (SceneContainerFlag.isEnabled) return
        listenForGoneToAodOrDozing()
        listenForGoneToDreaming()
        listenForGoneToLockscreenOrHubOrOccluded()
        listenForGoneToOccluded()
        listenForKeyguardNoLongerGoingAway()
    }

    fun showKeyguard() {
        scope.launch("$TAG#showKeyguard") {
            startTransitionTo(KeyguardState.LOCKSCREEN, ownerReason = "showKeyguard()")
        }
    }

    /**
     * A special case supported on foldables, where folding the device may put the device on an
     * unlocked lockscreen, but if an occluding app is already showing (like a active phone call),
     * then go directly to OCCLUDED.
     */
    private fun listenForGoneToOccluded() {
        scope.launch("$TAG#listenForGoneToOccluded") {
            keyguardInteractor.showDismissibleKeyguard.filterRelevantKeyguardState().collect {
                if (keyguardInteractor.isKeyguardOccluded.value) {
                    startTransitionTo(
                        KeyguardState.OCCLUDED,
                        ownerReason = "Dismissible keyguard with occlusion",
                    )
                }
            }
        }
    }

    // Primarily for when the user chooses to lock down the device
    private fun listenForGoneToLockscreenOrHubOrOccluded() {
        if (KeyguardWmStateRefactor.isEnabled) {
            scope.launch {
                keyguardShowWhileAwakeInteractor.showWhileAwakeEvents
                    .filterRelevantKeyguardState()
                    .sample(communalSceneInteractor.isIdleOnCommunalNotEditMode, ::Pair)
                    .collect { (lockReason, idleOnCommunal) ->
                        val to =
                            if (idleOnCommunal) {
                                KeyguardState.GLANCEABLE_HUB
                            } else {
                                KeyguardState.LOCKSCREEN
                            }
                        startTransitionTo(to, ownerReason = "lockWhileAwake: $lockReason")
                    }
            }
        } else {
            scope.launch("$TAG#listenForGoneToLockscreenOrHubOrOccluded") {
                keyguardInteractor.isKeyguardShowing
                    .filterRelevantKeyguardStateAnd { isKeyguardShowing -> isKeyguardShowing }
                    .sample(communalSceneInteractor.isIdleOnCommunalNotEditMode, ::Pair)
                    .collect { (_, isIdleOnCommunal) ->
                        val to =
                            if (isIdleOnCommunal) {
                                KeyguardState.GLANCEABLE_HUB
                            } else if (keyguardInteractor.isKeyguardOccluded.value) {
                                KeyguardState.OCCLUDED
                            } else {
                                KeyguardState.LOCKSCREEN
                            }
                        startTransitionTo(
                            to,
                            ownerReason = "keyguard interactor says keyguard is showing",
                        )
                    }
            }
        }
    }

    /**
     * The keyguard starts going away while the finger is still swiping it up, and this starts the
     * transition to GONE. If the swipe ends too early, the keyguard stays. It has been showing all
     * the time then, so [listenForGoneToLockscreenOrHubOrOccluded] doesn't notice, and everything
     * on the keyguard would stay invisible until the next swipe. So go back to where the swipe
     * started as soon as the keyguard is no longer going away.
     */
    private fun listenForKeyguardNoLongerGoingAway() {
        if (KeyguardWmStateRefactor.isEnabled) return
        scope.launch("$TAG#listenForKeyguardNoLongerGoingAway") {
            keyguardInteractor.isKeyguardGoingAway.collectLatest { isKeyguardGoingAway ->
                if (isKeyguardGoingAway || !isKeyguardStaying()) return@collectLatest

                // After a very short swipe the transition to GONE may not even have started yet.
                withTimeoutOrNull(GONE_START_TIMEOUT) {
                    transitionInteractor.startedKeyguardTransitionStep.first {
                        inOrTransitioningToRelevantKeyguardState()
                    }
                }

                if (inOrTransitioningToRelevantKeyguardState() && isKeyguardStaying()) {
                    startTransitionTo(
                        if (keyguardInteractor.isKeyguardOccluded.value) {
                            KeyguardState.OCCLUDED
                        } else {
                            KeyguardState.LOCKSCREEN
                        },
                        modeOnCanceled = TransitionModeOnCanceled.REVERSE,
                        ownerReason = "keyguard is no longer going away",
                    )
                }
            }
        }
    }

    /**
     * Whether a keyguard that has just stopped going away is still there. When the device gets
     * unlocked, it stops showing before it stops going away. When the device goes to sleep,
     * [listenForGoneToAodOrDozing] takes care of the transition.
     *
     * @return true if the keyguard is showing and the device is awake
     */
    private fun isKeyguardStaying(): Boolean {
        return keyguardInteractor.isKeyguardShowing.value &&
            powerInteractor.detailedWakefulness.value.isAwake()
    }

    private fun listenForGoneToDreaming() {
        scope.launch("$TAG#listenForGoneToDreaming") {
            keyguardInteractor.isDreaming
                .filterRelevantKeyguardStateAnd { isDreaming -> isDreaming }
                .collect { startTransitionTo(KeyguardState.DREAMING) }
        }
    }

    private fun listenForGoneToAodOrDozing() {
        scope.launch("$TAG#listenForGoneToAodOrDozing") {
            listenForSleepTransition(
                modeOnCanceledFromStartedStep = { TransitionModeOnCanceled.RESET }
            )
        }
    }

    override fun getDefaultAnimatorForTransitionsToState(toState: KeyguardState): ValueAnimator {
        return ValueAnimator().apply {
            interpolator = Interpolators.LINEAR
            duration =
                when (toState) {
                    KeyguardState.AOD -> TO_AOD_DURATION
                    KeyguardState.DOZING -> TO_DOZING_DURATION
                    KeyguardState.DREAMING -> TO_DREAMING_DURATION
                    KeyguardState.LOCKSCREEN -> TO_LOCKSCREEN_DURATION
                    KeyguardState.GLANCEABLE_HUB -> TO_GLANCEABLE_HUB_DURATION
                    KeyguardState.OCCLUDED -> TO_OCCLUDED_DURATION
                    else -> DEFAULT_DURATION
                }.inWholeMilliseconds
        }
    }

    companion object {
        private const val TAG = "FromGoneTransitionInteractor"
        private val DEFAULT_DURATION = 500.milliseconds

        /** How long to wait for a transition to GONE that has been requested, but not started. */
        private val GONE_START_TIMEOUT = 500.milliseconds
        val TO_AOD_DURATION = 1300.milliseconds
        val TO_DOZING_DURATION = 933.milliseconds
        val TO_DREAMING_DURATION = 933.milliseconds
        val TO_LOCKSCREEN_DURATION = DEFAULT_DURATION
        val TO_GLANCEABLE_HUB_DURATION = DEFAULT_DURATION
        val TO_OCCLUDED_DURATION = 100.milliseconds
    }
}
