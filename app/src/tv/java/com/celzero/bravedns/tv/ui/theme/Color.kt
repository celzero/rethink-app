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
 * "Cryptographic Iris & Pearl" — the TV flavor's security-grade 10-foot dark palette.
 *
 * Designed around zero-OLED-smear obsidian-graphite surfaces, calm iris-violet
 * interactive hierarchy, pearl-lavender D-pad focus rings, and strictly reserved
 * semantic telemetry (mint / amber / coral) that appears only when reporting real
 * tunnel, DNS, or firewall state.
 *
 * Tonal ladder:
 *  * [Background] `#0B0B0F` — living-room obsidian canvas floor.
 *  * [Surface] `#13131A` — permanent navigation rail & structural planes.
 *  * [SurfaceContainer] `#1B1B24` / [SurfaceContainerHigh] `#22222E` /
 *    [SurfaceContainerHighest] `#2A293A` — elevated card & tile steps.
 *  * [SurfaceFocused] `#252336` + [FocusRing] `#EDE9FE` — focused surface state.
 */
object TvColors {
    // Primary — cryptographic iris-violet. Never dims on D-pad focus;
    // primary CTAs step upward to [PrimaryBright] + [PrimaryFocusRing].
    val Primary = Color(0xFF9D8DF7)
    val OnPrimary = Color(0xFF110C29)
    val PrimaryBright = Color(0xFFB8ACFF)
    val OnPrimaryBright = Color(0xFF0E0924)
    val PrimaryContainer = Color(0xFF2D2654)
    val OnPrimaryContainer = Color(0xFFEDE9FE)
    val InversePrimary = Color(0xFF2D2654)

    // Secondary — cool periwinkle-slate for neutral DNS / proxy metadata.
    val Secondary = Color(0xFF7EA6F8)
    val OnSecondary = Color(0xFF0A1833)
    val SecondaryContainer = Color(0xFF1C2A48)
    val OnSecondaryContainer = Color(0xFFDCE8FF)

    // Tertiary — soft pearl-lavender accent for secondary controls & rules.
    val Tertiary = Color(0xFFC4B5FD)
    val OnTertiary = Color(0xFF1E1442)
    val TertiaryContainer = Color(0xFF31275E)
    val OnTertiaryContainer = Color(0xFFEDE9FE)

    // Semantic telemetry — strictly reserved for real protection truth.
    // Success: active tunnel / healthy resolver / allowed traffic.
    val Success = Color(0xFF4CC38A)
    val OnSuccess = Color(0xFF052014)
    val SuccessContainer = Color(0xFF112A1F)
    val OnSuccessContainer = Color(0xFFD1FAE5)

    // Warning: paused / partial protection / DNS-or-firewall attention.
    val Warning = Color(0xFFF5B041)
    val OnWarning = Color(0xFF261700)
    val WarningContainer = Color(0xFF2D210E)
    val OnWarningContainer = Color(0xFFFDE68A)

    // Error: blocked connection / failing transport / destructive action.
    val Error = Color(0xFFF06A78)
    val OnError = Color(0xFF2D070C)
    val ErrorContainer = Color(0xFF2F151A)
    val OnErrorContainer = Color(0xFFFECDD3)

    // Info — neutral informational status.
    val Info = Color(0xFF7EA6F8)

    // Background & surface planes (obsidian-graphite, never pure #000000).
    val Background = Color(0xFF0B0B0F)
    val OnBackground = Color(0xFFF3F2F8)
    val Surface = Color(0xFF13131A)
    val OnSurface = Color(0xFFF3F2F8)
    val SurfaceVariant = Color(0xFF1B1B24)
    val OnSurfaceVariant = Color(0xFFA3A1B5)

    // Tonal container ladder (tv-material 1.1.0 lacks M3 container slots).
    val SurfaceContainerLowest = Color(0xFF0E0E14)
    val SurfaceContainerLow = Color(0xFF13131A)
    val SurfaceContainer = Color(0xFF1B1B24)
    val SurfaceContainerHigh = Color(0xFF22222E)
    val SurfaceContainerHighest = Color(0xFF2A293A)
    val SurfaceDim = Color(0xFF0B0B0F)
    val SurfaceBright = Color(0xFF323047)

    // Dedicated D-pad focus tokens for 10-foot clarity across the room.
    val SurfaceFocused = Color(0xFF252336)
    val FocusRing = Color(0xFFEDE9FE)
    val PrimaryFocusRing = Color(0xFFFFFFFF)

    // Card-step aliases preserved for call-site compatibility.
    val SurfaceCard = SurfaceContainer
    val SurfaceCardHigh = SurfaceContainerHigh
    val SurfaceCardHighest = SurfaceContainerHighest

    // Inverse.
    val InverseSurface = Color(0xFFF3F2F8)
    val InverseOnSurface = Color(0xFF0B0B0F)

    // Borders & scrim — quiet 1.dp #2B2B38 resting hairline, #3D3C52 emphasis.
    val Border = Color(0xFF3D3C52)
    val BorderVariant = Color(0xFF2B2B38)
    val Scrim = Color(0xFF000000)

    // Dimmed states.
    val DisabledContainer = SurfaceVariant.copy(alpha = 0.38f)
    val DisabledContent = OnSurfaceVariant.copy(alpha = 0.38f)

    // Subtle iris & slate hero washes.
    val HeroGradientStart = Color(0xFF241F3D)
    val HeroGradientEnd = Color(0xFF161620)
    val FocusGlowScrim = Primary.copy(alpha = 0.34f)
    val HeroAccentStart = Primary.copy(alpha = 0.16f)
    val TealAccentStart = Secondary.copy(alpha = 0.12f)

    // Traffic telemetry tokens for activity charts & stat readouts.
    val TrafficAllowed = Success
    val TrafficBlocked = Warning
    val TrafficReceived = Secondary
    val TrafficSent = PrimaryBright
    val TrafficBlockedConn = Error
    val TrafficActiveConn = PrimaryBright
}
