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
 * Material You (M3 Expressive) 10-foot TV dark palette.
 *
 *  * Midnight-sapphire tonal planes prevent pure-black OLED smearing across
 *    living-room displays.
 *  * Aurora-sky primary (`#6CD2FF` → `#9FE4FF` on D-pad focus) and high-contrast
 *    focus rings (`#D9F2FF` / `#FFFFFF`) keep focus states legible at 10 feet
 *    (WCAG 2.2 AA/AAA).
 *  * Semantic telemetry roles (emerald / amber / coral) are reserved strictly
 *    for tunnel, DNS, and firewall status.
 *
 * Tonal ladder:
 *  * [Background] `#080C14` — canvas floor.
 *  * [Surface] `#0E1524` — permanent navigation rail & structural planes.
 *  * [SurfaceContainer] `#141E30` / [SurfaceContainerHigh] `#1B273D` /
 *    [SurfaceContainerHighest] `#23324D` — elevated Material You card & tile steps.
 *  * [SurfaceFocused] `#1E2F4C` + [FocusRing] `#D9F2FF` — focused surface state.
 */
object TvColors {
    // Primary — Material You Aurora Sky (HCT tone ~82). Never dims on D-pad focus;
    // primary CTAs step upward to [PrimaryBright] + [PrimaryFocusRing].
    val Primary = Color(0xFF6CD2FF)
    val OnPrimary = Color(0xFF003549)
    val PrimaryBright = Color(0xFF9FE4FF)
    val OnPrimaryBright = Color(0xFF002737)
    val PrimaryContainer = Color(0xFF0E3B54)
    val OnPrimaryContainer = Color(0xFFCFEFFF)
    val InversePrimary = Color(0xFF006689)

    // Secondary — Periwinkle Sapphire for DNS transports & network metadata.
    val Secondary = Color(0xFF9EC2FF)
    val OnSecondary = Color(0xFF052957)
    val SecondaryContainer = Color(0xFF183157)
    val OnSecondaryContainer = Color(0xFFD8E6FF)

    // Tertiary — Aurora Seafoam-Teal for firewall, WireGuard & custom rules.
    val Tertiary = Color(0xFF7CE8CC)
    val OnTertiary = Color(0xFF00382B)
    val TertiaryContainer = Color(0xFF103F34)
    val OnTertiaryContainer = Color(0xFFC8FAEC)

    // Semantic telemetry — strictly reserved for real protection truth.
    // Success: active tunnel / healthy resolver / allowed traffic.
    val Success = Color(0xFF52E09B)
    val OnSuccess = Color(0xFF00391F)
    val SuccessContainer = Color(0xFF0E3524)
    val OnSuccessContainer = Color(0xFFC6F9DD)

    // Warning: paused / partial protection / DNS-or-firewall attention.
    val Warning = Color(0xFFFFC257)
    val OnWarning = Color(0xFF3D2600)
    val WarningContainer = Color(0xFF3B2B0D)
    val OnWarningContainer = Color(0xFFFFE5B4)

    // Error: blocked connection / failing transport / destructive action.
    val Error = Color(0xFFFF7A85)
    val OnError = Color(0xFF49000E)
    val ErrorContainer = Color(0xFF3D161D)
    val OnErrorContainer = Color(0xFFFFD9DC)

    // Info — neutral informational status.
    val Info = Color(0xFF6CD2FF)

    // Background & surface planes (abyssal midnight-sapphire, never pure #000000).
    val Background = Color(0xFF080C14)
    val OnBackground = Color(0xFFEDF3FC)
    val Surface = Color(0xFF0E1524)
    val OnSurface = Color(0xFFEDF3FC)
    val SurfaceVariant = Color(0xFF141E30)
    val OnSurfaceVariant = Color(0xFF9BAAC2)

    // Material 3 tonal container ladder (tv-material 1.1.0 lacks M3 container slots).
    val SurfaceContainerLowest = Color(0xFF0B101B)
    val SurfaceContainerLow = Color(0xFF0E1524)
    val SurfaceContainer = Color(0xFF141E30)
    val SurfaceContainerHigh = Color(0xFF1B273D)
    val SurfaceContainerHighest = Color(0xFF23324D)
    val SurfaceDim = Color(0xFF080C14)
    val SurfaceBright = Color(0xFF2B3E5E)

    // Dedicated D-pad focus tokens for 10-foot clarity across the room.
    val SurfaceFocused = Color(0xFF1E2F4C)
    val FocusRing = Color(0xFFD9F2FF)
    val PrimaryFocusRing = Color(0xFFFFFFFF)

    // Card-step aliases preserved for call-site compatibility.
    val SurfaceCard = SurfaceContainer
    val SurfaceCardHigh = SurfaceContainerHigh
    val SurfaceCardHighest = SurfaceContainerHighest

    // Inverse.
    val InverseSurface = Color(0xFFEDF3FC)
    val InverseOnSurface = Color(0xFF080C14)

    // Borders & scrim — quiet 1.dp #22314A resting hairline, #34496B emphasis.
    val Border = Color(0xFF34496B)
    val BorderVariant = Color(0xFF22314A)
    val Scrim = Color(0xFF02050A)

    // Dimmed states.
    val DisabledContainer = SurfaceVariant.copy(alpha = 0.40f)
    val DisabledContent = OnSurfaceVariant.copy(alpha = 0.40f)

    // Atmospheric oceanic-sapphire & aurora-sky hero washes.
    val HeroGradientStart = Color(0xFF122B49)
    val HeroGradientEnd = Color(0xFF0D1627)
    val FocusGlowScrim = Primary.copy(alpha = 0.36f)
    val HeroAccentStart = Primary.copy(alpha = 0.18f)
    val TealAccentStart = Tertiary.copy(alpha = 0.13f)

    // Traffic telemetry tokens for activity charts & stat readouts.
    val TrafficAllowed = Success
    val TrafficBlocked = Warning
    val TrafficReceived = Secondary
    val TrafficSent = PrimaryBright
    val TrafficBlockedConn = Error
    val TrafficActiveConn = PrimaryBright
}
