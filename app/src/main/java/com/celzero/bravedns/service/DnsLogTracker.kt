/*
 * Copyright 2020 RethinkDNS and its authors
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

package com.celzero.bravedns.service

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import android.content.Context
import com.celzero.bravedns.R
import com.celzero.bravedns.database.DnsLog
import com.celzero.bravedns.database.DnsLogRepository
import com.celzero.bravedns.net.doh.Transaction
import com.celzero.bravedns.util.Constants.Companion.EMPTY_PACKAGE_NAME
import com.celzero.bravedns.util.Constants.Companion.INVALID_UID
import com.celzero.bravedns.util.Constants.Companion.UNSPECIFIED_IP_IPV4
import com.celzero.bravedns.util.Constants.Companion.UNSPECIFIED_IP_IPV6
import com.celzero.bravedns.util.ResourceRecordTypes
import com.celzero.bravedns.util.UIUtils.fetchFavIcon
import com.celzero.bravedns.util.Utilities.getCountryCode
import com.celzero.bravedns.util.Utilities.getFlag
import com.celzero.bravedns.util.Utilities.makeAddressPair
import com.celzero.bravedns.util.Utilities.normalizeIp
import com.celzero.bravedns.tunnel.TunDnsManager
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.DNSSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DnsLogTracker
internal constructor(
    private val dnsLogRepository: DnsLogRepository,
    private val persistentState: PersistentState,
    private val context: Context
) {

    private val favIconDispatcher = Dispatchers.IO.limitedParallelism(FAVICON_MAX_CONCURRENCY)
    private val favIconScope = CoroutineScope(SupervisorJob() + favIconDispatcher)
    private val favIconQueue =
        Channel<DnsLog>(capacity = FAVICON_QUEUE_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val favIconWorkersStarted = AtomicBoolean(false)

    companion object {

        // Some apps like firefox, instagram do not respect ttls
        // add a reasonable grace period to account for that
        // for eg: https://support.mozilla.org/en-US/questions/1213045
        val DNS_TTL_GRACE_SEC = TimeUnit.MINUTES.toSeconds(5L)
        private const val RDATA_MAX_LENGTH = 100
        private const val EMPTY_RESPONSE = "--"
        private const val FAVICON_MAX_CONCURRENCY = 2
        private const val FAVICON_QUEUE_CAPACITY = 64

        /**
         * Arrival-time blocked classification for a dns answer, derived from the
         * raw [com.celzero.firestack.backend.DNSSummary] fields. Mirrors the
         * isBlocked assignments made by [makeDnsLogObj] (including the
         * COMPLETE+ip override of an earlier BlockAll marker) so callers can
         * aggregate at log-arrival time without duplicating or re-deriving this
         * logic. makeDnsLogObj remains the persistence-side authority.
         */
        fun isBlockedDnsAnswer(
            transportId: String,
            statusCode: Int,
            response: String,
            qType: Long,
            blocklists: String,
            upstreamBlock: Boolean
        ): Boolean {
            var blocked = false

            // mark the query as blocked if the transport id is BlockAll/Block;
            // no need to check for blocklist as it is already marked as blocked
            if (transportId == Backend.BlockAll || transportId == Backend.Block) {
                blocked = true
            }

            if (Transaction.Status.fromId(statusCode) == Transaction.Status.COMPLETE &&
                ResourceRecordTypes.mayContainIP(qType.toInt())
            ) {
                val destination = normalizeIp(response.split(",").firstOrNull())
                if (destination != null) {
                    // overwrites any earlier BlockAll marker, matching makeDnsLogObj
                    blocked = destination.hostAddress == UNSPECIFIED_IP_IPV4 ||
                            destination.hostAddress == UNSPECIFIED_IP_IPV6
                } else if (response == EMPTY_RESPONSE && (blocklists.isNotEmpty() || upstreamBlock)) {
                    blocked = true
                }
            }

            return blocked
        }
    }

    fun processOnResponse(summary: DNSSummary): Transaction {
        val latencyMs = (TimeUnit.SECONDS.toMillis(1L) * summary.latency).toLong()
        var uid = INVALID_UID

        try {
            uid = summary.uid.toInt()
        } catch (_: NumberFormatException) {
            Logger.w(LOG_TAG_VPN, "onQuery: invalid uid: ${summary.uid}, using default uid: $uid")
        }

        val transaction = Transaction()
        // remove the trailing dot from the qName if present, it causes discrepancies in the
        // stats summary page when qname is used along domain from ConnectionTracker
        transaction.qName = summary.qName.dropLastWhile { it == '.' }
        transaction.type = summary.qType
        transaction.uid = uid
        transaction.id = summary.id
        transaction.queryTime = summary.start
        transaction.transportType = Transaction.TransportType.getType(summary.type)
        transaction.response = summary.rData ?: ""
        transaction.responseCode = summary.rCode
        transaction.ttl = summary.rTtl
        transaction.latency = latencyMs
        transaction.serverName = summary.server ?: ""
        transaction.status = Transaction.Status.fromId(summary.status)
        transaction.responseCalendar = Calendar.getInstance()
        transaction.blocklist = summary.blocklists ?: ""
        transaction.relayName = summary.rpid ?: ""
        transaction.proxyId = summary.pid ?: ""
        transaction.msg = summary.fid + "; " +summary.origin + "; " + summary.msg + "; " + summary.extra
        transaction.upstreamBlock = summary.upstreamBlocks
        transaction.region = summary.region
        transaction.isCached = summary.cached
        transaction.dnssecOk = summary.`do`
        transaction.dnssecValid = summary.ad
        transaction.blockedTarget = summary.blockedTarget
        transaction.isEch = summary.ech
        // consume the dns-filter decision recorded in onUpstreamAnswer for this query's
        // flow id; consumed exactly once so a reason is never duplicated across logs
        transaction.blockedReason = TunDnsManager.consumeDnsFilterReason(summary.fid)
        return transaction
    }

    suspend fun makeDnsLogObj(transaction: Transaction): DnsLog {
        val dnsLog = DnsLog()

        dnsLog.uid = transaction.uid
        dnsLog.blockLists = transaction.blocklist
        dnsLog.resolverId = transaction.id
        dnsLog.proxyId = transaction.proxyId
        dnsLog.relayIP = transaction.relayName
        dnsLog.dnsType = transaction.transportType.ordinal
        dnsLog.latency = transaction.latency
        dnsLog.queryStr = transaction.qName
        dnsLog.responseTime = transaction.latency
        dnsLog.serverIP = transaction.serverName
        dnsLog.status = transaction.status.name
        dnsLog.time = transaction.queryTime
        dnsLog.ttl = transaction.ttl
        dnsLog.msg = transaction.msg
        dnsLog.upstreamBlock = transaction.upstreamBlock
        dnsLog.region = transaction.region
        dnsLog.isCached = transaction.isCached
        dnsLog.dnssecOk = transaction.dnssecOk
        dnsLog.dnssecValid = transaction.dnssecValid
        dnsLog.blockedTarget = transaction.blockedTarget
        dnsLog.isEch = transaction.isEch
        dnsLog.blockedReason = transaction.blockedReason
        val typeName = ResourceRecordTypes.getTypeName(transaction.type.toInt())
        if (typeName == ResourceRecordTypes.UNKNOWN) {
            dnsLog.typeName = transaction.type.toString()
        } else {
            dnsLog.typeName = typeName.desc
        }

        dnsLog.resolver = transaction.serverName

        // mark the query as blocked if the transaction id is Dnsx.BlockAll, no need to check
        // for blocklist as it is already marked as blocked
        if (transaction.id == Backend.BlockAll || transaction.id == Backend.Block) {
            // TODO: rdata should be either empty / 0.0.0.0 / ::0 / -- for block all
            if (transaction.response.isNotEmpty() && transaction.response != UNSPECIFIED_IP_IPV4 && transaction.response != UNSPECIFIED_IP_IPV6 && transaction.response != EMPTY_RESPONSE) {
                Logger.w(
                    LOG_TAG_VPN,
                    "id is BlockAll, but rdata is not empty: ${transaction.response} for ${transaction.qName}"
                )
            }
            dnsLog.isBlocked = true
        }

        if (transaction.status === Transaction.Status.COMPLETE) {

            if (ResourceRecordTypes.mayContainIP(transaction.type.toInt())) {
                val addresses = transaction.response.split(",").toTypedArray()
                val destination = normalizeIp(addresses.getOrNull(0))

                if (destination != null) {
                    val countryCode: String? = getCountryCode(destination, context)
                    // addresses cannot be empty if destination is not null
                    dnsLog.response = makeAddressPair(countryCode, addresses[0])

                    dnsLog.responseIps =
                        addresses.joinToString(separator = ",") {
                            val addr = normalizeIp(it)
                            makeAddressPair(getCountryCode(addr, context), it)
                        }
                    dnsLog.isBlocked =
                        destination.hostAddress == UNSPECIFIED_IP_IPV4 ||
                                destination.hostAddress == UNSPECIFIED_IP_IPV6

                    dnsLog.flag = getFlagIfPresent(countryCode)
                } else {
                    // no ip address found
                    dnsLog.flag =
                        context.getString(R.string.unicode_question_sign) // white question mark
                    // add the response if it is not empty, in case of HTTP SVCB records, the
                    // ip address is empty but the response is not
                    if (transaction.response.isNotEmpty()) {
                        dnsLog.response = transaction.response.take(RDATA_MAX_LENGTH)
                    }
                    // there is no empty response, instead -- is added as response from go,
                    // there are cases where the response so check for empty response as well
                    if ((transaction.response == EMPTY_RESPONSE) && (transaction.blocklist.isNotEmpty() || transaction.upstreamBlock)) {
                        dnsLog.isBlocked = true
                    }
                }
            } else {
                // make sure we don't log too much data
                dnsLog.response = transaction.response.take(RDATA_MAX_LENGTH)
                dnsLog.flag = context.getString(R.string.unicode_check_sign) // green check mark
            }
        } else if (transaction.status == Transaction.Status.START) {
            if (transaction.response.isNotEmpty()) {
                dnsLog.response = transaction.response.take(RDATA_MAX_LENGTH)
            } else {
                dnsLog.response = transaction.status.name
            }
            dnsLog.flag = context.getString(R.string.unicode_start_sign) // start sign
        } else {
            // error
            dnsLog.response = transaction.status.name
            dnsLog.flag = context.getString(R.string.unicode_warning_sign) // Warning sign
        }

        if (persistentState.fetchFavIcon) {
            if (!dnsLog.groundedQuery()) {
                enqueueFavIcon(dnsLog)
            }
        }

        // fetch appName and packageName from uid
        if (transaction.uid != INVALID_UID) {
            val appNames = FirewallManager.getAppNamesByUid(transaction.uid)
            val appCount = appNames.count()
            if (appCount >= 1) {
                dnsLog.appName = if (appCount >= 2) {
                    context.getString(
                        R.string.ctbs_app_other_apps,
                        appNames[0],
                        appCount.minus(1).toString()
                    )
                } else {
                    appNames[0]
                }
                val pkgName = FirewallManager.getPackageNameByUid(transaction.uid)
                dnsLog.packageName = pkgName ?: EMPTY_PACKAGE_NAME
            } else {
                dnsLog.appName = context.getString(R.string.network_log_app_name_unnamed, transaction.uid.toString())
                dnsLog.packageName = EMPTY_PACKAGE_NAME
            }
        } else {
            dnsLog.appName = context.getString(R.string.network_log_app_name_unknown)
            dnsLog.packageName = EMPTY_PACKAGE_NAME
        }
        return dnsLog
    }

    private fun getFlagIfPresent(hostAddress: String?): String {
        if (hostAddress == null) {
            return context.getString(R.string.unicode_warning_sign)
        }
        return getFlag(hostAddress)
    }

    suspend fun insertBatch(logs: List<*>) {
        @Suppress("UNCHECKED_CAST")
        val dnsLogs = (logs as? List<DnsLog>) ?: return
        dnsLogRepository.insertBatch(dnsLogs)
    }

    private fun enqueueFavIcon(dnsLog: DnsLog) {
        if (favIconWorkersStarted.compareAndSet(false, true)) {
            repeat(FAVICON_MAX_CONCURRENCY) {
                favIconScope.launch {
                    for (item in favIconQueue) {
                        try {
                            fetchFavIcon(context, item)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Logger.v(LOG_TAG_VPN, "err fetching favicon: ${e.message}")
                        }
                    }
                }
            }
        }
        favIconQueue.trySend(dnsLog)
    }
}
