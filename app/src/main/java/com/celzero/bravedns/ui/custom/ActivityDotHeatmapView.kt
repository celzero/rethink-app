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

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.provider.Settings
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.celzero.bravedns.R
import com.celzero.bravedns.util.UIUtils
import kotlin.math.hypot

/**
 * 24x6 (24 trailing hours x 10-minute intervals) activity dot heatmap for Page 0
 * of the home-screen logs pager.
 *
 * Renders Allowed activity in the theme's info blue (`?attr/accentInfo`) and Blocked
 * activity in the theme's red accent (`?attr/accentBad`), aligning across all six
 * phone themes with [AppHistogramView] (Page 1) and [TrafficSplineView] (Page 2).
 * Columns always flow left-to-right (24h ago -> now) with a subtle live halo on the
 * bottom-right "now" slot and swipe-safe tap-to-inspect support inside ViewPager2.
 */
class ActivityDotHeatmapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** Reports the tapped slot index (`0..143`), or `null` for non-coordinate activation. */
    var onSlotSelected: ((Int?) -> Unit)? = null

    private var lightTheme = isLightThemeBySystem()
    private lateinit var palette: ActivityDotPalette

    private val fromLevels = IntArray(ACTIVITY_HEATMAP_SLOTS)
    private val targetLevels = IntArray(ACTIVITY_HEATMAP_SLOTS)
    private var fromBlocked = false
    private var targetBlocked = false
    private var hasSubmitted = false
    private var transitionProgress = 1f
    private var modeAnimator: ValueAnimator? = null

    private var tappedSlot = -1
    private val clearTapRingRunnable = Runnable {
        if (tappedSlot >= 0) {
            tappedSlot = -1
            invalidate()
        }
    }

    // Touch tracking for swipe-safe tap selection inside ViewPager2
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var trackingTap = false
    private var handlingTouchClick = false

    // Grid geometry, recomputed on size changes
    private var gridLeft = 0f
    private var gridTop = 0f
    private var colPitch = 0f
    private var rowPitch = 0f
    private var maxDotRadius = 0f
    private var minEmptyRadius = 0f

    private val density = resources.displayMetrics.density
    private val tapRingGapPx = TAP_RING_GAP_DP * density

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tapRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = TAP_RING_STROKE_DP * density
    }

    init {
        isClickable = true
        isFocusable = true
        if (importantForAccessibility == IMPORTANT_FOR_ACCESSIBILITY_AUTO) {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        resolvePalette()
    }

    private fun isLightThemeBySystem(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK !=
            Configuration.UI_MODE_NIGHT_YES
    }

    fun setLightTheme(light: Boolean) {
        lightTheme = light
        resolvePalette()
        invalidate()
    }

    /**
     * Updates the 144 heatmap levels (`0..4`) and active mode (`blocked` vs allowed).
     * Switching modes after the initial render smoothly interpolates dot radii and hues
     * unless system animations are disabled.
     */
    fun submit(levels: IntArray, blocked: Boolean) {
        val modeChanged = hasSubmitted && blocked != targetBlocked
        modeAnimator?.cancel()
        modeAnimator = null

        targetLevels.copyInto(fromLevels)
        fromBlocked = targetBlocked

        val copyCount = minOf(levels.size, ACTIVITY_HEATMAP_SLOTS)
        for (i in 0 until copyCount) {
            targetLevels[i] = levels[i].coerceIn(0, ACTIVITY_HEATMAP_LEVELS - 1)
        }
        for (i in copyCount until ACTIVITY_HEATMAP_SLOTS) {
            targetLevels[i] = 0
        }
        targetBlocked = blocked

        if (modeChanged && animatorDurationScale() > 0f) {
            transitionProgress = 0f
            hasSubmitted = true
            modeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = MODE_TRANSITION_MS
                interpolator = FastOutSlowInInterpolator()
                addUpdateListener { anim ->
                    transitionProgress = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            hasSubmitted = true
            transitionProgress = 1f
            invalidate()
        }
    }

    fun allowedTextAccentColor(): Int = palette.allowedTextAccent

    fun blockedTextAccentColor(): Int = palette.blockedTextAccent

    fun allowedDotAccentColor(): Int = palette.allowedDotAccent

    fun blockedDotAccentColor(): Int = palette.blockedDotAccent

    fun allowedChipFillColor(): Int = palette.allowedChipFill

    fun blockedChipFillColor(): Int = palette.blockedChipFill

    fun allowedChipStrokeColor(): Int = palette.allowedChipStroke

    fun blockedChipStrokeColor(): Int = palette.blockedChipStroke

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

        val allowedHue = UIUtils.fetchColor(context, R.attr.accentInfo)
            .takeIf { it != 0 }
            ?: ContextCompat.getColor(
                context,
                if (lightTheme) R.color.accentInfoLight else R.color.accentInfo
            )
        val blockedHue = UIUtils.fetchColor(context, R.attr.accentBad)
            .takeIf { it != 0 }
            ?: ContextCompat.getColor(
                context,
                if (lightTheme) R.color.accentBadLight else R.color.accentBad
            )

        palette = resolveActivityHeatmapPalette(
            cardBgArgb = rawCardBg,
            primaryTextArgb = primaryText,
            secondaryTextArgb = secondaryText,
            allowedHueArgb = allowedHue,
            blockedHueArgb = blockedHue,
            lightTheme = lightTheme
        )
    }

    private fun computeGeometry() {
        if (width <= 0 || height <= 0) {
            colPitch = 0f
            rowPitch = 0f
            return
        }
        gridLeft = 0f
        colPitch = width / ACTIVITY_HEATMAP_COLS.toFloat()
        rowPitch = minOf(height / ACTIVITY_HEATMAP_ROWS.toFloat(), colPitch * MAX_ROW_ASPECT_RATIO)
        gridTop = (height - rowPitch * ACTIVITY_HEATMAP_ROWS) / 2f
        maxDotRadius = minOf(minOf(colPitch, rowPitch) * CELL_RADIUS_RATIO, MAX_DOT_RADIUS_DP * density)
        minEmptyRadius = minOf(MIN_EMPTY_RADIUS_DP * density, maxDotRadius * 0.5f)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeGeometry()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (colPitch <= 0f || rowPitch <= 0f) return

        val progress = transitionProgress
        val animating = progress < 1f
        val halfCol = colPitch / 2f
        val halfRow = rowPitch / 2f

        for (col in 0 until ACTIVITY_HEATMAP_COLS) {
            val cx = gridLeft + col * colPitch + halfCol
            val colBase = col * ACTIVITY_HEATMAP_ROWS
            for (row in 0 until ACTIVITY_HEATMAP_ROWS) {
                val slot = colBase + row
                val cy = gridTop + row * rowPitch + halfRow

                val radius: Float
                val dotColor: Int
                if (!animating) {
                    val lvl = targetLevels[slot]
                    radius = radiusForFraction(ACTIVITY_DOT_RADIUS_FRACTIONS[lvl])
                    dotColor = dotColorForLevel(lvl, targetBlocked)
                } else {
                    val fLvl = fromLevels[slot]
                    val tLvl = targetLevels[slot]
                    val fFrac = ACTIVITY_DOT_RADIUS_FRACTIONS[fLvl]
                    val tFrac = ACTIVITY_DOT_RADIUS_FRACTIONS[tLvl]
                    radius = radiusForFraction(fFrac + (tFrac - fFrac) * progress)
                    dotColor = ColorUtils.blendARGB(
                        dotColorForLevel(fLvl, fromBlocked),
                        dotColorForLevel(tLvl, targetBlocked),
                        progress
                    )
                }

                if (slot == NOW_SLOT_INDEX) {
                    val haloColor = if (!animating) {
                        nowHaloColor(targetLevels[slot], targetBlocked)
                    } else {
                        ColorUtils.blendARGB(
                            nowHaloColor(fromLevels[slot], fromBlocked),
                            nowHaloColor(targetLevels[slot], targetBlocked),
                            progress
                        )
                    }
                    haloPaint.color = haloColor
                    canvas.drawCircle(cx, cy, maxOf(radius * NOW_HALO_SCALE, maxDotRadius * 0.85f), haloPaint)
                }

                dotPaint.color = dotColor
                canvas.drawCircle(cx, cy, radius, dotPaint)

                if (slot == tappedSlot) {
                    tapRingPaint.color =
                        if (targetBlocked) palette.tapRingBlocked else palette.tapRingAllowed
                    val ringRadius = maxOf(radius + tapRingGapPx, maxDotRadius * 1.25f)
                    canvas.drawCircle(cx, cy, ringRadius, tapRingPaint)
                }
            }
        }
    }

    private fun radiusForFraction(fraction: Float): Float {
        return maxOf(maxDotRadius * fraction, minEmptyRadius)
    }

    private fun dotColorForLevel(level: Int, blocked: Boolean): Int {
        return if (blocked) palette.blockedDotLevels[level] else palette.allowedDotLevels[level]
    }

    private fun nowHaloColor(level: Int, blocked: Boolean): Int {
        return when {
            level == 0 -> palette.emptyNowHalo
            blocked -> palette.blockedNowHalo
            else -> palette.allowedNowHalo
        }
    }

    private fun animatorDurationScale(): Float {
        return try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
        } catch (_: Exception) {
            1f
        }
    }

    private fun flashTapRing(slot: Int) {
        removeCallbacks(clearTapRingRunnable)
        tappedSlot = slot
        invalidate()
        postDelayed(clearTapRingRunnable, TAP_RING_DURATION_MS)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (colPitch <= 0f || rowPitch <= 0f) return false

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
                val slot = resolveHeatmapSlotIndex(
                    x = event.x,
                    y = event.y,
                    gridLeft = gridLeft,
                    gridTop = gridTop,
                    colPitch = colPitch,
                    rowPitch = rowPitch
                )
                if (slot >= 0) {
                    flashTapRing(slot)
                }
                handlingTouchClick = true
                try {
                    onSlotSelected?.invoke(slot.takeIf { it >= 0 })
                    performClick()
                } finally {
                    handlingTouchClick = false
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (!handlingTouchClick) {
            onSlotSelected?.invoke(null)
        }
        return true
    }

    override fun onDetachedFromWindow() {
        modeAnimator?.cancel()
        modeAnimator = null
        removeCallbacks(clearTapRingRunnable)
        tappedSlot = -1
        super.onDetachedFromWindow()
    }

    companion object {
        private const val NOW_SLOT_INDEX = ACTIVITY_HEATMAP_SLOTS - 1
        private const val MAX_ROW_ASPECT_RATIO = 1.15f
        private const val CELL_RADIUS_RATIO = 0.38f
        private const val MAX_DOT_RADIUS_DP = 4.75f
        private const val MIN_EMPTY_RADIUS_DP = 1.25f
        private const val NOW_HALO_SCALE = 1.48f
        private const val TAP_RING_STROKE_DP = 1.5f
        private const val TAP_RING_GAP_DP = 2.5f
        private const val TAP_RING_DURATION_MS = 280L
        private const val MODE_TRANSITION_MS = 220L
    }
}
