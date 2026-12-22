/*
 * Copyright 2025 RethinkDNS and its authors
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
package com.celzero.bravedns.customdownloader

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_DOWNLOAD
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.database.IpInfo
import com.celzero.bravedns.database.IpInfoRepository
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Constants.Companion.UNSPECIFIED_IP_IPV4
import com.celzero.bravedns.util.Constants.Companion.UNSPECIFIED_IP_IPV6
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonSyntaxException
import inet.ipaddr.IPAddressString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.pow

object IpInfoDownloader: KoinComponent {

    private val persistentState by inject<PersistentState>()
    private val db by inject<IpInfoRepository>()

    private const val TAG = "IpInfoDownloader"
    @Volatile private var retryAfterTimestamp = 0L
    @Volatile private var retryAttemptCount = 0
    private const val HTTP_TOO_MANY_REQUEST_CODE = 429
    private const val COOL_DOWN_PERIOD_MILLIS: Long = 1 * 60 * 60 * 1000 // 1 hour
    private const val SECONDS_PER_MINUTE = 60
    private const val MILLIS_PER_SECOND = 1000
    private val IP_INFO_TTL_MILLIS: Long = TimeUnit.DAYS.toMillis(15)

    // Max concurrent IP-info HTTP requests; keeps thread count bounded.
    private const val MAX_CONCURRENT_DOWNLOADS = 3
    private val downloadSemaphore = Semaphore(MAX_CONCURRENT_DOWNLOADS)
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // IPs whose download is currently in-flight; prevents duplicate concurrent fetches
    // for the same IP driven by rapid onSocketClosed() callbacks.
    private val inFlightIps: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private data class HttpClientEntry(
        val client: OkHttpClient,
        val isRinRActive: Boolean
    )

    private data class RetrofitCacheEntry(
        val retrofit: Retrofit,
        val isRinRActive: Boolean
    )

    @Volatile private var httpClientCache: HttpClientEntry? = null
    @Volatile private var retrofitCache: RetrofitCacheEntry? = null

    private fun getOrCreateHttpClient(isRinRActive: Boolean): OkHttpClient {
        val cached = httpClientCache
        if (cached != null && cached.isRinRActive == isRinRActive) return cached.client
        val newClient = RetrofitManager.okHttpClient(isRinRActive)
        httpClientCache = HttpClientEntry(newClient, isRinRActive)
        return newClient
    }

    private fun getOrCreateRetrofit(httpClient: OkHttpClient, isRinRActive: Boolean): Retrofit {
        val cached = retrofitCache
        if (cached != null && cached.isRinRActive == isRinRActive) return cached.retrofit
        val newRetrofit = Retrofit.Builder()
            .baseUrl(Constants.IP_INFO_BASE_URL)
            .client(httpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        retrofitCache = RetrofitCacheEntry(newRetrofit, isRinRActive)
        return newRetrofit
    }

    private fun isStale(ipInfo: IpInfo): Boolean {
        if (ipInfo.createdTs <= 0L) return true
        return (System.currentTimeMillis() - ipInfo.createdTs) >= IP_INFO_TTL_MILLIS
    }

    suspend fun fetchIpInfoIfRequired(ipToLookup: String) {
        if (!persistentState.downloadIpInfo) {
            return
        }

        val isLanIp = isLanIp(ipToLookup)
        if (isLanIp == null || isLanIp) {
            // if the ip is LAN IPv4 or IPv6, skip download
            Logger.vv(LOG_TAG_DOWNLOAD, "$TAG; lan-ip ($ipToLookup), skip download")
            return
        }

        // Deduplicate: if another coroutine is already fetching this IP, bail out.
        if (!inFlightIps.add(ipToLookup)) {
            Logger.vv(LOG_TAG_DOWNLOAD, "$TAG; already in-flight, skip download for $ipToLookup")
            return
        }

        try {
            // a broken/closed DB must never crash the VPN
            val ipInfo = try {
                db.getIpInfo(ipToLookup)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_DOWNLOAD, "$TAG; ip-info db read failed: ${e.message}")
                return
            }
            if (ipInfo != null && !isStale(ipInfo)) {
                Logger.vv(LOG_TAG_DOWNLOAD, "$TAG; already available, skip download")
                return
            }

            Logger.vv(LOG_TAG_DOWNLOAD, "$TAG; not present or stale, proceed download...")
            // Semaphore limits the total number of concurrent HTTP downloads so that
            // OkHttp's dispatcher cannot spin up unbounded threads from rapid socket-close events.
            downloadSemaphore.withPermit {
                val downloadSuccessful = performIpInfoDownload(ipToLookup)
                Logger.d(LOG_TAG_DOWNLOAD, "$TAG; download complete, success? $downloadSuccessful")
            }
        } finally {
            inFlightIps.remove(ipToLookup)
        }
    }

    private fun isLanIp(ipAddress: String): Boolean? {
        try {
            val ip = IPAddressString(ipAddress).address ?: return null

            return ip.isLoopback || ip.isLocal || ip.isAnyLocal || UNSPECIFIED_IP_IPV4.equals(ip) || UNSPECIFIED_IP_IPV6.equals(ip)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_VPN, "err in isLanIp ${e.message}", e)
        }
        return null
    }


    private suspend fun performIpInfoDownload(ipToLookup: String): Boolean {

        if (System.currentTimeMillis() < retryAfterTimestamp) {
            val remainingTime = retryAfterTimestamp - System.currentTimeMillis()
            Logger.i(LOG_TAG_DOWNLOAD, "$TAG; too many req, no attempt to download for $remainingTime")
            return false
        }

        // Reuse cached OkHttpClient and Retrofit instances rather than creating new
        // ones (and their thread pools) on every call. A fresh client per call was
        // the root cause of pthread OOM errors.
        val isRinRActive = persistentState.routeRethinkInRethink
        val httpClient = getOrCreateHttpClient(isRinRActive)
        val retrofitInstance = getOrCreateRetrofit(httpClient, isRinRActive)

        val ipInfoDownloadApi = retrofitInstance.create(IIpInfoDownload::class.java)

        return try {
            val downloadResponse = ipInfoDownloadApi.downloadIpInfo(ipToLookup)
            // in case if the response error is 429 do not send requests for next 5 minutes
            // if the response is 429 for second time, then exponentially increase the break time
            if (downloadResponse == null) {
                Logger.i(LOG_TAG_DOWNLOAD, "$TAG; download failed: response is null")
                return false
            }

            if (downloadResponse.isSuccessful) {
                val jsonResponse = downloadResponse.body()
                if (jsonResponse == null) {
                    Logger.i(LOG_TAG_DOWNLOAD, "$TAG; download failed: response body is null")
                    return false
                }
                val ipInfo = parseIpInfoFromJson(jsonResponse, ipToLookup)
                if (ipInfo == null) {
                    Logger.i(LOG_TAG_DOWNLOAD, "$TAG; download failed: ip is null")
                    return false
                }
                db.insertReplaceAsync(ipInfo)
                Logger.i(LOG_TAG_DOWNLOAD, "$TAG; download successful: $jsonResponse")
                true
            } else {
                if (downloadResponse.code() == HTTP_TOO_MANY_REQUEST_CODE) {
                    Logger.i(LOG_TAG_DOWNLOAD, "$TAG; download failed: ${downloadResponse.code()} ${downloadResponse.message()}")
                    var coolDownPeriodMillis: Long = COOL_DOWN_PERIOD_MILLIS
                    if (retryAttemptCount > 1) {
                        Logger.i(LOG_TAG_DOWNLOAD, "$TAG; download failed: too many attempts")
                        // increase the break time exponentially
                        coolDownPeriodMillis = (2.0.pow(retryAttemptCount.toDouble()) * SECONDS_PER_MINUTE * MILLIS_PER_SECOND).toLong()
                    }
                    retryAfterTimestamp = System.currentTimeMillis() + coolDownPeriodMillis
                    retryAttemptCount++
                }

                Logger.i(LOG_TAG_DOWNLOAD, "$TAG; download failed: ${downloadResponse.code()} ${downloadResponse.message()}")
                false
            }
        } catch (e: Exception) {
            Logger.i(LOG_TAG_DOWNLOAD, "$TAG; err while download: ${e.localizedMessage}")
            false
        }
    }

    suspend fun getIpInfo(ip: String): IpInfo? {
        if (!persistentState.downloadIpInfo) return null

        val isLanIp = isLanIp(ip)
        if (isLanIp == null || isLanIp) return null

        // a broken/closed DB must never crash
        val existing = try {
            db.getIpInfo(ip)
        } catch (e: Exception) {
            Logger.w(LOG_TAG_DOWNLOAD, "$TAG; ip-info db read failed: ${e.message}")
            return null
        }
        if (existing != null) {
            if (isStale(existing) && !inFlightIps.contains(ip)) {
                refreshScope.launch { fetchIpInfoIfRequired(ip) }
            }
            return existing
        }

        fetchIpInfoIfRequired(ip)
        return null
    }

    private fun parseIpInfoFromJson(ipInfoJson: JsonObject, ipToLookup: String): IpInfo? {
        try {
            val ipInfoJsonString = ipInfoJson.toString()
            val ipInfo = Gson().fromJson(ipInfoJsonString, IpInfo::class.java) ?: return null
            ipInfo.ip = ipToLookup
            ipInfo.createdTs = System.currentTimeMillis()
            return ipInfo
        } catch (e: JsonSyntaxException) {
            Logger.w(LOG_TAG_DOWNLOAD, "$TAG; err parsing ip info: ${e.message}")
        } catch (e: Exception) {
            Logger.w(LOG_TAG_DOWNLOAD, "$TAG; err parsing ip info: ${e.message}")
        }
        return null
    }
}
