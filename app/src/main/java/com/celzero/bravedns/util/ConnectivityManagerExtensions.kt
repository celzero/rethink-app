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
package com.celzero.bravedns.util

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.celzero.bravedns.util.Logger.LOG_TAG_CONNECTION
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private const val LOG_THROTTLE_MS = 60_000L
private const val UNSET_LOG_TS = Long.MIN_VALUE
private val lastExceptionLogMs = ConcurrentHashMap<String, AtomicLong>()

private fun shouldLogCmException(
    op: String,
    nowMs: Long = SystemClock.elapsedRealtime()
): Boolean {
    val last = lastExceptionLogMs.computeIfAbsent(op) { AtomicLong(UNSET_LOG_TS) }
    while (true) {
        val prev = last.get()
        if (prev != UNSET_LOG_TS && nowMs >= prev && (nowMs - prev) < LOG_THROTTLE_MS) {
            return false
        }
        if (last.compareAndSet(prev, nowMs)) {
            return true
        }
    }
}

// Catching RuntimeException in the safe* helpers below guards against Android 11
// SecurityException ("Package android does not belong to <uid>"), Samsung Android 11
// NullPointerException (SemCscFeature.getString rethrown across Binder),
// DeadSystemRuntimeException, and other Binder-propagated OEM runtime exceptions
// without swallowing Error.
private fun logCmException(op: String, e: RuntimeException) {
    if (shouldLogCmException(op)) {
        Logger.w(LOG_TAG_CONNECTION, "cm.$op: ${e.javaClass.simpleName} (${e.message})", e)
    }
}

@VisibleForTesting
internal fun resetConnectivityManagerLogThrottle() {
    lastExceptionLogMs.clear()
}

/**
 * Safely calls [ConnectivityManager.getNetworkCapabilities], catching [RuntimeException]
 * (including Android 11 `SecurityException` and OEM Binder `NullPointerException`) and
 * returning [fallback] only when that exception occurs. A legitimate `null` return from
 * the system service is preserved as `null`.
 */
fun ConnectivityManager.safeGetNetworkCapabilities(
    network: Network?,
    fallback: NetworkCapabilities? = null
): NetworkCapabilities? {
    if (network == null) return null
    return try {
        getNetworkCapabilities(network)
    } catch (e: RuntimeException) {
        logCmException("getNetworkCapabilities", e)
        fallback
    }
}

/**
 * Safely calls [ConnectivityManager.getLinkProperties], catching [RuntimeException]
 * (including Android 11 `SecurityException` and OEM Binder `NullPointerException`) and
 * returning [fallback] only when that exception occurs. A legitimate `null` return from
 * the system service is preserved as `null`.
 */
fun ConnectivityManager.safeGetLinkProperties(
    network: Network?,
    fallback: LinkProperties? = null
): LinkProperties? {
    if (network == null) return null
    return try {
        getLinkProperties(network)
    } catch (e: RuntimeException) {
        logCmException("getLinkProperties", e)
        fallback
    }
}

/**
 * Safely reads [ConnectivityManager.getActiveNetwork], catching [RuntimeException]
 * (including `SecurityException` and OEM Binder `NullPointerException`) and returning `null`.
 */
fun ConnectivityManager.safeActiveNetwork(): Network? {
    return try {
        activeNetwork
    } catch (e: RuntimeException) {
        logCmException("activeNetwork", e)
        null
    }
}

/**
 * Safely reads [ConnectivityManager.getAllNetworks], catching [RuntimeException]
 * (including `SecurityException` and OEM Binder `NullPointerException`) and returning an
 * empty array.
 */
@Suppress("DEPRECATION")
fun ConnectivityManager.safeAllNetworks(): Array<Network> {
    return try {
        allNetworks
    } catch (e: RuntimeException) {
        logCmException("allNetworks", e)
        emptyArray()
    }
}

/**
 * Safely reads [ConnectivityManager.isActiveNetworkMetered], catching [RuntimeException]
 * (including `SecurityException` and OEM Binder `NullPointerException`) and returning
 * [defaultValue].
 */
fun ConnectivityManager.safeIsActiveNetworkMetered(defaultValue: Boolean = false): Boolean {
    return try {
        isActiveNetworkMetered
    } catch (e: RuntimeException) {
        logCmException("isActiveNetworkMetered", e)
        defaultValue
    }
}
