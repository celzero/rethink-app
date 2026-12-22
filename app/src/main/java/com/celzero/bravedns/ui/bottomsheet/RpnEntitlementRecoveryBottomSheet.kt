/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.celzero.bravedns.ui.bottomsheet

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.celzero.bravedns.R
import com.celzero.bravedns.database.SubscriptionStatusRepository
import com.celzero.bravedns.databinding.BottomsheetRpnEntitlementRecoveryBinding
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.ui.activity.CustomerSupportActivity
import com.celzero.bravedns.ui.activity.FragmentHostActivity
import com.celzero.bravedns.ui.fragment.RethinkPlusFragment
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.Themes.Companion.getBottomSheetCurrentTheme
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.showToastUiCentered
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

/**
 * Recovery modal surfaced when local RPN entitlement is expired or out of sync with Google Play.
 * Offers non-destructive `POST /g/ack` re-sync, Restore Defaults delegation, Resubscribe,
 * and Customer Support without forcing users away from the RPN screen.
 */
class RpnEntitlementRecoveryBottomSheet : BaseBottomSheetDialogFragment() {

    private var _binding: BottomsheetRpnEntitlementRecoveryBinding? = null
    private val b
        get() = checkNotNull(_binding) { "Binding accessed outside of view lifecycle" }

    private val persistentState by inject<PersistentState>()
    private val subscriptionStatusRepository by inject<SubscriptionStatusRepository>()

    private var resyncInFlight: Boolean = false
    private var latestLivePlayActive: Boolean? = null
    private var latestAccountId: String = ""

    companion object {
        const val TAG = "RpnEntitlementRecoveryBS"
        const val REQUEST_KEY = "rpn_entitlement_recovery_result"
        const val KEY_ACTION = "action"
        const val ACTION_RECOVERED = "recovered"
        const val ACTION_RESTORE_DEFAULTS = "restore_defaults"

        fun newInstance(): RpnEntitlementRecoveryBottomSheet = RpnEntitlementRecoveryBottomSheet()
    }

    override fun getTheme(): Int =
        getBottomSheetCurrentTheme(isDarkThemeOn(), persistentState.theme)

    private fun isDarkThemeOn(): Boolean =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isCancelable = true
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomsheetRpnEntitlementRecoveryBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.window?.let { window ->
            Themes.applyBottomSheetSystemBarAppearance(window, isDarkThemeOn(), persistentState.theme)
        }

        applySheetCardSurfaceTones()

        val initialPlayActive = InAppBillingHandler.getLatestPlayActiveSubscription() != null
        renderMode(playChecking = true, playActive = initialPlayActive, accountId = "")

        b.btnContactSupport.setOnClickListener {
            if (resyncInFlight) return@setOnClickListener
            val hostActivity = activity ?: return@setOnClickListener
            CustomerSupportActivity.start(hostActivity)
        }

