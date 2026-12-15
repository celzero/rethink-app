/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Obsidian Graphite 10-foot Android TV dark palette.
 *
 *  * Neutral charcoal/graphite sRGB surface ladder avoids pure-black OLED
 *    smearing, pure-white glare, and blue color-cast blowout across consumer
 *    TV picture modes.
 *  * Restrained Rethink teal-cyan accent (`#4CC3D4`) provides intentional
 *    emphasis for primary actions, active switches, and selection markers
 *    without dominating large surfaces.
 *  * Neutral crisp focus rings (`#E6EAEF` / `#F4F6F8`) paired with lifted
 *    graphite (`#2B3038`) keep D-pad focus unmistakably distinct from
 *    selection-at-rest (`#24282F`).
 *  * Semantic telemetry roles (emerald / amber / coral) are reserved strictly
 *    for tunnel, DNS, firewall, and traffic status.
 */
object TvColors {
    // Primary — Controlled Rethink sRGB teal-cyan accent.
    val Primary = Color(0xFF4CC3D4)
    val OnPrimary = Color(0xFF081C20)
    val PrimaryBright = Color(0xFF72D4E2)
    val OnPrimaryBright = Color(0xFF061619)
    val PrimaryContainer = Color(0xFF183036)
    val PrimaryContainerFocused = Color(0xFF204048)
    val OnPrimaryContainer = Color(0xFFC6EDF2)
    val InversePrimary = Color(0xFF176E7B)

    // Secondary — Cool slate-grey for subdued metadata tags.
    val Secondary = Color(0xFF9BA5B4)
    val OnSecondary = Color(0xFF14171B)
    val SecondaryContainer = Color(0xFF242830)
    val OnSecondaryContainer = Color(0xFFD6DCE5)

    // Tertiary — Muted steel-teal for isolated/secondary distinctions.
    val Tertiary = Color(0xFF78B7C2)
    val OnTertiary = Color(0xFF0B2226)
    val TertiaryContainer = Color(0xFF1B2C30)
    val OnTertiaryContainer = Color(0xFFC7E5EA)

    // Semantic telemetry — strictly reserved for real protection truth.
    // Success: active tunnel / healthy resolver / allowed traffic.
    val Success = Color(0xFF4CD08A)
    val OnSuccess = Color(0xFF062414)
    val SuccessContainer = Color(0xFF142B20)
    val OnSuccessContainer = Color(0xFFBBEFD1)

    // Warning: paused / partial protection / DNS-or-firewall attention.
    val Warning = Color(0xFFE5AE4E)
    val OnWarning = Color(0xFF291A00)
    val WarningContainer = Color(0xFF2E2412)
    val OnWarningContainer = Color(0xFFF5DCA8)

    // Error: blocked connection / failing transport / destructive action.
    val Error = Color(0xFFE56B76)
    val OnError = Color(0xFF2B060B)
    val ErrorContainer = Color(0xFF36191D)
    val OnErrorContainer = Color(0xFFF7C6CC)

    // Info — informational DNS/proxy status.
    val Info = Color(0xFF5FAFD4)

    // Background & surface planes (neutral charcoal/graphite, never pure #000000).
    val Background = Color(0xFF101113)
    val OnBackground = Color(0xFFEAECEF)
    val Surface = Color(0xFF15171A)
    val OnSurface = Color(0xFFEAECEF)
    val SurfaceVariant = Color(0xFF1B1D21)
    val OnSurfaceVariant = Color(0xFF9CA3AE)

    // Neutral tonal container ladder.
    val SurfaceContainerLowest = Color(0xFF0D0E10)
    val SurfaceContainerLow = Color(0xFF15171A)
    val SurfaceContainer = Color(0xFF1B1D21)
    val SurfaceContainerHigh = Color(0xFF22252A)
    val SurfaceContainerHighest = Color(0xFF2A2E34)
    val SurfaceDim = Color(0xFF101113)
    val SurfaceBright = Color(0xFF343941)

    // Dedicated D-pad selection, focus, and press states.
    val SurfaceSelected = Color(0xFF24282F)
    val SurfaceFocused = Color(0xFF2B3038)
    val SurfacePressed = Color(0xFF333942)
    val FocusRing = Color(0xFFE6EAEF)
    val PrimaryFocusRing = Color(0xFFF4F6F8)

    // Card-step aliases preserved for call-site compatibility.
    val SurfaceCard = SurfaceContainer
    val SurfaceCardHigh = SurfaceContainerHigh
    val SurfaceCardHighest = SurfaceContainerHighest

    // Inverse.
    val InverseSurface = Color(0xFFEAECEF)
    val InverseOnSurface = Color(0xFF101113)

    // Borders & scrim — quiet 1.dp #272B31 resting hairline, #3A404A emphasis.
    val Border = Color(0xFF3A404A)
    val BorderVariant = Color(0xFF272B31)
    val Scrim = Color(0xFF060708)

    // Disabled states (opaque neutral container so surfaces never turn murky).
    val DisabledContainer = Color(0xFF16181B)
    val DisabledContent = Color(0xFF646B75)

    // Flat neutral aliases retained for token compatibility (no banding gradients).
    val HeroGradientStart = SurfaceContainerHigh
    val HeroGradientEnd = SurfaceContainerHigh
    val FocusGlowScrim = Color.Transparent
    val HeroAccentStart = Color.Transparent
    val TealAccentStart = Color.Transparent

    // Traffic telemetry tokens for activity charts & stat readouts.
    val TrafficAllowed = Success
    val TrafficBlocked = Warning
    val TrafficReceived = Color(0xFF8EA8C3)
    val TrafficSent = Primary
    val TrafficBlockedConn = Error
    val TrafficActiveConn = Primary
}
