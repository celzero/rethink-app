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
package com.celzero.bravedns.pac

import java.net.InetAddress
import java.util.Calendar
import java.util.TimeZone

/**
 * Host services used while evaluating a PAC file.
 *
 * The app supplies real implementations; tests supply deterministic ones. DNS lookups are
 * opt-in: resolving from inside the VPN process is expensive and can recurse, so by default the
 * `dnsResolve` family of helpers reports that nothing could be resolved.
 */
class PacEnvironment(
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val zone: TimeZone = TimeZone.getDefault(),
    private val myIp: () -> String = { "127.0.0.1" },
    private val resolver: (String) -> String? = { null },
    private val alert: (String) -> Unit = {}
) {

    fun now(): Long = clockMillis()

    fun calendar(gmt: Boolean): Calendar {
        val calendar = Calendar.getInstance(if (gmt) TimeZone.getTimeZone("GMT") else zone)
        calendar.timeInMillis = now()
        return calendar
    }

    fun localAddress(): String = myIp()

    fun resolve(host: String): String? = try {
        resolver(host)
    } catch (_: Exception) {
        null
    }

    fun showAlert(message: String) = alert(message)

    companion object {
        /** Environment for on-device evaluation: resolves through the system resolver. */
        fun system(): PacEnvironment = PacEnvironment(
            resolver = { host ->
                runCatching {
                    InetAddress.getAllByName(host)
                        .firstOrNull { it is java.net.Inet4Address }
                        ?.hostAddress
                }.getOrNull()
            }
        )
    }
}

/**
 * Implements the PAC helper library (the functions a PAC file may call besides `FindProxyForURL`).
 *
 * Reference: https://developer.mozilla.org/en-US/docs/Web/HTTP/Proxy_servers_and_tunneling/Proxy_Auto-Configuration_PAC_file
 */
internal object PacLibrary {

    fun install(scope: Scope, environment: PacEnvironment) {
        scope.declare("alert", native("alert") { args ->
            environment.showAlert(args.firstOrNull()?.toDisplayString().orEmpty())
            PacValue.Undefined
        })
        scope.declare("isPlainHostName", native("isPlainHostName") { args ->
            PacValue.of(!args.host(0).contains('.'))
        })
        scope.declare("dnsDomainIs", native("dnsDomainIs") { args ->
            PacValue.of(args.host(0).endsWith(args.host(1)))
        })
        scope.declare("localHostOrDomainIs", native("localHostOrDomainIs") { args ->
            val host = args.host(0)
            val hostDom = args.host(1)
            PacValue.of(host == hostDom || hostDom.startsWith("$host."))
        })
        scope.declare("isResolvable", native("isResolvable") { args ->
            PacValue.of(environment.resolve(args.host(0)) != null)
        })
        scope.declare("dnsResolve", native("dnsResolve") { args ->
            environment.resolve(args.host(0))?.let { PacValue.Str(it) } ?: PacValue.Null
        })
        scope.declare("myIpAddress", native("myIpAddress") { PacValue.Str(environment.localAddress()) })
        scope.declare("dnsDomainLevels", native("dnsDomainLevels") { args ->
            PacValue.of(args.host(0).count { it == '.' })
        })
        scope.declare("shExpMatch", native("shExpMatch") { args ->
            PacValue.of(globMatches(args.host(0), args.host(1)))
        })
        scope.declare("convert_addr", native("convert_addr") { args ->
            PacValue.of(ipToLong(args.host(0))?.toDouble() ?: 0.0)
        })
        scope.declare("isInNet", native("isInNet") { args ->
            PacValue.of(isInNet(args, environment))
        })
        scope.declare("weekdayRange", native("weekdayRange") { args ->
            PacValue.of(weekdayRange(args, environment))
        })
        scope.declare("dateRange", native("dateRange") { args ->
            PacValue.of(dateRange(args, environment))
        })
        scope.declare("timeRange", native("timeRange") { args ->
            PacValue.of(timeRange(args, environment))
        })

        scope.declare("parseInt", native("parseInt") { args ->
            val text = args.host(0).trim()
            val radix = args.getOrNull(1)?.toNumber()?.toInt()?.takeIf { it in 2..36 } ?: 10
            PacValue.of(text.toLongOrNull(radix)?.toDouble() ?: parseLeadingDigits(text, radix))
        })
        scope.declare("parseFloat", native("parseFloat") { args ->
            PacValue.of(args.host(0).trim().toDoubleOrNull() ?: parseLeadingFloat(args.host(0)))
        })
        scope.declare("isNaN", native("isNaN") { args ->
            PacValue.of(args.firstOrNull()?.toNumber()?.isNaN() ?: true)
        })
        scope.declare("String", native("String") { args ->
            PacValue.Str(args.firstOrNull()?.toDisplayString() ?: "")
        })
        scope.declare("Number", native("Number") { args ->
            PacValue.of(args.firstOrNull()?.toNumber() ?: 0.0)
        })
        scope.declare("Boolean", native("Boolean") { args ->
            PacValue.of(args.firstOrNull()?.isTruthy() ?: false)
        })

        scope.declare("Math", PacValue.Obj(mutableMapOf<String, PacValue>(
            "floor" to native("floor") { args -> PacValue.of(kotlin.math.floor(args.number(0))) },
            "ceil" to native("ceil") { args -> PacValue.of(kotlin.math.ceil(args.number(0))) },
            "round" to native("round") { args -> PacValue.of(kotlin.math.round(args.number(0))) },
            "abs" to native("abs") { args -> PacValue.of(kotlin.math.abs(args.number(0))) },
            "max" to native("max") { args ->
                PacValue.of(args.maxOfOrNull { it.toNumber() } ?: Double.NaN)
            },
            "min" to native("min") { args ->
                PacValue.of(args.minOfOrNull { it.toNumber() } ?: Double.NaN)
            },
            "pow" to native("pow") { args ->
                PacValue.of(args.number(0).pow(args.number(1)))
            },
            "sqrt" to native("sqrt") { args -> PacValue.of(kotlin.math.sqrt(args.number(0))) }
        )))
    }

