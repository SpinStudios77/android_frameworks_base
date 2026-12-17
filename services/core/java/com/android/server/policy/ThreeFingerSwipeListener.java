/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.policy;

import android.content.Context;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.util.Slog;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.InputEventReceiver;
import android.view.InputMonitor;
import android.view.MotionEvent;

/**
 * Recognises a swipe down with three fingers on the touchscreen of the default display and runs a
 * callback (the policy takes a screenshot with it).
 *
 * It watches the touches through a gesture monitor: a spy window that sees every touch without
 * taking it away from the app below. Once the swipe is recognised the monitor pilfers the
 * pointers, so the app gets a cancel instead of the rest of the swipe. The monitor only exists
 * while the feature is enabled, so it costs nothing when the setting is off.
 */
final class ThreeFingerSwipeListener {
    private static final String TAG = "ThreeFingerSwipe";

    /** Number of fingers of the gesture. */
    private static final int FINGERS = 3;
    /** Longest time between the first and the third finger landing, in ms. */
    private static final long MAX_FINGER_DOWN_SPREAD_MS = 400;
    /** Longest time from the third finger landing to the end of the swipe, in ms. */
    private static final long MAX_SWIPE_DURATION_MS = 1000;
    /** Distance every finger has to travel downwards, in dp. */
    private static final float SWIPE_DISTANCE_DP = 80f;

    private final Context mContext;
    private final Handler mHandler;
    private final Runnable mOnSwipe;
    private final float mSwipeDistancePx;

    private final int[] mPointerIds = new int[FINGERS];
    private final float[] mStartX = new float[FINGERS];
    private final float[] mStartY = new float[FINGERS];

    private InputMonitor mInputMonitor;
    private InputEventReceiver mInputEventReceiver;
    private long mFirstDownTime;
    private long mTrackingStartTime;
    private boolean mTracking;
    private boolean mFired;

    /**
     * Creates the listener, disabled.
     *
     * @param context system context, used for the input manager and the display density
     * @param handler handler whose thread receives the touch events and runs the callback;
     *                {@link #setEnabled} must be called on that thread too
     * @param onSwipe what to run when a three-finger swipe down is recognised
     */
    ThreeFingerSwipeListener(Context context, Handler handler, Runnable onSwipe) {
        mContext = context;
        mHandler = handler;
        mOnSwipe = onSwipe;
        mSwipeDistancePx = SWIPE_DISTANCE_DP * context.getResources().getDisplayMetrics().density;
    }

    /**
     * Starts or stops watching the touchscreen. Must run on the handler's thread.
     *
     * @param enabled true to create the gesture monitor, false to remove it
     */
    void setEnabled(boolean enabled) {
        if (enabled == (mInputMonitor != null)) {
            return;
        }
        if (!enabled) {
            mInputEventReceiver.dispose();
            mInputEventReceiver = null;
            mInputMonitor.dispose();
            mInputMonitor = null;
            mTracking = false;
            return;
        }
        try {
            mInputMonitor = mContext.getSystemService(InputManager.class)
                    .monitorGestureInput(TAG, Display.DEFAULT_DISPLAY);
        } catch (RuntimeException e) {
            Slog.w(TAG, "Could not monitor the touchscreen", e);
            return;
        }
        mInputEventReceiver = new InputEventReceiver(mInputMonitor.getInputChannel(),
                mHandler.getLooper()) {
            /**
             * Passes touch events to the gesture recogniser and always hands them back unhandled,
             * since a monitor never consumes events.
             *
             * @param event the input event from the monitor
             */
            @Override
            public void onInputEvent(InputEvent event) {
                try {
                    if (event instanceof MotionEvent) {
                        onMotionEvent((MotionEvent) event);
                    }
                } finally {
                    finishInputEvent(event, false);
                }
            }
        };
    }

    /**
     * Follows the touch stream. A gesture starts when the third finger lands at most
     * {@link #MAX_FINGER_DOWN_SPREAD_MS} after the first one, and ends when a finger leaves, a
     * fourth one lands, or the swipe takes too long. The callback fires at most once per stream.
     *
     * @param event a motion event from the gesture monitor
     */
    private void onMotionEvent(MotionEvent event) {
        if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) {
            return;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mFirstDownTime = event.getEventTime();
                mTracking = false;
                mFired = false;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                mTracking = false;
                if (!mFired && event.getPointerCount() == FINGERS
                        && event.getEventTime() - mFirstDownTime <= MAX_FINGER_DOWN_SPREAD_MS) {
                    for (int i = 0; i < FINGERS; i++) {
                        mPointerIds[i] = event.getPointerId(i);
                        mStartX[i] = event.getX(i);
                        mStartY[i] = event.getY(i);
                    }
                    mTrackingStartTime = event.getEventTime();
                    mTracking = true;
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (mTracking) {
                    checkSwipe(event);
                }
                break;
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mTracking = false;
                break;
            default:
                break;
        }
    }

    /**
     * Fires the callback once all three fingers have moved down by the swipe distance, each more
     * down than sideways. Stops tracking when the time is up or a finger went missing.
     *
     * @param event a move event while three fingers are tracked
     */
    private void checkSwipe(MotionEvent event) {
        if (event.getEventTime() - mTrackingStartTime > MAX_SWIPE_DURATION_MS
                || event.getPointerCount() != FINGERS) {
            mTracking = false;
            return;
        }
        for (int i = 0; i < FINGERS; i++) {
            final int index = event.findPointerIndex(mPointerIds[i]);
            if (index < 0) {
                mTracking = false;
                return;
            }
            final float dy = event.getY(index) - mStartY[i];
            final float dx = Math.abs(event.getX(index) - mStartX[i]);
            if (dy < mSwipeDistancePx || dx > dy) {
                return;
            }
        }
        mTracking = false;
        mFired = true;
        try {
            mInputMonitor.pilferPointers();
        } catch (RuntimeException e) {
            Slog.w(TAG, "Could not take the touches from the app", e);
        }
        mOnSwipe.run();
    }
}