        if (Utilities.isFdroidFlavour()) {
            renderMode(playChecking = false, playActive = false, accountId = "", rebindActions = false)
            b.btnPrimary.isVisible = false
            b.btnSecondary.isVisible = false
            b.btnTertiary.isVisible = false
            return
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                RpnProxyManager.collectSubscriptionState().collect { state ->
                    if (!resyncInFlight && state.hasValidSubscription && isAdded && !isStateSaved) {
                        parentFragmentManager.setFragmentResult(
                            REQUEST_KEY,
                            Bundle().apply { putString(KEY_ACTION, ACTION_RECOVERED) }
                        )
                        dismissAllowingStateLoss()
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            val cachedSub = withContext(Dispatchers.IO) {
                runCatching { subscriptionStatusRepository.getCurrentSubscription() }.getOrNull()
            }
            val accountId = cachedSub?.accountId.orEmpty()
            if (_binding == null || !isAdded) return@launch
            renderMode(
                playChecking = true,
                playActive = initialPlayActive,
                accountId = accountId,
                rebindActions = !resyncInFlight
            )

            val livePlaySub = withContext(Dispatchers.IO) {
                InAppBillingHandler.queryPlayActiveSubscription()
            }
            if (_binding == null || !isAdded) return@launch
            val liveActive = livePlaySub != null
            val resolvedAccountId = livePlaySub?.accountId?.takeIf { it.isNotBlank() } ?: accountId
            latestLivePlayActive = liveActive
            latestAccountId = resolvedAccountId
            renderMode(
                playChecking = false,
                playActive = liveActive,
                accountId = resolvedAccountId,
                rebindActions = !resyncInFlight
            )
        }
    }

    override fun onDestroyView() {
        resyncInFlight = false
        _binding = null
        super.onDestroyView()
    }

    private fun applySheetCardSurfaceTones() {
        val (cardFill, cardStroke) = resolveSheetCardSurfaceColors(b.root.context)
        listOf(b.cardStateComparison, b.feedbackContainer).forEach { card ->
            card.setCardBackgroundColor(cardFill)
            card.strokeColor = cardStroke
        }
        if (cardStroke != 0) {
            b.dividerRow1.setBackgroundColor(cardStroke)
            b.dividerAccount.setBackgroundColor(cardStroke)
        }
    }

    /**
     * Resolves card fill and subtle stroke inside the Dialog's BottomSheet theme so grouped
     * cards stay distinct across all six phone themes (including TrueBlack, LightPlus, and Frost).
     */
    private fun resolveSheetCardSurfaceColors(ctx: Context): Pair<Int, Int> {
        val outline = UIUtils.fetchColor(ctx, R.attr.colorOutline)
        if (persistentState.theme == Themes.DARK_FROST.id) {
            val frostFill =
                UIUtils.fetchColor(ctx, androidx.cardview.R.attr.cardBackgroundColor).takeIf {
                    it != 0
                } ?: UIUtils.fetchColor(ctx, R.attr.colorSurfaceContainer)
            val frostStroke = if (outline != 0) ColorUtils.setAlphaComponent(outline, 64) else 0
            return frostFill to frostStroke
        }
        val surface =
            UIUtils.fetchColor(ctx, com.google.android.material.R.attr.colorSurface).takeIf {
                it != 0
            } ?: UIUtils.fetchColor(ctx, R.attr.bottomSheetBackground)
        val surfaceContainer = UIUtils.fetchColor(ctx, R.attr.colorSurfaceContainer)
        val surfaceVariant = UIUtils.fetchColor(ctx, R.attr.colorSurfaceVariant)
        val cardFill = when {
            surfaceContainer == 0 || surfaceContainer == surface ->
                if (surfaceVariant != 0) surfaceVariant else surfaceContainer
            else -> surfaceContainer
        }
        val cardStroke =
            if (outline != 0) ColorUtils.setAlphaComponent(outline, 56) else surfaceVariant
        return cardFill to cardStroke
    }

    private fun renderMode(
        playChecking: Boolean,
        playActive: Boolean,
        accountId: String,
        rebindActions: Boolean = true
    ) {
        val ctx = context ?: return
        val accentGood = UIUtils.fetchColor(ctx, R.attr.accentGood)
        val accentWarning = UIUtils.fetchColor(ctx, R.attr.accentWarning)
        val accentBad = UIUtils.fetchColor(ctx, R.attr.accentBad)
        val mutedText = UIUtils.fetchColor(ctx, R.attr.primaryLightColorText)
        val heroAccent = if (playActive) accentWarning else accentBad
        val heroSoftBg = ColorUtils.setAlphaComponent(heroAccent, 38)

        b.heroIconContainer.setCardBackgroundColor(heroSoftBg)
        b.ivHeroIcon.setImageResource(if (playActive) R.drawable.ic_refresh else R.drawable.ic_cloud_error)
        b.ivHeroIcon.imageTintList = ColorStateList.valueOf(heroAccent)

        b.chipStatusContainer.setCardBackgroundColor(heroSoftBg)
        b.tvStatusChip.setTextColor(heroAccent)
        b.tvStatusChip.setText(
            if (playActive) R.string.rpn_recovery_mismatch_chip else R.string.lbl_expired
        )

        b.tvTitle.setText(
            if (playActive) R.string.rpn_recovery_mismatch_title else R.string.rpn_recovery_expired_title
        )
        b.tvDescription.setText(
            if (playActive) R.string.rpn_recovery_mismatch_desc else R.string.rpn_recovery_expired_desc
        )

        when {
            playChecking -> {
                b.tvPlayStatus.setText(R.string.rpn_status_syncing)
                b.tvPlayStatus.setTextColor(mutedText)
            }
            playActive -> {
                b.tvPlayStatus.setText(R.string.lbl_active)
                b.tvPlayStatus.setTextColor(accentGood)
            }
            else -> {
                b.tvPlayStatus.setText(R.string.lbl_expired)
                b.tvPlayStatus.setTextColor(accentBad)
            }
        }
        b.tvServerStatus.setText(R.string.lbl_expired)
        b.tvServerStatus.setTextColor(accentBad)

        val maskedCid = maskCid(accountId)
        val showCid = maskedCid.isNotBlank()
        b.dividerAccount.isVisible = showCid
        b.rowAccountId.isVisible = showCid
        if (showCid) {
            b.tvAccountId.text = maskedCid
        }

        if (!rebindActions) return

        if (playActive) {
            b.btnPrimary.setText(R.string.rpn_recovery_btn_resync)
            b.btnPrimary.setIconResource(R.drawable.ic_refresh)
            b.btnPrimary.setOnClickListener { performResync() }

            b.btnSecondary.setText(R.string.rpn_restore_confirm_title)
            b.btnSecondary.setOnClickListener { requestRestoreDefaults() }

            b.btnTertiary.setText(R.string.resubscribe_title)
            b.btnTertiary.setOnClickListener { openResubscribe() }
        } else {
            b.btnPrimary.setText(R.string.resubscribe_title)
            b.btnPrimary.icon = null
            b.btnPrimary.setOnClickListener { openResubscribe() }

            b.btnSecondary.setText(R.string.rpn_recovery_btn_resync)
            b.btnSecondary.setOnClickListener { performResync() }

            b.btnTertiary.setText(R.string.rpn_restore_confirm_title)
            b.btnTertiary.setOnClickListener { requestRestoreDefaults() }
        }
    }

    private fun performResync() {
        if (resyncInFlight) return
        val ctx = context ?: return
        if (!isOnline(ctx)) {
            showFeedback(getString(R.string.no_internet_purchase_msg), busy = false, isError = true)
            return
        }
        resyncInFlight = true
        isCancelable = false
        setButtonsEnabled(false)
        showFeedback(getString(R.string.rpn_recovery_resyncing), busy = true, isError = false)

        viewLifecycleOwner.lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { RpnProxyManager.resyncExpiredEntitlement() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(LOG_TAG_UI, "$TAG: resync failed: ${e.message}", e)
                RpnProxyManager.EntitlementRecoveryResult.Failed(e.message ?: "Unexpected error")
            }

            val currentCtx = context ?: return@launch
            if (_binding == null || !isAdded) return@launch
            resyncInFlight = false
            isCancelable = true
            setButtonsEnabled(true)

            if (result !is RpnProxyManager.EntitlementRecoveryResult.Recovered) {
                latestLivePlayActive?.let { liveActive ->
                    renderMode(
                        playChecking = false,
                        playActive = liveActive,
                        accountId = latestAccountId,
                        rebindActions = true
                    )
                }
            }

            when (result) {
                is RpnProxyManager.EntitlementRecoveryResult.Recovered -> {
                    showToastUiCentered(
                        currentCtx.applicationContext,
                        getString(R.string.rpn_recovery_resync_success),
                        Toast.LENGTH_SHORT
                    )
                    parentFragmentManager.setFragmentResult(
                        REQUEST_KEY,
                        Bundle().apply { putString(KEY_ACTION, ACTION_RECOVERED) }
                    )
                    dismissAllowingStateLoss()
                }
                is RpnProxyManager.EntitlementRecoveryResult.StillExpired -> {
                    showFeedback(
                        getString(R.string.rpn_recovery_resync_still_expired),
                        busy = false,
                        isError = true
                    )
                }
                is RpnProxyManager.EntitlementRecoveryResult.Failed -> {
                    showFeedback(
                        getString(R.string.rpn_recovery_resync_failed, result.reason),
                        busy = false,
                        isError = true
                    )
                }
            }
        }
    }

