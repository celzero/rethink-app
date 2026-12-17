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
package com.celzero.bravedns.service

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import com.celzero.bravedns.R
import java.util.Locale
import kotlin.math.roundToInt

internal data class NotificationTrafficText(
    val collapsed: CharSequence,
    val expanded: CharSequence,
    val dedupKey: String
)

/**
 * Formats trailing-10m traffic + trend cue, trailing-24h traffic totals, and
 * 24h shield impact (block rate, DNS/Firewall breakdown, and 10m delta) for
 * [BraveVPNService]'s ongoing foreground notification using standard Android
 * typography spans (bold metric values only, no color spans).
 */
internal object NotificationTrafficFormatter {
    private const val KB = 1024.0
    private const val MB = KB * 1024.0
    private const val GB = MB * 1024.0
    private const val TB = GB * 1024.0

    private const val MB_ROUND_THRESHOLD = 1023.5 * KB
    private const val GB_ROUND_THRESHOLD = 1023.5 * MB
    private const val TB_ROUND_THRESHOLD = 1023.95 * GB

    private const val MIN_TREND_BUCKETS = 3
    private const val BUSY_TREND_RATIO = 1.5
    private const val QUIET_TREND_RATIO = 0.4
    private const val MIN_BUSY_BYTES_10M = 100L * 1024L

    private const val ARG_START = '\uE000'
    private const val ARG_END = '\uE001'
    private const val GROUP_SEPARATOR = " | "
    private const val ITEM_SEPARATOR = ", "
    private const val WINDOW_10M = "10m"
    private const val WINDOW_24H = "24h"

    internal data class Templates(
        val lastWindow: String,
        val trendQuiet: String,
        val trendNormal: String,
        val avgLabel: String,
        val blockedLabel: String,
        val blockedLower: String,
        val dnsLabel: String,
        val firewallLabel: String,
        val blocked10mDelta: String
    ) {
        companion object {
            fun fromContext(context: Context): Templates = Templates(
                lastWindow = context.getString(R.string.notif_traffic_last_window),
                trendQuiet = context.getString(R.string.notif_traffic_trend_quiet),
                trendNormal = context.getString(R.string.notif_traffic_trend_normal),
                avgLabel = context.getString(R.string.logs_card_traffic_stat_avg),
                blockedLabel = context.getString(R.string.lbl_blocked),
                blockedLower = context.getString(R.string.firewall_status_blocked),
                dnsLabel = context.getString(R.string.app_mode_dns),
                firewallLabel = context.getString(R.string.app_mode_firewall),
                blocked10mDelta = context.getString(R.string.notif_traffic_blocked_10m_delta)
            )
        }
    }

    fun formatBytes(bytes: Long, locale: Locale = Locale.getDefault()): String {
        val safe = bytes.coerceAtLeast(0L)
        val v = safe.toDouble()
        return when {
            v >= TB_ROUND_THRESHOLD -> String.format(locale, "%.1f TB", v / TB)
            v >= GB_ROUND_THRESHOLD -> String.format(locale, "%.1f GB", v / GB)
            v >= 10.0 * MB -> String.format(locale, "%.0f MB", v / MB)
            v >= MB_ROUND_THRESHOLD -> String.format(locale, "%.1f MB", v / MB)
            v >= KB -> String.format(locale, "%.0f KB", v / KB)
            else -> String.format(locale, "%d B", safe)
        }
    }

    fun formatCount(count: Long, locale: Locale = Locale.getDefault()): String {
        val safe = count.coerceAtLeast(0L)
        if (safe < 1_000L) return safe.toString()
        val v = safe.toDouble()
        return when {
            v >= 999_500_000.0 -> formatCompactUnit(v / 1_000_000_000.0, "B", locale)
            v >= 999_500.0 -> formatCompactUnit(v / 1_000_000.0, "M", locale)
            else -> formatCompactUnit(v / 1_000.0, "K", locale)
        }
    }

    private fun formatCompactUnit(scaled: Double, suffix: String, locale: Locale): String {
        if (scaled >= 9.95) return String.format(locale, "%.0f%s", scaled, suffix)
        val rounded = (scaled * 10.0).roundToInt() / 10.0
        return if (rounded == rounded.toLong().toDouble()) {
            String.format(locale, "%.0f%s", rounded, suffix)
        } else {
            String.format(locale, "%.1f%s", rounded, suffix)
        }
    }

    fun formatMultiplier(ratio: Double, locale: Locale = Locale.getDefault()): String {
        val safe = ratio.coerceAtLeast(0.0)
        return when {
            safe >= 99.5 -> "99+×"
            safe >= 9.95 -> String.format(locale, "%.0f×", safe)
            else -> String.format(locale, "%.1f×", safe)
        }
    }

