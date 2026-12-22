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
 *
 */

package com.android.systemui.keyguard.ui.preview

import android.app.IActivityManager
import android.app.IProcessObserver
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.ArrayMap
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.android.app.tracing.traceSection
import com.android.systemui.Flags
import com.android.app.tracing.coroutines.launchTraced as launch
import com.android.app.tracing.coroutines.runBlockingTraced as runBlocking
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.keyguard.shared.model.ClockSizeSetting
import com.android.systemui.shared.keyguard.shared.model.KeyguardQuickAffordanceSlots.SLOT_ID_BOTTOM_START
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.CLOCK_SIZE_DYNAMIC
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.CLOCK_SIZE_SMALL
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.KEY_CLOCK_SIZE
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.KEY_HIDE_SMART_SPACE
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.KEY_INITIALLY_SELECTED_SLOT_ID
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.KEY_QUICK_AFFORDANCE_ID
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.KEY_SLOT_ID
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.MESSAGE_ID_DEFAULT_PREVIEW
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.MESSAGE_ID_HIDE_SMART_SPACE
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.MESSAGE_ID_PREVIEW_CLOCK_SIZE
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.MESSAGE_ID_PREVIEW_QUICK_AFFORDANCE_SELECTED
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.MESSAGE_ID_SLOT_SELECTED
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.MESSAGE_ID_START_CUSTOMIZING_QUICK_AFFORDANCES
import com.android.systemui.util.kotlin.logD
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

@SysUISingleton
class KeyguardRemotePreviewManager
@Inject
constructor(
    private val previewFactory: KeyguardPreviewFactory,
    @Application private val applicationScope: CoroutineScope,
    @Main private val mainDispatcher: CoroutineDispatcher,
    @Background private val backgroundHandler: Handler,
    private val activityManager: IActivityManager,
) {
    private val activePreviews: ArrayMap<Pair<IBinder?, Int>, PreviewLifecycleObserver> =
        ArrayMap<Pair<IBinder?, Int>, PreviewLifecycleObserver>()

    /** The process that requested each active preview. Also guards the observer registration. */
    private val previewPids = ArrayMap<PreviewLifecycleObserver, Int>()

    /**
     * Destroys the previews of processes that die, e.g. because the user swiped the app away or the
     * system needed memory. Such a process can't send its cleanup message, and the death of its
     * host token doesn't tell either: that is an input token, which lives in system_server. The
     * preview's full-screen buffers were kept until SystemUI restarted.
     */
    private val processObserver =
        object : IProcessObserver.Stub() {
            override fun onProcessDied(pid: Int, uid: Int) {
                backgroundHandler.post { destroyPreviewsOf(pid) }
            }

            override fun onProcessStarted(
                pid: Int,
                processUid: Int,
                packageUid: Int,
                packageName: String?,
                processName: String?,
            ) {}

            override fun onForegroundActivitiesChanged(
                pid: Int,
                uid: Int,
                foregroundActivities: Boolean,
            ) {}

            override fun onForegroundServicesChanged(pid: Int, uid: Int, serviceTypes: Int) {}
        }

    /**
     * Renders a preview of the lock screen for another process.
     *
     * @param request the options sent by that process
     * @param callingPid its process id; the preview is destroyed when the process dies
     * @return the surface package and the callback of the preview, or null if there is none
     */
    fun preview(request: Bundle?, callingPid: Int): Bundle? {
        if (request == null) {
            return null
        }

        var observer: PreviewLifecycleObserver? = null
        return try {
            val preview = if (Flags.doNotUseRunBlocking()) {
                traceSection("$TAG#previewRepositoryFactory.create") {
                    previewFactory.create(request)
                }
            } else {
                runBlocking("$TAG#previewRepositoryFactory.create", mainDispatcher) {
                    previewFactory.create(request)
                }
            }

            observer =
                PreviewLifecycleObserver(
                    applicationScope,
                    mainDispatcher,
                    preview,
                    ::destroyObserver,
                )

            logD(TAG) { "Created observer $observer" }

            // Destroy any previous renderer associated with this token.
            activePreviews[preview.id]?.let { destroyObserver(it) }
            activePreviews[preview.id] = observer
            watchProcess(observer, callingPid)
            preview.renderer.render()
            preview.repository.hostToken?.linkToDeath(observer, 0)
            val result = Bundle()
            result.putParcelable(KEY_PREVIEW_SURFACE_PACKAGE, preview.renderer.surfacePackage)
            val messenger = Messenger(Handler(backgroundHandler.looper, observer))
            // NOTE: The process on the other side can retain messenger indefinitely.
            // (e.g. GC might not trigger and cleanup the reference)
            val msg = Message.obtain()
            msg.replyTo = messenger
            result.putParcelable(KEY_PREVIEW_CALLBACK, msg)
            result
        } catch (e: Exception) {
            Log.e(TAG, "Unable to generate preview", e)
            observer?.let { destroyObserver(it) }
            null
        }
    }

    /**
     * Remembers which process requested a preview, and starts watching for processes that die.
     *
     * @param observer the observer of the preview
     * @param pid the process that requested it
     */
    private fun watchProcess(observer: PreviewLifecycleObserver, pid: Int) {
        synchronized(previewPids) {
            if (previewPids.isEmpty()) {
                try {
                    activityManager.registerProcessObserver(processObserver)
                } catch (e: RemoteException) {
                    Log.e(TAG, "Unable to watch for processes that die", e)
                }
            }
            previewPids[observer] = pid
        }
    }

    /**
     * Forgets a preview, and stops watching processes after the last one.
     *
     * @param observer the observer of the preview
     */
    private fun unwatchProcess(observer: PreviewLifecycleObserver) {
        synchronized(previewPids) {
            if (previewPids.remove(observer) != null && previewPids.isEmpty()) {
                try {
                    activityManager.unregisterProcessObserver(processObserver)
                } catch (e: RemoteException) {
                    Log.e(TAG, "Unable to stop watching for processes that die", e)
                }
            }
        }
    }

    /**
     * Destroys all previews requested by a process.
     *
     * @param pid the process
     */
    private fun destroyPreviewsOf(pid: Int) {
        val observers = synchronized(previewPids) { previewPids.filterValues { it == pid }.keys }
        observers.forEach { destroyObserver(it) }
    }

    /**
     * Destroys a preview, unless that has been done already.
     *
     * @param observer the observer of the preview
     */
    private fun destroyObserver(observer: PreviewLifecycleObserver) {
        unwatchProcess(observer)
        observer.onDestroy()?.let { identifier ->
            if (activePreviews[identifier] === observer) {
                activePreviews.remove(identifier)
            }
        }
    }

    companion object {
        internal const val TAG = "KeyguardRemotePreviewManager"
        @VisibleForTesting const val KEY_PREVIEW_SURFACE_PACKAGE = "surface_package"
        @VisibleForTesting const val KEY_PREVIEW_CALLBACK = "callback"
    }
}

