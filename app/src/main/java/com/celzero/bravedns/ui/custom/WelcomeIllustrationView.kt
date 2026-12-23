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
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.provider.Settings
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.celzero.bravedns.R
import com.celzero.bravedns.util.Utilities
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Theme-adaptive, vector-crisp Canvas visual stage for [com.celzero.bravedns.ui.activity.WelcomeActivity].
 *
 * Renders five distinct editorial illustrations using only resolved semantic theme tokens so
 * visuals harmonize cleanly across Light, Dark, True Black, Light Plus, Dark Plus, Dark Frost,
 * and Alpha accent overlays. Automatically respects system reduced-motion settings.
 */
class WelcomeIllustrationView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    enum class Mode {
        HERO_SHIELD,
        DNS_FILTER,
        FIREWALL_APPS,
        RPN_ROUTE,
        SETUP_HALO
    }

    var mode: Mode = Mode.HERO_SHIELD
        set(value) {
            if (field != value) {
                field = value
                cachedWidth = 0
                cachedHeight = 0
                cachedRpnRouteShader = null
                cachedSetupHaloShader = null
                ellipsizeCache.clear()
                invalidate()
            }
        }

    var isReadyState: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                cachedSetupHaloShader = null
                invalidate()
            }
        }

    private val density = resources.displayMetrics.density

    private var accentColor = Color.CYAN
    private var positiveColor = Color.GREEN
    private var negativeColor = Color.RED
    private var warningColor = Color.YELLOW
    private var onSurfaceColor = Color.WHITE
    private var onSurfaceVariantColor = Color.LTGRAY
    private var surfaceContainerColor = Color.DKGRAY
    private var isLightSurface = false

    private var phase = 0f
    private var animator: ValueAnimator? = null

    private var cachedWidth = 0
    private var cachedHeight = 0

    // Reusable drawing primitives (no allocations in onDraw)
    private data class EllipsizeCacheEntry(
        val source: String,
        val paint: TextPaint,
        val textSize: Float,
        val maxWidth: Float,
        val result: String
    )

    private val heroRingScales = floatArrayOf(0.56f, 0.78f, 1.0f)
    private val heroRingAlphasLight = intArrayOf(58, 38, 22)
    private val heroRingAlphasDark = intArrayOf(68, 42, 24)
    private var cachedRpnRouteShader: LinearGradient? = null
    private var cachedRpnShaderX0 = Float.NaN
    private var cachedRpnShaderX3 = Float.NaN
    private var cachedRpnShaderY = Float.NaN
    private var cachedSetupHaloShader: RadialGradient? = null
    private var cachedSetupHaloTone = 0
    private var cachedSetupHaloCx = Float.NaN
    private var cachedSetupHaloCy = Float.NaN
    private var cachedSetupHaloRadius = Float.NaN
    private val ellipsizeCache = ArrayList<EllipsizeCacheEntry>(16)

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val monoPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
    }
    private val badgePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val rect = RectF()
    private val auxRect = RectF()
    private val routePath = Path()
    private val shieldPath = Path()
    private val pathMeasure = PathMeasure()
    private val pathPos = FloatArray(2)
    private val dashEffect = DashPathEffect(floatArrayOf(dp(5f), dp(5f)), 0f)

    private var dnsHeaderLabel = ""
    private var dnsListsBadge = ""
    private var dnsRows: List<DnsDemoRow> = emptyList()
    private var firewallRows: List<FirewallDemoRow> = emptyList()
    private var nodeDeviceLabel = ""
    private var nodeEntryLabel = ""
    private var nodeExitLabel = ""
    private var nodeWebLabel = ""

    init {
        resolveThemePalette()
    }

    private fun resolveThemePalette() {
        accentColor = resolveAttrColor(R.attr.accentGood, 0xFF18FFFF.toInt())
        positiveColor = resolveAttrColor(R.attr.chipTextPositive, accentColor)
        negativeColor = resolveAttrColor(R.attr.accentBad, 0xFFFF4081.toInt())
        warningColor = resolveAttrColor(R.attr.accentWarning, 0xFFFFD149.toInt())
        onSurfaceColor = resolveAttrColor(R.attr.primaryTextColor, Color.WHITE)
        onSurfaceVariantColor = resolveAttrColor(R.attr.primaryLightColorText, Color.LTGRAY)
        surfaceContainerColor = resolveAttrColor(
            R.attr.colorSurfaceContainer,
            0xFF24262A.toInt()
        )
        val bg = resolveAttrColor(
            com.google.android.material.R.attr.colorSurface,
            0xFF1A1B1E.toInt()
        )
        isLightSurface = ColorUtils.calculateLuminance(bg) > 0.45
        if (isLightSurface && ColorUtils.calculateLuminance(warningColor) > 0.30) {
            warningColor = ColorUtils.blendARGB(warningColor, 0xFF7A4100.toInt(), 0.48f)
        }

        val locale = Locale.getDefault()
        val blockedBadge = context.getString(R.string.lbl_blocked).uppercase(locale)
        val allowedBadge = context.getString(R.string.lbl_allowed).uppercase(locale)
        val isolatedBadge =
            context.getString(R.string.fapps_firewall_filter_isolate).uppercase(locale)

        dnsHeaderLabel = context.getString(R.string.dc_doh)
        dnsListsBadge =
            context.getString(R.string.rsv_blocklist_count_text, "190+").uppercase(locale)
        dnsRows = listOf(
            DnsDemoRow("ads.tracker.net", blockedBadge, negativeColor),
            DnsDemoRow("telemetry.sdk.io", blockedBadge, negativeColor),
            DnsDemoRow("api.signal.org", allowedBadge, positiveColor)
        )
        firewallRows = listOf(
            FirewallDemoRow(
                name = context.getString(R.string.category_name_installed),
                detail = context.getString(
                    R.string.two_argument_dot,
                    context.getString(R.string.logs_card_apps_legend_wifi),
                    context.getString(R.string.logs_card_apps_legend_mobile)
                ),
                badge = allowedBadge,
                color = positiveColor,
                allowed = true
            ),
            FirewallDemoRow(
                name = context.getString(R.string.category_name_sys_apps),
                detail = context.getString(R.string.firewall_rule_foreground),
                badge = blockedBadge,
                color = negativeColor,
                allowed = false
            ),
            FirewallDemoRow(
                name = context.getString(R.string.category_name_non_app_sys),
                detail = context.getString(
                    R.string.two_argument_dot,
                    context.getString(R.string.ada_app_metered),
                    context.getString(R.string.ada_app_unmetered)
                ),
                badge = isolatedBadge,
                color = warningColor,
                allowed = false
            )
        )
        nodeDeviceLabel =
            if (Utilities.isAlphaBuild()) context.getString(R.string.app_name_alpha)
            else context.getString(R.string.app_name)
        nodeEntryLabel = context.getString(R.string.cd_dns_crypt_relay_heading)
        nodeExitLabel = context.getString(R.string.settings_proxy_header)
        nodeWebLabel = context.getString(R.string.lbl_network)
        cachedRpnRouteShader = null
        cachedSetupHaloShader = null
        ellipsizeCache.clear()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimationState(isShown && windowVisibility == VISIBLE)
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateAnimationState(
            visibility == VISIBLE && isShown && isAttachedToWindow && windowVisibility == VISIBLE
        )
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateAnimationState(visibility == VISIBLE && isShown && isAttachedToWindow)
    }

    private fun updateAnimationState(visible: Boolean) {
        if (visible) {
            startAnimationIfAllowed()
        } else {
            stopAnimation()
        }
    }

    private fun startAnimationIfAllowed() {
        if (animator?.isRunning == true) return
        val scale = try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
        } catch (_: Exception) {
            1f
        }
        if (scale <= 0f) {
            phase = 0.25f
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 6400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopAnimation() {
        animator?.cancel()
        animator = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cachedWidth = w
        cachedHeight = h
        rebuildRadialGlow(w, h)
    }

    private fun rebuildRadialGlow(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        cachedRpnRouteShader = null
        cachedSetupHaloShader = null
        ellipsizeCache.clear()
        val cx = w * 0.5f
        val cy = h * 0.5f
        val r = min(w, h) * 0.52f
        val glowCore = if (isLightSurface) 34 else 46
        val glowMid = if (isLightSurface) 14 else 18
        glowPaint.shader = RadialGradient(
            cx,
            cy,
            r.coerceAtLeast(1f),
            intArrayOf(
                ColorUtils.setAlphaComponent(accentColor, glowCore),
                ColorUtils.setAlphaComponent(accentColor, glowMid),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (w != cachedWidth || h != cachedHeight) {
            cachedWidth = w
            cachedHeight = h
            rebuildRadialGlow(w, h)
        }

        when (mode) {
            Mode.HERO_SHIELD -> drawHeroShield(canvas, w.toFloat(), h.toFloat())
            Mode.DNS_FILTER -> drawDnsFilterShowcase(canvas, w.toFloat(), h.toFloat())
            Mode.FIREWALL_APPS -> drawFirewallAppsShowcase(canvas, w.toFloat(), h.toFloat())
            Mode.RPN_ROUTE -> drawRpnRouteShowcase(canvas, w.toFloat(), h.toFloat())
            Mode.SETUP_HALO -> drawSetupHalo(canvas, w.toFloat(), h.toFloat())
        }
    }

    // -------------------------------------------------------------------------
    // Slide 1: Concentric radar/shield rings + subtle orbiting privacy nodes
    // -------------------------------------------------------------------------
    private fun drawHeroShield(canvas: Canvas, w: Float, h: Float) {
        val cx = w * 0.5f
        val cy = h * 0.5f
        val maxR = min(w, h) * 0.45f

        // Ambient radial halo
        canvas.drawCircle(cx, cy, maxR * 1.15f, glowPaint)

        // Three crisp concentric orbital rings
        val ringScales = heroRingScales
        val ringAlphas = if (isLightSurface) heroRingAlphasLight else heroRingAlphasDark
        for (i in ringScales.indices) {
            val radius = maxR * ringScales[i]
            strokePaint.strokeWidth = dp(if (i == 0) 1.3f else 1f)
            strokePaint.color = ColorUtils.setAlphaComponent(accentColor, ringAlphas[i])
            if (i == 2) {
                dashedPaint.strokeWidth = dp(1f)
                dashedPaint.color = ColorUtils.setAlphaComponent(accentColor, ringAlphas[i] + 10)
                dashedPaint.pathEffect = dashEffect
                canvas.drawCircle(cx, cy, radius, dashedPaint)
            } else {
                canvas.drawCircle(cx, cy, radius, strokePaint)
            }
        }

        // Expanding soft radar wave
        val pulseR = maxR * (0.48f + 0.52f * phase)
        val pulseAlpha = ((1f - phase) * (if (isLightSurface) 52f else 64f)).toInt().coerceIn(0, 255)
        strokePaint.strokeWidth = dp(1.6f)
        strokePaint.color = ColorUtils.setAlphaComponent(accentColor, pulseAlpha)
        canvas.drawCircle(cx, cy, pulseR, strokePaint)

        // Subtle orbiting encrypted nodes on outer & middle rings
        val angle1 = phase * 2.0 * PI - PI / 4.0
        val angle2 = -phase * 2.0 * PI + PI * 0.65
        val angle3 = phase * 2.0 * PI + PI * 0.35

        drawOrbitalNode(
            canvas,
            cx + (maxR * 0.78f) * cos(angle1).toFloat(),
            cy + (maxR * 0.78f) * sin(angle1).toFloat(),
            dp(4.5f),
            accentColor
        )
        drawOrbitalNode(
            canvas,
            cx + (maxR * 1.0f) * cos(angle2).toFloat(),
            cy + (maxR * 1.0f) * sin(angle2).toFloat(),
            dp(3.5f),
            positiveColor
        )
        drawOrbitalNode(
            canvas,
            cx + (maxR * 0.56f) * cos(angle3).toFloat(),
            cy + (maxR * 0.56f) * sin(angle3).toFloat(),
            dp(3f),
            accentColor
        )
    }

    private fun drawOrbitalNode(canvas: Canvas, x: Float, y: Float, r: Float, color: Int) {
        fillPaint.color = ColorUtils.setAlphaComponent(color, if (isLightSurface) 50 else 72)
        canvas.drawCircle(x, y, r * 2.1f, fillPaint)
        fillPaint.color = color
        canvas.drawCircle(x, y, r, fillPaint)
    }

    // -------------------------------------------------------------------------
    // Slide 2: Live Encrypted DNS Query Feed Showcase
    // -------------------------------------------------------------------------
    private fun drawDnsFilterShowcase(canvas: Canvas, w: Float, h: Float) {
        val cx = w * 0.5f
        val cy = h * 0.5f
        canvas.drawCircle(cx, cy, min(w, h) * 0.54f, glowPaint)

        val cardW = min(w - dp(16f), dp(320f))
        val cardH = min(h - dp(16f), dp(208f))
        val left = (w - cardW) * 0.5f
        val top = (h - cardH) * 0.5f
        val radius = dp(20f)

        // Elevated preview card frame
        drawShowcaseSurface(canvas, left, top, left + cardW, top + cardH, radius)

        // Header bar inside preview card
        val headerY = top + dp(24f)
        val dotPulse = 0.65f + 0.35f * sin(phase * 2.0 * PI).toFloat()
        fillPaint.color = ColorUtils.setAlphaComponent(accentColor, (dotPulse * 255).toInt())
        canvas.drawCircle(left + dp(20f), headerY, dp(4f), fillPaint)

        val maxPillW = cardW * 0.42f
        // Live badge on top-right of card
        val headerPillLeft = drawPillTag(
            canvas,
            right = left + cardW - dp(14f),
            centerY = headerY,
            label = dnsListsBadge,
            color = accentColor,
            bgAlpha = if (isLightSurface) 24 else 32,
            maxPillWidth = maxPillW
        )

        val headerTextX = left + dp(32f)
        textPaint.color = onSurfaceColor
        textPaint.textSize = sp(12f)
        textPaint.textAlign = Paint.Align.LEFT
        drawClampedText(
            canvas,
            dnsHeaderLabel,
            headerTextX,
            headerY + dp(4f),
            textPaint,
            headerPillLeft - headerTextX - dp(8f)
        )

        // Hairline divider
        val divY = top + dp(44f)
        strokePaint.strokeWidth = dp(1f)
        strokePaint.color = ColorUtils.setAlphaComponent(onSurfaceColor, if (isLightSurface) 20 else 24)
        canvas.drawLine(left + dp(16f), divY, left + cardW - dp(16f), divY, strokePaint)

        // Three crisp live query rows
        val rowPadY = dp(8f)
        val availableH = cardH - dp(44f) - rowPadY * 2f
        val rowH = availableH / 3f

        for (i in dnsRows.indices) {
            val (domain, status, color) = dnsRows[i]
            val rowTop = divY + rowPadY + i * rowH
            val rowMidY = rowTop + rowH * 0.5f

            // Subtle scanning highlight moving softly across rows
            val scanIdx = ((phase * 3f).toInt()) % 3
            if (scanIdx == i) {
                auxRect.left = left + dp(10f)
                auxRect.top = rowTop + dp(2f)
                auxRect.right = left + cardW - dp(10f)
                auxRect.bottom = rowTop + rowH - dp(2f)
                fillPaint.color = ColorUtils.setAlphaComponent(color, if (isLightSurface) 14 else 18)
                canvas.drawRoundRect(auxRect, dp(12f), dp(12f), fillPaint)
            }

            // Status indicator dot
            fillPaint.color = color
            canvas.drawCircle(left + dp(22f), rowMidY, dp(3.5f), fillPaint)

            // Action badge pill on right
            val pillLeft = drawPillTag(
                canvas,
                right = left + cardW - dp(16f),
                centerY = rowMidY,
                label = status,
                color = color,
                bgAlpha = if (isLightSurface) 28 else 38,
                maxPillWidth = maxPillW
            )

            // Domain name in monospace
            val domainX = left + dp(34f)
            monoPaint.color = onSurfaceColor
            monoPaint.textSize = sp(12f)
            monoPaint.textAlign = Paint.Align.LEFT
            val textBaseline = rowMidY - (monoPaint.descent() + monoPaint.ascent()) * 0.5f
            drawClampedText(
                canvas,
                domain,
                domainX,
                textBaseline,
                monoPaint,
                pillLeft - domainX - dp(8f)
            )
        }
    }

    // -------------------------------------------------------------------------
    // Slide 3: Per-App Firewall Rules Matrix Showcase
    // -------------------------------------------------------------------------
    private fun drawFirewallAppsShowcase(canvas: Canvas, w: Float, h: Float) {
        val cx = w * 0.5f
        val cy = h * 0.5f
        canvas.drawCircle(cx, cy, min(w, h) * 0.54f, glowPaint)

        val cardW = min(w - dp(16f), dp(320f))
        val cardH = min(h - dp(16f), dp(212f))
        val left = (w - cardW) * 0.5f
        val top = (h - cardH) * 0.5f
        val radius = dp(20f)

        drawShowcaseSurface(canvas, left, top, left + cardW, top + cardH, radius)

        val innerPad = dp(14f)
        val rowGap = dp(8f)
        val rowH = (cardH - innerPad * 2f - rowGap * 2f) / 3f
        val maxPillW = cardW * 0.38f

        for (i in firewallRows.indices) {
            val (name, detail, badge, color, allowed) = firewallRows[i]
            val rTop = top + innerPad + i * (rowH + rowGap)
            val rBottom = rTop + rowH
            val rMidY = (rTop + rBottom) * 0.5f

            // Inner row pill container
            auxRect.left = left + innerPad
            auxRect.top = rTop
            auxRect.right = left + cardW - innerPad
            auxRect.bottom = rBottom
            fillPaint.color = ColorUtils.setAlphaComponent(
                onSurfaceColor,
                if (isLightSurface) 10 else 13
            )
            canvas.drawRoundRect(auxRect, dp(14f), dp(14f), fillPaint)

            // Rounded app-icon placeholder tile on left
            val iconSize = dp(32f)
            val iconLeft = left + innerPad + dp(10f)
            val iconTop = rMidY - iconSize * 0.5f
            rect.set(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
            fillPaint.color = ColorUtils.setAlphaComponent(color, if (isLightSurface) 30 else 38)
            canvas.drawRoundRect(rect, dp(10f), dp(10f), fillPaint)

            // Crisp geometric glyph inside icon tile
            strokePaint.strokeWidth = dp(1.8f)
            strokePaint.color = color
            val icx = iconLeft + iconSize * 0.5f
            val icy = iconTop + iconSize * 0.5f
            if (allowed) {
                // Checkmark
                canvas.drawLine(icx - dp(5f), icy, icx - dp(1.5f), icy + dp(3.5f), strokePaint)
                canvas.drawLine(icx - dp(1.5f), icy + dp(3.5f), icx + dp(5.5f), icy - dp(4f), strokePaint)
            } else if (i == 1) {
                // Slash-circle block
                canvas.drawCircle(icx, icy, dp(6.5f), strokePaint)
                canvas.drawLine(icx - dp(4.5f), icy - dp(4.5f), icx + dp(4.5f), icy + dp(4.5f), strokePaint)
            } else {
                // Lock / isolate node
                canvas.drawCircle(icx, icy, dp(6f), strokePaint)
                fillPaint.color = color
                canvas.drawCircle(icx, icy, dp(2.2f), fillPaint)
            }

            // Status pill on right
            val pillLeft = drawPillTag(
                canvas,
                right = left + cardW - innerPad - dp(10f),
                centerY = rMidY,
                label = badge,
                color = color,
                bgAlpha = if (isLightSurface) 26 else 36,
                maxPillWidth = maxPillW
            )

            // App title + subtitle clamped before pill
            val textX = iconLeft + iconSize + dp(12f)
            val availTextW = pillLeft - textX - dp(8f)
            textPaint.color = onSurfaceColor
            textPaint.textSize = sp(13f)
            textPaint.textAlign = Paint.Align.LEFT
            drawClampedText(canvas, name, textX, rMidY - dp(2f), textPaint, availTextW)

            textPaint.color = onSurfaceVariantColor
            textPaint.textSize = sp(10.5f)
            drawClampedText(canvas, detail, textX, rMidY + dp(11f), textPaint, availTextW)
        }
    }

    // -------------------------------------------------------------------------
    // Slide 4: Rethink+ Multi-Hop Route Arc (rendered inside Hero Gradient Card)
    // -------------------------------------------------------------------------
    private fun drawRpnRouteShowcase(canvas: Canvas, w: Float, h: Float) {
        val x0 = dp(32f)
        val nodeY = h * 0.60f
        val relayY = nodeY - dp(14f)
        val x1 = w * 0.36f
        val x2 = w * 0.64f
        val x3 = w - x0
        val archPeakOuter = h * 0.24f
        val archPeakMid = h * 0.14f

        // Smooth upward triple-arch multi-hop cubic route path
        routePath.reset()
        routePath.moveTo(x0, nodeY)
        routePath.cubicTo(
            x0 + (x1 - x0) * 0.35f, archPeakOuter,
            x1 - (x1 - x0) * 0.30f, archPeakOuter,
            x1, relayY
        )
        routePath.cubicTo(
            x1 + (x2 - x1) * 0.32f, archPeakMid,
            x2 - (x2 - x1) * 0.32f, archPeakMid,
            x2, relayY
        )
        routePath.cubicTo(
            x2 + (x3 - x2) * 0.30f, archPeakOuter,
            x3 - (x3 - x2) * 0.35f, archPeakOuter,
            x3, nodeY
        )

        // Base subtle dashed route track
        dashedPaint.strokeWidth = dp(2f)
        dashedPaint.color = ColorUtils.setAlphaComponent(accentColor, if (isLightSurface) 85 else 95)
        dashedPaint.pathEffect = dashEffect
        canvas.drawPath(routePath, dashedPaint)

        // Luminous gradient solid highlight along the route
        strokePaint.strokeWidth = dp(2.4f)
        if (cachedRpnRouteShader == null ||
            cachedRpnShaderX0 != x0 ||
            cachedRpnShaderX3 != x3 ||
            cachedRpnShaderY != nodeY
        ) {
            cachedRpnShaderX0 = x0
            cachedRpnShaderX3 = x3
            cachedRpnShaderY = nodeY
            cachedRpnRouteShader = LinearGradient(
                x0, nodeY, x3, nodeY,
                intArrayOf(
                    ColorUtils.setAlphaComponent(accentColor, 60),
                    accentColor,
                    positiveColor
                ),
                null,
                Shader.TileMode.CLAMP
            )
        }
        strokePaint.shader = cachedRpnRouteShader
        canvas.drawPath(routePath, strokePaint)
        strokePaint.shader = null

        // Animated encrypted packet travelling smoothly along the hops
        pathMeasure.setPath(routePath, false)
        val totalLen = pathMeasure.length
        if (totalLen > 0f) {
            val packetDist = (phase * totalLen) % totalLen
            pathMeasure.getPosTan(packetDist, pathPos, null)
            fillPaint.color = ColorUtils.setAlphaComponent(accentColor, 72)
            canvas.drawCircle(pathPos[0], pathPos[1], dp(9f), fillPaint)
            fillPaint.color = accentColor
            canvas.drawCircle(pathPos[0], pathPos[1], dp(4.2f), fillPaint)

            // Secondary trailing packet
            val packet2Dist = ((phase + 0.5f) % 1f) * totalLen
            pathMeasure.getPosTan(packet2Dist, pathPos, null)
            fillPaint.color = ColorUtils.setAlphaComponent(positiveColor, 58)
            canvas.drawCircle(pathPos[0], pathPos[1], dp(7f), fillPaint)
            fillPaint.color = positiveColor
            canvas.drawCircle(pathPos[0], pathPos[1], dp(3.2f), fillPaint)
        }

        // Hop Nodes + crisp captions
        val maxNodeLabelW = w * 0.24f
        drawRouteNode(canvas, x0, nodeY, nodeDeviceLabel, false, maxNodeLabelW)
        drawRouteNode(canvas, x1, relayY, nodeEntryLabel, true, maxNodeLabelW)
        drawRouteNode(canvas, x2, relayY, nodeExitLabel, true, maxNodeLabelW)
        drawRouteNode(canvas, x3, nodeY, nodeWebLabel, false, maxNodeLabelW)
    }

    private fun drawRouteNode(
        canvas: Canvas,
        x: Float,
        y: Float,
        label: String,
        isRelay: Boolean,
        maxLabelWidth: Float
    ) {
        val outerR = dp(if (isRelay) 13f else 10f)
        val innerR = dp(if (isRelay) 6.5f else 4.5f)

        fillPaint.color = ColorUtils.setAlphaComponent(
            if (isRelay) accentColor else onSurfaceColor,
            if (isLightSurface) 34 else 42
        )
        canvas.drawCircle(x, y, outerR, fillPaint)

        strokePaint.strokeWidth = dp(1.5f)
        strokePaint.color = if (isRelay) accentColor else ColorUtils.setAlphaComponent(onSurfaceColor, 150)
        canvas.drawCircle(x, y, outerR, strokePaint)

        fillPaint.color = if (isRelay) accentColor else onSurfaceColor
        canvas.drawCircle(x, y, innerR, fillPaint)

        textPaint.color = onSurfaceColor
        textPaint.textSize = sp(11f)
        textPaint.textAlign = Paint.Align.CENTER
        drawClampedText(canvas, label, x, y + outerR + dp(16f), textPaint, maxLabelWidth)
    }

    // -------------------------------------------------------------------------
    // Slide 5: Compact pulsing shield halo for Setup Header
    // -------------------------------------------------------------------------
    private fun drawSetupHalo(canvas: Canvas, w: Float, h: Float) {
        val cx = w * 0.5f
        val cy = h * 0.5f
        val r = min(w, h) * 0.44f
        val activeTone = if (isReadyState) positiveColor else accentColor

        // Radial tint halo
        val coreAlpha = if (isLightSurface) 38 else 52
        val haloRadius = (r * 1.15f).coerceAtLeast(1f)
        if (cachedSetupHaloShader == null ||
            cachedSetupHaloTone != activeTone ||
            cachedSetupHaloCx != cx ||
            cachedSetupHaloCy != cy ||
            cachedSetupHaloRadius != haloRadius
        ) {
            cachedSetupHaloTone = activeTone
            cachedSetupHaloCx = cx
            cachedSetupHaloCy = cy
            cachedSetupHaloRadius = haloRadius
            cachedSetupHaloShader = RadialGradient(
                cx,
                cy,
                haloRadius,
                intArrayOf(
                    ColorUtils.setAlphaComponent(activeTone, coreAlpha),
                    Color.TRANSPARENT
                ),
                null,
                Shader.TileMode.CLAMP
            )
        }
        fillPaint.shader = cachedSetupHaloShader
        canvas.drawCircle(cx, cy, r * 1.15f, fillPaint)
        fillPaint.shader = null

        // Crisp concentric rings
        strokePaint.strokeWidth = dp(1.2f)
        strokePaint.color = ColorUtils.setAlphaComponent(activeTone, if (isLightSurface) 68 else 78)
        canvas.drawCircle(cx, cy, r * 0.72f, strokePaint)

        val pulseR = r * (0.72f + 0.28f * phase)
        val pulseAlpha = ((1f - phase) * 70f).toInt().coerceIn(0, 255)
        strokePaint.color = ColorUtils.setAlphaComponent(activeTone, pulseAlpha)
        canvas.drawCircle(cx, cy, pulseR, strokePaint)

        // Centered crisp vector shield outline
        val s = r * 0.38f
        shieldPath.reset()
        shieldPath.moveTo(cx, cy - s)
        shieldPath.lineTo(cx + s * 0.86f, cy - s * 0.58f)
        shieldPath.lineTo(cx + s * 0.86f, cy + s * 0.10f)
        shieldPath.cubicTo(
            cx + s * 0.86f, cy + s * 0.68f,
            cx + s * 0.35f, cy + s * 0.96f,
            cx, cy + s * 1.08f
        )
        shieldPath.cubicTo(
            cx - s * 0.35f, cy + s * 0.96f,
            cx - s * 0.86f, cy + s * 0.68f,
            cx - s * 0.86f, cy + s * 0.10f
        )
        shieldPath.lineTo(cx - s * 0.86f, cy - s * 0.58f)
        shieldPath.close()

        fillPaint.color = ColorUtils.setAlphaComponent(activeTone, if (isLightSurface) 34 else 44)
        canvas.drawPath(shieldPath, fillPaint)
        strokePaint.strokeWidth = dp(2.1f)
        strokePaint.color = activeTone
        canvas.drawPath(shieldPath, strokePaint)

        // Crisp checkmark inside shield
        strokePaint.strokeWidth = dp(2.2f)
        canvas.drawLine(cx - s * 0.32f, cy + s * 0.04f, cx - s * 0.06f, cy + s * 0.30f, strokePaint)
        canvas.drawLine(cx - s * 0.06f, cy + s * 0.30f, cx + s * 0.38f, cy - s * 0.22f, strokePaint)
    }

    // -------------------------------------------------------------------------
    // Shared visual helpers
    // -------------------------------------------------------------------------
    private fun drawShowcaseSurface(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radius: Float
    ) {
        rect.set(left, top, right, bottom)
        fillPaint.color = surfaceContainerColor
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        strokePaint.strokeWidth = dp(1f)
        strokePaint.color = ColorUtils.setAlphaComponent(
            onSurfaceColor,
            if (isLightSurface) 26 else 32
        )
        canvas.drawRoundRect(rect, radius, radius, strokePaint)
    }

    private fun drawPillTag(
        canvas: Canvas,
        right: Float,
        centerY: Float,
        label: String,
        color: Int,
        bgAlpha: Int,
        maxPillWidth: Float
    ): Float {
        badgePaint.textSize = sp(9.5f)
        val padX = dp(16f)
        val maxTextW = (maxPillWidth - padX).coerceAtLeast(dp(24f))
        val displayLabel = ellipsizeCached(label, badgePaint, maxTextW)
        val textW = badgePaint.measureText(displayLabel)
        val pillH = dp(22f)
        val pillW = textW + padX
        val left = right - pillW
        val top = centerY - pillH * 0.5f

        rect.set(left, top, right, top + pillH)
        fillPaint.color = ColorUtils.setAlphaComponent(color, bgAlpha)
        canvas.drawRoundRect(rect, pillH * 0.5f, pillH * 0.5f, fillPaint)

        badgePaint.color = color
        val baseline = centerY - (badgePaint.descent() + badgePaint.ascent()) * 0.5f
        canvas.drawText(displayLabel, left + pillW * 0.5f, baseline, badgePaint)
        return left
    }

    private fun drawClampedText(
        canvas: Canvas,
        text: String,
        x: Float,
        y: Float,
        paint: TextPaint,
        maxWidth: Float
    ) {
        if (maxWidth <= 0f) return
        val display = if (paint.measureText(text) <= maxWidth) {
            text
        } else {
            ellipsizeCached(text, paint, maxWidth)
        }
        canvas.drawText(display, x, y, paint)
    }

    private fun ellipsizeCached(text: String, paint: TextPaint, maxWidth: Float): String {
        val textSize = paint.textSize
        for (i in 0 until ellipsizeCache.size) {
            val entry = ellipsizeCache[i]
            if (entry.source == text &&
                entry.paint === paint &&
                entry.textSize == textSize &&
                entry.maxWidth == maxWidth
            ) {
                return entry.result
            }
        }
        val ellipsized = TextUtils.ellipsize(
            text,
            paint,
            maxWidth,
            TextUtils.TruncateAt.END
        ).toString()
        if (ellipsizeCache.size < 32) {
            ellipsizeCache.add(EllipsizeCacheEntry(text, paint, textSize, maxWidth, ellipsized))
        }
        return ellipsized
    }

    private fun resolveAttrColor(attrRes: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(attrRes, tv, true)) {
            if (tv.resourceId != 0) {
                ContextCompat.getColor(context, tv.resourceId)
            } else {
                tv.data
            }
        } else {
            fallback
        }
    }

    private fun dp(value: Float): Float = value * density
    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

    private data class DnsDemoRow(
        val domain: String,
        val status: String,
        val color: Int
    )

    private data class FirewallDemoRow(
        val name: String,
        val detail: String,
        val badge: String,
        val color: Int,
        val allowed: Boolean
    )
}