    fun formatPercent(
        blocked: Long,
        allowed: Long,
        locale: Locale = Locale.getDefault()
    ): String? {
        if (blocked <= 0L || allowed <= 0L) return null
        val pct = ((blocked * 100.0) / (blocked + allowed)).roundToInt().coerceIn(1, 99)
        return String.format(locale, "%d%%", pct)
    }

    fun format(
        context: Context,
        summary: NotificationTrafficSummary?,
        blockedSummary: NotificationBlockedSummary?,
        locale: Locale = Locale.getDefault()
    ): NotificationTrafficText? {
        return formatTemplates(
            templates = Templates.fromContext(context),
            summary = summary,
            blockedSummary = blockedSummary,
            locale = locale
        )
    }

    internal fun formatTemplates(
        templates: Templates,
        summary: NotificationTrafficSummary?,
        blockedSummary: NotificationBlockedSummary?,
        locale: Locale = Locale.getDefault()
    ): NotificationTrafficText? {
        val hasTraffic = summary != null && (
            summary.rxBytes10m > 0L ||
                summary.txBytes10m > 0L ||
                summary.rxBytes24h > 0L ||
                summary.txBytes24h > 0L
            )
        val hasBlockedPositive = blockedSummary != null && blockedSummary.blocked24h > 0L

        if (!hasTraffic && !hasBlockedPositive) {
            return null
        }

        val lines = ArrayList<Pair<CharSequence, String>>(3)
        var line24h: Pair<CharSequence, String>? = null
        var rx24hStr = ""
        var tx24hStr = ""
        if (summary != null && hasTraffic) {
            lines.add(formatLast10mLine(templates, summary, locale))
            rx24hStr = formatBytes(summary.rxBytes24h, locale)
            tx24hStr = formatBytes(summary.txBytes24h, locale)
            line24h = formatRich(
                templates.lastWindow,
                locale,
                WINDOW_24H,
                formatTxRx(tx24hStr, rx24hStr).first
            )
            lines.add(line24h)
        }

        var lineBlocked: Pair<CharSequence, String>? = null
        var blockedPctStr: String? = null
        var blockedCountStr = ""
        if (blockedSummary != null) {
            val blocked24h = blockedSummary.blocked24h.coerceAtLeast(0L)
            val allowed24h = blockedSummary.allowed24h.coerceAtLeast(0L)
            blockedPctStr = formatPercent(blocked24h, allowed24h, locale)
            blockedCountStr = formatCount(blocked24h, locale)
            lineBlocked = formatBlockedLine(templates, blockedSummary, blockedCountStr, blockedPctStr, locale)
            lines.add(lineBlocked)
        }

        if (lines.isEmpty()) return null

        val collapsedPair: Pair<CharSequence, String> = when {
            hasTraffic && hasBlockedPositive -> {
                val blockedPart = formatBoldWithLabel(
                    blockedPctStr ?: blockedCountStr,
                    templates.blockedLower
                )
                val collapsedTxRx = formatTxRx(tx24hStr, rx24hStr)
                val spannable = SpannableStringBuilder(blockedPart.first)
                    .append(GROUP_SEPARATOR)
                    .append(collapsedTxRx.first)
                spannable to "${blockedPart.second}$GROUP_SEPARATOR${collapsedTxRx.second}"
            }
            line24h != null -> line24h
            lineBlocked != null -> lineBlocked
            else -> lines.first()
        }

        val expanded = SpannableStringBuilder()
        val expandedPlain = StringBuilder()
        for (i in lines.indices) {
            if (i > 0) {
                expanded.append('\n')
                expandedPlain.append('\n')
            }
            expanded.append(lines[i].first)
            expandedPlain.append(lines[i].second)
        }

        return NotificationTrafficText(
            collapsed = collapsedPair.first,
            expanded = expanded,
            dedupKey = "${collapsedPair.second}\n$expandedPlain"
        )
    }

    private fun formatLast10mLine(
        templates: Templates,
        summary: NotificationTrafficSummary,
        locale: Locale
    ): Pair<CharSequence, String> {
        val rx10m = summary.rxBytes10m.coerceAtLeast(0L)
        val tx10m = summary.txBytes10m.coerceAtLeast(0L)
        val total10m = rx10m + tx10m
        if (total10m == 0L) {
            return formatRich(templates.lastWindow, locale, WINDOW_10M, bold(templates.trendQuiet))
        }

        val rx10mStr = formatBytes(rx10m, locale)
        val tx10mStr = formatBytes(tx10m, locale)
        val base = formatRich(
            templates.lastWindow,
            locale,
            WINDOW_10M,
            formatTxRx(tx10mStr, rx10mStr).first
        )
        if (summary.activeBuckets24h < MIN_TREND_BUCKETS || summary.avgBytes10m24h <= 0L) {
            return base
        }

        val ratio = total10m.toDouble() / summary.avgBytes10m24h.toDouble()
        val trendPart: CharSequence = when {
            ratio >= BUSY_TREND_RATIO && total10m >= MIN_BUSY_BYTES_10M ->
                SpannableStringBuilder("▲ ")
                    .append(bold(formatMultiplier(ratio, locale)))
                    .append(' ')
                    .append(templates.avgLabel)
            ratio <= QUIET_TREND_RATIO -> templates.trendQuiet
            else -> templates.trendNormal
        }
        val spannable = SpannableStringBuilder(base.first)
            .append(GROUP_SEPARATOR)
            .append(trendPart)
        return spannable to "${base.second}$GROUP_SEPARATOR$trendPart"
    }