/**
 * Handles messages from the other process and handles cleanup.
 *
 * NOTE: The other process might hold on to reference of this class indefinitely. It's entirely
 * possible that GC won't trigger and we'll leak this for all times even if [onDestroy] was called.
 * This helps make sure no non-Singleton objects are retained beyond destruction to prevent leaks.
 */
@VisibleForTesting(VisibleForTesting.PRIVATE)
class PreviewLifecycleObserver(
    private val scope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher,
    private val preview: KeyguardPreview,
    onDestroy: (PreviewLifecycleObserver) -> Unit,
) : Handler.Callback, IBinder.DeathRecipient {

    private var isDestroyedOrDestroying = false
    // These two are null after destruction
    private val repository = preview.repository
    @VisibleForTesting var renderer: KeyguardPreviewRenderer? = preview.renderer
    @VisibleForTesting var onDestroy: ((PreviewLifecycleObserver) -> Unit)? = onDestroy

    override fun handleMessage(message: Message): Boolean {
        if (isDestroyedOrDestroying) {
            return true
        }

        if (renderer == null || onDestroy == null) {
            Log.wtf(TAG, "Renderer/onDestroy should not be null.")
            return true
        }

        when (message.what) {
            MESSAGE_ID_START_CUSTOMIZING_QUICK_AFFORDANCES -> {
                renderer?.onStartCustomizingQuickAffordances(
                    initiallySelectedSlotId =
                        message.data.getString(KEY_INITIALLY_SELECTED_SLOT_ID)
                            ?: SLOT_ID_BOTTOM_START
                )
            }
            MESSAGE_ID_SLOT_SELECTED -> {
                message.data.getString(KEY_SLOT_ID)?.let { slotId ->
                    renderer?.onSlotSelected(slotId = slotId)
                }
            }
            MESSAGE_ID_PREVIEW_QUICK_AFFORDANCE_SELECTED -> {
                val slotId = message.data.getString(KEY_SLOT_ID)
                val quickAffordanceId = message.data.getString(KEY_QUICK_AFFORDANCE_ID)
                if (slotId != null && quickAffordanceId != null) {
                    renderer?.onPreviewQuickAffordanceSelected(
                        slotId = slotId,
                        quickAffordanceId = quickAffordanceId,
                    )
                }
            }
            MESSAGE_ID_DEFAULT_PREVIEW -> {
                renderer?.onDefaultPreview()
            }
            MESSAGE_ID_HIDE_SMART_SPACE -> {
                renderer?.hideSmartspace(message.data.getBoolean(KEY_HIDE_SMART_SPACE))
            }
            MESSAGE_ID_PREVIEW_CLOCK_SIZE -> {
                message.data
                    .getString(KEY_CLOCK_SIZE)
                    ?.let {
                        when (it) {
                            CLOCK_SIZE_DYNAMIC -> ClockSizeSetting.DYNAMIC
                            CLOCK_SIZE_SMALL -> ClockSizeSetting.SMALL
                            else -> null
                        }
                    }
                    ?.also {
                        repository.requestedClockSize.value = it
                        renderer?.onClockSizeSelected(it)
                    }
            }
            else -> onDestroy?.invoke(this)
        }

        return true
    }

    override fun binderDied() {
        onDestroy?.invoke(this)
    }

    fun onDestroy(): Pair<IBinder?, Int>? {
        if (isDestroyedOrDestroying) {
            return null
        }

        logD(TAG) { "Destroying $this" }

        isDestroyedOrDestroying = true
        return renderer?.let { rendererToDestroy ->
            this.renderer = null
            this.onDestroy = null
            val hostToken = repository.hostToken
            hostToken?.unlinkToDeath(this, 0)
            scope.launch(context = mainDispatcher) { rendererToDestroy.destroy() }
            preview.id
        }
    }

    companion object {
        private const val TAG = "KeyguardRemotePreviewManager"
    }
}