    private fun Double.pow(exponent: Double): Double = Math.pow(this, exponent)

    private fun native(name: String, fn: (List<PacValue>) -> PacValue) = PacValue.Native(name, fn)

    private fun List<PacValue>.host(index: Int): String =
        this.getOrNull(index)?.toDisplayString().orEmpty()

    private fun List<PacValue>.number(index: Int): Double = this.getOrNull(index)?.toNumber() ?: Double.NaN

    private fun parseLeadingDigits(text: String, radix: Int): Double {
        val digits = text.takeWhile { c ->
            if (radix == 16) c.isLetterOrDigit() else c.isDigit()
        }
        return digits.toLongOrNull(radix)?.toDouble() ?: Double.NaN
    }

    private fun parseLeadingFloat(text: String): Double {
        val match = Regex("^[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?").find(text.trim())
        return match?.value?.toDoubleOrNull() ?: Double.NaN
    }

    /**
     * `shExpMatch` compares against a shell expression where `*` matches any sequence and `?`
     * matches a single character.
     */
    fun globMatches(value: String, expression: String): Boolean {
        val pattern = StringBuilder()
        var i = 0
        while (i < expression.length) {
            when (val c = expression[i]) {
                '*' -> pattern.append(".*")
                '?' -> pattern.append('.')
                '.', '\\', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|' -> pattern.append('\\').append(c)
                else -> pattern.append(c)
            }
            i++
        }
        return runCatching { Regex(pattern.toString()).matches(value) }.getOrDefault(false)
    }

    private fun ipToLong(ip: String): Long? {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return null
        var value = 0L
        for (part in parts) {
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            value = (value shl 8) or octet.toLong()
        }
        return value
    }

    private fun isInNet(args: List<PacValue>, environment: PacEnvironment): Boolean {
        val mask = ipToLong(args.host(2)) ?: return false
        val network = ipToLong(args.host(1)) ?: return false
        val target = ipToLong(args.host(0)) ?: environment.resolve(args.host(0))?.let { ipToLong(it) }
        if (target == null) return false
        return (target and mask) == (network and mask)
    }

    private fun weekdayRange(args: List<PacValue>, environment: PacEnvironment): Boolean {
        val gmt = args.lastOrNull()?.toDisplayString()?.equals("GMT", ignoreCase = true) == true
        val days = args.filterNot { it is PacValue.Str && it.value.equals("GMT", true) }
            .mapNotNull { DAYS[it.toDisplayString().uppercase()] }
        if (days.isEmpty()) return false
        val today = environment.calendar(gmt).get(Calendar.DAY_OF_WEEK) - 1 // 0 = Sunday
        return when (days.size) {
            1 -> today == days[0]
            else -> inWrappingRange(today, days[0], days[1])
        }
    }

