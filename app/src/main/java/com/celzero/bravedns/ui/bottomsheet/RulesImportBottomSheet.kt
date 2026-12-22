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

import android.content.ActivityNotFoundException
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.widget.RadioButton
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.net.toUri
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.celzero.bravedns.R
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.databinding.BottomSheetImportRulesBinding
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.ui.fragment.RulesImportHelper
import com.celzero.bravedns.ui.fragment.RulesImportHelper.ImportType
import com.celzero.bravedns.ui.fragment.RulesImportHelper.UiImportState
import com.celzero.bravedns.util.Constants.Companion.UID_EVERYBODY
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.Themes.Companion.getBottomSheetCurrentTheme
import com.celzero.bravedns.util.UIUtils.fetchColor
import com.celzero.bravedns.util.UIUtils.fetchToggleBtnColors
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import java.text.NumberFormat

/**
 * Bottom sheet that guides, validates, previews, and imports plain-text rule lists into
 * **Universal** Domain or IP rules ([UID_EVERYBODY]) up to [RulesImportHelper.MAX_UNIVERSAL_RULES].
 */
class RulesImportBottomSheet : BaseBottomSheetDialogFragment() {

    private var _binding: BottomSheetImportRulesBinding? = null
    private val b: BottomSheetImportRulesBinding
        get() = checkNotNull(_binding) { "Binding accessed outside of view lifecycle" }

    private val persistentState by inject<PersistentState>()
    private val eventLogger by inject<EventLogger>()

    private lateinit var importType: ImportType
    private var isAllowActionSelected: Boolean = false
    private var currentExistingCount: Int = 0
    private var selectedUri: Uri? = null
    private var completedSummaryText: String? = null
    private var currentPlan: RulesImportHelper.ImportPlan? = null
    private var uiState: SheetState = SheetState.IDLE

    private val numberFormat: NumberFormat
        get() = NumberFormat.getIntegerInstance()