    private fun requestRestoreDefaults() {
        if (resyncInFlight) return
        parentFragmentManager.setFragmentResult(
            REQUEST_KEY,
            Bundle().apply { putString(KEY_ACTION, ACTION_RESTORE_DEFAULTS) }
        )
        dismissAllowingStateLoss()
    }

    private fun openResubscribe() {
        if (resyncInFlight) return
        val hostActivity = activity ?: return
        val args = Bundle().apply {
            putBoolean(RethinkPlusFragment.ARG_RESUBSCRIBE_MODE, true)
        }
        hostActivity.startActivity(
            FragmentHostActivity.createIntent(
                context = hostActivity,
                fragmentClass = RethinkPlusFragment::class.java,
                args = args
            )
        )
        dismissAllowingStateLoss()
    }

    private fun showFeedback(message: String, busy: Boolean, isError: Boolean) {
        val ctx = context ?: return
        b.feedbackContainer.isVisible = true
        b.progressResync.isVisible = busy
        b.tvFeedbackMessage.text = message
        val textColor = when {
            isError -> UIUtils.fetchColor(ctx, R.attr.accentBad)
            busy -> UIUtils.fetchColor(ctx, R.attr.primaryTextColor)
            else -> UIUtils.fetchColor(ctx, R.attr.accentGood)
        }
        b.tvFeedbackMessage.setTextColor(textColor)
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        b.btnPrimary.isEnabled = enabled
        b.btnSecondary.isEnabled = enabled
        b.btnTertiary.isEnabled = enabled
        b.btnContactSupport.isEnabled = enabled
    }

    private fun maskCid(cid: String): String {
        if (cid.length <= 16) return cid
        return cid.take(12)
    }

    private fun isOnline(ctx: Context): Boolean = try {
        val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val network = cm?.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (e: Exception) {
        Logger.w(LOG_TAG_UI, "$TAG: connectivity check failed: ${e.message}")
        true
    }
}
