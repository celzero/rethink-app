/*
 * Copyright 2025 RethinkDNS and its authors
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
package com.celzero.bravedns.ui.activity

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.celzero.bravedns.BuildConfig
import com.celzero.bravedns.R
import com.celzero.bravedns.database.ConsoleLogRepository
import com.celzero.bravedns.database.RpnLogRepository
import com.celzero.bravedns.database.SubscriptionStateHistoryDao
import com.celzero.bravedns.database.SubscriptionStatus
import com.celzero.bravedns.database.SubscriptionStatusDao
import com.celzero.bravedns.databinding.ActivityCustomerSupportBinding
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.scheduler.BugReportZipper
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.ui.activity.CustomerSupportActivity.Companion.BUG_ZIP_TRIM_BUDGET_BYTES
import com.celzero.bravedns.ui.activity.CustomerSupportActivity.Companion.BUG_ZIP_TRIM_THRESHOLD_BYTES
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.ProcessInfoCollector
import com.celzero.bravedns.util.SupportDiagnostics
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.TraceLogExporter
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import dev.androidbroadcast.vbpd.viewBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * CustomerSupportActivity: lets users submit a support request via email.
 */
class CustomerSupportActivity : BaseActivity(R.layout.activity_customer_support) {

    private val b by viewBinding(ActivityCustomerSupportBinding::bind)

    private val persistentState by inject<PersistentState>()
    private val consoleLogRepository by inject<ConsoleLogRepository>()
    private val rpnLogRepository by inject<RpnLogRepository>()
    private val subscriptionStatusDao by inject<SubscriptionStatusDao>()
    private val subscriptionStateHistoryDao by inject<SubscriptionStateHistoryDao>()

    companion object {
        private const val TAG = "CustomerSupportAct"
        private const val MAX_HISTORY_ENTRIES = 50
        private const val DIAG_FILE_NAME = "rpn_support_diag.txt"
        private const val SUPPORT_ZIP_FILE_NAME = "rpn_support_diagnostics.zip"
        private const val SUPPORT_CONSOLE_LOG_FILE_NAME = "console_logs.txt"
        private const val SUPPORT_RPN_LOG_FILE_NAME = "rpn_logs.txt"
        private const val SUPPORT_TRACE_LOG_FILE_NAME = "trace_logs.txt"
        private const val WIRELOG_ATTACH_LIMIT_BYTES = 1 * 1024 * 1024L  // 1 MB
        private const val OTHER_ATTACH_THRESHOLD_BYTES = 1 * 1024 * 1024L // cap wirelog at 1 MB if other attachments exceed this
        private const val SUPPORT_ZIP_OVERHEAD_RESERVE_BYTES = 64 * 1024L
        private const val MIN_CONSOLE_LOG_ATTACHMENT_BYTES = 64 * 1024L
        // process info (stack traces) larger than this is zipped as process_info.zip
        private const val PROC_INFO_ZIP_THRESHOLD_BYTES = 512 * 1024
        // bugreport zips larger than this keep only the newest entries when attached
        private const val BUG_ZIP_TRIM_THRESHOLD_BYTES = 8L * 1024L * 1024L // 8 MB
        // hard cap on uncompressed bytes kept from a trimmed bugreport zip
        private const val BUG_ZIP_TRIM_BUDGET_BYTES = 6L * 1024L * 1024L // 6 MB

        private const val EXTRA_ACCOUNT_ID = "extra_account_id"
        private const val EXTRA_DEVICE_ID_PREFIX = "extra_device_id_prefix"

        fun start(context: Context) {
            context.startActivity(Intent(context, CustomerSupportActivity::class.java))
        }

        /**
         * Entry point used by error flows (e.g. [DeviceAuthErrorBottomSheet]):
         * opens the support screen with the description pre-filled
         */
        fun start(context: Context, accountId: String, deviceIdPrefix: String) {
            context.startActivity(
                Intent(context, CustomerSupportActivity::class.java).apply {
                    putExtra(EXTRA_ACCOUNT_ID, accountId)
                    putExtra(EXTRA_DEVICE_ID_PREFIX, deviceIdPrefix)
                }
            )
        }
    }

    private fun Context.isDarkThemeOn() =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES

    override fun onCreate(savedInstanceState: Bundle?) {
        theme.applyStyle(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme), true)
        super.onCreate(savedInstanceState)