    private enum class SheetState {
        IDLE,
        PARSING,
        PREVIEW,
        IMPORTING,
        COMPLETED
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null && (_binding != null)) {
            selectedUri = uri
            completedSummaryText = null
            handleSelectedUri(uri)
        }
    }

    companion object {
        const val TAG = "RulesImportBtmSht"
        private const val ARG_IMPORT_TYPE = "arg_import_type"
        private const val STATE_ALLOW_SELECTED = "state_allow_selected"
        private const val STATE_SELECTED_URI = "state_selected_uri"
        private const val STATE_IS_COMPLETED = "state_is_completed"
        private const val STATE_SUMMARY_TEXT = "state_summary_text"

        fun newInstance(importType: ImportType): RulesImportBottomSheet {
            return RulesImportBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_IMPORT_TYPE, importType.name)
                }
            }
        }

        private fun recordImportEvent(
            logger: com.celzero.bravedns.service.EventLogger,
            type: ImportType,
            fileName: String,
            action: String,
            summary: RulesImportHelper.ImportSummary
        ) {
            val label = when (type) {
                ImportType.IP -> "Universal IP Import"
                ImportType.DOMAIN -> "Universal Domain Import"
            }
            logger.log(
                type = EventType.FW_RULE_MODIFIED,
                severity = Severity.LOW,
                message = label,
                source = EventSource.UI,
                userAction = true,
                details = "File: $fileName, Action: $action, Added: ${summary.added}, Updated: ${summary.updated}, Unchanged: ${summary.unchanged}",
            )
        }
    }

    private fun isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    }

    override fun getTheme(): Int =
        getBottomSheetCurrentTheme(isDarkThemeOn(), persistentState.theme)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val typeName = arguments?.getString(ARG_IMPORT_TYPE)
        importType = typeName?.let {
            runCatching { ImportType.valueOf(it) }.getOrNull()
        } ?: ImportType.DOMAIN

        isAllowActionSelected = savedInstanceState?.getBoolean(STATE_ALLOW_SELECTED, false) ?: false
        selectedUri = savedInstanceState?.getString(STATE_SELECTED_URI)?.toUri()
        if (savedInstanceState?.getBoolean(STATE_IS_COMPLETED, false) == true) {
            completedSummaryText = savedInstanceState.getString(STATE_SUMMARY_TEXT)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ALLOW_SELECTED, isAllowActionSelected)
        selectedUri?.let { outState.putString(STATE_SELECTED_URI, it.toString()) }
        outState.putBoolean(STATE_IS_COMPLETED, uiState == SheetState.COMPLETED)
        completedSummaryText?.let { outState.putString(STATE_SUMMARY_TEXT, it) }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetImportRulesBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.window?.let { window ->
            Themes.applyBottomSheetSystemBarAppearance(window, isDarkThemeOn(), persistentState.theme)
        }
        setupAccessibilityHeadings()
        setupStaticLabels()
        updateActionSelectionUi()
        setupClickListeners()
        observeActiveImportState()
        refreshQuotaCount()
        restoreSavedUiStateIfNeeded()
    }

    private fun restoreSavedUiStateIfNeeded() {
        val activeState = RulesImportHelper.uiImportState.value
        val hasTrackedStateForType = when (activeState) {
            is UiImportState.Running -> activeState.importType == importType
            is UiImportState.Succeeded -> activeState.importType == importType
            is UiImportState.Failed -> activeState.importType == importType
            UiImportState.Idle -> false
        }
        if (hasTrackedStateForType) return

        val summaryText = completedSummaryText
        if (summaryText != null) {
            b.bsirSummaryText.text = summaryText
            setSheetState(SheetState.COMPLETED)
            return
        }

        val savedUri = selectedUri
        if (savedUri != null && uiState == SheetState.IDLE) {
            handleSelectedUri(savedUri)
        }
    }

    private fun observeActiveImportState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                RulesImportHelper.uiImportState.collect { state ->
                    if (_binding == null) return@collect
                    when (state) {
                        UiImportState.Idle -> Unit
                        is UiImportState.Running -> {
                            if (state.importType == importType && uiState != SheetState.IMPORTING) {
                                setSheetState(SheetState.IMPORTING)
                            }
                        }
                        is UiImportState.Succeeded -> {
                            if (state.importType != importType) return@collect
                            val updatedTotal = withContext(Dispatchers.IO) {
                                fetchExistingUniversalCount()
                            }
                            if (_binding == null) return@collect
                            currentExistingCount = updatedTotal
                            updateQuotaSubtitle(updatedTotal)
                            val baseSummary = getString(
                                R.string.import_rules_summary,
                                fmt(state.summary.added),
                                fmt(state.summary.updated),
                                fmt(state.summary.unchanged),
                                fmt(state.parseInvalidCount + state.summary.invalid)
                            )
                            val summaryStr = if (importType == ImportType.DOMAIN &&
                                (state.idnConvertedCount > 0 || state.nonAsciiInvalidCount > 0)
                            ) {
                                baseSummary + "\n" + getString(
                                    R.string.import_rules_non_ascii_notice,
                                    fmt(state.idnConvertedCount),
                                    fmt(state.nonAsciiInvalidCount)
                                )
                            } else {
                                baseSummary
                            }
                            completedSummaryText = summaryStr
                            b.bsirSummaryText.text = summaryStr
                            setSheetState(SheetState.COMPLETED)
                            RulesImportHelper.consumeTerminalUiImportState(importType)
                        }
                        is UiImportState.Failed -> {
                            if (state.importType != importType) return@collect
                            if (state.isQuotaExceeded) {
                                val refreshedPlan = RulesImportHelper.prepareImportPlan(
                                    parsed = state.parsed,
                                    importType = importType,
                                    uid = UID_EVERYBODY
                                )
                                if (_binding == null) return@collect
                                currentPlan = refreshedPlan
                                updateQuotaSubtitle(refreshedPlan.existingCount)
                                bindPlanPreview(refreshedPlan)
                                setSheetState(SheetState.PREVIEW)
                            } else {
                                if (currentPlan == null) {
                                    setSheetState(SheetState.IDLE)
                                } else {
                                    setSheetState(SheetState.PREVIEW)
                                }
                                showErrorBanner(getString(R.string.import_rules_err_file))
                            }
                            RulesImportHelper.consumeTerminalUiImportState(importType)
                        }
                    }
                }
            }
        }
    }

    private fun setupAccessibilityHeadings() {
        ViewCompat.setAccessibilityHeading(b.bsirTitle, true)
        ViewCompat.setAccessibilityHeading(b.bsirActionHeader, true)
        ViewCompat.setAccessibilityHeading(b.bsirFileHeader, true)
        ViewCompat.setAccessibilityHeading(b.bsirSummaryHeader, true)
        ViewCompat.setAccessibilityHeading(b.bsirGuideHeader, true)
    }

    private fun setupStaticLabels() {
        val maxFormatted = fmt(RulesImportHelper.MAX_UNIVERSAL_RULES)
        when (importType) {
            ImportType.DOMAIN -> {
                val title = getString(
                    R.string.three_argument,
                    getString(R.string.lbl_import),
                    getString(R.string.firewall_act_universal_tab),
                    getString(R.string.lbl_domain_rules)
                )
                b.bsirTitle.text = getString(
                    R.string.two_argument_space,
                    title,
                    getString(R.string.lbl_experimental)
                )
                b.bsirBadgeAllow.setText(R.string.ci_trust_initial)
                b.bsirBadgeAllow.textSize = 12f
                b.bsirActionAllowTitle.setText(R.string.ci_trust_rule)
                b.bsirGuideBody.text = getString(R.string.import_rules_guide_domain, maxFormatted)
            }
            ImportType.IP -> {
                val title = getString(
                    R.string.three_argument,
                    getString(R.string.lbl_import),
                    getString(R.string.firewall_act_universal_tab),
                    getString(R.string.lbl_ip_rules)
                )
                b.bsirTitle.text = getString(
                    R.string.two_argument_space,
                    title,
                    getString(R.string.lbl_experimental)
                )
                b.bsirBadgeAllow.setText(R.string.ci_bypass_universal_initial)
                b.bsirBadgeAllow.textSize = 11f
                b.bsirActionAllowTitle.setText(R.string.ci_bypass_universal)
                b.bsirGuideBody.text = getString(R.string.import_rules_guide_ip, maxFormatted)
            }
        }
        b.bsirSummaryHeader.text = getString(
            R.string.two_argument_colon,
            getString(R.string.lbl_import),
            getString(R.string.config_add_success_toast)
        )
        updateQuotaSubtitle(0)
    }

    private fun setupClickListeners() {
        b.bsirActionRowBlock.setOnClickListener {
            if (uiState == SheetState.PARSING || uiState == SheetState.IMPORTING) return@setOnClickListener
            isAllowActionSelected = false
            updateActionSelectionUi()
            b.bsirActionRowBlock.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
        }

        b.bsirActionRowAllow.setOnClickListener {
            if (uiState == SheetState.PARSING || uiState == SheetState.IMPORTING) return@setOnClickListener
            isAllowActionSelected = true
            updateActionSelectionUi()
            b.bsirActionRowAllow.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
        }

        b.bsirChangeFileBtn.setOnClickListener {
            if (uiState == SheetState.PARSING || uiState == SheetState.IMPORTING) return@setOnClickListener
            launchDocumentPicker()
        }

        b.bsirCancelBtn.setOnClickListener {
            if (uiState == SheetState.IMPORTING) return@setOnClickListener
            dismiss()
        }

        b.bsirPrimaryBtn.setOnClickListener {
            when (uiState) {
                SheetState.IDLE -> launchDocumentPicker()
                SheetState.PREVIEW -> {
                    val plan = currentPlan
                    if (plan != null && !plan.exceedsLimit) {
                        executeImport(plan)
                    }
                }
                SheetState.COMPLETED -> dismiss()
                SheetState.PARSING, SheetState.IMPORTING -> Unit
            }
        }
    }

    private fun launchDocumentPicker() {
        if (RulesImportHelper.isImportInProgress) {
            showErrorBanner(getString(R.string.processing_dialog_desc))
            return
        }
        try {
            // Accept text/* and application/octet-stream so .txt, .hosts, .list, .conf, and
            // extensionless /etc/hosts files are selectable across Android document providers.
            filePickerLauncher.launch(arrayOf("text/*", "application/octet-stream"))
        } catch (_: ActivityNotFoundException) {
            try {
                filePickerLauncher.launch(arrayOf("*/*"))
            } catch (e: Exception) {
                Logger.w(LOG_TAG_UI, "$TAG: no document picker available: ${e.message}")
            }
        }
    }

    private fun refreshQuotaCount() {
        viewLifecycleOwner.lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) {
                fetchExistingUniversalCount()
            }
            if (_binding == null) return@launch
            currentExistingCount = count
            updateQuotaSubtitle(count)
        }
    }

    private suspend fun fetchExistingUniversalCount(): Int {
        return when (importType) {
            ImportType.IP -> IpRulesManager.getRulesByUid(UID_EVERYBODY).count { it.isActive }
            ImportType.DOMAIN -> DomainRulesManager.getDomainsByUid(UID_EVERYBODY).size
        }
    }

    private fun handleSelectedUri(uri: Uri) {
        val appCtx = requireContext().applicationContext
        setSheetState(SheetState.PARSING)

        viewLifecycleOwner.lifecycleScope.launch {
            val parsed = RulesImportHelper.parseFile(appCtx, uri, importType)
            if (_binding == null) return@launch

            if (parsed == null || parsed.isBinary) {
                selectedUri = null
                currentPlan = null
                setSheetState(SheetState.IDLE)
                showErrorBanner(getString(R.string.import_rules_err_file))
                return@launch
            }

            if (parsed.isScanLimitExceeded) {
                selectedUri = null
                currentPlan = null
                setSheetState(SheetState.IDLE)
                showErrorBanner(
                    getString(
                        R.string.import_rules_err_file_too_large,
                        fmt(RulesImportHelper.MAX_UNIVERSAL_RULES)
                    )
                )
                return@launch
            }

            if (parsed.totalUniqueValid == 0) {
                selectedUri = null
                currentPlan = null
                setSheetState(SheetState.IDLE)
                val msg = if (importType == ImportType.DOMAIN && parsed.nonAsciiInvalidCount > 0) {
                    getString(R.string.import_rules_err_no_valid_rules, fmt(parsed.invalidCount)) +
                        "\n" +
                        getString(R.string.cd_dialog_error_non_ascii)
                } else {
                    getString(R.string.import_rules_err_no_valid_rules, fmt(parsed.invalidCount))
                }
                showErrorBanner(msg)
                return@launch
            }

            val plan = RulesImportHelper.prepareImportPlan(
                parsed = parsed,
                importType = importType,
                uid = UID_EVERYBODY
            )
            if (_binding == null) return@launch

            currentExistingCount = plan.existingCount
            currentPlan = plan
            updateQuotaSubtitle(plan.existingCount)
            bindPlanPreview(plan)
            setSheetState(SheetState.PREVIEW)
        }
    }

    private fun bindPlanPreview(plan: RulesImportHelper.ImportPlan) {
        val (fileName, _, invalidCount, totalUniqueValid, inFileDuplicates) = plan.parsed
        b.bsirFileName.text = fileName
        b.bsirPreviewStats.text = getString(
            R.string.import_rules_preview_summary,
            fmt(totalUniqueValid),
            fmt(plan.newCount),
            fmt(plan.existingMatchCount),
            fmt(inFileDuplicates),
            fmt(invalidCount)
        )
        if (importType == ImportType.DOMAIN &&
            (plan.parsed.idnConvertedCount > 0 || plan.parsed.nonAsciiInvalidCount > 0)
        ) {
            b.bsirNonAsciiWarning.text = getString(
                R.string.import_rules_non_ascii_notice,
                fmt(plan.parsed.idnConvertedCount),
                fmt(plan.parsed.nonAsciiInvalidCount)
            )
            b.bsirNonAsciiWarning.visibility = View.VISIBLE
        } else {
            b.bsirNonAsciiWarning.visibility = View.GONE
        }
        b.bsirProjectedCount.text = getString(
            R.string.two_argument,
            fmt(plan.projectedTotal),
            fmt(plan.maxAllowed)
        )

        if (plan.exceedsLimit) {
            b.bsirProjectedCount.setTextColor(fetchColor(requireContext(), R.attr.accentBad))
            showErrorBanner(
                getString(
                    R.string.import_rules_limit_exceeded,
                    fmt(plan.maxAllowed),
                    fmt(plan.existingCount),
                    fmt(plan.newCount)
                )
            )
        } else {
            b.bsirProjectedCount.setTextColor(fetchColor(requireContext(), R.attr.primaryTextColor))
            b.bsirErrorCard.visibility = View.GONE
        }
    }

    private fun executeImport(plan: RulesImportHelper.ImportPlan) {
        val ipStatus = if (isAllowActionSelected) {
            IpRulesManager.IpRuleStatus.BYPASS_UNIVERSAL
        } else {
            IpRulesManager.IpRuleStatus.BLOCK
        }
        val domainStatus = if (isAllowActionSelected) {
            DomainRulesManager.Status.TRUST
        } else {
            DomainRulesManager.Status.BLOCK
        }
        val actionDesc = when (importType) {
            ImportType.DOMAIN -> domainStatus.name
            ImportType.IP -> ipStatus.name
        }
        val fileName = plan.parsed.fileName
        val typeSnapshot = importType

        val logger = eventLogger
        setSheetState(SheetState.IMPORTING)
        val started = RulesImportHelper.launchTrackedUiImport(
            plan = plan,
            importType = typeSnapshot,
            ipStatus = ipStatus,
            domainStatus = domainStatus,
            onCommitted = { summary ->
                recordImportEvent(logger, typeSnapshot, fileName, actionDesc, summary)
            }
        )
        if (!started) {
            setSheetState(SheetState.PREVIEW)
            showErrorBanner(getString(R.string.processing_dialog_desc))
        }
    }

    private fun setSheetState(newState: SheetState) {
        uiState = newState
        val isBusy = newState == SheetState.PARSING || newState == SheetState.IMPORTING
        isCancelable = newState != SheetState.IMPORTING
        (dialog as? BottomSheetDialog)?.behavior?.isDraggable = newState != SheetState.IMPORTING

        b.bsirActionRowBlock.isEnabled = !isBusy && newState != SheetState.COMPLETED
        b.bsirActionRowAllow.isEnabled = !isBusy && newState != SheetState.COMPLETED
        b.bsirActionCard.visibility = if (newState == SheetState.COMPLETED) View.GONE else View.VISIBLE

        when (newState) {
            SheetState.IDLE -> {
                b.bsirProgressCard.visibility = View.GONE
                b.bsirPreviewCard.visibility = View.GONE
                b.bsirSummaryCard.visibility = View.GONE
                b.bsirGuideCard.visibility = View.VISIBLE
                b.bsirCancelBtn.visibility = View.VISIBLE
                b.bsirCancelBtn.isEnabled = true
                b.bsirPrimaryBtn.setText(R.string.brbs_restore_pick_source_browse)
                b.bsirPrimaryBtn.isEnabled = true
                b.bsirPrimaryBtn.alpha = 1f
            }

            SheetState.PARSING -> {
                b.bsirErrorCard.visibility = View.GONE
                b.bsirPreviewCard.visibility = View.GONE
                b.bsirSummaryCard.visibility = View.GONE
                b.bsirProgressText.setText(R.string.lbl_checking)
                b.bsirProgressCard.visibility = View.VISIBLE
                b.bsirCancelBtn.visibility = View.VISIBLE
                b.bsirCancelBtn.isEnabled = true
                b.bsirPrimaryBtn.isEnabled = false
                b.bsirPrimaryBtn.alpha = 0.45f
            }

            SheetState.PREVIEW -> {
                b.bsirProgressCard.visibility = View.GONE
                b.bsirSummaryCard.visibility = View.GONE
                b.bsirPreviewCard.visibility = View.VISIBLE
                b.bsirGuideCard.visibility = View.VISIBLE
                b.bsirCancelBtn.visibility = View.VISIBLE
                b.bsirCancelBtn.isEnabled = true
                b.bsirPrimaryBtn.setText(R.string.lbl_import)
                val canImport = currentPlan?.exceedsLimit == false
                b.bsirPrimaryBtn.isEnabled = canImport
                b.bsirPrimaryBtn.alpha = if (canImport) 1f else 0.45f
            }

            SheetState.IMPORTING -> {
                b.bsirErrorCard.visibility = View.GONE
                b.bsirProgressText.setText(R.string.processing_dialog_desc)
                b.bsirProgressCard.visibility = View.VISIBLE
                b.bsirChangeFileBtn.isEnabled = false
                b.bsirCancelBtn.isEnabled = false
                b.bsirPrimaryBtn.isEnabled = false
                b.bsirPrimaryBtn.alpha = 0.45f
            }

            SheetState.COMPLETED -> {
                b.bsirProgressCard.visibility = View.GONE
                b.bsirPreviewCard.visibility = View.GONE
                b.bsirErrorCard.visibility = View.GONE
                b.bsirGuideCard.visibility = View.GONE
                b.bsirSummaryCard.visibility = View.VISIBLE
                b.bsirCancelBtn.visibility = View.GONE
                b.bsirPrimaryBtn.setText(R.string.config_add_success_toast)
                b.bsirPrimaryBtn.isEnabled = true
                b.bsirPrimaryBtn.alpha = 1f
            }
        }

        if (newState != SheetState.IMPORTING) {
            b.bsirChangeFileBtn.isEnabled = true
        }
    }

    private fun showErrorBanner(message: String) {
        b.bsirErrorText.text = message
        b.bsirErrorCard.visibility = View.VISIBLE
    }

    private fun updateQuotaSubtitle(existingCount: Int) {
        val label = getString(
            R.string.two_argument_space,
            getString(R.string.firewall_act_universal_tab),
            getString(R.string.lbl_rules)
        )
        val quota = getString(
            R.string.two_argument,
            fmt(existingCount),
            fmt(RulesImportHelper.MAX_UNIVERSAL_RULES)
        )
        b.bsirQuotaSubtitle.text = getString(R.string.two_argument_colon, label, quota)
    }

    private fun updateActionSelectionUi() {
        val ctx = context ?: return
        if (!isAllowActionSelected) {
            selectRowUi(
                badge = b.bsirBadgeBlock,
                rb = b.bsirRbBlock,
                txtColor = fetchColor(ctx, R.attr.chipTextNegative),
                bgColor = fetchColor(ctx, R.attr.chipBgColorNegative)
            )
            unselectRowUi(b.bsirBadgeAllow, b.bsirRbAllow)
        } else {
            unselectRowUi(b.bsirBadgeBlock, b.bsirRbBlock)
            selectRowUi(
                badge = b.bsirBadgeAllow,
                rb = b.bsirRbAllow,
                txtColor = fetchColor(ctx, R.attr.chipTextPositive),
                bgColor = fetchColor(ctx, R.attr.chipBgColorPositive)
            )
        }
        applyRadioAccessibility(b.bsirActionRowBlock, isChecked = !isAllowActionSelected)
        applyRadioAccessibility(b.bsirActionRowAllow, isChecked = isAllowActionSelected)
    }

    private fun applyRadioAccessibility(row: View, isChecked: Boolean) {
        ViewCompat.setAccessibilityDelegate(
            row,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat,
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = RadioButton::class.java.name
                    info.isCheckable = true
                    info.setChecked(
                        if (isChecked) {
                            AccessibilityNodeInfoCompat.CHECKED_STATE_TRUE
                        } else {
                            AccessibilityNodeInfoCompat.CHECKED_STATE_FALSE
                        }
                    )
                }
            }
        )
    }

    private fun selectRowUi(badge: AppCompatTextView, rb: RadioButton, txtColor: Int, bgColor: Int) {
        badge.setTextColor(txtColor)
        badge.backgroundTintList = ColorStateList.valueOf(bgColor)
        rb.isChecked = true
    }

    private fun unselectRowUi(badge: AppCompatTextView, rb: RadioButton) {
        val ctx = context ?: return
        badge.setTextColor(fetchToggleBtnColors(ctx, R.color.defaultToggleBtnTxt))
        badge.backgroundTintList = ColorStateList.valueOf(
            fetchToggleBtnColors(ctx, R.color.defaultToggleBtnBg)
        )
        rb.isChecked = false
    }

    private fun fmt(value: Int): String = numberFormat.format(value)
}
