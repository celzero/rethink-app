/*
 * Copyright 2021 RethinkDNS and its authors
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

import android.content.Context
import androidx.core.net.toUri
import com.celzero.bravedns.BuildConfig
import com.celzero.bravedns.R
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Daemons
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_OKHTTP
import com.celzero.bravedns.util.SupportDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import org.koin.core.context.GlobalContext
import retrofit2.Invocation
import retrofit2.Retrofit
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.enums.enumEntries

class RetrofitManager {

    companion object {
        private const val CONNECT_TIMEOUT_MINUTES = 1L
        private const val READ_TIMEOUT_MINUTES = 20L
        private const val WRITE_TIMEOUT_MINUTES = 5L

        enum class OkHttpDnsType {
            DEFAULT,
            CLOUDFLARE,
            GOOGLE,
            SYSTEM_DNS,
            FALLBACK_DNS
        }

        // Single-thread dispatcher dedicated to fire-and-forget log I/O so that
        // log writes never block OkHttp's network threads.
        private val logScope = CoroutineScope(Daemons.make("RayIdLogger"))

        /**
         * Compile-time constant User-Agent identifying app-originated requests.
         * Usable directly inside Retrofit @Headers annotations
         */
        const val USER_AGENT: String = "rethink-app/${BuildConfig.VERSION_NAME}"

        /** Captures Cloudflare's cf-ray header for request tracing. */
        val rayIdInterceptor = Interceptor { chain ->
            val request = chain.request()
            val reqTime = System.currentTimeMillis()
            val isBillingApiCall = isBillingApiCall(request)

            // Log request line asynchronously
            logScope.launch {
                val ts = SupportDiagnostics.formatTs(reqTime)
                val msg = "$ts --> ${request.method} ${request.url}"
                Logger.d(LOG_OKHTTP, msg)
                if (isBillingApiCall) Logger.wireLog(msg)
            }

            val response = chain.proceed(request)
            val respTime = System.currentTimeMillis()

            try {
                val cfRay = response.header("cf-ray")

                logScope.launch {
                    val ts = SupportDiagnostics.formatTs(respTime)
                    val prefix = "$ts <-- ${response.code} ${request.method} ${request.url}"
                    val msg = if (cfRay != null) "$prefix | cf-ray: $cfRay" else "$prefix | no-ray"
                    Logger.d(LOG_OKHTTP, msg)
                    if (isBillingApiCall) Logger.wireLog(msg)
                }
            } catch (e: Exception) {
                Logger.e(LOG_OKHTTP, "err extracting ray-id from response: ${e.message}", e)
            }
            response
        }

        private fun isBillingApiCall(request: okhttp3.Request): Boolean {
            val service = request.tag(Invocation::class.java)?.method()?.declaringClass
            return service == IBillingServerApi::class.java ||
                service == IBillingServerApiTest::class.java
        }

        fun getBlocklistBaseBuilder(isRinRActive: Boolean): Retrofit.Builder {
            return Retrofit.Builder()
                .baseUrl(Constants.DOWNLOAD_BASE_URL)
                .client(okHttpClient(isRinRActive))
        }

        fun getRpnBaseBuilder(isRinRActive: Boolean): Retrofit.Builder {
            return Retrofit.Builder()
                .baseUrl(Constants.RPN_BASE_URL)
                .client(okHttpClient(isRinRActive))
        }

        fun getIpInfoBaseBuilder(isRinRActive: Boolean): Retrofit.Builder {
            return Retrofit.Builder()
                .baseUrl(Constants.IP_INFO_BASE_URL)
                .client(okHttpClient(isRinRActive))
        }

        private val sharedBaseClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(CONNECT_TIMEOUT_MINUTES, TimeUnit.MINUTES)
                .readTimeout(READ_TIMEOUT_MINUTES, TimeUnit.MINUTES)
                .writeTimeout(WRITE_TIMEOUT_MINUTES, TimeUnit.MINUTES)
                .retryOnConnectionFailure(true)
                // Never consult ProxySelector.getDefault(): when a device-wide HTTP proxy is set
                // without a port (Settings.Global.HTTP_PROXY), the platform populates
                // http(s).proxyPort with -1 and DefaultProxySelector.select() throws
                // IllegalArgumentException("port out of range:-1") inside OkHttp's RouteSelector.
                // Pinning NO_PROXY bypasses the selector entirely (see RethinkGlideModule).
                .proxy(Proxy.NO_PROXY)
                // Always active: captures cf-ray header; never logs
                // request headers (cid / did / sessionToken stay out of logs).
                .addInterceptor(rayIdInterceptor)
                .build()
        }

        private val sharedClientWithCustomDns: OkHttpClient by lazy {
            val b = sharedBaseClient.newBuilder()
            // Share Dispatcher and ConnectionPool with sharedBaseClient while overriding DNS
            // when RinR is inactive.
            customDns(sharedBaseClient)?.let { b.dns(it) }
            b.build()
        }

        fun okHttpClient(isRinRActive: Boolean): OkHttpClient {
            return if (isRinRActive) sharedBaseClient else sharedClientWithCustomDns
        }

        // Attempts DNS providers in priority order: Quad9 → Cloudflare → Google → System.
        // If a provider fails to construct or resolve, the next is tried transparently at runtime.
        private fun customDns(bootstrapClient: OkHttpClient): Dns? {
            val providers = mutableListOf<Dns>()
            enumEntries<OkHttpDnsType>().forEach {
                try {
                    val dns = when (it) {
                        OkHttpDnsType.DEFAULT -> DnsOverHttps.Builder()
                            .client(bootstrapClient)
                            .url("https://dns.quad9.net/dns-query".toHttpUrl())
                            .bootstrapDnsHosts(
                                getByIp("9.9.9.9"),
                                getByIp("149.112.112.112"),
                                getByIp("2620:fe::9"),
                                getByIp("2620:fe::fe")
                            )
                            .includeIPv6(true)
                            .build()
                        OkHttpDnsType.CLOUDFLARE -> DnsOverHttps.Builder()
                            .client(bootstrapClient)
                            .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
                            .bootstrapDnsHosts(
                                getByIp("1.1.1.1"),
                                getByIp("1.0.0.1"),
                                getByIp("2606:4700:4700::1111"),
                                getByIp("2606:4700:4700::1001")
                            )
                            .includeIPv6(true)
                            .build()
                        OkHttpDnsType.GOOGLE -> DnsOverHttps.Builder()
                            .client(bootstrapClient)
                            .url("https://dns.google/dns-query".toHttpUrl())
                            .bootstrapDnsHosts(
                                getByIp("8.8.8.8"),
                                getByIp("8.8.4.4"),
                                getByIp("2001:4860:4860:0:0:0:0:8888"),
                                getByIp("2001:4860:4860:0:0:0:0:8844")
                            )
                            .includeIPv6(true)
                            .build()
                        OkHttpDnsType.SYSTEM_DNS -> Dns.SYSTEM
                        OkHttpDnsType.FALLBACK_DNS -> null
                    }
                    dns?.let { providers.add(it) }
                } catch (e: Exception) {
                    Logger.crash(Logger.LOG_TAG_DOWNLOAD, "err; custom dns: ${e.message}", e)
                }
            }
            return if (providers.isEmpty()) null else FallbackDns(providers)
        }

        private fun getByIp(ip: String): InetAddress {
            return try {
                InetAddress.getByName(ip)
            } catch (e: Exception) {
                Logger.e(Logger.LOG_TAG_DOWNLOAD, "err while getting ip address: ${e.message}", e)
                throw e
            }
        }

        // The custom DNS resolver. For hosts with pinned IPs (dl/svc.rethinkdns.com from
        // R.array.urls / R.array.ips) those IPs are placed first in the returned list, ahead of
        // the provider-cascade result; OkHttp (with retryOnConnectionFailure(true)) connects to
        // the pinned IPs first and only falls back to the resolved addresses if a pinned IP fails
        // at the socket layer. For non-pinned hosts this behaves as a plain provider cascade.
        private class FallbackDns(private val providers: List<Dns>) : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val pinnedIps = pinnedHosts[hostname] ?: emptyList()
                for (provider in providers) {
                    try {
                        val result = provider.lookup(hostname)
                        if (result.isNotEmpty()) {
                            return pinnedIps + result
                        }
                    } catch (_: Exception) {
                    }
                }
                if (pinnedIps.isNotEmpty()) return pinnedIps
                throw UnknownHostException(
                    "All DNS providers failed for $hostname"
                )
            }
        }

        /**
         * Hostname -> pinned IP addresses, read once from R.array.urls / R.array.ips -- the same
         * table that backs GoVpnAdapter.getIpString. Matched by exact host so that, e.g.,
         * dl.rethinkdns.com does not collide with basic.rethinkdns.com. Empty when the table
         * cannot be read or Koin is not yet up (in which case OkHttp simply resolves normally).
         */
        private val pinnedHosts: Map<String, List<InetAddress>> by lazy { readPinnedHosts() }

        private fun readPinnedHosts(): Map<String, List<InetAddress>> {
            val ctx: Context = try {
                GlobalContext.get().get<Context>()
            } catch (e: Exception) {
                Logger.e(
                    Logger.LOG_TAG_DOWNLOAD,
                    "err; koin context unavailable, skip host pinning: ${e.message}",
                    e
                )
                return emptyMap()
            }
            val urls: Array<String>
            val ips: Array<String>
            try {
                urls = ctx.resources.getStringArray(R.array.urls)
                ips = ctx.resources.getStringArray(R.array.ips)
            } catch (e: Exception) {
                Logger.e(Logger.LOG_TAG_DOWNLOAD, "err; reading server table: ${e.message}", e)
                return emptyMap()
            }
            if (urls.size != ips.size) {
                // Mismatched arrays would misalign host<->IP; bail out rather than guess.
                Logger.e(
                    Logger.LOG_TAG_DOWNLOAD,
                    "err; urls (${urls.size}) / ips (${ips.size}) length mismatch; skip host pinning"
                )
                return emptyMap()
            }
            val out = mutableMapOf<String, List<InetAddress>>()
            for (i in urls.indices) {
                val host = urls[i].toUri().host ?: continue
                if (host.isEmpty() || out.containsKey(host)) continue
                // getByName does NOT perform a lookup for literal IP strings; it parses them
                // directly (same assumption the existing getByIp helper relies on). Skip any
                // malformed entry instead of failing the whole table.
                val parsed = ips[i].split(',').mapNotNull { token ->
                    val t = token.trim()
                    if (t.isEmpty()) return@mapNotNull null
                    try {
                        // If a literal IP address is supplied, only the validity of the address
                        // format is checked.
                        InetAddress.getByName(t)
                    } catch (_: Exception) {
                        null
                    }
                }
                if (parsed.isNotEmpty()) out[host] = parsed
            }
            return out
        }
    }
}
