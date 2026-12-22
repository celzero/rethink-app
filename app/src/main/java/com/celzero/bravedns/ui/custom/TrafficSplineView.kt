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
package com.celzero.bravedns.ui.custom

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.celzero.bravedns.R
import com.celzero.bravedns.util.UIUtils
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Dual-lane Upload (top) and Download (bottom) quantile wave chart for the
 * home-screen traffic card. Both lanes grow upward from their own baseline on
 * independent logarithmic rate scales so quieter upload traffic remains
 * clearly readable alongside download bursts.
 *
 * Each lane embeds a directional up/down icon with its byte total (plus the
 * inspected 10-minute window when tapped) and lane-colored pattern swatches
 * mapped directly to min (P25–P75 band), avg (P50 spline), and max (dashed P99
 * crest) rate readouts along the upper edge of the wave.
 * Upload renders in the theme's sky blue upload accent and download in the
 * theme's violet/plum download accent. All four quantile curves share identical
 * smoothing and monotonic clamping so P50 never escapes P25-P75 and P75 never
 * exceeds P99. Sampled idle buckets rest continuously on the baseline while
 * unsampled (VPN-off) periods render as shaded vertical bands.
 *
 * Tapping any slot selects that 10-minute bucket (snapping within fingertip
 * radius to nearby sampled waves), draws a vertical inspection cursor across
 * both lanes, and notifies [onSlotSelected]; tapping near the selected slot
 * again clears the selection.
 */
class TrafficSplineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class Slot(
        val startMs: Long = 0L,
        val txBytes: Long = 0L,
        val rxBytes: Long = 0L,
        val txP25: Float,
        val txP50: Float,
        val txP75: Float,
        val txP99: Float,
        val rxP25: Float,
        val rxP50: Float,
        val rxP75: Float,
        val rxP99: Float,
        // false for buckets without rate samples: dimmed background band
        val sampled: Boolean
    )

    data class LaneHud(
        val totalLabel: String,
        val p25: Long,
        val p50: Long,
        val p75: Long,
        val p99: Long,
        val liveRate: Long? = null
    )

    /** Reports the tapped slot index, or null when the selection was cleared. */
    var onSlotSelected: ((Int?) -> Unit)? = null

    /**
     * Reports the left/start Y-axis gutter width in pixels whenever layout or
     * scale changes, so sibling hour-axis labels align with the plotted width.
     */
    var onPlotStartInsetChanged: ((Int) -> Unit)? = null
        set(value) {
            field = value
            val current = lastReportedPlotLeftPx
            if (value != null && current >= 0) {
                post { value.invoke(current) }
            }
        }

    private var lightTheme = isLightThemeBySystem()

    private var slots: List<Slot> = emptyList()
    private var sampledFlags: BooleanArray = BooleanArray(0)
    private var rxHud: LaneHud = LaneHud("", 0L, 0L, 0L, 0L)
    private var txHud: LaneHud = LaneHud("", 0L, 0L, 0L, 0L)
    private var inspectedWindowLabel: String? = null
    private val hudStatLabels = arrayOf(
        context.getString(R.string.logs_card_traffic_stat_min),
        context.getString(R.string.logs_card_traffic_stat_avg),
        context.getString(R.string.logs_card_traffic_stat_max)
    )

    private var selectedIndex = -1
    private var selectedStartMs = -1L
    private var lastReportedPlotLeftPx = -1

    // touch tracking for swipe-safe tap-to-inspect inside ViewPager2
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var trackingTap = false

    // lane geometry, recomputed on size/data changes
    private var slotPitch = 0f
    private var plotLeft = 0f
    private var plotRight = 0f
    private var yAxisIncludePerSec = true
    private var yAxisTextSizePx = 0f
    private var rxLaneTop = 0f
    private var rxPlotTop = 0f
    private var rxLaneBottom = 0f
    private var txLaneTop = 0f
    private var txPlotTop = 0f
    private var txLaneBottom = 0f
    private var rxScale = MIN_SCALE_BYTES_PER_SEC
    private var txScale = MIN_SCALE_BYTES_PER_SEC
    private var rxPeakRate = 0f
    private var txPeakRate = 0f
    private var rxPeakIndex = -1
    private var txPeakIndex = -1
    private var rxRawPeakRate = 0f
    private var txRawPeakRate = 0f

    private var seriesRxP25: FloatArray = FloatArray(0)
    private var seriesRxP50: FloatArray = FloatArray(0)
    private var seriesRxP75: FloatArray = FloatArray(0)
    private var seriesRxP99: FloatArray = FloatArray(0)
    private var seriesTxP25: FloatArray = FloatArray(0)
    private var seriesTxP50: FloatArray = FloatArray(0)
    private var seriesTxP75: FloatArray = FloatArray(0)
    private var seriesTxP99: FloatArray = FloatArray(0)
    private var stoppedBands: List<Pair<Int, Int>> = emptyList()

    private var hudTotalBaseSizePx = 0f
    private var hudQuantBaseSizePx = 0f

    // Reusable per-frame scratch and cached display structures (no allocations in onDraw)
    private class CachedHudDisplay(
        val hud: LaneHud,
        val windowBadge: String?,
        val leftText: String,
        val windowText: String?,
        val liveRateTextFull: String?,
        val liveRateTextCompact: String?,
        val qRunsFull: Array<List<HudTextRun>>,
        val qRunsCompact: Array<List<HudTextRun>>
    )

    private var cachedTxHudDisplay: CachedHudDisplay? = null
    private var cachedRxHudDisplay: CachedHudDisplay? = null
    private var cachedTxMaxValueText = ""
    private var cachedTxMaxUnitText = ""
    private var cachedRxMaxValueText = ""
    private var cachedRxMaxUnitText = ""
    private var cachedZeroValueText = ""
    private var cachedZeroUnitText = ""
    private var cachedTxPeakRateKey = Long.MIN_VALUE
    private var cachedTxPeakRuns: List<HudTextRun> = emptyList()
    private var cachedRxPeakRateKey = Long.MIN_VALUE
    private var cachedRxPeakRuns: List<HudTextRun> = emptyList()

    private var scratchCenter = FloatArray(0)
    private var scratchHalfWidth = FloatArray(0)
    private var scratchCenterTangents = FloatArray(0)
    private var scratchWidthTangents = FloatArray(0)
    private var scratchSplineY = FloatArray(0)
    private var scratchSplineTangents = FloatArray(0)
    private var scratchSecants = FloatArray(0)

    private fun ensureSplineScratch(pointCount: Int) {
        if (scratchCenter.size >= pointCount) return
        scratchCenter = FloatArray(pointCount)
        scratchHalfWidth = FloatArray(pointCount)
        scratchCenterTangents = FloatArray(pointCount)
        scratchWidthTangents = FloatArray(pointCount)
        scratchSplineY = FloatArray(pointCount)
        scratchSplineTangents = FloatArray(pointCount)
        scratchSecants = FloatArray(pointCount)
    }

    private fun buildHudDisplay(hud: LaneHud, windowBadge: String?): CachedHudDisplay {
        val liveRate = if (windowBadge == null) hud.liveRate else null
        return CachedHudDisplay(
            hud = hud,
            windowBadge = windowBadge,
            leftText = hud.totalLabel,
            windowText = windowBadge?.let { " · $it" },
            liveRateTextFull = liveRate?.let { formatCompactRate(it, includePerSec = true) },
            liveRateTextCompact = liveRate?.let { formatCompactRate(it, includePerSec = false) },
            qRunsFull = arrayOf(
                splitValueAndUnitRuns(formatCompactRate(hud.p25, includePerSec = true)),
                splitValueAndUnitRuns(formatCompactRateRange(hud.p50, hud.p75, includePerSec = true)),
                splitValueAndUnitRuns(formatCompactRate(hud.p99, includePerSec = true))
            ),
            qRunsCompact = arrayOf(
                splitValueAndUnitRuns(formatCompactRate(hud.p25, includePerSec = false)),
                splitValueAndUnitRuns(formatCompactRateRange(hud.p50, hud.p75, includePerSec = false)),
                splitValueAndUnitRuns(formatCompactRate(hud.p99, includePerSec = false))
            )
        )
    }

    private fun getOrUpdateHudDisplay(isUp: Boolean, hud: LaneHud, windowBadge: String?): CachedHudDisplay {
        val existing = if (isUp) cachedTxHudDisplay else cachedRxHudDisplay
        if (existing != null && existing.hud == hud && existing.windowBadge == windowBadge) {
            return existing
        }
        val rebuilt = buildHudDisplay(hud, windowBadge)
        if (isUp) {
            cachedTxHudDisplay = rebuilt
        } else {
            cachedRxHudDisplay = rebuilt
        }
        return rebuilt
    }

    private fun getPeakRunsCached(rawRate: Long, isTx: Boolean): List<HudTextRun> {
        if (isTx) {
            if (cachedTxPeakRateKey != rawRate) {
                cachedTxPeakRateKey = rawRate
                cachedTxPeakRuns = splitValueAndUnitRuns(formatCompactRate(rawRate, includePerSec = true))
            }
            return cachedTxPeakRuns
        }
        if (cachedRxPeakRateKey != rawRate) {
            cachedRxPeakRateKey = rawRate
            cachedRxPeakRuns = splitValueAndUnitRuns(formatCompactRate(rawRate, includePerSec = true))
        }
        return cachedRxPeakRuns
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val peakLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        val d = resources.displayMetrics.density
        strokeWidth = P99_STROKE_DP * d
        pathEffect = DashPathEffect(floatArrayOf(3f * d, 2.5f * d), 0f)
    }
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
    }
    private val hudTotalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val hudWindowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val hudQuantLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val hudQuantValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val hudUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val hudIconPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hudScrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val peakBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.75f * resources.displayMetrics.density
    }

    private val splinePath = Path()
    private val bandPath = Path()
    private val hudArrowPath = Path()
    private val scrimRect = RectF()
    private val swatchRect = RectF()
    private val singleBandRect = RectF()
    private val peakPillRect = RectF()

    private var colorCardBgOpaque = Color.TRANSPARENT
    private var colorRxTextAccent = Color.TRANSPARENT
    private var colorTxTextAccent = Color.TRANSPARENT
    private var colorRxP50 = Color.TRANSPARENT
    private var colorTxP50 = Color.TRANSPARENT
    private var colorRxP99 = Color.TRANSPARENT
    private var colorTxP99 = Color.TRANSPARENT
    private var colorRxPeakBorder = Color.TRANSPARENT
    private var colorTxPeakBorder = Color.TRANSPARENT
    private var colorRxIqrBand = Color.TRANSPARENT
    private var colorTxIqrBand = Color.TRANSPARENT
    private var colorRxBurstBand = Color.TRANSPARENT
    private var colorTxBurstBand = Color.TRANSPARENT
    private var colorRxBandSwatch = Color.TRANSPARENT
    private var colorTxBandSwatch = Color.TRANSPARENT
    private var colorRxPeakSwatch = Color.TRANSPARENT
    private var colorTxPeakSwatch = Color.TRANSPARENT
    private var colorUnsampledBand = Color.TRANSPARENT
    private var colorBaseline = Color.TRANSPARENT
    private var colorMidGrid = Color.TRANSPARENT
    private var colorCursor = Color.TRANSPARENT
    private var colorAxisText = Color.TRANSPARENT
    private var colorHudTotal = Color.TRANSPARENT
    private var colorHudLabel = Color.TRANSPARENT
    private var colorHudValue = Color.TRANSPARENT
    private var colorHudUnit = Color.TRANSPARENT
    private var colorHudScrim = Color.TRANSPARENT

    init {
        resolvePalette()
    }

    fun setLightTheme(light: Boolean) {
        lightTheme = light
        resolvePalette()
        invalidate()
    }

    fun setLaneHuds(rx: LaneHud, tx: LaneHud, inspectedWindow: String? = null) {
        rxHud = rx
        txHud = tx
        inspectedWindowLabel = inspectedWindow?.takeIf { it.isNotBlank() }
        cachedTxHudDisplay = getOrUpdateHudDisplay(isUp = true, hud = txHud, windowBadge = inspectedWindowLabel)
        cachedRxHudDisplay = getOrUpdateHudDisplay(isUp = false, hud = rxHud, windowBadge = null)
        invalidate()
    }

    fun selectedSlotIndex(): Int? = selectedIndex.takeIf { it in slots.indices }

    fun clearSelection(notify: Boolean = false) {
        if (selectedIndex == -1) return
        selectedIndex = -1
        selectedStartMs = -1L
        invalidate()
        if (notify) onSlotSelected?.invoke(null)
    }

    fun submit(items: List<Slot>) {
        slots = items
        if (selectedStartMs > 0L) {
            selectedIndex = items.indexOfFirst { it.startMs == selectedStartMs }
            if (selectedIndex < 0) selectedStartMs = -1L
        } else if (selectedIndex !in items.indices) {
            selectedIndex = -1
        }
        computeSeries()
        computeGeometry()
        invalidate()
    }

    private fun isLightThemeBySystem(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK !=
            Configuration.UI_MODE_NIGHT_YES
    }

    private fun resolvePalette() {
        val primaryText = UIUtils.fetchColor(context, R.attr.colorOnSurface)
            .takeIf { it != 0 }
            ?: UIUtils.fetchColor(context, R.attr.primaryTextColor)
        val secondaryText = UIUtils.fetchColor(context, R.attr.colorOnSurfaceVariant)
            .takeIf { it != 0 }
            ?: UIUtils.fetchColor(context, R.attr.primaryLightColorText)
        // Prefer the actual card surface (including Dark Frost's translucent
        // frost_glass_fill) so embedded HUD scrims match the card in all 6 themes.
        val rawCardBg = UIUtils.fetchColor(context, androidx.cardview.R.attr.cardBackgroundColor)
            .takeIf { it != 0 }
            ?: UIUtils.fetchColor(context, R.attr.colorSurfaceContainer)
        val opaqueCardBg = ColorUtils.setAlphaComponent(rawCardBg, 0xFF)
        colorCardBgOpaque = opaqueCardBg
        val opaquePrimary = ColorUtils.setAlphaComponent(primaryText, 0xFF)
        val isFrostCard = Color.alpha(rawCardBg) < 0xFF

        // Upload (TX) uses theme sky blue; Download (RX) uses theme violet/plum.
        val txHue = UIUtils.fetchColor(context, R.attr.accentUpload)
            .takeIf { it != 0 }
            ?: ContextCompat.getColor(
                context,
                if (lightTheme) R.color.accentUploadLight else R.color.accentUpload
            )
        val rxHue = UIUtils.fetchColor(context, R.attr.accentDownload)
            .takeIf { it != 0 }
            ?: ContextCompat.getColor(
                context,
                if (lightTheme) R.color.accentDownloadLight else R.color.accentDownload
            )
        val rxOpaque = ColorUtils.setAlphaComponent(rxHue, 0xFF)
        val txOpaque = ColorUtils.setAlphaComponent(txHue, 0xFF)

        // Guarantee WCAG 2.2 AA (>= 4.5:1) for small embedded accent text
        // while preserving each theme's hue identity.
        colorRxTextAccent = ensureContrastColor(
            ColorUtils.setAlphaComponent(rxOpaque, if (lightTheme) ACCENT_ALPHA_LIGHT else ACCENT_ALPHA_DARK),
            opaqueCardBg,
            opaquePrimary,
            MIN_TEXT_CONTRAST
        )
        colorTxTextAccent = ensureContrastColor(
            ColorUtils.setAlphaComponent(txOpaque, if (lightTheme) ACCENT_ALPHA_LIGHT else ACCENT_ALPHA_DARK),
            opaqueCardBg,
            opaquePrimary,
            MIN_TEXT_CONTRAST
        )

        colorRxP50 = ensureContrastColor(
            ColorUtils.setAlphaComponent(rxOpaque, if (lightTheme) P50_ALPHA_LIGHT else P50_ALPHA_DARK),
            opaqueCardBg,
            opaquePrimary,
            MIN_GRAPHIC_CONTRAST
        )
        colorTxP50 = ensureContrastColor(
            ColorUtils.setAlphaComponent(txOpaque, if (lightTheme) P50_ALPHA_LIGHT else P50_ALPHA_DARK),
            opaqueCardBg,
            opaquePrimary,
            MIN_GRAPHIC_CONTRAST
        )
        colorRxP99 =
            ColorUtils.setAlphaComponent(rxOpaque, if (lightTheme) P99_ALPHA_LIGHT else P99_ALPHA_DARK)
        colorTxP99 =
            ColorUtils.setAlphaComponent(txOpaque, if (lightTheme) P99_ALPHA_LIGHT else P99_ALPHA_DARK)
        colorRxIqrBand =
            ColorUtils.setAlphaComponent(rxOpaque, if (lightTheme) IQR_ALPHA_LIGHT else IQR_ALPHA_DARK)
        colorTxIqrBand =
            ColorUtils.setAlphaComponent(txOpaque, if (lightTheme) IQR_ALPHA_LIGHT else IQR_ALPHA_DARK)
        colorRxBurstBand =
            ColorUtils.setAlphaComponent(rxOpaque, if (lightTheme) BURST_ALPHA_LIGHT else BURST_ALPHA_DARK)
        colorTxBurstBand =
            ColorUtils.setAlphaComponent(txOpaque, if (lightTheme) BURST_ALPHA_LIGHT else BURST_ALPHA_DARK)
        colorRxBandSwatch =
            ColorUtils.setAlphaComponent(rxOpaque, if (lightTheme) SWATCH_BAND_ALPHA_LIGHT else SWATCH_BAND_ALPHA_DARK)
        colorTxBandSwatch =
            ColorUtils.setAlphaComponent(txOpaque, if (lightTheme) SWATCH_BAND_ALPHA_LIGHT else SWATCH_BAND_ALPHA_DARK)
        colorRxPeakSwatch =
            ColorUtils.setAlphaComponent(rxOpaque, if (lightTheme) SWATCH_PEAK_ALPHA_LIGHT else SWATCH_PEAK_ALPHA_DARK)
        colorTxPeakSwatch =
            ColorUtils.setAlphaComponent(txOpaque, if (lightTheme) SWATCH_PEAK_ALPHA_LIGHT else SWATCH_PEAK_ALPHA_DARK)
        colorRxPeakBorder = ensureContrastColor(
            ColorUtils.setAlphaComponent(rxOpaque, if (lightTheme) PEAK_BORDER_ALPHA_LIGHT else PEAK_BORDER_ALPHA_DARK),
            opaqueCardBg,
            opaquePrimary,
            MIN_GRAPHIC_CONTRAST
        )
        colorTxPeakBorder = ensureContrastColor(
            ColorUtils.setAlphaComponent(txOpaque, if (lightTheme) PEAK_BORDER_ALPHA_LIGHT else PEAK_BORDER_ALPHA_DARK),
            opaqueCardBg,
            opaquePrimary,
            MIN_GRAPHIC_CONTRAST
        )

        val secondaryRgb = ColorUtils.setAlphaComponent(secondaryText, 0xFF)
        colorUnsampledBand =
            ColorUtils.setAlphaComponent(
                secondaryRgb,
                if (lightTheme) UNSAMPLED_ALPHA_LIGHT else UNSAMPLED_ALPHA_DARK
            )
        colorBaseline =
            ColorUtils.setAlphaComponent(
                secondaryRgb,
                if (lightTheme) BASELINE_ALPHA_LIGHT else BASELINE_ALPHA_DARK
            )
        colorMidGrid =
            ColorUtils.setAlphaComponent(
                secondaryRgb,
                if (lightTheme) MID_GRID_ALPHA_LIGHT else MID_GRID_ALPHA_DARK
            )
        colorCursor =
            ColorUtils.setAlphaComponent(
                opaquePrimary,
                if (lightTheme) CURSOR_ALPHA_LIGHT else CURSOR_ALPHA_DARK
            )
        colorAxisText = ensureContrastColor(
            ColorUtils.setAlphaComponent(
                secondaryRgb,
                if (lightTheme) AXIS_TEXT_ALPHA_LIGHT else AXIS_TEXT_ALPHA_DARK
            ),
            opaqueCardBg,
            opaquePrimary,
            MIN_TEXT_CONTRAST
        )

        colorHudTotal = ColorUtils.setAlphaComponent(opaquePrimary, HUD_TOTAL_ALPHA)
        colorHudLabel = ensureContrastColor(
            ColorUtils.setAlphaComponent(
                secondaryRgb,
                if (lightTheme) HUD_LABEL_ALPHA_LIGHT else HUD_LABEL_ALPHA_DARK
            ),
            opaqueCardBg,
            opaquePrimary,
            MIN_TEXT_CONTRAST
        )
        colorHudValue = ColorUtils.setAlphaComponent(
            opaquePrimary,
            if (lightTheme) HUD_VALUE_ALPHA_LIGHT else HUD_VALUE_ALPHA_DARK
        )
        colorHudUnit = ensureContrastColor(
            ColorUtils.setAlphaComponent(
                secondaryRgb,
                if (lightTheme) HUD_UNIT_ALPHA_LIGHT else HUD_UNIT_ALPHA_DARK
            ),
            opaqueCardBg,
            opaquePrimary,
            MIN_TEXT_CONTRAST
        )
        colorHudScrim =
            ColorUtils.setAlphaComponent(
                rawCardBg,
                when {
                    isFrostCard -> HUD_SCRIM_ALPHA_FROST
                    lightTheme -> HUD_SCRIM_ALPHA_LIGHT
                    else -> HUD_SCRIM_ALPHA_DARK
                }
            )
    }

    private fun computeSeries() {
        val n = slots.size
        val rawRxP25 = FloatArray(n)
        val rawRxP50 = FloatArray(n)
        val rawRxP75 = FloatArray(n)
        val rawRxP99 = FloatArray(n)
        val rawTxP25 = FloatArray(n)
        val rawTxP50 = FloatArray(n)
        val rawTxP75 = FloatArray(n)
        val rawTxP99 = FloatArray(n)
        val valid = BooleanArray(n)

        for (i in 0 until n) {
            val s = slots[i]
            rawRxP25[i] = s.rxP25
            rawRxP50[i] = s.rxP50
            rawRxP75[i] = s.rxP75
            rawRxP99[i] = s.rxP99
            rawTxP25[i] = s.txP25
            rawTxP50[i] = s.txP50
            rawTxP75[i] = s.txP75
            rawTxP99[i] = s.txP99
            valid[i] = s.sampled
        }

        sampledFlags = valid
        val rxSeries = prepareQuantileSeries(rawRxP25, rawRxP50, rawRxP75, rawRxP99, valid)
        val txSeries = prepareQuantileSeries(rawTxP25, rawTxP50, rawTxP75, rawTxP99, valid)

        seriesRxP25 = rxSeries.p25
        seriesRxP50 = rxSeries.p50
        seriesRxP75 = rxSeries.p75
        seriesRxP99 = rxSeries.p99
        seriesTxP25 = txSeries.p25
        seriesTxP50 = txSeries.p50
        seriesTxP75 = txSeries.p75
        seriesTxP99 = txSeries.p99

        rxPeakIndex = findPeakSlotIndex(rawRxP99, valid)
        txPeakIndex = findPeakSlotIndex(rawTxP99, valid)
        rxRawPeakRate = if (rxPeakIndex >= 0) rawRxP99[rxPeakIndex] else 0f
        txRawPeakRate = if (txPeakIndex >= 0) rawTxP99[txPeakIndex] else 0f

        var smoothedRxPeak = 0f
        var smoothedTxPeak = 0f
        for (i in 0 until n) {
            if (!valid[i]) continue
            smoothedRxPeak = max(smoothedRxPeak, seriesRxP99[i])
            smoothedTxPeak = max(smoothedTxPeak, seriesTxP99[i])
        }
        rxPeakRate = max(smoothedRxPeak, rxRawPeakRate)
        txPeakRate = max(smoothedTxPeak, txRawPeakRate)

        stoppedBands = buildStoppedBands()
    }

    private fun buildStoppedBands(): List<Pair<Int, Int>> {
        val bands = ArrayList<Pair<Int, Int>>()
        var start = -1
        slots.forEachIndexed { i, s ->
            if (!s.sampled) {
                if (start < 0) start = i
            } else if (start >= 0) {
                bands.add(start to i - 1)
                start = -1
            }
        }
        if (start >= 0) bands.add(start to slots.size - 1)
        return bands
    }

    private fun computeGeometry() {
        if (slots.isEmpty() || width <= 0 || height <= 0) return

        val density = resources.displayMetrics.density
        val topPad = TOP_PAD_DP * density
        val bottomPad = BOTTOM_PAD_DP * density
        val laneGap = LANE_GAP_DP * density
        val laneHeight = max(1f, (height - topPad - bottomPad - laneGap) / 2f)

        // Reserve room at the upper edge of each lane for the embedded HUD pills
        // so Y-axis max labels and peak callouts never collide with the HUD.
        val dm = resources.displayMetrics
        val requestedTotalPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            HUD_TOTAL_SIZE_SP,
            dm
        )
        val requestedQuantPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            HUD_QUANT_SIZE_SP,
            dm
        )
        val hudLayout = computeLaneHudLayout(
            laneHeightPx = laneHeight,
            requestedTotalTextPx = requestedTotalPx,
            requestedQuantTextPx = requestedQuantPx,
            rowHeightForTotal = { px ->
                hudTotalPaint.textSize = px
                val fm = hudTotalPaint.fontMetrics
                (fm.descent - fm.ascent) + HUD_PILL_PAD_V_DP * 2f * density
            },
            plotGapPx = HUD_PLOT_GAP_DP * density,
            maxTotalLaneRatio = HUD_TOTAL_MAX_LANE_RATIO,
            maxQuantLaneRatio = HUD_QUANT_MAX_LANE_RATIO,
            maxHeadroomRatio = HUD_HEADROOM_MAX_RATIO
        )
        hudTotalBaseSizePx = hudLayout.totalTextSizePx
        hudQuantBaseSizePx = hudLayout.quantTextSizePx
        val hudHeadroom = hudLayout.headroomPx

        txLaneTop = topPad
        txLaneBottom = txLaneTop + laneHeight
        txPlotTop = (txLaneTop + hudHeadroom).coerceAtMost(txLaneBottom - 1f)

        rxLaneTop = txLaneBottom + laneGap
        rxLaneBottom = rxLaneTop + laneHeight
        rxPlotTop = (rxLaneTop + hudHeadroom).coerceAtMost(rxLaneBottom - 1f)

        rxScale = niceAxisScaleBytesPerSec(max(rxPeakRate * PEAK_HEADROOM, MIN_SCALE_BYTES_PER_SEC))
        txScale = niceAxisScaleBytesPerSec(max(txPeakRate * PEAK_HEADROOM, MIN_SCALE_BYTES_PER_SEC))

        val maxAxisTextPx = (laneHeight * 0.16f).coerceAtLeast(1f)
        yAxisTextSizePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            Y_AXIS_SIZE_SP,
            resources.displayMetrics
        ).coerceAtMost(maxAxisTextPx)

        val leftPad = Y_AXIS_LEFT_PAD_DP * density
        val tickGap = Y_AXIS_TICK_GAP_DP * density
        val maxAxisGutter = width * MAX_Y_AXIS_WIDTH_RATIO

        fun measureYAxisWidth(includePerSec: Boolean, textSizePx: Float): Float {
            hudQuantValuePaint.textSize = textSizePx
            hudUnitPaint.textSize = textSizePx * Y_AXIS_UNIT_SIZE_RATIO
            val rates = longArrayOf(0L, txScale.toLong(), rxScale.toLong())
            var maxW = 0f
            for (rate in rates) {
                val (valueText, unitText) = splitAxisValueAndUnit(rate, includePerSec)
                val w = max(
                    hudQuantValuePaint.measureText(valueText),
                    hudUnitPaint.measureText(unitText)
                )
                if (w > maxW) maxW = w
            }
            return leftPad + maxW + tickGap
        }

        yAxisIncludePerSec = true
        var axisGutter = measureYAxisWidth(true, yAxisTextSizePx)
        if (axisGutter > maxAxisGutter) {
            yAxisIncludePerSec = false
            axisGutter = measureYAxisWidth(false, yAxisTextSizePx)
        }
        if (axisGutter > maxAxisGutter) {
            val contentWidth = (axisGutter - leftPad - tickGap).coerceAtLeast(1f)
            val availableContent = (maxAxisGutter - leftPad - tickGap).coerceAtLeast(1f)
            val shrink = (availableContent / contentWidth).coerceIn(0.65f, 1f)
            yAxisTextSizePx *= shrink
            axisGutter = measureYAxisWidth(yAxisIncludePerSec, yAxisTextSizePx)
        }

        plotLeft = axisGutter.coerceAtMost(maxAxisGutter)
        plotRight = width.toFloat()
        val (txV, txU) = splitAxisValueAndUnit(txScale.toLong(), yAxisIncludePerSec)
        cachedTxMaxValueText = txV
        cachedTxMaxUnitText = txU
        val (rxV, rxU) = splitAxisValueAndUnit(rxScale.toLong(), yAxisIncludePerSec)
        cachedRxMaxValueText = rxV
        cachedRxMaxUnitText = rxU
        val (zeroV, zeroU) = splitAxisValueAndUnit(0L, yAxisIncludePerSec)
        cachedZeroValueText = zeroV
        cachedZeroUnitText = zeroU
        val plotWidth = (plotRight - plotLeft).coerceAtLeast(1f)
        slotPitch = plotWidth / slots.size.toFloat()

        val insetPx = plotLeft.roundToInt()
        if (insetPx != lastReportedPlotLeftPx) {
            lastReportedPlotLeftPx = insetPx
            post { onPlotStartInsetChanged?.invoke(insetPx) }
        }
    }

    private fun yFor(value: Float, scale: Float, plotTop: Float, plotBottom: Float): Float {
        val normalized =
            ln1p(value.coerceAtLeast(0f).toDouble() / LOG_KNEE_BYTES_PER_SEC) /
                ln1p(scale.toDouble() / LOG_KNEE_BYTES_PER_SEC)
        return plotBottom - normalized.toFloat().coerceIn(0f, 1f) * (plotBottom - plotTop)
    }

    private fun xFor(index: Int): Float = plotLeft + index * slotPitch + slotPitch / 2f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeGeometry()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (slots.isEmpty() || slotPitch <= 0f) return

        drawStoppedBands(canvas, txLaneTop, txLaneBottom)
        drawStoppedBands(canvas, rxLaneTop, rxLaneBottom)

        drawLaneGrid(canvas, txPlotTop, txLaneBottom)
        drawLaneGrid(canvas, rxPlotTop, rxLaneBottom)
        drawLaneYAxis(canvas, txScale, txPlotTop, txLaneBottom)
        drawLaneYAxis(canvas, rxScale, rxPlotTop, rxLaneBottom)

        drawLaneWaves(
            canvas = canvas,
            p25 = seriesTxP25,
            p50 = seriesTxP50,
            p75 = seriesTxP75,
            p99 = seriesTxP99,
            iqrColor = colorTxIqrBand,
            burstColor = colorTxBurstBand,
            p99Color = colorTxP99,
            p50Color = colorTxP50,
            scale = txScale,
            plotTop = txPlotTop,
            plotBottom = txLaneBottom
        )

        drawLaneWaves(
            canvas = canvas,
            p25 = seriesRxP25,
            p50 = seriesRxP50,
            p75 = seriesRxP75,
            p99 = seriesRxP99,
            iqrColor = colorRxIqrBand,
            burstColor = colorRxBurstBand,
            p99Color = colorRxP99,
            p50Color = colorRxP50,
            scale = rxScale,
            plotTop = rxPlotTop,
            plotBottom = rxLaneBottom
        )

        drawSelectionCursor(canvas)

        drawPeakMarker(
            canvas = canvas,
            peakIndex = txPeakIndex,
            rawPeakRate = txRawPeakRate,
            seriesP99 = seriesTxP99,
            scale = txScale,
            plotTop = txPlotTop,
            plotBottom = txLaneBottom,
            laneHeight = txLaneBottom - txLaneTop,
            accentColor = colorTxTextAccent,
            borderColor = colorTxPeakBorder
        )
        drawPeakMarker(
            canvas = canvas,
            peakIndex = rxPeakIndex,
            rawPeakRate = rxRawPeakRate,
            seriesP99 = seriesRxP99,
            scale = rxScale,
            plotTop = rxPlotTop,
            plotBottom = rxLaneBottom,
            laneHeight = rxLaneBottom - rxLaneTop,
            accentColor = colorRxTextAccent,
            borderColor = colorRxPeakBorder
        )

        drawLaneHud(
            canvas = canvas,
            hud = txHud,
            isUp = true,
            accentColor = colorTxTextAccent,
            bandSwatchColor = colorTxBandSwatch,
            avgSwatchColor = colorTxP50,
            peakSwatchColor = colorTxPeakSwatch,
            windowBadge = inspectedWindowLabel,
            laneTop = txLaneTop,
            laneHeight = txLaneBottom - txLaneTop
        )
        drawLaneHud(
            canvas = canvas,
            hud = rxHud,
            isUp = false,
            accentColor = colorRxTextAccent,
            bandSwatchColor = colorRxBandSwatch,
            avgSwatchColor = colorRxP50,
            peakSwatchColor = colorRxPeakSwatch,
            windowBadge = null,
            laneTop = rxLaneTop,
            laneHeight = rxLaneBottom - rxLaneTop
        )
    }

    private fun drawStoppedBands(canvas: Canvas, top: Float, bottom: Float) {
        val halfPitch = slotPitch / 2f
        bandPaint.color = colorUnsampledBand
        for (i in stoppedBands.indices) {
            val band = stoppedBands[i]
            val left = (xFor(band.first) - halfPitch).coerceAtLeast(plotLeft)
            val right = (xFor(band.second) + halfPitch).coerceAtMost(plotRight)
            if (right > left) {
                canvas.drawRect(left, top, right, bottom, bandPaint)
            }
        }
    }

    private fun drawLaneGrid(canvas: Canvas, plotTop: Float, plotBottom: Float) {
        val density = resources.displayMetrics.density
        gridPaint.strokeWidth = 0.75f * density
        gridPaint.color = colorMidGrid
        canvas.drawLine(plotLeft, plotTop, plotRight, plotTop, gridPaint)
        val middle = plotTop + (plotBottom - plotTop) / 2f
        canvas.drawLine(plotLeft, middle, plotRight, middle, gridPaint)

        gridPaint.strokeWidth = density
        gridPaint.color = colorBaseline
        canvas.drawLine(plotLeft, plotBottom, plotRight, plotBottom, gridPaint)
    }

    private fun splitAxisValueAndUnit(
        rateBytesPerSec: Long,
        includePerSec: Boolean
    ): Pair<String, String> {
        val runs = splitValueAndUnitRuns(
            formatAxisRate(rateBytesPerSec, includePerSec = includePerSec)
        )
        val valueBuilder = StringBuilder()
        val unitBuilder = StringBuilder()
        for (run in runs) {
            when (run.kind) {
                HudTextRunKind.VALUE, HudTextRunKind.SEPARATOR -> valueBuilder.append(run.text)
                HudTextRunKind.UNIT -> unitBuilder.append(run.text)
            }
        }
        return valueBuilder.toString() to unitBuilder.toString()
    }

    private fun drawLaneYAxis(canvas: Canvas, scale: Float, plotTop: Float, plotBottom: Float) {
        if (plotLeft <= 0f || yAxisTextSizePx <= 0f) return
        val density = resources.displayMetrics.density
        val tickLen = Y_AXIS_TICK_LEN_DP * density
        val tickGap = Y_AXIS_TICK_GAP_DP * density
        val leftPad = Y_AXIS_LEFT_PAD_DP * density

        gridPaint.strokeWidth = density
        gridPaint.color = colorBaseline
        canvas.drawLine(plotLeft, plotTop, plotLeft, plotBottom, gridPaint)
        canvas.drawLine((plotLeft - tickLen).coerceAtLeast(0f), plotTop, plotLeft, plotTop, gridPaint)
        canvas.drawLine((plotLeft - tickLen).coerceAtLeast(0f), plotBottom, plotLeft, plotBottom, gridPaint)

        hudQuantValuePaint.textSize = yAxisTextSizePx
        hudQuantValuePaint.color = colorAxisText
        val valueFm = hudQuantValuePaint.fontMetrics

        hudUnitPaint.textSize = yAxisTextSizePx * Y_AXIS_UNIT_SIZE_RATIO
        hudUnitPaint.color = colorHudUnit
        val unitFm = hudUnitPaint.fontMetrics

        val labelRight = plotLeft - tickGap
        val minTextX = leftPad * 0.5f

        val maxValueText: String
        val maxUnitText: String
        if (scale == txScale && cachedTxMaxValueText.isNotEmpty()) {
            maxValueText = cachedTxMaxValueText
            maxUnitText = cachedTxMaxUnitText
        } else if (scale == rxScale && cachedRxMaxValueText.isNotEmpty()) {
            maxValueText = cachedRxMaxValueText
            maxUnitText = cachedRxMaxUnitText
        } else {
            val split = splitAxisValueAndUnit(scale.toLong(), yAxisIncludePerSec)
            maxValueText = split.first
            maxUnitText = split.second
        }
        val minValueText: String
        val minUnitText: String
        if (cachedZeroValueText.isNotEmpty()) {
            minValueText = cachedZeroValueText
            minUnitText = cachedZeroUnitText
        } else {
            val split = splitAxisValueAndUnit(0L, yAxisIncludePerSec)
            minValueText = split.first
            minUnitText = split.second
        }

        val maxValueX = (labelRight - hudQuantValuePaint.measureText(maxValueText)).coerceAtLeast(minTextX)
        val maxUnitX = (labelRight - hudUnitPaint.measureText(maxUnitText)).coerceAtLeast(minTextX)
        val topValueBaseline = (plotTop - valueFm.ascent).coerceAtMost(plotBottom - valueFm.descent)
        val topUnitBaseline = topValueBaseline + valueFm.descent - unitFm.ascent * 0.85f

        canvas.drawText(maxValueText, maxValueX, topValueBaseline, hudQuantValuePaint)
        val topUnitFits = maxUnitText.isNotEmpty() && topUnitBaseline + unitFm.descent <= plotBottom
        if (topUnitFits) {
            canvas.drawText(maxUnitText, maxUnitX, topUnitBaseline, hudUnitPaint)
        }
        val topBottomEdge =
            if (topUnitFits) topUnitBaseline + unitFm.descent else topValueBaseline + valueFm.descent

        val minValueX = (labelRight - hudQuantValuePaint.measureText(minValueText)).coerceAtLeast(minTextX)
        val minUnitX = (labelRight - hudUnitPaint.measureText(minUnitText)).coerceAtLeast(minTextX)
        val bottomUnitBaseline = plotBottom - unitFm.descent
        val bottomValueBaseline = bottomUnitBaseline + unitFm.ascent * 0.85f - valueFm.descent

        if (bottomValueBaseline + valueFm.ascent >= topBottomEdge + 1f * density) {
            canvas.drawText(minValueText, minValueX, bottomValueBaseline, hudQuantValuePaint)
            if (minUnitText.isNotEmpty()) {
                canvas.drawText(minUnitText, minUnitX, bottomUnitBaseline, hudUnitPaint)
            }
        } else {
            val fallbackBaseline = plotBottom - valueFm.descent
            if (fallbackBaseline + valueFm.ascent >= topBottomEdge + 1f * density) {
                canvas.drawText(minValueText, minValueX, fallbackBaseline, hudQuantValuePaint)
            }
        }
    }

    private fun drawPeakMarker(
        canvas: Canvas,
        peakIndex: Int,
        rawPeakRate: Float,
        seriesP99: FloatArray,
        scale: Float,
        plotTop: Float,
        plotBottom: Float,
        laneHeight: Float,
        accentColor: Int,
        borderColor: Int
    ) {
        if (peakIndex !in slots.indices || rawPeakRate <= 0f) return
        val density = resources.displayMetrics.density
        val px = xFor(peakIndex)
        val py = yFor(seriesP99[peakIndex], scale, plotTop, plotBottom)

        val haloR = PEAK_HALO_DP * density
        val ringR = PEAK_RING_DP * density
        val dotR = PEAK_DOT_DP * density
        bandPaint.color = ColorUtils.setAlphaComponent(accentColor, MEDIAN_HALO_ALPHA)
        canvas.drawCircle(px, py, haloR, bandPaint)
        bandPaint.color = colorCardBgOpaque
        canvas.drawCircle(px, py, ringR, bandPaint)
        bandPaint.color = accentColor
        canvas.drawCircle(px, py, dotR, bandPaint)

        val textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            PEAK_LABEL_SIZE_SP,
            resources.displayMetrics
        ).coerceAtMost(laneHeight * 0.22f)
        val unitSize = textSize * HUD_QUANT_UNIT_SIZE_RATIO
        val sepSize = textSize * HUD_SEP_SIZE_RATIO
        val gap = VALUE_UNIT_GAP_DP * density

        hudQuantValuePaint.textSize = textSize
        val fm = hudQuantValuePaint.fontMetrics
        val runs = getPeakRunsCached(rawPeakRate.toLong(), isTx = plotTop == txPlotTop)
        val textW = measureStyledValue(runs, hudQuantValuePaint, unitSize, sepSize, gap)
        val padH = PEAK_PILL_PAD_H_DP * density
        val padV = PEAK_PILL_PAD_V_DP * density
        val pillW = textW + padH * 2f
        val pillH = (fm.descent - fm.ascent) + padV * 2f
        val edgeMargin = 2f * density
        val dotGap = 3f * density

        val maxLeft = (plotRight - pillW - edgeMargin).coerceAtLeast(plotLeft + edgeMargin)
        val maxTop = (plotBottom - pillH - 1f * density).coerceAtLeast(plotTop)

        val pillLeft: Float
        val pillTop: Float
        if (py - ringR - dotGap - pillH >= plotTop) {
            pillTop = py - ringR - dotGap - pillH
            pillLeft = (px - pillW / 2f).coerceIn(plotLeft + edgeMargin, maxLeft)
        } else {
            pillTop = (py - pillH / 2f).coerceIn(plotTop, maxTop)
            val leftCandidate = px - ringR - dotGap - pillW
            pillLeft = if (leftCandidate >= plotLeft + edgeMargin) {
                leftCandidate
            } else {
                (px + ringR + dotGap).coerceIn(plotLeft + edgeMargin, maxLeft)
            }
        }

        val pillRadius = pillH / 2f
        peakPillRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
        hudScrimPaint.color = colorHudScrim
        canvas.drawRoundRect(peakPillRect, pillRadius, pillRadius, hudScrimPaint)
        peakBorderPaint.color = borderColor
        canvas.drawRoundRect(peakPillRect, pillRadius, pillRadius, peakBorderPaint)

        val baseline = pillTop + padV - fm.ascent
        drawStyledValue(
            canvas = canvas,
            runs = runs,
            startX = pillLeft + padH,
            baseline = baseline,
            valuePaint = hudQuantValuePaint,
            valueColor = accentColor,
            unitColor = colorHudUnit,
            unitSize = unitSize,
            sepSize = sepSize,
            valueUnitGap = gap
        )
    }

    private fun drawLaneWaves(
        canvas: Canvas,
        p25: FloatArray,
        p50: FloatArray,
        p75: FloatArray,
        p99: FloatArray,
        iqrColor: Int,
        burstColor: Int,
        p99Color: Int,
        p50Color: Int,
        scale: Float,
        plotTop: Float,
        plotBottom: Float
    ) {
        // Outer burst envelope (P75–P99)
        drawPercentileBand(canvas, p75, p99, burstColor, sampledFlags, scale, plotTop, plotBottom)
        // Core interquartile wave body (P25–P75)
        drawPercentileBand(canvas, p25, p75, iqrColor, sampledFlags, scale, plotTop, plotBottom)
        // Subtle dashed P99 peak crest
        drawPeakCrest(canvas, p99, p99Color, sampledFlags, scale, plotTop, plotBottom)
        // Primary P50 median spline
        drawMedianSeries(canvas, p50, p50Color, sampledFlags, scale, plotTop, plotBottom)
        // Live endpoint dot on the most recent sampled slot when not inspecting
        if (selectedIndex !in slots.indices) {
            drawCurrentMedian(canvas, p50, sampledFlags, scale, plotTop, plotBottom, p50Color)
        }
    }

    private fun drawSelectionCursor(canvas: Canvas) {
        val idx = selectedIndex
        if (idx !in slots.indices) return
        val x = xFor(idx)
        cursorPaint.color = colorCursor
        canvas.drawLine(x, txLaneTop, x, rxLaneBottom, cursorPaint)
        if (sampledFlags.getOrNull(idx) == true) {
            drawMedianMarker(canvas, idx, seriesTxP50[idx], txScale, txPlotTop, txLaneBottom, colorTxP50)
            drawMedianMarker(canvas, idx, seriesRxP50[idx], rxScale, rxPlotTop, rxLaneBottom, colorRxP50)
        }
    }

    private fun drawLaneHud(
        canvas: Canvas,
        hud: LaneHud,
        isUp: Boolean,
        accentColor: Int,
        bandSwatchColor: Int,
        avgSwatchColor: Int,
        peakSwatchColor: Int,
        windowBadge: String?,
        laneTop: Float,
        @Suppress("UNUSED_PARAMETER") laneHeight: Float
    ) {
        val density = resources.displayMetrics.density
        val inset = HUD_INSET_DP * density
        var totalTextSize = hudTotalBaseSizePx
        var quantTextSize = hudQuantBaseSizePx

        val isRtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val hudDisplay = getOrUpdateHudDisplay(isUp, hud, windowBadge)
        val leftText = hudDisplay.leftText
        val windowText = hudDisplay.windowText
        var liveRateText = hudDisplay.liveRateTextFull

        val qLabels = hudStatLabels
        var qValueRuns = hudDisplay.qRunsFull

        val available = (width - inset * 2f).coerceAtLeast(1f)
        val minCenterGap = (HUD_PILL_PAD_H_DP * 2f + 2f) * density
        var scaleFactor = 1f
        var pairGap = 5.5f * density
        var kvGap = 2f * density
        var prefixGap = 3.5f * density
        var valueUnitGap = VALUE_UNIT_GAP_DP * density
        var swatchW = HUD_SWATCH_WIDTH_DP * density
        var swatchGap = HUD_SWATCH_GAP_DP * density

        var startWidth = measureHudStartWidth(
            totalTextSize = totalTextSize,
            prefixGap = prefixGap,
            leftText = leftText,
            windowText = windowText,
            liveRateText = liveRateText
        )
        var quantWidth = measureHudQuantilesWidth(
            quantTextSize = quantTextSize,
            pairGap = pairGap,
            kvGap = kvGap,
            valueUnitGap = valueUnitGap,
            swatchW = swatchW,
            swatchGap = swatchGap,
            qLabels = qLabels,
            qValueRuns = qValueRuns
        )
        if (startWidth + minCenterGap + quantWidth > available) {
            pairGap = 4f * density
            qValueRuns = hudDisplay.qRunsCompact
            quantWidth = measureHudQuantilesWidth(
                quantTextSize = quantTextSize,
                pairGap = pairGap,
                kvGap = kvGap,
                valueUnitGap = valueUnitGap,
                swatchW = swatchW,
                swatchGap = swatchGap,
                qLabels = qLabels,
                qValueRuns = qValueRuns
            )
        }
        if (startWidth + minCenterGap + quantWidth > available && liveRateText != null) {
            liveRateText = hudDisplay.liveRateTextCompact
            startWidth = measureHudStartWidth(
                totalTextSize = totalTextSize,
                prefixGap = prefixGap,
                leftText = leftText,
                windowText = windowText,
                liveRateText = liveRateText
            )
        }
        if (startWidth + minCenterGap + quantWidth > available) {
            val quantBudget = (available - startWidth - minCenterGap).coerceAtLeast(1f)
            scaleFactor = (quantBudget / quantWidth.coerceAtLeast(1f)).coerceIn(0.72f, 1f)
            quantTextSize *= scaleFactor
            pairGap *= scaleFactor
            kvGap *= scaleFactor
            valueUnitGap *= scaleFactor
            swatchW *= scaleFactor
            swatchGap *= scaleFactor
            quantWidth = measureHudQuantilesWidth(
                quantTextSize = quantTextSize,
                pairGap = pairGap,
                kvGap = kvGap,
                valueUnitGap = valueUnitGap,
                swatchW = swatchW,
                swatchGap = swatchGap,
                qLabels = qLabels,
                qValueRuns = qValueRuns
            )
        }
        if (startWidth + minCenterGap + quantWidth > available) {
            val startBudget = (available - quantWidth - minCenterGap).coerceAtLeast(1f)
            val startScale = (startBudget / startWidth.coerceAtLeast(1f)).coerceIn(0.65f, 1f)
            totalTextSize *= startScale
            prefixGap *= startScale
            startWidth = measureHudStartWidth(
                totalTextSize = totalTextSize,
                prefixGap = prefixGap,
                leftText = leftText,
                windowText = windowText,
                liveRateText = liveRateText
            )
        }

        val row1Top = laneTop + 1f * density
        hudTotalPaint.textSize = totalTextSize
        val row1Fm = hudTotalPaint.fontMetrics
        val row1Baseline = row1Top + HUD_PILL_PAD_V_DP * density - row1Fm.ascent
        val row1Bottom = row1Top + (row1Fm.descent - row1Fm.ascent) + HUD_PILL_PAD_V_DP * 2f * density
        val row1CenterY = (row1Top + row1Bottom) / 2f

        hudQuantLabelPaint.textSize = quantTextSize * 0.92f
        hudQuantValuePaint.textSize = quantTextSize
        val row2Fm = hudQuantValuePaint.fontMetrics
        val row2Height = (row2Fm.descent - row2Fm.ascent) + HUD_PILL_PAD_V_DP * 2f * density
        val row2Top = row1CenterY - row2Height / 2f
        val row2Bottom = row2Top + row2Height
        val row2Baseline = row2Top + HUD_PILL_PAD_V_DP * density - row2Fm.ascent

        val startX: Float
        val quantX: Float
        if (isRtl) {
            quantX = inset
            startX = (width - inset - startWidth).coerceAtLeast(quantX + quantWidth + minCenterGap)
        } else {
            startX = inset
            quantX = (width - inset - quantWidth).coerceAtLeast(startX + startWidth + minCenterGap)
        }

        val arrowSize = totalTextSize * HUD_ARROW_SIZE_RATIO
        val pillPadH = HUD_PILL_PAD_H_DP * density
        val row1Radius = (row1Bottom - row1Top) / 2f
        val row2Radius = (row2Bottom - row2Top) / 2f

        // Subtle surface scrim behind both HUD segments so tall max bursts
        // passing underneath never degrade text contrast.
        hudScrimPaint.color = colorHudScrim
        scrimRect.set(
            (startX - pillPadH).coerceAtLeast(0f),
            row1Top,
            (startX + startWidth + pillPadH).coerceAtMost(width.toFloat()),
            row1Bottom
        )
        canvas.drawRoundRect(scrimRect, row1Radius, row1Radius, hudScrimPaint)

        scrimRect.set(
            (quantX - pillPadH).coerceAtLeast(0f),
            row2Top,
            (quantX + quantWidth + pillPadH).coerceAtMost(width.toFloat()),
            row2Bottom
        )
        canvas.drawRoundRect(scrimRect, row2Radius, row2Radius, hudScrimPaint)

        // Draw start badge: directional up/down icon + bold monospace byte total (+ live rate or inspected window)
        var cursorX = startX
        val arrowCenterY = row1Baseline - totalTextSize * 0.36f
        drawDirectionArrow(canvas, cursorX, arrowCenterY, arrowSize, isUp, accentColor)
        cursorX += arrowSize
        if (leftText.isNotEmpty() || windowText != null || liveRateText != null) {
            cursorX += prefixGap
        }
        if (leftText.isNotEmpty()) {
            hudTotalPaint.color = colorHudTotal
            canvas.drawText(leftText, cursorX, row1Baseline, hudTotalPaint)
            cursorX += hudTotalPaint.measureText(leftText)
        }
        if (windowText != null) {
            hudWindowPaint.textSize = totalTextSize * HUD_WINDOW_SIZE_RATIO
            hudWindowPaint.color = colorHudLabel
            canvas.drawText(windowText, cursorX, row1Baseline, hudWindowPaint)
        } else if (liveRateText != null) {
            hudWindowPaint.textSize = totalTextSize * HUD_SEP_SIZE_RATIO
            hudWindowPaint.color = colorHudLabel
            canvas.drawText(LIVE_SEPARATOR, cursorX, row1Baseline, hudWindowPaint)
            cursorX += hudWindowPaint.measureText(LIVE_SEPARATOR)
            hudTotalPaint.color = accentColor
            canvas.drawText(liveRateText, cursorX, row1Baseline, hudTotalPaint)
        }

        // Draw end stat strip with lane-colored pattern swatches:
        // "[■] min 96 kbps  [—] avg 48 kb–180 kbps  [--] max 2.4 mbps"
        var qx = quantX
        val swatchCenterY = row2Baseline - quantTextSize * 0.34f
        val bandH = (HUD_SWATCH_BAND_HEIGHT_DP * density * scaleFactor).coerceAtLeast(2f * density)
        val bandCorner = 1f * density * scaleFactor
        for (i in qLabels.indices) {
            if (i > 0) qx += pairGap
            drawQuantileSwatch(
                canvas = canvas,
                index = i,
                left = qx,
                centerY = swatchCenterY,
                swatchWidth = swatchW,
                bandHeight = bandH,
                bandCorner = bandCorner,
                scaleFactor = scaleFactor,
                bandColor = bandSwatchColor,
                avgColor = avgSwatchColor,
                peakColor = peakSwatchColor
            )
            qx += swatchW + swatchGap
            hudQuantLabelPaint.color = colorHudLabel
            canvas.drawText(qLabels[i], qx, row2Baseline, hudQuantLabelPaint)
            qx += hudQuantLabelPaint.measureText(qLabels[i]) + kvGap
            // Subtle accent emphasis on avg value, calm primary text on min/max,
            // with smaller, softer lowercase unit suffixes.
            qx += drawStyledValue(
                canvas = canvas,
                runs = qValueRuns[i],
                startX = qx,
                baseline = row2Baseline,
                valuePaint = hudQuantValuePaint,
                valueColor = if (i == 1) accentColor else colorHudValue,
                unitColor = colorHudUnit,
                unitSize = quantTextSize * HUD_QUANT_UNIT_SIZE_RATIO,
                sepSize = quantTextSize * HUD_SEP_SIZE_RATIO,
                valueUnitGap = valueUnitGap
            )
        }
    }

    private fun measureStyledValue(
        runs: List<HudTextRun>,
        valuePaint: Paint,
        unitSize: Float,
        sepSize: Float,
        valueUnitGap: Float
    ): Float {
        var total = 0f
        var prevKind: HudTextRunKind? = null
        for (run in runs) {
            if (prevKind == HudTextRunKind.VALUE && run.kind == HudTextRunKind.UNIT) {
                total += valueUnitGap
            }
            total += paintForRun(run.kind, valuePaint, unitSize, sepSize).measureText(run.text)
            prevKind = run.kind
        }
        return total
    }

    private fun drawStyledValue(
        canvas: Canvas,
        runs: List<HudTextRun>,
        startX: Float,
        baseline: Float,
        valuePaint: Paint,
        valueColor: Int,
        unitColor: Int,
        unitSize: Float,
        sepSize: Float,
        valueUnitGap: Float
    ): Float {
        var x = startX
        var prevKind: HudTextRunKind? = null
        for (run in runs) {
            if (prevKind == HudTextRunKind.VALUE && run.kind == HudTextRunKind.UNIT) {
                x += valueUnitGap
            }
            val paint = paintForRun(run.kind, valuePaint, unitSize, sepSize)
            paint.color = if (run.kind == HudTextRunKind.VALUE) valueColor else unitColor
            canvas.drawText(run.text, x, baseline, paint)
            x += paint.measureText(run.text)
            prevKind = run.kind
        }
        return x - startX
    }

    private fun paintForRun(
        kind: HudTextRunKind,
        valuePaint: Paint,
        unitSize: Float,
        sepSize: Float
    ): Paint {
        return when (kind) {
            HudTextRunKind.VALUE -> valuePaint
            HudTextRunKind.UNIT -> hudUnitPaint.apply { textSize = unitSize }
            HudTextRunKind.SEPARATOR -> hudUnitPaint.apply { textSize = sepSize }
        }
    }

    private fun drawDirectionArrow(
        canvas: Canvas,
        left: Float,
        centerY: Float,
        size: Float,
        isUp: Boolean,
        color: Int
    ) {
        val density = resources.displayMetrics.density
        val cx = left + size / 2f
        val halfShaft = size * 0.36f
        val wingX = size * 0.28f
        val topY = centerY - halfShaft
        val bottomY = centerY + halfShaft
        val wingY = if (isUp) topY + size * 0.28f else bottomY - size * 0.28f

        hudIconPaint.style = Paint.Style.STROKE
        hudIconPaint.strokeCap = Paint.Cap.ROUND
        hudIconPaint.strokeJoin = Paint.Join.ROUND
        hudIconPaint.strokeWidth = max(1.6f * density, size * 0.16f)
        hudIconPaint.color = color

        hudArrowPath.reset()
        hudArrowPath.moveTo(cx, topY)
        hudArrowPath.lineTo(cx, bottomY)
        if (isUp) {
            hudArrowPath.moveTo(cx - wingX, wingY)
            hudArrowPath.lineTo(cx, topY)
            hudArrowPath.lineTo(cx + wingX, wingY)
        } else {
            hudArrowPath.moveTo(cx - wingX, wingY)
            hudArrowPath.lineTo(cx, bottomY)
            hudArrowPath.lineTo(cx + wingX, wingY)
        }
        canvas.drawPath(hudArrowPath, hudIconPaint)
    }

    private fun drawQuantileSwatch(
        canvas: Canvas,
        index: Int,
        left: Float,
        centerY: Float,
        swatchWidth: Float,
        bandHeight: Float,
        bandCorner: Float,
        scaleFactor: Float,
        bandColor: Int,
        avgColor: Int,
        peakColor: Int
    ) {
        val density = resources.displayMetrics.density
        when (index) {
            0 -> {
                hudIconPaint.style = Paint.Style.FILL
                hudIconPaint.color = bandColor
                swatchRect.set(
                    left,
                    centerY - bandHeight / 2f,
                    left + swatchWidth,
                    centerY + bandHeight / 2f
                )
                canvas.drawRoundRect(swatchRect, bandCorner, bandCorner, hudIconPaint)
            }
            1 -> {
                val stroke = (P50_STROKE_DP * density * scaleFactor).coerceAtLeast(density)
                val capInset = stroke / 2f
                hudIconPaint.style = Paint.Style.STROKE
                hudIconPaint.strokeCap = Paint.Cap.ROUND
                hudIconPaint.strokeWidth = stroke
                hudIconPaint.color = avgColor
                canvas.drawLine(
                    left + capInset,
                    centerY,
                    (left + swatchWidth - capInset).coerceAtLeast(left + capInset),
                    centerY,
                    hudIconPaint
                )
            }
            else -> {
                val stroke = (HUD_SWATCH_PEAK_STROKE_DP * density * scaleFactor).coerceAtLeast(0.85f * density)
                val capInset = stroke / 2f
                hudIconPaint.style = Paint.Style.STROKE
                hudIconPaint.strokeCap = Paint.Cap.ROUND
                hudIconPaint.strokeWidth = stroke
                hudIconPaint.color = peakColor
                val dash1End = (left + swatchWidth * 0.34f).coerceAtLeast(left + capInset)
                val dash2Start = (left + swatchWidth * 0.66f).coerceAtMost(left + swatchWidth - capInset)
                canvas.drawLine(left + capInset, centerY, dash1End, centerY, hudIconPaint)
                canvas.drawLine(
                    dash2Start,
                    centerY,
                    (left + swatchWidth - capInset).coerceAtLeast(dash2Start),
                    centerY,
                    hudIconPaint
                )
            }
        }
    }

    private fun drawCurrentMedian(
        canvas: Canvas,
        values: FloatArray,
        valid: BooleanArray,
        scale: Float,
        plotTop: Float,
        plotBottom: Float,
        color: Int
    ) {
        val last = valid.indexOfLast { it }
        if (last <= 0 || !valid[last - 1]) return
        drawMedianMarker(canvas, last, values[last], scale, plotTop, plotBottom, color)
    }

    private fun drawMedianMarker(
        canvas: Canvas,
        index: Int,
        value: Float,
        scale: Float,
        plotTop: Float,
        plotBottom: Float,
        color: Int
    ) {
        val density = resources.displayMetrics.density
        val x = xFor(index)
        val y = yFor(value, scale, plotTop, plotBottom)
        bandPaint.color = ColorUtils.setAlphaComponent(color, MEDIAN_HALO_ALPHA)
        canvas.drawCircle(x, y, ENDPOINT_HALO_DP * density, bandPaint)
        bandPaint.color = color
        canvas.drawCircle(x, y, ENDPOINT_DOT_DP * density, bandPaint)
    }

    private fun drawMedianSeries(
        canvas: Canvas,
        values: FloatArray,
        color: Int,
        valid: BooleanArray,
        scale: Float,
        plotTop: Float,
        plotBottom: Float
    ) {
        linePaint.color = color
        linePaint.strokeWidth = P50_STROKE_DP * resources.displayMetrics.density
        drawRuns(valid) { runStart, runEnd ->
            if (runStart == runEnd) {
                drawMedianMarker(canvas, runStart, values[runStart], scale, plotTop, plotBottom, color)
            } else {
                drawSplineRun(canvas, values, runStart, runEnd, scale, plotTop, plotBottom, linePaint)
            }
        }
    }

    private fun drawPeakCrest(
        canvas: Canvas,
        values: FloatArray,
        color: Int,
        valid: BooleanArray,
        scale: Float,
        plotTop: Float,
        plotBottom: Float
    ) {
        peakLinePaint.color = color
        drawRuns(valid) { runStart, runEnd ->
            if (runEnd > runStart) {
                drawSplineRun(canvas, values, runStart, runEnd, scale, plotTop, plotBottom, peakLinePaint)
            }
        }
    }

    private fun drawPercentileBand(
        canvas: Canvas,
        lower: FloatArray,
        upper: FloatArray,
        color: Int,
        valid: BooleanArray,
        scale: Float,
        plotTop: Float,
        plotBottom: Float
    ) {
        bandPaint.color = color
        drawRuns(valid) { runStart, runEnd ->
            if (runStart == runEnd) {
                drawSingleBand(canvas, lower[runStart], upper[runStart], runStart, scale, plotTop, plotBottom)
            } else {
                drawBandRun(canvas, lower, upper, runStart, runEnd, scale, plotTop, plotBottom)
            }
        }
    }

    private inline fun drawRuns(valid: BooleanArray, onRun: (Int, Int) -> Unit) {
        var runStart = -1
        for (i in 0..valid.size) {
            val inRun = i < valid.size && valid[i]
            if (inRun && runStart < 0) {
                runStart = i
            } else if (!inRun && runStart >= 0) {
                onRun(runStart, i - 1)
                runStart = -1
            }
        }
    }

    private fun drawSingleBand(
        canvas: Canvas,
        lower: Float,
        upper: Float,
        index: Int,
        scale: Float,
        plotTop: Float,
        plotBottom: Float
    ) {
        if (upper <= 0f && lower <= 0f) return
        val density = resources.displayMetrics.density
        val x = xFor(index)
        val halfWidth = max(SINGLE_BAND_WIDTH_DP * density, slotPitch * 0.8f) / 2f
        var top = yFor(upper, scale, plotTop, plotBottom)
        var bottom = yFor(lower, scale, plotTop, plotBottom)
        val minHeight = SINGLE_BAND_HEIGHT_DP * density
        if (bottom - top < minHeight) {
            val center = (top + bottom) / 2f
            top = (center - minHeight / 2f).coerceAtLeast(plotTop)
            bottom = (center + minHeight / 2f).coerceAtMost(plotBottom)
        }
        singleBandRect.set(x - halfWidth, top, x + halfWidth, bottom)
        canvas.drawRoundRect(
            singleBandRect,
            SINGLE_BAND_CORNER_DP * density,
            SINGLE_BAND_CORNER_DP * density,
            bandPaint
        )
    }

    private fun drawBandRun(
        canvas: Canvas,
        lower: FloatArray,
        upper: FloatArray,
        from: Int,
        to: Int,
        scale: Float,
        plotTop: Float,
        plotBottom: Float
    ) {
        val pointCount = to - from + 1
        ensureSplineScratch(pointCount)
        val center = scratchCenter
        val halfWidth = scratchHalfWidth
        for (offset in 0 until pointCount) {
            val index = from + offset
            val top = yFor(upper[index], scale, plotTop, plotBottom)
            val bottom = yFor(lower[index], scale, plotTop, plotBottom)
            center[offset] = (top + bottom) / 2f
            halfWidth[offset] = max((bottom - top) / 2f, 0f)
        }
        val centerTangents = scratchCenterTangents
        val widthTangents = scratchWidthTangents
        monotoneSplineTangentsInto(center, pointCount, centerTangents, scratchSecants)
        monotoneSplineTangentsInto(halfWidth, pointCount, widthTangents, scratchSecants)

        bandPath.reset()
        bandPath.moveTo(xFor(from), center[0] - halfWidth[0])
        for (offset in 0 until pointCount - 1) {
            appendBandSegment(
                path = bandPath,
                fromIndex = from + offset,
                toIndex = from + offset + 1,
                center = center,
                halfWidth = halfWidth,
                centerTangents = centerTangents,
                widthTangents = widthTangents,
                fromOffset = offset,
                toOffset = offset + 1,
                boundarySign = -1f,
                direction = 1f
            )
        }
        bandPath.lineTo(xFor(to), center[pointCount - 1] + halfWidth[pointCount - 1])
        for (offset in pointCount - 1 downTo 1) {
            appendBandSegment(
                path = bandPath,
                fromIndex = from + offset,
                toIndex = from + offset - 1,
                center = center,
                halfWidth = halfWidth,
                centerTangents = centerTangents,
                widthTangents = widthTangents,
                fromOffset = offset,
                toOffset = offset - 1,
                boundarySign = 1f,
                direction = -1f
            )
        }
        bandPath.close()
        canvas.drawPath(bandPath, bandPaint)
    }

    private fun appendBandSegment(
        path: Path,
        fromIndex: Int,
        toIndex: Int,
        center: FloatArray,
        halfWidth: FloatArray,
        centerTangents: FloatArray,
        widthTangents: FloatArray,
        fromOffset: Int,
        toOffset: Int,
        boundarySign: Float,
        direction: Float
    ) {
        val x1 = xFor(fromIndex)
        val x2 = xFor(toIndex)
        val dx = x2 - x1
        val y1 = center[fromOffset] + boundarySign * halfWidth[fromOffset]
        val y2 = center[toOffset] + boundarySign * halfWidth[toOffset]
        val tangent1 =
            direction *
                (centerTangents[fromOffset] + boundarySign * widthTangents[fromOffset])
        val tangent2 =
            direction *
                (centerTangents[toOffset] + boundarySign * widthTangents[toOffset])

        path.cubicTo(
            x1 + dx / 3f,
            y1 + tangent1 / 3f,
            x2 - dx / 3f,
            y2 - tangent2 / 3f,
            x2,
            y2
        )
    }

    private fun drawSplineRun(
        canvas: Canvas,
        values: FloatArray,
        from: Int,
        to: Int,
        scale: Float,
        plotTop: Float,
        plotBottom: Float,
        paint: Paint
    ) {
        if (to < from) return
        splinePath.reset()
        appendSpline(splinePath, values, from, to, scale, plotTop, plotBottom)
        canvas.drawPath(splinePath, paint)
    }

    private fun measureHudStartWidth(
        totalTextSize: Float,
        prefixGap: Float,
        leftText: String,
        windowText: String?,
        liveRateText: String?
    ): Float {
        hudTotalPaint.textSize = totalTextSize
        val arrowW = totalTextSize * HUD_ARROW_SIZE_RATIO
        var w = arrowW
        if (leftText.isNotEmpty() || windowText != null || liveRateText != null) {
            w += prefixGap
        }
        if (leftText.isNotEmpty()) {
            w += hudTotalPaint.measureText(leftText)
        }
        if (windowText != null) {
            hudWindowPaint.textSize = totalTextSize * HUD_WINDOW_SIZE_RATIO
            w += hudWindowPaint.measureText(windowText)
        } else if (liveRateText != null) {
            hudWindowPaint.textSize = totalTextSize * HUD_SEP_SIZE_RATIO
            w += hudWindowPaint.measureText(LIVE_SEPARATOR)
            w += hudTotalPaint.measureText(liveRateText)
        }
        return w
    }

    private fun measureHudQuantilesWidth(
        quantTextSize: Float,
        pairGap: Float,
        kvGap: Float,
        valueUnitGap: Float,
        swatchW: Float,
        swatchGap: Float,
        qLabels: Array<String>,
        qValueRuns: Array<List<HudTextRun>>
    ): Float {
        hudQuantLabelPaint.textSize = quantTextSize * 0.92f
        hudQuantValuePaint.textSize = quantTextSize
        var total = 0f
        for (i in qLabels.indices) {
            if (i > 0) total += pairGap
            total += swatchW + swatchGap +
                hudQuantLabelPaint.measureText(qLabels[i]) + kvGap +
                measureStyledValue(
                    qValueRuns[i],
                    hudQuantValuePaint,
                    quantTextSize * HUD_QUANT_UNIT_SIZE_RATIO,
                    quantTextSize * HUD_SEP_SIZE_RATIO,
                    valueUnitGap
                )
        }
        return total
    }

    private fun appendSpline(
        path: Path,
        values: FloatArray,
        from: Int,
        to: Int,
        scale: Float,
        plotTop: Float,
        plotBottom: Float
    ) {
        val step = if (to >= from) 1 else -1
        val pointCount = if (to >= from) to - from + 1 else from - to + 1
        ensureSplineScratch(pointCount)
        val yValues = scratchSplineY
        for (offset in 0 until pointCount) {
            yValues[offset] = yFor(values[from + offset * step], scale, plotTop, plotBottom)
        }
        val tangents = scratchSplineTangents
        monotoneSplineTangentsInto(yValues, pointCount, tangents, scratchSecants)
        path.moveTo(xFor(from), yValues[0])

        for (offset in 0 until pointCount - 1) {
            val fromIndex = from + offset * step
            val toIndex = fromIndex + step
            val x1 = xFor(fromIndex)
            val x2 = xFor(toIndex)
            val dx = x2 - x1
            path.cubicTo(
                x1 + dx / 3f,
                yValues[offset] + tangents[offset] / 3f,
                x2 - dx / 3f,
                yValues[offset + 1] - tangents[offset + 1] / 3f,
                x2,
                yValues[offset + 1]
            )
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (slots.isEmpty() || slotPitch <= 0f) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = event.x
                touchDownY = event.y
                trackingTap = true
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                trackingTap = false
                return false
            }
            MotionEvent.ACTION_UP -> {
                if (!trackingTap) return false
                trackingTap = false
                if (hypot(event.x - touchDownX, event.y - touchDownY) > touchSlop) {
                    return false
                }
                handleTap(event.x)
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleTap(x: Float) {
        if (x < plotLeft) return
        val density = resources.displayMetrics.density
        // Tapping near the active cursor deselects immediately, mirroring
        // AppHistogramView's toggle-off behavior.
        if (selectedIndex in slots.indices &&
            abs(x - xFor(selectedIndex)) <= DESELECT_RADIUS_DP * density
        ) {
            clearSelection(notify = true)
            return
        }

        val rawIndex = ((x - plotLeft) / slotPitch).toInt().coerceIn(0, slots.lastIndex)
        val searchRadiusSlots = ((TAP_SNAP_RADIUS_DP * density) / slotPitch).roundToInt().coerceAtLeast(1)
        val resolved = findNearestInspectSlot(sampledFlags, rawIndex, searchRadiusSlots)
        if (resolved !in slots.indices) return

        if (resolved == selectedIndex) {
            clearSelection(notify = true)
            return
        }

        selectedIndex = resolved
        selectedStartMs = slots[resolved].startMs
        invalidate()
        onSlotSelected?.invoke(resolved)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    companion object {
        private const val P50_STROKE_DP = 2.0f
        private const val P99_STROKE_DP = 1.0f
        private const val TOP_PAD_DP = 1f
        private const val BOTTOM_PAD_DP = 2f
        private const val LANE_GAP_DP = 6f
        private const val HUD_PLOT_GAP_DP = 2f
        private const val HUD_INSET_DP = 4f
        private const val HUD_PILL_PAD_H_DP = 3.5f
        private const val HUD_PILL_PAD_V_DP = 1f
        private const val HUD_TOTAL_SIZE_SP = 13f
        private const val HUD_QUANT_SIZE_SP = 8.75f
        private const val HUD_WINDOW_SIZE_RATIO = 0.78f
        private const val HUD_QUANT_UNIT_SIZE_RATIO = 0.84f
        private const val HUD_SEP_SIZE_RATIO = 0.90f
        private const val HUD_ARROW_SIZE_RATIO = 0.85f
        private const val HUD_TOTAL_MAX_LANE_RATIO = 0.28f
        private const val HUD_QUANT_MAX_LANE_RATIO = 0.16f
        private const val HUD_HEADROOM_MAX_RATIO = 0.32f
        private const val HUD_SWATCH_WIDTH_DP = 8f
        private const val HUD_SWATCH_BAND_HEIGHT_DP = 5f
        private const val HUD_SWATCH_GAP_DP = 2.5f
        private const val HUD_SWATCH_PEAK_STROKE_DP = 1.25f
        private const val VALUE_UNIT_GAP_DP = 1.5f
        private const val LIVE_SEPARATOR = " · "

        private const val Y_AXIS_SIZE_SP = 7.25f
        private const val Y_AXIS_UNIT_SIZE_RATIO = 0.80f
        private const val Y_AXIS_LEFT_PAD_DP = 1f
        private const val Y_AXIS_TICK_LEN_DP = 2f
        private const val Y_AXIS_TICK_GAP_DP = 2.5f
        private const val MAX_Y_AXIS_WIDTH_RATIO = 0.14f

        private const val PEAK_LABEL_SIZE_SP = 8.5f
        private const val PEAK_PILL_PAD_H_DP = 4f
        private const val PEAK_PILL_PAD_V_DP = 1.5f
        private const val PEAK_HALO_DP = 4.75f
        private const val PEAK_RING_DP = 3.25f
        private const val PEAK_DOT_DP = 2.1f

        private const val ENDPOINT_HALO_DP = 4.75f
        private const val ENDPOINT_DOT_DP = 2.25f
        private const val SINGLE_BAND_WIDTH_DP = 3f
        private const val SINGLE_BAND_HEIGHT_DP = 2f
        private const val SINGLE_BAND_CORNER_DP = 1.5f

        private const val TAP_SNAP_RADIUS_DP = 8f
        private const val DESELECT_RADIUS_DP = 12f

        private const val LOG_KNEE_BYTES_PER_SEC = 64.0
        private const val MIN_SCALE_BYTES_PER_SEC = 1024f
        private const val PEAK_HEADROOM = 1.15f

        private const val MIN_TEXT_CONTRAST = 4.5
        private const val MIN_GRAPHIC_CONTRAST = 3.0

        private const val ACCENT_ALPHA_LIGHT = 0xFF
        private const val ACCENT_ALPHA_DARK = 0xEB
        private const val P50_ALPHA_LIGHT = 0xEB
        private const val P50_ALPHA_DARK = 0xD9
        private const val P99_ALPHA_LIGHT = 0x8C
        private const val P99_ALPHA_DARK = 0x7A
        private const val IQR_ALPHA_LIGHT = 0x4A
        private const val IQR_ALPHA_DARK = 0x42
        private const val BURST_ALPHA_LIGHT = 0x22
        private const val BURST_ALPHA_DARK = 0x1D
        private const val SWATCH_BAND_ALPHA_LIGHT = 0x7A
        private const val SWATCH_BAND_ALPHA_DARK = 0x6E
        private const val SWATCH_PEAK_ALPHA_LIGHT = 0xBA
        private const val SWATCH_PEAK_ALPHA_DARK = 0xAD
        private const val PEAK_BORDER_ALPHA_LIGHT = 0x7A
        private const val PEAK_BORDER_ALPHA_DARK = 0x7A
        private const val AXIS_TEXT_ALPHA_LIGHT = 0xC4
        private const val AXIS_TEXT_ALPHA_DARK = 0xB8
        private const val UNSAMPLED_ALPHA_LIGHT = 0x14
        private const val UNSAMPLED_ALPHA_DARK = 0x1F
        private const val BASELINE_ALPHA_LIGHT = 0x33
        private const val BASELINE_ALPHA_DARK = 0x38
        private const val MID_GRID_ALPHA_LIGHT = 0x18
        private const val MID_GRID_ALPHA_DARK = 0x1F
        private const val CURSOR_ALPHA_LIGHT = 0x66
        private const val CURSOR_ALPHA_DARK = 0x70
        private const val MEDIAN_HALO_ALPHA = 0x3D

        private const val HUD_TOTAL_ALPHA = 0xFF
        private const val HUD_LABEL_ALPHA_LIGHT = 0xCC
        private const val HUD_LABEL_ALPHA_DARK = 0xB8
        private const val HUD_VALUE_ALPHA_LIGHT = 0xEB
        private const val HUD_VALUE_ALPHA_DARK = 0xEB
        private const val HUD_UNIT_ALPHA_LIGHT = 0xB8
        private const val HUD_UNIT_ALPHA_DARK = 0xA6
        private const val HUD_SCRIM_ALPHA_LIGHT = 0xCC
        private const val HUD_SCRIM_ALPHA_DARK = 0xCC
        private const val HUD_SCRIM_ALPHA_FROST = 0xAD
    }
}