        handleFrostEffectIfNeeded(persistentState.theme)

        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars = Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }

        setupToolbar()
        loadSubscriptionSummary()
        prefillDescriptionFromExtras()
        setupSendButton()
        applyScrollPadding()
    }

    private fun prefillDescriptionFromExtras() {
        val accountId = intent.getStringExtra(EXTRA_ACCOUNT_ID) ?: return
        val deviceIdPrefix = intent.getStringExtra(EXTRA_DEVICE_ID_PREFIX).orEmpty()
        if (accountId.isBlank() && deviceIdPrefix.isBlank()) return

        val sb = StringBuilder()
        sb.append("Device authorization issue (HTTP 401).\n")
        if (accountId.isNotBlank()) sb.append("Account ID: $accountId\n")
        if (deviceIdPrefix.isNotBlank()) sb.append("Device ID: $deviceIdPrefix\n")
        b.etDescription.setText(sb.toString().trimEnd())
    }

    /**
     * Pads the scroll view's bottom by the runtime height of the bottom bar so
     * the send button bar never covers the last content.
     */
    private fun applyScrollPadding() {
        b.layoutBottomBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateScrollPadding()
        }
        b.nestedScroll.post { updateScrollPadding() }
    }

    private fun updateScrollPadding() {
        b.nestedScroll.setPadding(
            b.nestedScroll.paddingLeft,
            b.nestedScroll.paddingTop,
            b.nestedScroll.paddingRight,
            b.layoutBottomBar.height
        )
    }

    private fun setupToolbar() {
        setSupportActionBar(b.toolbar)
        b.collapsingToolbar.title = getString(R.string.contact_support_title)
        supportActionBar?.setDisplayHomeAsUpEnabled(false)
    }

    /**
     * Called after subscription data is loaded to fill the hero subtitle: purchase
     * token (first 12 chars) · accountId (first 12 chars) • deviceId (first 4 chars).
     * The exact same value that [RethinkPlusDashboardFragment],
     * [RethinkPlusManagePurchaseFragment] and [ServerOrderHistoryActivity] show as
     * their hero's last line.
     */
    private fun updateHeroSubtitle(sub: SubscriptionStatus?, deviceId: String, expiry: String) {
        if (sub == null) return
        b.tvHeroSubtitle.text = heroIdentityLine(sub.purchaseToken, sub.accountId, deviceId, expiry)
    }

    private fun heroIdentityLine(token: String, accountId: String, deviceId: String, expiry: String): String {
        val t = token.take(12)
        val a = accountId.take(12)
        val d = deviceId.take(4)
        val idPart = listOf(a, d).filter { it.isNotBlank() }.joinToString(" • ")
        return listOf(t, idPart, expiry).filter { it.isNotBlank() }.joinToString(" · ")
    }

    /**
     * Loads the current subscription from the DB and populates the summary card.
     * Also toggles the refund/moneyback category chips based on how long ago the
     * purchase was made
     */
    private fun loadSubscriptionSummary() {
        lifecycleScope.launch(Dispatchers.IO) {
            val sub = try {
                subscriptionStatusDao.getCurrentSubscription()
            } catch (e: Exception) {
                Logger.e(LOG_TAG_UI, "$TAG loadSubscriptionSummary error: ${e.message}", e)
                null
            }
            val deviceId = InAppBillingHandler.getObfuscatedDeviceId()
            val expiry = VpnController.getWinExpiryTs() ?: 0L
            val hex = expiry.toString(16)

            // Refund is available within the purchase revoke window; moneyback
            // within the global moneyback window
            val purchaseTs = sub?.purchaseTime ?: 0L
            val elapsedMs = if (purchaseTs > 0L) System.currentTimeMillis() - purchaseTs else Long.MAX_VALUE
            val dayMs = 24 * 60 * 60 * 1000L
            val windowDays = sub?.windowDays?.takeIf { it > 0 } ?: InAppBillingHandler.REVOKE_WINDOW_SUBS_MONTHLY_DAYS
            val refundVisible = elapsedMs < windowDays * dayMs
            val moneybackVisible = elapsedMs < InAppBillingHandler.MONEYBACK_WINDOW_DAYS * dayMs

            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                updateHeroSubtitle(sub, deviceId, hex)
                b.chipRefund.isVisible = refundVisible
                b.chipMoneyback.isVisible = moneybackVisible
            }
        }
    }

    private fun setupSendButton() {
        b.btnSendEmail.setOnClickListener {
            hideKeyboard()
            val description = b.etDescription.text?.toString()?.trim() ?: ""
            val category = selectedCategory()

            if (description.isEmpty() && category == null) {
                b.tilDescription.error = getString(R.string.support_error_empty_description)
                return@setOnClickListener
            }
            b.tilDescription.error = null
            collectAndSend(description, category)
        }
    }

    private fun selectedCategory(): String? {
        return when {
            b.chipPayment.isChecked -> getString(R.string.support_category_payment)
            b.chipActivation.isChecked -> getString(R.string.support_category_activation)
            b.chipConnectivity.isChecked -> getString(R.string.support_category_connectivity)
            b.chipRefund.isChecked -> getString(R.string.support_category_refund)
            b.chipMoneyback.isChecked -> getString(R.string.support_category_moneyback)
            b.chipOther.isChecked -> getString(R.string.category_name_others)
            else -> null
        }
    }

    /**
     * Gathers all requested data on IO, writes the diagnostic file, then launches
     * the email chooser on Main.  Shows a progress bar while working.
     */
    private fun collectAndSend(description: String, category: String?) {
        setLoading(true)

        lifecycleScope.launch(Dispatchers.IO) {
            try {

                val allStatuses: List<SubscriptionStatus> =
                    runCatching { subscriptionStatusDao.getAllSubscriptions() }.getOrElse { emptyList() }
                val currentValidStatus = try {
                    subscriptionStatusDao.getCurrentValidSubscription()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_UI, "$TAG current subscription lookup failed", e)
                    null
                }
                val deviceIdsByAccountId = SupportDiagnostics.resolveStoredDeviceIds(allStatuses)
                val emailStatus = currentValidStatus ?: allStatuses.firstOrNull()

                val recentHistory = runCatching {
                    subscriptionStateHistoryDao.getRecentHistory(MAX_HISTORY_ENTRIES)
                }.getOrElse { emptyList() }

                val entitlementJson = runCatching {
                    val details = RpnProxyManager.getEntitlementDetails()
                    if (details == null) {
                        "unavailable"
                    } else {
                        val sb = StringBuilder()
                        sb.append("cid: " + details.cid()?.take(12) + "\n")
                        sb.append("did: " + SupportDiagnostics.redactDid(details.did()) + "\n")
                        sb.append("expiry: " + Utilities.convertLongToTime(details.expiry(),
                            Constants.TIME_FORMAT_4) + "\n")
                        sb.append("providerId: " + details.providerID() + "\n")
                        sb.append("test: " + details.test() + "\n")
                        sb.append("allowRestore: " + details.allowRestore() + "\n\n")
                        sb.toString()
                    }
                }.getOrElse { null }

                val diagContent = buildDiagnosticText(
                    description  = description,
                    category     = category,
                    statuses     = allStatuses,
                    history      = recentHistory,
                    entitlementJson = entitlementJson,
                    deviceIdsByAccountId = deviceIdsByAccountId,
                )

                val diagFile = writeDiagFile(diagContent)

                val procInfoBytes = try {
                    ProcessInfoCollector.collect(this@CustomerSupportActivity)
                        .toByteArray(Charsets.UTF_8)
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_UI, "$TAG proc info error: ${e.message}", e)
                    null
                }

                // attach the bug report zip produced by BugReportZipper
                // (files/rethinkdns.bugreport.zip); absent unless the user has
                // generated a bug report via About > Bug Report
                val bugZip = File(BugReportZipper.getZipFileName(filesDir))
                    .takeIf { it.exists() && it.length() > 0L }
                    ?.let { trimBugZipIfNeeded(it) }
                val procInfoAttachment = procInfoBytes?.let {
                    if (it.size > PROC_INFO_ZIP_THRESHOLD_BYTES) {
                        "process_info.zip" to zipBytes("process_info.txt", it)
                    } else {
                        "process_info.txt" to it
                    }
                }

                val hasConsoleLogs = consoleLogRepository.getLogCount() > 0
                val hasRpnLogs = rpnLogRepository.getLogCount() > 0
                val supportDir = File(filesDir, "support").also { it.mkdirs() }
                val consoleLogFile = File(supportDir, SUPPORT_CONSOLE_LOG_FILE_NAME)
                val rpnLogFile = File(supportDir, SUPPORT_RPN_LOG_FILE_NAME)
                var attachedBugZip = bugZip
                var attachedProcInfo = procInfoAttachment
                var wirelogReserve = WIRELOG_ATTACH_LIMIT_BYTES
                var includeConsoleLogs = hasConsoleLogs

                fun fixedAttachmentSize(): Long =
                    (diagFile?.length() ?: 0L) +
                        (attachedProcInfo?.second?.size?.toLong() ?: 0L) +
                        (attachedBugZip?.length() ?: 0L)

                fun logBudget(): Long =
                    (BugReportZipper.MAX_ZIP_SIZE_BYTES -
                        fixedAttachmentSize() -
                        wirelogReserve -
                        SUPPORT_ZIP_OVERHEAD_RESERVE_BYTES)

                fun isOverBudget(): Boolean {
                    val budget = logBudget()
                    return if (hasRpnLogs || includeConsoleLogs) {
                        budget < MIN_CONSOLE_LOG_ATTACHMENT_BYTES
                    } else {
                        budget < 0L
                    }
                }

                // drop order: bug zip → process info → wirelogs → console logs;
                // RPN logs are never dropped (this is the RPN support screen)
                if (isOverBudget() && attachedBugZip != null) {
                    Logger.w(LOG_TAG_UI, "$TAG omitting bug report zip to fit support logs within email size limit")
                    attachedBugZip = null
                }
                if (isOverBudget() && attachedProcInfo != null) {
                    Logger.w(LOG_TAG_UI, "$TAG omitting process info to fit support logs within email size limit")
                    attachedProcInfo = null
                }
                if (isOverBudget()) {
                    Logger.w(LOG_TAG_UI, "$TAG omitting wirelogs to fit support attachment size limit")
                    wirelogReserve = 0L
                }
                if (isOverBudget() && includeConsoleLogs) {
                    Logger.w(LOG_TAG_UI, "$TAG omitting console logs to keep RPN logs within email size limit")
                    includeConsoleLogs = false
                }
                if (isOverBudget()) {
                    throw IllegalStateException("Support diagnostics exceed the email attachment size limit")
                }

                val maxLogBytes = logBudget().coerceAtLeast(0L)
                val exportedRpnLogs = hasRpnLogs &&
                    BugReportZipper.dumpRpnLogs(
                        rpnLogRepository,
                        rpnLogFile,
                        maxBytes = maxLogBytes
                    )
                if (hasRpnLogs && !exportedRpnLogs) {
                    throw IllegalStateException("Unable to include RPN logs in the support attachment")
                }
                val rpnLogs = rpnLogFile.takeIf { exportedRpnLogs && it.exists() && it.length() > 0L }

                val maxConsoleLogBytes = (maxLogBytes - (rpnLogs?.length() ?: 0L)).coerceAtLeast(0L)
                val exportedConsoleLogs = includeConsoleLogs &&
                    BugReportZipper.dumpConsoleLogs(
                        consoleLogRepository,
                        consoleLogFile,
                        maxBytes = maxConsoleLogBytes
                    )
                if (includeConsoleLogs && !exportedConsoleLogs) {
                    Logger.w(LOG_TAG_UI, "$TAG console log export did not fit, omitting console logs")
                }
                val consoleLogs = consoleLogFile.takeIf { exportedConsoleLogs && it.exists() && it.length() > 0L }

                // dumpRpnLogs exports RpnLog rows verbatim from the dedicated RPN in-memory
                // database; dumpConsoleLogs exports the remaining (non-RPN) console logs.
                val otherAttachSize = fixedAttachmentSize() +
                    (rpnLogs?.length() ?: 0L) +
                    (consoleLogs?.length() ?: 0L)
                val wirelogBytes =
                    if (wirelogReserve > 0L) prepareWirelogAttachment(otherAttachSize) else null
                // trace logs ride along unconditionally, exempt from the size budget
                val traceLogs = TraceLogExporter.dumpTraceLogsFile(this@CustomerSupportActivity)
                var supportZip = buildSupportZip(
                    diagFile,
                    wirelogBytes,
                    attachedProcInfo,
                    attachedBugZip,
                    consoleLogs,
                    rpnLogs,
                    traceLogs
                )
                // trace logs are exempt from the drop-order budget but not from
                // the hard cap: rebuild the zip without them before giving up
                if (supportZip != null && traceLogs != null &&
                    supportZip.length() > BugReportZipper.MAX_ZIP_SIZE_BYTES
                ) {
                    Logger.w(LOG_TAG_UI, "$TAG support zip over size limit, rebuilding without trace logs")
                    supportZip.delete()
                    supportZip = buildSupportZip(
                        diagFile,
                        wirelogBytes,
                        attachedProcInfo,
                        attachedBugZip,
                        consoleLogs,
                        rpnLogs,
                        null
                    )
                }
                traceLogs?.let {
                    if (it.exists() && !it.delete()) {
                        Logger.w(LOG_TAG_UI, "$TAG failed to delete temporary trace log attachment")
                    }
                }
                rpnLogs?.let {
                    if (it.exists() && !it.delete()) {
                        Logger.w(LOG_TAG_UI, "$TAG failed to delete temporary RPN log attachment")
                    }
                }
                consoleLogs?.let {
                    if (it.exists() && !it.delete()) {
                        Logger.w(LOG_TAG_UI, "$TAG failed to delete temporary console log attachment")
                    }
                }
                if (supportZip != null && supportZip.length() > BugReportZipper.MAX_ZIP_SIZE_BYTES) {
                    supportZip.delete()
                    throw IllegalStateException("Support attachment exceeds the email size limit")
                }

                val emailBody = buildEmailBody(description, category, emailStatus)

                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    setLoading(false)
                    launchEmailIntent(emailBody, supportZip, category, currentValidStatus)
                }
            } catch (e: Exception) {
                Logger.e(LOG_TAG_UI, "$TAG collectAndSend error: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    setLoading(false)
                    Toast.makeText(
                        this@CustomerSupportActivity,
                        getString(R.string.support_error_collect),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun buildDiagnosticText(
        description: String,
        category: String?,
        statuses: List<SubscriptionStatus>,
        history: List<com.celzero.bravedns.database.SubscriptionStateHistory>,
        entitlementJson: String? = null,
        deviceIdsByAccountId: Map<String, String> = emptyMap(),
    ): String {
        // Use plain ASCII separators only: Unicode box-drawing characters (===, ---, arrows)
        // get mangled by email clients and devices that mis-detect encoding.
        val heavy = "===========================================================\n"
        val light = "-----------------------------------------------------------\n"
        val sb = StringBuilder()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.getDefault()).format(Date())
        val versionName = appVersionName()

        sb.append(heavy)
        sb.append("  RPN DIAGNOSTIC REPORT\n")
        sb.append(heavy)
        sb.append("Generated   : $now\n")
        sb.append("App version : $versionName\n")
        sb.append("Flavour     : ${appFlavour()}\n")
        sb.append("Device      : ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n")
        sb.append("Android     : ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})\n")
        sb.append("Package     : $packageName\n")
        sb.append("\n")

        sb.append(light)
        sb.append("  USER DESCRIPTION\n")
        sb.append(light)
        if (category != null) sb.append("Category : $category\n")
        sb.append(description.ifEmpty { "(no description provided)" })
        sb.append("\n\n")

        sb.append(light)
        sb.append("  SUBSCRIPTION STATUS (${statuses.size} row(s))\n")
        sb.append(light)
        if (statuses.isEmpty()) {
            sb.append("  No subscription records found.\n")
        } else {
            statuses.forEachIndexed { idx, s ->
                sb.append("\n  -- Row ${idx + 1} ----------------------------------\n")
                sb.append("  id               : ${s.id}\n")
                sb.append("  status           : ${SubscriptionStatus.SubscriptionState.fromId(s.status).name} (${s.status})\n")
                sb.append("  productId        : ${s.productId}\n")
                sb.append("  planId           : ${s.planId}\n")
                sb.append("  productTitle     : ${s.productTitle}\n")
                sb.append("  purchaseToken    : ${s.purchaseToken}\n")
                sb.append("  orderId          : ${s.orderId.ifEmpty { "N/A" }}\n")
                // accountId: max 12 chars visible, rest redacted
                sb.append("  accountId        : ${redactId(s.accountId)}\n")
                val deviceId = if (SubscriptionStatus.hasDeviceId(s.deviceId)) {
                    deviceIdsByAccountId[s.accountId].orEmpty()
                } else {
                    ""
                }
                sb.append("  deviceId         : ${SupportDiagnostics.redactDid(deviceId)}\n")
                sb.append("  purchaseTime     : ${formatTs(s.purchaseTime)}\n")
                sb.append("  billingExpiry    : ${formatTs(s.billingExpiry)}\n")
                sb.append("  accountExpiry    : ${formatTs(s.accountExpiry)}\n")
                sb.append("  lastUpdatedTs    : ${formatTs(s.lastUpdatedTs)}\n")
                sb.append("  previousProductId: ${s.previousProductId.ifEmpty { "N/A" }}\n")
                sb.append("  previousToken    : ${s.previousPurchaseToken.ifEmpty { "N/A" }}\n")
                sb.append("  replacedAt       : ${if (s.replacedAt > 0) formatTs(s.replacedAt) else "N/A"}\n")
                // sessionToken truncated to 32 chars - it can be very long
                val tokenDisplay = if (s.sessionToken.length > 32)
                    s.sessionToken.take(32) + "..." else s.sessionToken
                sb.append("  sessionToken     : $tokenDisplay\n")
            }
        }
        sb.append("\n")

        sb.append(light)
        sb.append("  STATE HISTORY (${history.size} of last $MAX_HISTORY_ENTRIES)\n")
        sb.append(light)
        if (history.isEmpty()) {
            sb.append("  No history records found.\n")
        } else {
            history.forEach { h ->
                val from = SubscriptionStatus.SubscriptionState.fromId(h.fromState).name.removePrefix("STATE_")
                val to   = SubscriptionStatus.SubscriptionState.fromId(h.toState).name.removePrefix("STATE_")
                sb.append("  ${formatTs(h.timestamp)}  $from -> $to")
                if (!h.reason.isNullOrBlank()) sb.append("  [${h.reason}]")
                sb.append("\n")
            }
        }
        sb.append("\n")

        if (!entitlementJson.isNullOrBlank()) {
            sb.append(light)
            sb.append("  ENTITLEMENT JSON\n")
            sb.append(light)
            sb.append(entitlementJson)
            sb.append("\n\n")
        }

        sb.append(heavy)
        sb.append("  END OF REPORT\n")
        sb.append(heavy)

        return sb.toString()
    }

    /**
     * All subscription data, stats, and history are in the attached diagnostic file.
     */
    private fun buildEmailBody(
        description: String,
        category: String?,
        supportStatus: SubscriptionStatus?,
    ): String {
        val sb = StringBuilder()

        sb.append("Hello Rethink Support,\n\n")

        if (category != null) {
            sb.append("Issue category: $category\n\n")
        }

        sb.append(
            description.ifEmpty { "(No description provided, please see the attached diagnostic file for details.)" }
        )

        sb.append("\n\n")
        sb.append("--- App info ---\n")
        sb.append("App version : ${appVersionName()}\n")
        sb.append("Flavour     : ${appFlavour()}\n")
        sb.append("Android     : ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})\n")
        sb.append("\n")
        sb.append(SupportDiagnostics.formatAccountInfo(supportStatus))
        sb.append("Subscription status, state history, proxy statistics, and available recent console logs\n")
        sb.append("are included in the attached diagnostic ZIP.\n\n")
        sb.append("--\nSent via RPN Support")

        return sb.toString()
    }

    private fun prepareWirelogAttachment(otherAttachmentsSize: Long): ByteArray? {
        val srcFile = File(filesDir, "${Logger.WIRELOG_FOLDER_NAME}/${Logger.WIRELOG_FILE_NAME}")
        if (!srcFile.exists() || srcFile.length() == 0L) return null
        return try {
            val maxBytes = if (otherAttachmentsSize > OTHER_ATTACH_THRESHOLD_BYTES) {
                WIRELOG_ATTACH_LIMIT_BYTES
            } else {
                Logger.WIRELOG_MAX_SIZE_BYTES
            }
            readTailBytes(srcFile, maxBytes)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_UI, "$TAG prepareWirelogAttachment error: ${e.message}", e)
            null
        }
    }

    private fun readTailBytes(file: File, maxBytes: Long): ByteArray {
        val size = file.length()
        val start = maxOf(0L, size - maxBytes)
        return java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val toRead = (size - start).toInt()
            val buf = ByteArray(toRead)
            raf.readFully(buf)
            buf
        }
    }

    private fun buildSupportZip(
        diagFile: File?,
        wirelogBytes: ByteArray?,
        procInfoAttachment: Pair<String, ByteArray>?,
        bugZip: File?,
        consoleLogs: File?,
        rpnLogs: File?,
        traceLogs: File?
    ): File? {
        if (diagFile == null && wirelogBytes == null && procInfoAttachment == null &&
            bugZip == null && consoleLogs == null && rpnLogs == null && traceLogs == null
        ) {
            return null
        }
        return try {
            val outFile = File(File(filesDir, "support").also { it.mkdirs() }, SUPPORT_ZIP_FILE_NAME)
            java.util.zip.ZipOutputStream(outFile.outputStream().buffered()).use { zos ->
                diagFile?.takeIf { it.exists() }?.let {
                    zos.putNextEntry(java.util.zip.ZipEntry("diagnostic_report.txt"))
                    it.inputStream().use { ins -> ins.copyTo(zos) }
                    zos.closeEntry()
                }
                procInfoAttachment?.takeIf { it.second.isNotEmpty() }?.let { (name, bytes) ->
                    zos.putNextEntry(java.util.zip.ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
                wirelogBytes?.takeIf { it.isNotEmpty() }?.let {
                    zos.putNextEntry(java.util.zip.ZipEntry("wirelogs.txt"))
                    zos.write(it)
                    zos.closeEntry()
                }
                bugZip?.takeIf { it.exists() }?.let {
                    zos.putNextEntry(java.util.zip.ZipEntry("bugreport.zip"))
                    it.inputStream().use { ins -> ins.copyTo(zos) }
                    zos.closeEntry()
                }
                rpnLogs?.takeIf { it.exists() && it.length() > 0L }?.let {
                    zos.putNextEntry(java.util.zip.ZipEntry(SUPPORT_RPN_LOG_FILE_NAME))
                    it.inputStream().use { ins -> ins.copyTo(zos) }
                    zos.closeEntry()
                }
                consoleLogs?.takeIf { it.exists() && it.length() > 0L }?.let {
                    zos.putNextEntry(java.util.zip.ZipEntry(SUPPORT_CONSOLE_LOG_FILE_NAME))
                    it.inputStream().use { ins -> ins.copyTo(zos) }
                    zos.closeEntry()
                }
                traceLogs?.takeIf { it.exists() && it.length() > 0L }?.let {
                    zos.putNextEntry(java.util.zip.ZipEntry(SUPPORT_TRACE_LOG_FILE_NAME))
                    it.inputStream().use { ins -> ins.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            outFile
        } catch (e: Exception) {
            Logger.e(LOG_TAG_UI, "$TAG buildSupportZip error: ${e.message}", e)
            null
        }
    }

    /** Returns [bytes] compressed as a single-entry zip named [entryName]. */
    private fun zipBytes(entryName: String, bytes: ByteArray): ByteArray {
        return java.io.ByteArrayOutputStream().also { bos ->
            java.util.zip.ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry(entryName))
                zos.write(bytes)
                zos.closeEntry()
            }
        }.toByteArray()
    }

    /**
     * If [bugZip] exceeds [BUG_ZIP_TRIM_THRESHOLD_BYTES], returns a trimmed copy
     * (cacheDir/bugreport_trimmed.zip) keeping only the newest entries that fit
     * within [BUG_ZIP_TRIM_BUDGET_BYTES] of uncompressed data — always at least
     * the single newest entry. Falls back to the original zip on any error.
     */
    private fun trimBugZipIfNeeded(bugZip: File): File {
        if (bugZip.length() <= BUG_ZIP_TRIM_THRESHOLD_BYTES) return bugZip

        val trimmed = File(cacheDir, "bugreport_trimmed.zip")
        try {
            java.util.zip.ZipFile(bugZip).use { zf ->
                // newest first; ZipEntry.time reflects when the entry was written
                val newestFirst = zf.entries().toList()
                    .filter { !it.isDirectory }
                    .sortedByDescending { it.time }

                java.util.zip.ZipOutputStream(trimmed.outputStream().buffered()).use { zos ->
                    var kept = 0L
                    for (e in newestFirst) {
                        val entrySize = (if (e.size > 0) e.size else zf.getInputStream(e).use { it.available().toLong() })
                        if (kept > 0 && kept + entrySize > BUG_ZIP_TRIM_BUDGET_BYTES) break
                        zf.getInputStream(e).use { ins ->
                            zos.putNextEntry(java.util.zip.ZipEntry(e.name))
                            ins.copyTo(zos)
                            zos.closeEntry()
                        }
                        kept += entrySize
                    }
                }
            }
            Logger.i(LOG_TAG_UI, "$TAG trimmed bugzip: ${bugZip.length()} -> ${trimmed.length()} bytes")
            return trimmed
        } catch (e: Exception) {
            Logger.w(LOG_TAG_UI, "$TAG trim bugzip error: ${e.message}", e)
            trimmed.delete()
            return bugZip
        }
    }

    private fun writeDiagFile(content: String): File? {
        return try {
            val dir = File(filesDir, "support").also { it.mkdirs() }
            val file = File(dir, DIAG_FILE_NAME)
            file.writeText(content, Charsets.UTF_8)
            file
        } catch (e: Exception) {
            Logger.e(LOG_TAG_UI, "$TAG writeDiagFile error: ${e.message}", e)
            null
        }
    }

    private fun getFileUri(file: File?): Uri? {
        file ?: return null
        return try {
            if (file.exists()) {
                FileProvider.getUriForFile(
                    applicationContext,
                    BugReportZipper.FILE_PROVIDER_NAME,
                    file
                )
            } else null
        } catch (e: Exception) {
            Logger.e(LOG_TAG_UI, "$TAG getFileUri error: ${e.message}", e)
            null
        }
    }

    private fun launchEmailIntent(
        body: String,
        supportZip: File?,
        category: String?,
        currentValidStatus: SubscriptionStatus?,
    ) {
        try {
            val subject = SupportDiagnostics.buildSubject(category, currentValidStatus)
            val email = getString(R.string.about_mail_to)
            val zipUri = getFileUri(supportZip)

            val intent = if (zipUri != null) {
                Intent(Intent.ACTION_SEND).apply {
                    type = "message/rfc822"
                    putExtra(Intent.EXTRA_EMAIL, arrayOf(email))
                    putExtra(Intent.EXTRA_SUBJECT, subject)
                    putExtra(Intent.EXTRA_TEXT, body)
                    putExtra(Intent.EXTRA_STREAM, zipUri)
                    clipData = ClipData.newUri(contentResolver, "Support Diagnostics", zipUri)
                    flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                }
            } else {
                Intent(Intent.ACTION_SEND).apply {
                    type = "message/rfc822"
                    putExtra(Intent.EXTRA_EMAIL, arrayOf(email))
                    putExtra(Intent.EXTRA_SUBJECT, subject)
                    putExtra(Intent.EXTRA_TEXT, body)
                }
            }

            startActivity(
                Intent.createChooser(intent, getString(R.string.support_email_chooser_title))
            )
        } catch (e: Exception) {
            Logger.e(LOG_TAG_UI, "$TAG launchEmailIntent error: ${e.message}", e)
            Toast.makeText(this, getString(R.string.support_error_email), Toast.LENGTH_LONG).show()
        }
    }

    /** Returns the app version name, falling back to "?" on error. */
    private fun appVersionName(): String =
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" }
            .getOrElse { "?" }

    /**
     * Returns the distribution channel of the installed build: "play",
     * "fdroid", "website", "izzy", "alpha" or "unknown". IzzyOnDroid builds
     * use the fdroid flavor with an ".izzy" application id suffix, similar to
     * the ".alpha" suffix used by alpha builds.
     */
    private fun appFlavour(): String {
        return when {
            packageName.contains(".izzy") -> "izzy"
            packageName.contains(".alpha") -> Constants.BUILD_TYPE_ALPHA
            Utilities.isPlayStoreFlavour() -> Constants.FLAVOR_PLAY
            Utilities.isFdroidFlavour() -> Constants.FLAVOR_FDROID
            Utilities.isWebsiteFlavour() -> Constants.FLAVOR_WEBSITE
            else -> BuildConfig.FLAVOR_releaseChannel
        }
    }

    /**
     * Redacts a sensitive ID (accountId, cid, etc.) so that at most the first
     * 12 characters are visible and the rest is replaced with "***".
     *
     * Examples:
     *   "37e3d67bc99b89eb4ac600f7ffdb4019" → "37e3d67bc99b***"
     *   "short123" → "short123"  (≤12 chars shown as-is)
     *   "" → "-"
     */
    private fun redactId(id: String): String {
        if (id.isEmpty()) return "N/A"
        return if (id.length > 12) "${id.take(12)}***" else id
    }

    private fun setLoading(loading: Boolean) {
        b.btnSendEmail.isEnabled = !loading
        b.btnSendEmail.text = if (loading)
            getString(R.string.support_btn_sending)
        else
            getString(R.string.about_bug_report_dialog_positive_btn)
        b.layoutLoading.isVisible = loading
        // the bar's height changes with the loading row; refresh after re-layout
        b.nestedScroll.post { updateScrollPadding() }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        currentFocus?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    private fun formatTs(ms: Long): String {
        if (ms <= 0L || ms == Long.MAX_VALUE) return "N/A"
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ms))
    }
}