    private fun dateRange(args: List<PacValue>, environment: PacEnvironment): Boolean {
        val gmt = args.lastOrNull()?.toDisplayString()?.equals("GMT", ignoreCase = true) == true
        val values = args.filterNot { it is PacValue.Str && it.value.equals("GMT", true) }
        if (values.isEmpty()) return false
        val calendar = environment.calendar(gmt)
        val day = calendar.get(Calendar.DAY_OF_MONTH)
        val month = calendar.get(Calendar.MONTH) // 0 = January
        val year = calendar.get(Calendar.YEAR)

        fun dayOf(value: PacValue): Int? = (value as? PacValue.Num)?.value?.toInt()
        fun monthOf(value: PacValue): Int? =
            MONTHS[value.toDisplayString().uppercase()]

        return when (values.size) {
            1 -> dayOf(values[0])?.let { if (it > 31) year == it else day == it } ?: false
            2 -> {
                val first = values[0]
                val second = values[1]
                val month1 = monthOf(first)
                val month2 = monthOf(second)
                when {
                    month1 != null && month2 != null -> inWrappingRange(month, month1, month2)
                    month1 != null && dayOf(second) != null -> month == month1 && year == dayOf(second)
                    else -> {
                        val a = dayOf(first) ?: return false
                        val b = dayOf(second) ?: return false
                        if (a > 31 || b > 31) inWrappingRange(year, a, b) else inWrappingRange(day, a, b)
                    }
                }
            }

            3 -> monthOf(values[1])?.let { m ->
                day == dayOf(values[0]) && month == m && year == dayOf(values[2])
            } ?: false

            4 -> {
                val startMonth = monthOf(values[0]) ?: return false
                val startYear = dayOf(values[1]) ?: return false
                val endMonth = monthOf(values[2]) ?: return false
                val endYear = dayOf(values[3]) ?: return false
                compareMonthYear(month, year, startMonth, startYear, endMonth, endYear)
            }

            6 -> {
                val startDay = dayOf(values[0]) ?: return false
                val startMonth = monthOf(values[1]) ?: return false
                val startYear = dayOf(values[2]) ?: return false
                val endDay = dayOf(values[3]) ?: return false
                val endMonth = monthOf(values[4]) ?: return false
                val endYear = dayOf(values[5]) ?: return false
                compareFullDate(
                    day, month, year,
                    startDay, startMonth, startYear,
                    endDay, endMonth, endYear
                )
            }

            else -> false
        }
    }

    private fun timeRange(args: List<PacValue>, environment: PacEnvironment): Boolean {
        val gmt = args.lastOrNull()?.toDisplayString()?.equals("GMT", ignoreCase = true) == true
        val values = args.filterNot { it is PacValue.Str && it.value.equals("GMT", true) }
            .map { it.toNumber().toInt() }
        if (values.isEmpty()) return false
        val calendar = environment.calendar(gmt)
        val secondsOfDay = calendar.get(Calendar.HOUR_OF_DAY) * 3600 +
            calendar.get(Calendar.MINUTE) * 60 +
            calendar.get(Calendar.SECOND)

        fun compare(start: Int, end: Int) = inWrappingRange(secondsOfDay, start, end)

        return when (values.size) {
            1 -> compare(values[0] * 3600, values[0] * 3600 + 3599)
            2 -> compare(values[0] * 3600, values[1] * 3600 + 3599)
            4 -> compare(
                values[0] * 3600 + values[1] * 60,
                values[2] * 3600 + values[3] * 60 + 59
            )

            6 -> compare(
                values[0] * 3600 + values[1] * 60 + values[2],
                values[3] * 3600 + values[4] * 60 + values[5]
            )

            else -> false
        }
    }

    private fun compareMonthYear(
        month: Int,
        year: Int,
        startMonth: Int,
        startYear: Int,
        endMonth: Int,
        endYear: Int
    ): Boolean {
        val current = year * 12 + month
        val start = startYear * 12 + startMonth
        val end = endYear * 12 + endMonth
        return inWrappingRange(current, start, end)
    }

    private fun compareFullDate(
        day: Int,
        month: Int,
        year: Int,
        startDay: Int,
        startMonth: Int,
        startYear: Int,
        endDay: Int,
        endMonth: Int,
        endYear: Int
    ): Boolean {
        val current = year * 10000 + month * 100 + day
        val start = startYear * 10000 + startMonth * 100 + startDay
        val end = endYear * 10000 + endMonth * 100 + endDay
        return inWrappingRange(current, start, end)
    }

    // PAC ranges wrap around: a start after the end means "from start, through the end of the
    // cycle, into the start of the next one".
    private fun inWrappingRange(value: Int, start: Int, end: Int): Boolean {
        if (start > end) return value >= start || value <= end
        return value in start..end
    }

    private val DAYS = mapOf(
        "SUN" to 0, "MON" to 1, "TUE" to 2, "WED" to 3, "THU" to 4, "FRI" to 5, "SAT" to 6
    )

    private val MONTHS = mapOf(
        "JAN" to 0, "FEB" to 1, "MAR" to 2, "APR" to 3, "MAY" to 4, "JUN" to 5,
        "JUL" to 6, "AUG" to 7, "SEP" to 8, "OCT" to 9, "NOV" to 10, "DEC" to 11
    )
}
