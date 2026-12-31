package com.android.systemui.keyguard.ui.view.layout.sections

import android.content.res.Resources
import android.view.LayoutInflater
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import com.android.keyguard.FaceIconView
import com.android.keyguard.FaceIconViewController
import com.android.keyguard.KeyguardUpdateMonitor
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.deviceentry.domain.interactor.DeviceEntryFaceAuthInteractor
import com.android.systemui.keyguard.domain.interactor.KeyguardInteractor
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.keyguard.ui.viewmodel.DreamingToLockscreenTransitionViewModel
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.plugins.statusbar.StatusBarStateController
import com.android.systemui.customization.clocks.R as clocksR
import com.android.systemui.plugins.keyguard.ui.clocks.ClockViewIds
import com.android.systemui.res.R
import com.android.systemui.statusbar.phone.KeyguardBypassController
import com.android.systemui.statusbar.policy.ConfigurationController
import com.android.systemui.statusbar.policy.KeyguardStateController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import javax.inject.Inject

import com.android.systemui.dagger.SysUISingleton

@SysUISingleton
open class FaceIconSection
@Inject
constructor(
    private val layoutInflater: LayoutInflater,
    private val keyguardUpdateMonitor: KeyguardUpdateMonitor,
    private val statusBarStateController: StatusBarStateController,
    private val configurationController: ConfigurationController,
    private val keyguardBypassController: KeyguardBypassController,
    private val keyguardStateController: KeyguardStateController,
    private val deviceEntryFaceAuthInteractor: DeviceEntryFaceAuthInteractor,
    private val keyguardInteractor: KeyguardInteractor,
    private val dreamingToLockscreenTransitionViewModel: DreamingToLockscreenTransitionViewModel,
    @Main private val resources: Resources,
) : KeyguardSection() {

    private lateinit var faceIconView: FaceIconView
    private var controller: FaceIconViewController? = null

    override fun addViews(constraintLayout: ConstraintLayout) {
        faceIconView = layoutInflater.inflate(
            R.layout.keyguard_face_icon_view,
            constraintLayout,
            false
        ) as FaceIconView
        constraintLayout.addView(faceIconView)
    }

    override fun bindData(constraintLayout: ConstraintLayout) {
        controller = FaceIconViewController(
            faceIconView,
            keyguardUpdateMonitor,
            statusBarStateController,
            configurationController,
            keyguardBypassController,
            keyguardStateController,
            deviceEntryFaceAuthInteractor,
            resources
        ).apply { init() }

        faceIconView.repeatWhenAttached {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    dreamingToLockscreenTransitionViewModel.lockscreenAlpha.collect { alphaValue ->
                        faceIconView.alpha = alphaValue
                    }
                }
            }
        }
    }

    /**
     * Puts the icon at the end of the screen, under the front camera if the device says where that is, otherwise as far from the edge as the date is from the other
     * one, and at the height of the small clock, which is also where the date is with the large clock. Clock and date don't depend on it.
     *
     * @param constraintSet the layout of the lock screen
     */
    override fun applyConstraints(constraintSet: ConstraintSet) {
        val faceIconId = R.id.face_icon_view
        val width = resources.getDimensionPixelSize(R.dimen.keyguard_face_icon_width)
        val camera = resources.getInteger(R.integer.keyguard_face_icon_camera_distance_px)
        val margin = if (camera > 0) {
            camera - width / 2
        } else {
            resources.getDimensionPixelSize(clocksR.dimen.clock_padding_start) +
                resources.getDimensionPixelSize(clocksR.dimen.status_view_margin_horizontal) -
                resources.getDimensionPixelSize(R.dimen.keyguard_face_icon_padding)
        }

        constraintSet.apply {
            clear(faceIconId, ConstraintSet.START)
            connect(faceIconId, ConstraintSet.TOP, ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL, ConstraintSet.TOP)
            connect(faceIconId, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END, margin)

            constrainWidth(faceIconId, width)
            constrainHeight(faceIconId, resources.getDimensionPixelSize(R.dimen.keyguard_face_icon_height))
        }
    }

    override fun removeViews(constraintLayout: ConstraintLayout) {
        constraintLayout.removeView(faceIconView)
        controller = null
    }
}
