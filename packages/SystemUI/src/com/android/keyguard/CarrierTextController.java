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

package com.android.keyguard;

import android.hardware.biometrics.BiometricSourceType;

import com.android.systemui.util.ViewController;

import javax.inject.Inject;

/**
 * Controller for {@link CarrierText}.
 */
public class CarrierTextController extends ViewController<CarrierText> {
    private final CarrierTextManager mCarrierTextManager;
    private final KeyguardUpdateMonitor mKeyguardUpdateMonitor;
    /** Whether the device is awake, i.e. the text may scroll if it is too long. */
    private boolean mAwake;
    private final KeyguardUpdateMonitorCallback mFaceScanCallback =
            new KeyguardUpdateMonitorCallback() {
                @Override
                public void onBiometricRunningStateChanged(
                        boolean running, BiometricSourceType biometricSourceType) {
                    if (biometricSourceType == BiometricSourceType.FACE) updateMarquee();
                }
            };
    private final CarrierTextManager.CarrierTextCallback mCarrierTextCallback =
            new CarrierTextManager.CarrierTextCallback() {
                @Override
                public void updateCarrierInfo(CarrierTextManager.CarrierTextCallbackInfo info) {
                    mView.setText(info.carrierText);
                }

                @Override
                public void startedGoingToSleep() {
                    mAwake = false;
                    updateMarquee();
                }

                @Override
                public void finishedWakingUp() {
                    mAwake = true;
                    updateMarquee();
                }
            };

    @Inject
    public CarrierTextController(CarrierText view,
            CarrierTextManager.Builder carrierTextManagerBuilder,
            KeyguardUpdateMonitor keyguardUpdateMonitor) {
        super(view);

        mCarrierTextManager = carrierTextManagerBuilder
                .setShowAirplaneMode(mView.getShowAirplaneMode())
                .setShowMissingSim(mView.getShowMissingSim())
                .setDebugLocationString(mView.getDebugLocation())
                .build();
        mKeyguardUpdateMonitor = keyguardUpdateMonitor;
    }

    @Override
    protected void onInit() {
        super.onInit();
        mAwake = mKeyguardUpdateMonitor.isDeviceInteractive();
        updateMarquee();
    }

    /**
     * Scrolls the text (if it is too long) while the device is awake, but not during a face scan:
     * the scrolling redraws the lock screen for every display frame, which takes most of a CPU away
     * from the software face unlock.
     */
    private void updateMarquee() {
        mView.setSelected(mAwake && !mKeyguardUpdateMonitor.isFaceAuthOrDetectionRunning());
    }

    @Override
    protected void onViewAttached() {
        mCarrierTextManager.setListening(mCarrierTextCallback);
        mKeyguardUpdateMonitor.registerCallback(mFaceScanCallback);
    }

    @Override
    protected void onViewDetached() {
        mCarrierTextManager.setListening(null);
        mKeyguardUpdateMonitor.removeCallback(mFaceScanCallback);
    }
}
