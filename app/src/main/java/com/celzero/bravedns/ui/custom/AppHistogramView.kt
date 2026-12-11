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
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.celzero.bravedns.R
import com.celzero.bravedns.util.UIUtils
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Per-app activity histogram for the home-screen logs card:
 * one fixed-width slot per app, ordered left to right by the caller's chosen
 * order (most recent activity first).
 *
 * Two render modes:
 * - Allowed: the circular app icon sits vertically centered between an upper
 *   Upload bar (TX, theme upload sky blue, growing upward from the icon) and a
 *   lower Download bar (RX, theme download violet/plum, growing downward from
 *   the icon). Both directions share a single window-wide square-root-compressed
 *   scale across all upload and download totals so directional spikes are
 *   directly comparable. Within each half, unmetered (Wi-Fi) sits at full
 *   strength nearest the icon and metered (mobile data) stacks outward at a
 *   softer shade.
 * - Blocked: the app icon stays above a single rounded bar in theme-aware
 *   rose/crimson encoding the blocked-attempt count.
 *
 * The view is intentionally not scrollable: all slots share the available
 * width so the top apps are visible (and swipe-safe inside a ViewPager2)
 * without any inner scrolling. Tapping a slot selects it and reports the
 * entry back via [onEntrySelected]; tapping the selected slot deselects it.
 */
class AppHistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class Entry(
        val uid: Int,
        val appName: String,
        // byte sums by direction and connection type (allowed mode); zero in blocked mode
        val unmeteredUploadBytes: Long,
        val meteredUploadBytes: Long,
        val unmeteredDownloadBytes: Long,
        val meteredDownloadBytes: Long,
        // blocked-attempt count (blocked mode); zero in allowed mode
        val blockedCount: Long,
        val icon: Drawable?
    ) {
        fun uploadTotalBytes(): Long = unmeteredUploadBytes + meteredUploadBytes

        fun downloadTotalBytes(): Long = unmeteredDownloadBytes + meteredDownloadBytes

        fun unmeteredTotalBytes(): Long = unmeteredUploadBytes + unmeteredDownloadBytes

        fun meteredTotalBytes(): Long = meteredUploadBytes + meteredDownloadBytes
    }

    /** Reports the tapped slot; null when the selection was cleared. */
    var onEntrySelected: ((Entry?) -> Unit)? = null

    // the app supports manual light/dark themes that can diverge from the
    // system uiMode, so the fragment passes its resolved theme down before
    // submit(); defaults to the system setting
    private var lightTheme = isLightThemeBySystem()

    fun setLightTheme(light: Boolean) {
        lightTheme = light
        resolvePalette()
        buildDrawables()
        invalidate()
    }

    private var entries: List<Entry> = emptyList()
    private var blockedMode = false
    private var selectedIndex = -1

    // touch tracking for swipe-safe tap selection inside ViewPager2
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var trackingTap = false

    // geometry, recomputed on size/data changes
    private var slotWidth = 0f
    private var barWidth = 0f
    private var barHeight = 0f
    private var barTop = 0f
    private var iconTop = 0f
    private var uploadTop = 0f
    private var uploadBottom = 0f
    private var uploadHalfHeight = 1f
    private var downloadTop = 0f
    private var downloadBottom = 0f
    private var downloadHalfHeight = 1f
    private var gridStartX = 0f
    private var maxTrafficValue = 1L
    private var maxBlockedValue = 1L

    private val segmentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val barClipPath = Path()
    private val trackPath = Path()
    private val trackRect = RectF()
    private val selectionRect = RectF()
    private val topHalfRadii = FloatArray(8)
    private val bottomHalfRadii = FloatArray(8)
    private val fullBarRadii = FloatArray(8)

    private val cornerRadiusPx
        get() = barWidth / 2f
    private val iconSizePx =
        ICON_SIZE_DP * resources.displayMetrics.density
    private val minSegmentPx =
        MIN_SEGMENT_DP * resources.displayMetrics.density
    private val selectionInsetPx =
        SLOT_GAP_DP * resources.displayMetrics.density

    // circular icon clip, built once since iconSizePx never changes
    private val iconClipPath = Path().apply {
        addCircle(iconSizePx / 2f, iconSizePx / 2f, iconSizePx / 2f, Path.Direction.CW)
    }

    // per-slot selection bounds, recomputed only when geometry or data changes
    private var selectionBounds: List<Rect> = emptyList()

    private var paletteResolved = false
    private var colorUploadTextAccent = Color.TRANSPARENT
    private var colorDownloadTextAccent = Color.TRANSPARENT
    private var colorBlockedTextAccent = Color.TRANSPARENT
    private var colorUploadUnmetered = Color.TRANSPARENT
    private var colorUploadMetered = Color.TRANSPARENT
    private var colorDownloadUnmetered = Color.TRANSPARENT
    private var colorDownloadMetered = Color.TRANSPARENT
    private var colorBlockedBar = Color.TRANSPARENT
    private var colorTrack = Color.TRANSPARENT
    private var colorSelection = Color.TRANSPARENT

    init {
        resolvePalette()
    }

    private fun isLightThemeBySystem(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK !=
            Configuration.UI_MODE_NIGHT_YES
    }

    /**
     * Replaces the rendered data. [items] is expected pre-sorted by the
     * caller's display order (most recent activity first); more entries than
     * fit the width are simply not drawn. Icons must be resolved by the caller
     * (off the ui thread) before calling this.
     */
    fun submit(items: List<Entry>, blocked: Boolean) {
        entries = items
        blockedMode = blocked
        selectedIndex = -1
        onEntrySelected?.invoke(null)
        computeGeometry()
        buildDrawables()
        invalidate()
    }

    fun clearSelection(notify: Boolean = false) {
        if (selectedIndex == -1) return
        selectedIndex = -1
        invalidate()
        if (notify) onEntrySelected?.invoke(null)
    }

    private fun computeGeometry() {
        if (entries.isEmpty() || width <= 0 || height <= 0) {
            slotWidth = 0f
            return
        }
        val density = resources.displayMetrics.density
        val slots = entries.size
        val idealSlot = width / slots.toFloat()
        val maxSlot = MAX_SLOT_DP * density
        slotWidth = minOf(idealSlot, maxSlot)
        val gridWidth = slotWidth * slots
        val startX = ((width - gridWidth) / 2f).coerceAtLeast(0f)
        slotWidth = slotWidth.coerceAtLeast(1f)
        gridStartX = startX

        barWidth = minOf(BAR_WIDTH_DP * density, slotWidth - SLOT_GAP_DP * density)
            .coerceAtLeast(2f)

        if (blockedMode) {
            iconTop = 0f
            val iconGap = ICON_GAP_DP * density
            barTop = iconSizePx + iconGap
            barHeight = max(1f, height - barTop)
        } else {
            val centerY = height / 2f
            iconTop = centerY - iconSizePx / 2f
            val iconBarGap = ICON_BAR_GAP_DP * density
            uploadTop = 0f
            uploadBottom = (iconTop - iconBarGap).coerceAtLeast(1f)
            uploadHalfHeight = (uploadBottom - uploadTop).coerceAtLeast(1f)
            downloadTop = (iconTop + iconSizePx + iconBarGap).coerceAtMost(height - 1f)
            downloadBottom = height.toFloat()
            downloadHalfHeight = (downloadBottom - downloadTop).coerceAtLeast(1f)
        }

        val outerR = barWidth / 2f
        val innerR = minOf(INNER_CORNER_DP * density, outerR)
        topHalfRadii[0] = outerR; topHalfRadii[1] = outerR
        topHalfRadii[2] = outerR; topHalfRadii[3] = outerR
        topHalfRadii[4] = innerR; topHalfRadii[5] = innerR
        topHalfRadii[6] = innerR; topHalfRadii[7] = innerR

        bottomHalfRadii[0] = innerR; bottomHalfRadii[1] = innerR
        bottomHalfRadii[2] = innerR; bottomHalfRadii[3] = innerR
        bottomHalfRadii[4] = outerR; bottomHalfRadii[5] = outerR
        bottomHalfRadii[6] = outerR; bottomHalfRadii[7] = outerR

        fullBarRadii.fill(outerR)

        maxTrafficValue = computeSharedTrafficMax(
            uploadTotals = entries.map { it.uploadTotalBytes() },
            downloadTotals = entries.map { it.downloadTotalBytes() }
        )
        maxBlockedValue = maxOf(1L, entries.maxOf { it.blockedCount })
    }

    /**
     * Resolves the theme-aware Upload (sky blue), Download (violet/plum), and
     * Blocked (rose/crimson) palette mirroring TrafficSplineView, with
     * WCAG 2.2 AA contrast guarantees against the actual card surface across
     * all 6 phone themes.
     */
    private fun resolvePalette() {
        val primaryText = UIUtils.fetchColor(context, R.attr.colorOnSurface)
            .takeIf { it != 0 }
            ?: UIUtils.fetchColor(context, R.attr.primaryTextColor)
        val secondaryText = UIUtils.fetchColor(context, R.attr.colorOnSurfaceVariant)
            .takeIf { it != 0 }
            ?: UIUtils.fetchColor(context, R.attr.primaryLightColorText)
        val rawCardBg = UIUtils.fetchColor(context, androidx.cardview.R.attr.cardBackgroundColor)
            .takeIf { it != 0 }
            ?: UIUtils.fetchColor(context, R.attr.colorSurfaceContainer)

        val opaqueCardBg = ColorUtils.setAlphaComponent(rawCardBg, 0xFF)
        val opaquePrimary = ColorUtils.setAlphaComponent(primaryText, 0xFF)
        val secondaryRgb = ColorUtils.setAlphaComponent(secondaryText, 0xFF)

        val rawUploadHue = UIUtils.fetchColor(context, R.attr.accentUpload)
            .takeIf { it != 0 }
            ?: ContextCompat.getColor(
                context,
                if (lightTheme) R.color.accentUploadLight else R.color.accentUpload
            )
        val rawDownloadHue = UIUtils.fetchColor(context, R.attr.accentDownload)
            .takeIf { it != 0 }
            ?: ContextCompat.getColor(
                context,
                if (lightTheme) R.color.accentDownloadLight else R.color.accentDownload
            )
        val rawBlockedHue = UIUtils.fetchColor(context, R.attr.accentBad)
            .takeIf { it != 0 }
            ?: ContextCompat.getColor(
                context,
                if (lightTheme) R.color.accentBadLight else R.color.accentBad
            )
        val uploadHue = ColorUtils.setAlphaComponent(rawUploadHue, 0xFF)
        val downloadHue = ColorUtils.setAlphaComponent(rawDownloadHue, 0xFF)
        val blockedHue = ColorUtils.setAlphaComponent(rawBlockedHue, 0xFF)

        colorUploadTextAccent = ensureContrastColor(
            ColorUtils.setAlphaComponent(
                uploadHue,
                if (lightTheme) ACCENT_ALPHA_LIGHT else ACCENT_ALPHA_DARK
            ),
            opaqueCardBg,
            opaquePrimary,
            MIN_TEXT_CONTRAST
        )
        colorDownloadTextAccent = ensureContrastColor(
            ColorUtils.setAlphaComponent(
                downloadHue,
                if (lightTheme) ACCENT_ALPHA_LIGHT else ACCENT_ALPHA_DARK
            ),
            opaqueCardBg,
            opaquePrimary,
            MIN_TEXT_CONTRAST
        )
        colorUploadUnmetered = ensureContrastColor(
            ColorUtils.setAlphaComponent(
                uploadHue,
                if (lightTheme) UNMETERED_ALPHA_LIGHT else UNMETERED_ALPHA_DARK
            ),
            opaqueCardBg,
            opaquePrimary,
            MIN_GRAPHIC_CONTRAST
        )
        colorUploadMetered = ColorUtils.setAlphaComponent(
            uploadHue,
            if (lightTheme) METERED_ALPHA_LIGHT else METERED_ALPHA_DARK
        )
        colorDownloadUnmetered = ensureContrastColor(
            ColorUtils.setAlphaComponent(
                downloadHue,
                if (lightTheme) UNMETERED_ALPHA_LIGHT else UNMETERED_ALPHA_DARK
            ),
            opaqueCardBg,
            opaquePrimary,
            MIN_GRAPHIC_CONTRAST
        )
        colorDownloadMetered = ColorUtils.setAlphaComponent(
            downloadHue,
            if (lightTheme) METERED_ALPHA_LIGHT else METERED_ALPHA_DARK
        )
        colorBlockedBar = ensureContrastColor(
            ColorUtils.setAlphaComponent(
                blockedHue,
                if (lightTheme) UNMETERED_ALPHA_LIGHT else UNMETERED_ALPHA_DARK
            ),
            opaqueCardBg,
            opaquePrimary,
            MIN_GRAPHIC_CONTRAST
        )
        colorBlockedTextAccent = ensureContrastColor(
            ColorUtils.setAlphaComponent(
                blockedHue,
                if (lightTheme) ACCENT_ALPHA_LIGHT else ACCENT_ALPHA_DARK
            ),
            opaqueCardBg,
            opaquePrimary,
            MIN_TEXT_CONTRAST
        )

        colorTrack = ColorUtils.setAlphaComponent(
            secondaryRgb,
            if (lightTheme) TRACK_ALPHA_LIGHT else TRACK_ALPHA_DARK
        )
        colorSelection = ColorUtils.setAlphaComponent(
            opaquePrimary,
            if (lightTheme) SELECTION_ALPHA_LIGHT else SELECTION_ALPHA_DARK
        )
        paletteResolved = true
    }

    private fun buildDrawables() {
        selectionBounds = emptyList()
        if (entries.isEmpty() || slotWidth <= 0f) return

        val halfSlotWidth = slotWidth / 2f
        val sBounds = ArrayList<Rect>(entries.size)
        entries.indices.forEach { index ->
            val centerX = gridStartX + index * slotWidth + halfSlotWidth
            sBounds.add(
                Rect(
                    (centerX - halfSlotWidth + selectionInsetPx).roundToInt(),
                    0,
                    (centerX + halfSlotWidth - selectionInsetPx).roundToInt(),
                    height
                )
            )
        }
        selectionBounds = sBounds
    }

    fun uploadTextAccentColor(): Int = colorUploadTextAccent

    fun downloadTextAccentColor(): Int = colorDownloadTextAccent

    fun blockedTextAccentColor(): Int = colorBlockedTextAccent

    fun uploadUnmeteredColor(): Int = colorUploadUnmetered

    fun uploadMeteredColor(): Int = colorUploadMetered

    fun downloadUnmeteredColor(): Int = colorDownloadUnmetered

    fun downloadMeteredColor(): Int = colorDownloadMetered

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeGeometry()
        buildDrawables()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (entries.isEmpty() || slotWidth <= 0f || !paletteResolved) return

        val halfBarWidth = barWidth / 2f
        val halfSlotWidth = slotWidth / 2f
        val halfIconSize = iconSizePx / 2f
        val barBottom = barTop + barHeight
        val iconBoundsPx = iconSizePx.roundToInt()
        val sBounds = selectionBounds
        val selRadius = cornerRadiusPx * 2f

        trackPaint.color = colorTrack
        selectionPaint.color = colorSelection

        for (index in entries.indices) {
            val entry = entries[index]
            val centerX = gridStartX + index * slotWidth + halfSlotWidth

            if (index == selectedIndex && index in sBounds.indices) {
                selectionRect.set(sBounds[index])
                canvas.drawRoundRect(selectionRect, selRadius, selRadius, selectionPaint)
            }

            val barLeftF = (centerX - halfBarWidth).roundToInt().toFloat()
            val barRightF = (centerX + halfBarWidth).roundToInt().toFloat()

            if (blockedMode) {
                drawTrack(canvas, barLeftF, barTop, barRightF, barBottom, fullBarRadii)
                val segH = computeSingleSegmentHeight(
                    entry.blockedCount,
                    maxBlockedValue,
                    barHeight,
                    minSegmentPx
                )
                if (segH > 0f) {
                    barClipPath.reset()
                    barClipPath.addRoundRect(
                        barLeftF,
                        barTop,
                        barRightF,
                        barBottom,
                        fullBarRadii,
                        Path.Direction.CW
                    )
                    canvas.save()
                    canvas.clipPath(barClipPath)
                    drawSegment(
                        canvas,
                        barLeftF,
                        barRightF,
                        barBottom - segH,
                        barBottom,
                        colorBlockedBar
                    )
                    canvas.restore()
                }
            } else {
                drawTrack(canvas, barLeftF, uploadTop, barRightF, uploadBottom, topHalfRadii)
                drawTrack(canvas, barLeftF, downloadTop, barRightF, downloadBottom, bottomHalfRadii)

                val upSegs = computeStackedSegmentHeights(
                    primaryBytes = entry.unmeteredUploadBytes,
                    secondaryBytes = entry.meteredUploadBytes,
                    maxBytes = maxTrafficValue,
                    availablePx = uploadHalfHeight,
                    minSegmentPx = minSegmentPx
                )
                if (upSegs.primaryPx > 0f || upSegs.secondaryPx > 0f) {
                    barClipPath.reset()
                    barClipPath.addRoundRect(
                        barLeftF,
                        uploadTop,
                        barRightF,
                        uploadBottom,
                        topHalfRadii,
                        Path.Direction.CW
                    )
                    canvas.save()
                    canvas.clipPath(barClipPath)
                    var upCursor = uploadBottom
                    if (upSegs.primaryPx > 0f) {
                        drawSegment(
                            canvas,
                            barLeftF,
                            barRightF,
                            upCursor - upSegs.primaryPx,
                            upCursor,
                            colorUploadUnmetered
                        )
                        upCursor -= upSegs.primaryPx
                    }
                    if (upSegs.secondaryPx > 0f) {
                        drawSegment(
                            canvas,
                            barLeftF,
                            barRightF,
                            upCursor - upSegs.secondaryPx,
                            upCursor,
                            colorUploadMetered
                        )
                    }
                    canvas.restore()
                }

                val downSegs = computeStackedSegmentHeights(
                    primaryBytes = entry.unmeteredDownloadBytes,
                    secondaryBytes = entry.meteredDownloadBytes,
                    maxBytes = maxTrafficValue,
                    availablePx = downloadHalfHeight,
                    minSegmentPx = minSegmentPx
                )
                if (downSegs.primaryPx > 0f || downSegs.secondaryPx > 0f) {
                    barClipPath.reset()
                    barClipPath.addRoundRect(
                        barLeftF,
                        downloadTop,
                        barRightF,
                        downloadBottom,
                        bottomHalfRadii,
                        Path.Direction.CW
                    )
                    canvas.save()
                    canvas.clipPath(barClipPath)
                    var downCursor = downloadTop
                    if (downSegs.primaryPx > 0f) {
                        drawSegment(
                            canvas,
                            barLeftF,
                            barRightF,
                            downCursor,
                            downCursor + downSegs.primaryPx,
                            colorDownloadUnmetered
                        )
                        downCursor += downSegs.primaryPx
                    }
                    if (downSegs.secondaryPx > 0f) {
                        drawSegment(
                            canvas,
                            barLeftF,
                            barRightF,
                            downCursor,
                            downCursor + downSegs.secondaryPx,
                            colorDownloadMetered
                        )
                    }
                    canvas.restore()
                }
            }

            entry.icon?.let { icon ->
                canvas.save()
                canvas.translate(centerX - halfIconSize, iconTop)
                canvas.clipPath(iconClipPath)
                icon.setBounds(0, 0, iconBoundsPx, iconBoundsPx)
                icon.alpha = ICON_ALPHA
                icon.draw(canvas)
                canvas.restore()
            }
        }
    }

    private fun drawTrack(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radii: FloatArray
    ) {
        if (bottom <= top || right <= left) return
        trackPath.reset()
        trackRect.set(left, top, right, bottom)
        trackPath.addRoundRect(trackRect, radii, Path.Direction.CW)
        canvas.drawPath(trackPath, trackPaint)
    }

    private fun drawSegment(
        canvas: Canvas,
        left: Float,
        right: Float,
        top: Float,
        bottom: Float,
        color: Int
    ) {
        if (bottom <= top) return
        segmentPaint.color = color
        canvas.drawRect(left, top, right, bottom, segmentPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (entries.isEmpty() || slotWidth <= 0f) return false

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
                val index = ((event.x - gridStartX) / slotWidth).toInt()
                if (index < 0 || index >= entries.size) return true
                selectedIndex = if (selectedIndex == index) -1 else index
                invalidate()
                onEntrySelected?.invoke(entries.getOrNull(selectedIndex))
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    companion object {
        private const val MAX_SLOT_DP = 40f
        private const val BAR_WIDTH_DP = 10f
        private const val SLOT_GAP_DP = 3f
        private const val ICON_SIZE_DP = 14f
        private const val ICON_GAP_DP = 5f
        private const val ICON_BAR_GAP_DP = 3.5f
        private const val INNER_CORNER_DP = 1.5f
        private const val MIN_SEGMENT_DP = 2f

        private const val MIN_TEXT_CONTRAST = 4.5
        private const val MIN_GRAPHIC_CONTRAST = 3.0

        private const val ACCENT_ALPHA_LIGHT = 0xFF
        private const val ACCENT_ALPHA_DARK = 0xEB
        private const val UNMETERED_ALPHA_LIGHT = 0xEB
        private const val UNMETERED_ALPHA_DARK = 0xDB
        private const val METERED_ALPHA_LIGHT = 0x73
        private const val METERED_ALPHA_DARK = 0x61
        private const val TRACK_ALPHA_LIGHT = 0x1F
        private const val TRACK_ALPHA_DARK = 0x24
        private const val SELECTION_ALPHA_LIGHT = 0x14
        private const val SELECTION_ALPHA_DARK = 0x1A

        private const val ICON_ALPHA = 230
    }
}
