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

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.graphics.ColorUtils
import com.celzero.bravedns.util.UIUtils
import java.util.Locale
import kotlin.math.ln1p
import kotlin.math.max

/**
 * Combined RX/TX spline chart for the home-screen traffic card. Both
 * directions share one plot and time axis; each has its own labeled log rate
 * scale so a quieter upload wave remains visible beside download.
 *
 * The display-smoothed P25-P99 envelope and dimmed P50 median keep the graph
 * legible without plotting every percentile. Unsampled buckets remain distinct
 * from sampled idle buckets.
 */
class TrafficSplineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class Slot(
        val txP25: Float,
        val txP50: Float,
        val txP99: Float,
        val rxP25: Float,
        val rxP50: Float,
        val rxP99: Float,
        // false for buckets without rate samples: dimmed background band
        val sampled: Boolean
    )

    // the app supports manual light/dark themes that can diverge from the
    // system uiMode, so the fragment passes its resolved theme down before
    // submit(); defaults to the system setting
    private var lightTheme = isLightThemeBySystem()

    private var slots: List<Slot> = emptyList()
    private var rxScaleLabel = ""
    private var txScaleLabel = ""

    // geometry, recomputed on size/data changes
    private var slotPitch = 0f
    private var plotTop = 0f
    private var plotBottom = 0f
    private var rxScale = 1f
    private var txScale = 1f
    private var rxPeakRate = 0f
    private var txPeakRate = 0f
    private var seriesRxP25: FloatArray = FloatArray(0)
    private var seriesRxP50: FloatArray = FloatArray(0)
    private var seriesRxP99: FloatArray = FloatArray(0)
    private var seriesTxP25: FloatArray = FloatArray(0)
    private var seriesTxP50: FloatArray = FloatArray(0)
    private var seriesTxP99: FloatArray = FloatArray(0)
    // contiguous [start, end] slot-index runs of unsampled slots
    private var stoppedBands: List<Pair<Int, Int>> = emptyList()
    private var rxPercentileValid: BooleanArray = BooleanArray(0)
    private var txPercentileValid: BooleanArray = BooleanArray(0)

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
    }
    private val scaleLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val splinePath = Path()
    private val bandPath = Path()

    private var colorRx = Color.TRANSPARENT
    private var colorTx = Color.TRANSPARENT
    private var colorRxWave = Color.TRANSPARENT
    private var colorTxWave = Color.TRANSPARENT
    private var colorRxBand = Color.TRANSPARENT
    private var colorTxBand = Color.TRANSPARENT
    private var colorBand = Color.TRANSPARENT
    private var colorGrid = Color.TRANSPARENT

    fun setLightTheme(light: Boolean) {
        lightTheme = light
        resolvePalette()
        invalidate()
    }

    fun setScaleLabels(rx: String, tx: String) {
        rxScaleLabel = rx
        txScaleLabel = tx
        invalidate()
    }

    /** Legend swatch colors, resolved even before the first submit. */
    fun rxColor(): Int = colorRx
    fun txColor(): Int = colorTx

    /** Blend of both median hues for the percentile legend. */
    fun waveColor(): Int = ColorUtils.blendARGB(colorRxWave, colorTxWave, 0.5f)
    fun rangeColor(): Int = ColorUtils.blendARGB(colorRxBand, colorTxBand, 0.5f)

    fun rxRangeMaxRate(): Long = rxPeakRate.toLong()
    fun txRangeMaxRate(): Long = txPeakRate.toLong()

    fun rateLabel(bytesPerSecond: Long): String = formatRate(bytesPerSecond.toFloat())

    fun submit(items: List<Slot>) {
        slots = items
        computeSeries()
        computeGeometry()
        invalidate()
    }

    private fun isLightThemeBySystem(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK !=
            Configuration.UI_MODE_NIGHT_YES
    }

    private fun resolvePalette() {
        val base = UIUtils.fetchColor(context, com.celzero.bravedns.R.attr.primaryLightColorText)
        // Keep the rate lines subordinate so the percentile envelope and
        // median remain the chart's visual focus.
        val rxHue = UIUtils.fetchColor(context, com.celzero.bravedns.R.attr.accentInfo)
        val txHue = UIUtils.fetchColor(context, com.celzero.bravedns.R.attr.colorGolden)
        colorRx =
            ColorUtils.setAlphaComponent(rxHue, if (lightTheme) RATE_ALPHA_LIGHT else RATE_ALPHA_DARK)
        colorTx =
            ColorUtils.setAlphaComponent(txHue, if (lightTheme) RATE_ALPHA_LIGHT else RATE_ALPHA_DARK)
        colorRxWave =
            ColorUtils.setAlphaComponent(rxHue, if (lightTheme) P50_ALPHA_LIGHT else P50_ALPHA_DARK)
        colorTxWave =
            ColorUtils.setAlphaComponent(txHue, if (lightTheme) P50_ALPHA_LIGHT else P50_ALPHA_DARK)
        colorRxBand =
            ColorUtils.setAlphaComponent(rxHue, if (lightTheme) BAND_ALPHA_LIGHT else BAND_ALPHA_DARK)
        colorTxBand =
            ColorUtils.setAlphaComponent(txHue, if (lightTheme) BAND_ALPHA_LIGHT else BAND_ALPHA_DARK)
        colorBand =
            ColorUtils.setAlphaComponent(
                base,
                if (lightTheme) UNSAMPLED_ALPHA_LIGHT else UNSAMPLED_ALPHA_DARK
            )
        colorGrid =
            ColorUtils.setAlphaComponent(base, if (lightTheme) GRID_ALPHA_LIGHT else GRID_ALPHA_DARK)
    }

    private fun computeSeries() {
        val n = slots.size
        seriesRxP25 = FloatArray(n)
        seriesRxP50 = FloatArray(n)
        seriesRxP99 = FloatArray(n)
        seriesTxP25 = FloatArray(n)
        seriesTxP50 = FloatArray(n)
        seriesTxP99 = FloatArray(n)
        rxPercentileValid = BooleanArray(n)
        txPercentileValid = BooleanArray(n)
        for (i in 0 until n) {
            val s = slots[i]
            seriesRxP25[i] = s.rxP25
            seriesRxP50[i] = s.rxP50
            seriesRxP99[i] = s.rxP99
            seriesTxP25[i] = s.txP25
            seriesTxP50[i] = s.txP50
            seriesTxP99[i] = s.txP99
            rxPercentileValid[i] =
                s.sampled && hasValidQuantiles(s.rxP25, s.rxP50, s.rxP99)
            txPercentileValid[i] =
                s.sampled && hasValidQuantiles(s.txP25, s.txP50, s.txP99)
        }
        rxPeakRate = 0f
        txPeakRate = 0f
        for (i in slots.indices) {
            if (rxPercentileValid[i]) rxPeakRate = max(rxPeakRate, seriesRxP99[i])
            if (txPercentileValid[i]) txPeakRate = max(txPeakRate, seriesTxP99[i])
        }
        seriesRxP25 = smoothThreeBucketSeries(seriesRxP25, rxPercentileValid)
        seriesRxP99 = smoothThreeBucketSeries(seriesRxP99, rxPercentileValid)
        seriesTxP25 = smoothThreeBucketSeries(seriesTxP25, txPercentileValid)
        seriesTxP99 = smoothThreeBucketSeries(seriesTxP99, txPercentileValid)
        stoppedBands = buildStoppedBands()
    }

    private fun hasValidQuantiles(p25: Float, p50: Float, p99: Float): Boolean {
        return p25 >= 0f && p25 <= p50 && p50 <= p99 && p99 > 0f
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

        slotPitch = width / slots.size.toFloat()
        val density = resources.displayMetrics.density
        val scaleLabelSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            SCALE_LABEL_SIZE_SP,
            resources.displayMetrics
        )
        val scaleHeaderHeight =
            max(SCALE_HEADER_DP * density, scaleLabelSize + SCALE_LABEL_BOTTOM_GAP_DP * density)
        val bottomInset = GRID_INSET_DP * density
        plotTop = scaleHeaderHeight
        plotBottom = max(plotTop + 1f, height - bottomInset)

        rxScale = max(rxPeakRate * PEAK_HEADROOM, 1f)
        txScale = max(txPeakRate * PEAK_HEADROOM, 1f)
    }

    private fun yFor(value: Float, scale: Float): Float {
        val normalized =
            ln1p(value.coerceAtLeast(0f).toDouble() / KB) /
                ln1p(scale.toDouble() / KB)
        return plotBottom - normalized.toFloat() * (plotBottom - plotTop)
    }

    private fun xFor(index: Int): Float {
        return index * slotPitch + slotPitch / 2f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeGeometry()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (slots.isEmpty() || slotPitch <= 0f) return

        drawStoppedBands(canvas)
        drawGridlines(canvas)
        drawPercentileBand(
            canvas, seriesRxP25, seriesRxP99, colorRxBand, rxPercentileValid, rxScale
        )
        drawPercentileBand(
            canvas, seriesTxP25, seriesTxP99, colorTxBand, txPercentileValid, txScale
        )
        drawSeries(
            canvas, seriesRxP50, colorRxWave, P50_STROKE_DP, rxScale,
            valid = rxPercentileValid
        )
        drawSeries(
            canvas, seriesTxP50, colorTxWave, P50_STROKE_DP, txScale,
            valid = txPercentileValid
        )
        drawCurrentMedian(canvas, seriesRxP50, rxPercentileValid, rxScale, colorRxWave)
        drawCurrentMedian(canvas, seriesTxP50, txPercentileValid, txScale, colorTxWave)
        drawScaleLabels(canvas)
    }

    private fun drawStoppedBands(canvas: Canvas) {
        val halfPitch = slotPitch / 2f
        for ((from, to) in stoppedBands) {
            val left = (xFor(from) - halfPitch).coerceAtLeast(0f)
            val right = (xFor(to) + halfPitch).coerceAtMost(width.toFloat())
            bandPaint.color = colorBand
            canvas.drawRect(RectF(left, plotTop, right, plotBottom), bandPaint)
        }
    }

    private fun drawGridlines(canvas: Canvas) {
        gridPaint.color = colorGrid
        val middle = plotTop + (plotBottom - plotTop) / 2f
        canvas.drawLine(0f, plotTop, width.toFloat(), plotTop, gridPaint)
        canvas.drawLine(0f, middle, width.toFloat(), middle, gridPaint)
        canvas.drawLine(0f, plotBottom, width.toFloat(), plotBottom, gridPaint)
    }

    private fun drawScaleLabels(canvas: Canvas) {
        if (rxScaleLabel.isEmpty() && txScaleLabel.isEmpty()) return
        val textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            SCALE_LABEL_SIZE_SP,
            resources.displayMetrics
        )
        val inset = SCALE_LABEL_INSET_DP * resources.displayMetrics.density
        val baseline = textSize
        scaleLabelPaint.textSize = textSize
        scaleLabelPaint.color = colorRx
        if (rxScaleLabel.isNotEmpty()) {
            canvas.drawText(rxScaleLabel, inset, baseline, scaleLabelPaint)
        }
        scaleLabelPaint.color = colorTx
        if (txScaleLabel.isNotEmpty()) {
            canvas.drawText(
                txScaleLabel,
                (width - scaleLabelPaint.measureText(txScaleLabel) - inset).coerceAtLeast(inset),
                baseline,
                scaleLabelPaint
            )
        }
    }

    private fun drawCurrentMedian(
        canvas: Canvas,
        values: FloatArray,
        valid: BooleanArray,
        scale: Float,
        color: Int
    ) {
        val last = valid.indexOfLast { it }
        if (last <= 0 || !valid[last - 1]) return
        drawMedianMarker(canvas, last, values[last], scale, color)
    }

    private fun drawMedianMarker(
        canvas: Canvas,
        index: Int,
        value: Float,
        scale: Float,
        color: Int
    ) {
        val density = resources.displayMetrics.density
        bandPaint.color = ColorUtils.setAlphaComponent(color, MEDIAN_HALO_ALPHA)
        canvas.drawCircle(xFor(index), yFor(value, scale), ENDPOINT_HALO_DP * density, bandPaint)
        bandPaint.color = color
        canvas.drawCircle(xFor(index), yFor(value, scale), ENDPOINT_DOT_DP * density, bandPaint)
    }

    // Percentile curves only draw runs with actual estimates.
    private fun drawSeries(
        canvas: Canvas,
        values: FloatArray,
        color: Int,
        strokeDp: Float,
        scale: Float,
        valid: BooleanArray? = null
    ) {
        linePaint.color = color
        linePaint.strokeWidth = strokeDp * resources.displayMetrics.density

        var runStart = -1
        for (i in 0..values.size) {
            val inRun = i < values.size && (valid == null || valid[i])
            if (inRun && runStart < 0) {
                runStart = i
            } else if (!inRun && runStart >= 0) {
                val runEnd = i - 1
                if (runStart == runEnd) {
                    drawMedianMarker(canvas, runStart, values[runStart], scale, color)
                } else {
                    drawSplineRun(canvas, values, runStart, runEnd, scale)
                }
                runStart = -1
            }
        }
    }

    private fun drawPercentileBand(
        canvas: Canvas,
        lower: FloatArray,
        upper: FloatArray,
        color: Int,
        valid: BooleanArray,
        scale: Float
    ) {
        bandPaint.color = color
        var runStart = -1
        for (i in 0..lower.size) {
            val inRun = i < lower.size && valid[i]
            if (inRun && runStart < 0) {
                runStart = i
            } else if (!inRun && runStart >= 0) {
                val runEnd = i - 1
                if (runStart == runEnd) {
                    drawSingleBand(canvas, lower[runStart], upper[runStart], runStart, scale)
                } else {
                    drawBandRun(canvas, lower, upper, runStart, runEnd, scale)
                }
                runStart = -1
            }
        }
    }

    private fun drawSingleBand(
        canvas: Canvas,
        lower: Float,
        upper: Float,
        index: Int,
        scale: Float
    ) {
        val density = resources.displayMetrics.density
        val x = xFor(index)
        val halfWidth = max(SINGLE_BAND_WIDTH_DP * density, slotPitch * 0.8f) / 2f
        var top = yFor(upper, scale)
        var bottom = yFor(lower, scale)
        val minHeight = SINGLE_BAND_HEIGHT_DP * density
        if (bottom - top < minHeight) {
            val center = (top + bottom) / 2f
            top = (center - minHeight / 2f).coerceAtLeast(plotTop)
            bottom = (center + minHeight / 2f).coerceAtMost(plotBottom)
        }
        canvas.drawRoundRect(
            RectF(x - halfWidth, top, x + halfWidth, bottom),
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
        scale: Float
    ) {
        val pointCount = to - from + 1
        val center = FloatArray(pointCount)
        val halfWidth = FloatArray(pointCount)
        for (offset in 0 until pointCount) {
            val index = from + offset
            val top = yFor(upper[index], scale)
            val bottom = yFor(lower[index], scale)
            center[offset] = (top + bottom) / 2f
            halfWidth[offset] = max((bottom - top) / 2f, 0f)
        }
        val centerTangents = monotoneSplineTangents(center)
        val widthTangents = monotoneSplineTangents(halfWidth)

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
        bandPath.lineTo(xFor(to), center.last() + halfWidth.last())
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
        scale: Float
    ) {
        if (to < from) return
        splinePath.reset()
        appendSpline(splinePath, values, from, to, scale)
        canvas.drawPath(splinePath, linePaint)
    }

    private fun appendSpline(
        path: Path,
        values: FloatArray,
        from: Int,
        to: Int,
        scale: Float
    ) {
        val step = if (to >= from) 1 else -1
        val pointCount = if (to >= from) to - from + 1 else from - to + 1
        val yValues =
            FloatArray(pointCount) { offset ->
                yFor(values[from + offset * step], scale)
            }
        val tangents = monotoneSplineTangents(yValues)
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

    // compact rate label: whole numbers below MB/s, one decimal above
    private fun formatRate(bytesPerSec: Float): String {
        val v = max(bytesPerSec, 0f)
        return when {
            v >= GB -> String.format(Locale.US, "%.1f GB/s", v / GB)
            v >= MB -> String.format(Locale.US, "%.1f MB/s", v / MB)
            v >= KB -> String.format(Locale.US, "%.0f KB/s", v / KB)
            else -> String.format(Locale.US, "%.0f B/s", v)
        }
    }

    companion object {
        private const val P50_STROKE_DP = 2.25f
        private const val SCALE_HEADER_DP = 14f
        private const val SCALE_LABEL_BOTTOM_GAP_DP = 3f
        private const val SCALE_LABEL_INSET_DP = 4f
        private const val SCALE_LABEL_SIZE_SP = 9f
        private const val GRID_INSET_DP = 4f
        private const val ENDPOINT_HALO_DP = 5f
        private const val ENDPOINT_DOT_DP = 2.25f
        private const val SINGLE_BAND_WIDTH_DP = 3f
        private const val SINGLE_BAND_HEIGHT_DP = 2f
        private const val SINGLE_BAND_CORNER_DP = 1.5f
        private const val MEDIAN_HALO_ALPHA = 0x38
        private const val PEAK_HEADROOM = 1.15f

        private const val KB = 1024f
        private const val MB = KB * 1024f
        private const val GB = MB * 1024f

        private const val RATE_ALPHA_LIGHT = 0xA6
        private const val RATE_ALPHA_DARK = 0x8C
        private const val P50_ALPHA_LIGHT = 0xA6
        private const val P50_ALPHA_DARK = 0x8C
        private const val BAND_ALPHA_LIGHT = 0x35
        private const val BAND_ALPHA_DARK = 0x2F
        private const val UNSAMPLED_ALPHA_LIGHT = 0x14
        private const val UNSAMPLED_ALPHA_DARK = 0x1F
        private const val GRID_ALPHA_LIGHT = 0x1F
        private const val GRID_ALPHA_DARK = 0x24
    }
}