    private fun formatBlockedLine(
        templates: Templates,
        blockedSummary: NotificationBlockedSummary,
        blockedCountStr: String,
        blockedPctStr: String?,
        locale: Locale
    ): Pair<CharSequence, String> {
        val blocked24h = blockedSummary.blocked24h.coerceAtLeast(0L)
        val baseSpannable = SpannableStringBuilder(templates.blockedLabel)
            .append(" (")
            .append(WINDOW_24H)
            .append("): ")
            .append(bold(blockedCountStr))
        val basePlain = StringBuilder()
            .append(templates.blockedLabel)
            .append(" (")
            .append(WINDOW_24H)
            .append("): ")
            .append(blockedCountStr)
        if (blocked24h > 0L && blockedPctStr != null) {
            baseSpannable.append(" (").append(bold(blockedPctStr)).append(')')
            basePlain.append(" (").append(blockedPctStr).append(')')
        }
        val base = baseSpannable to basePlain.toString()
        if (blocked24h == 0L) {
            return base
        }

        val layers = ArrayList<Pair<CharSequence, String>>(2)
        val dnsBlocked = blockedSummary.dnsBlocked24h.coerceAtLeast(0L)
        val fwBlocked = blockedSummary.firewallBlocked24h.coerceAtLeast(0L)
        val blocked10m = blockedSummary.blocked10m.coerceAtLeast(0L)
        if (dnsBlocked > 0L) {
            layers.add(formatBoldWithLabel(formatCount(dnsBlocked, locale), templates.dnsLabel))
        }
        if (fwBlocked > 0L) {
            layers.add(formatBoldWithLabel(formatCount(fwBlocked, locale), templates.firewallLabel))
        }

        val groups = ArrayList<Pair<CharSequence, String>>(2)
        if (layers.isNotEmpty()) {
            val layerSpannable = SpannableStringBuilder()
            val layerPlain = StringBuilder()
            for (i in layers.indices) {
                if (i > 0) {
                    layerSpannable.append(ITEM_SEPARATOR)
                    layerPlain.append(ITEM_SEPARATOR)
                }
                layerSpannable.append(layers[i].first)
                layerPlain.append(layers[i].second)
            }
            groups.add(layerSpannable to layerPlain.toString())
        }
        if (blocked10m > 0L) {
            groups.add(formatRich(templates.blocked10mDelta, locale, bold(formatCount(blocked10m, locale))))
        }

        if (groups.isEmpty()) return base

        val spannable = SpannableStringBuilder(base.first)
        val plain = StringBuilder(base.second)
        for (group in groups) {
            spannable.append(GROUP_SEPARATOR).append(group.first)
            plain.append(GROUP_SEPARATOR).append(group.second)
        }
        return spannable to plain.toString()
    }

    private fun formatTxRx(txStr: String, rxStr: String): Pair<CharSequence, String> {
        val spannable = SpannableStringBuilder("↑ ")
            .append(bold(txStr))
            .append(", ↓ ")
            .append(bold(rxStr))
        return spannable to "↑ $txStr, ↓ $rxStr"
    }

    private fun formatBoldWithLabel(value: String, label: String): Pair<CharSequence, String> {
        val spannable = SpannableStringBuilder(bold(value))
            .append(' ')
            .append(label)
        return spannable to "$value $label"
    }

    private fun bold(text: String): CharSequence {
        if (text.isEmpty()) return text
        return SpannableString(text).apply {
            setSpan(StyleSpan(Typeface.BOLD), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun formatRich(
        template: String,
        locale: Locale,
        vararg args: CharSequence
    ): Pair<CharSequence, String> {
        val markers = Array<Any>(args.size) { i -> "$ARG_START$i$ARG_END" }
        val formatted = String.format(locale, template, *markers)
        val spannable = SpannableStringBuilder()
        val plain = StringBuilder(formatted.length)
        var i = 0
        while (i < formatted.length) {
            val ch = formatted[i]
            if (ch == ARG_START) {
                val end = formatted.indexOf(ARG_END, i + 1)
                if (end > i + 1) {
                    val idx = formatted.substring(i + 1, end).toIntOrNull()
                    if (idx != null && idx in args.indices) {
                        val arg = args[idx]
                        spannable.append(arg)
                        plain.append(arg.toString())
                        i = end + 1
                        continue
                    }
                }
            }
            spannable.append(ch)
            plain.append(ch)
            i++
        }
        return spannable to plain.toString()
    }
}
