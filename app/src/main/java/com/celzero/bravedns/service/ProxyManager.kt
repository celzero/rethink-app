/*
 * Copyright 2023 RethinkDNS and its authors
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

import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_PROXY
import com.celzero.bravedns.database.AppInfo
import com.celzero.bravedns.database.ProxyAppMappingRepository
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.database.ProxyApplicationMapping
import com.celzero.bravedns.util.UIUtils.getRelativeTimeSpan
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.RouterStats
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object ProxyManager : KoinComponent {

    private val db: ProxyAppMappingRepository by inject()
    private val appConfig: AppConfig by inject()

    const val ID_ORBOT_BASE = "ORBOT"
    const val ID_ORBOT_HTTP = "ORBOT_HTTP"
    const val ID_WG_BASE = "wg"
    const val ID_TCP_BASE = "TCP"
    const val ID_S5_BASE = "S5"
    const val ID_HTTP_BASE = "HTTP"
    const val ID_NONE = "SYSTEM" // no proxy
    val ID_RPN_WIN get() = Backend.RpnWin // rpn win proxy

    const val TCP_PROXY_NAME = "Rethink-Proxy"
    const val ORBOT_PROXY_NAME = "Orbot"

    // we are using ProxyAppMapTuple instead of ProxyApplicationMapping for the pamSet as the equals
    // and hash method implementation is overridden and cannot be used for the pamSet
    data class ProxyAppMapTuple(val uid: Int, val packageName: String, val proxyId: String)

    // Proxy mode values
    private const val PROXY_MODE_SOCKS5 = 0
    private const val PROXY_MODE_HTTP = 1
    private const val PROXY_MODE_ORBOT_SOCKS5 = 2
    private const val PROXY_MODE_ORBOT_HTTP = 3

    // TODO: consider adding other proxy modes (e.g, Wireguard, Rethink, etc.)
    enum class ProxyMode(val value: Int) {
        SOCKS5(PROXY_MODE_SOCKS5),
        HTTP(PROXY_MODE_HTTP),
        ORBOT_SOCKS5(PROXY_MODE_ORBOT_SOCKS5),
        ORBOT_HTTP(PROXY_MODE_ORBOT_HTTP);

        companion object {
            fun get(v: Int?): ProxyMode? {
                if (v == null) return null
                return when (v) {
                    SOCKS5.value -> SOCKS5
                    HTTP.value -> HTTP
                    ORBOT_SOCKS5.value -> ORBOT_SOCKS5
                    ORBOT_HTTP.value -> ORBOT_HTTP
                    else -> null
                }
            }
        }

        fun isCustomSocks5(): Boolean {
            return this == SOCKS5
        }

        fun isCustomHttp(): Boolean {
            return this == HTTP
        }

        fun isOrbotSocks5(): Boolean {
            return this == ORBOT_SOCKS5
        }

        fun isOrbotHttp(): Boolean {
            return this == ORBOT_HTTP
        }
    }

    @Volatile private var pamSet: Set<ProxyAppMapTuple> = emptySet()
    @Volatile private var proxyNamesMap: Map<String, String> = emptyMap()

    // mutex protecting all proxy-app mapping mutations and refresh maintenance from
    // concurrent updates
    private val pamMutex = Mutex()

    // pamSet is only a cache of the ProxyApplicationMapping table. It used to be filled only by
    // RefreshDatabase (vpn start, periodic job), so with the vpn off it could be empty: screens
    // showed no apps, the exclusive-owner check passed, and removals never reached the db.
    @Volatile private var loaded = false

    suspend fun load(): Int {
        pamMutex.withLock { return loadLocked() }
    }

    // loads the cache once per process; call before reading it from ui
    fun isLoaded(): Boolean = loaded

    suspend fun ensureLoaded() {
        if (loaded) return
        pamMutex.withLock { ensureLoadedLocked() }
    }

    private suspend fun ensureLoadedLocked() {
        if (!loaded) loadLocked()
    }

    private suspend fun loadLocked(): Int {
        var a = db.getApps()
        if (a.any { it.proxyId == Backend.RpnWin }) {
            db.migrateProxyId(Backend.RpnWin, Backend.RpnWin + RpnProxyManager.AUTO_SERVER_ID)
            a = db.getApps()
        }
        val cfg = runCatching { getKoin().getOrNull<AppConfig>() }.getOrNull()
        if (cfg != null && a.any { it.proxyId == ID_S5_BASE }) {
            val s5Id = runCatching { cfg.getSocks5ProxyDetails()?.id }.getOrNull()
            if (s5Id != null && s5Id > 0) {
                db.migrateProxyId(ID_S5_BASE, s5ProxyId(s5Id))
                a = db.getApps()
            }
        }
        if (cfg != null && a.any { it.proxyId == ID_HTTP_BASE }) {
            val httpId = runCatching { cfg.getHttpProxyDetails()?.id }.getOrNull()
            if (httpId != null && httpId > 0) {
                db.migrateProxyId(ID_HTTP_BASE, httpProxyId(httpId))
                a = db.getApps()
            }
        }
        val entries = a.mapTo(HashSet()) { ProxyAppMapTuple(it.uid, it.packageName, it.proxyId) }
        val names = HashMap<String, String>()
        a.forEach {
            if (it.proxyId.isNotEmpty() && it.proxyName.isNotBlank()) {
                names[it.proxyId] = it.proxyName
            }
        }
        pamSet = entries
        proxyNamesMap = names
        loaded = true
        return a.size
    }

    fun getProxyIdForApp(uid: Int): List<String> {
        val pids =
            pamSet
                .filter { it.uid == uid }
                .map { it.proxyId.takeUnless { it.isBlank() } ?: ID_NONE }
                .distinct()
                .ifEmpty { listOf(ID_NONE) }
        return pids
    }

    fun s5ProxyId(endpointId: Int): String = "$ID_S5_BASE$endpointId"

    fun httpProxyId(endpointId: Int): String = "$ID_HTTP_BASE$endpointId"

    fun customProxyId(mode: Int, endpointId: Int): String =
        if (mode == ProxyMode.HTTP.value) httpProxyId(endpointId) else s5ProxyId(endpointId)

    fun isS5ProxyId(pid: String): Boolean {
        return pid == ID_S5_BASE ||
            (pid.startsWith(ID_S5_BASE) && pid.removePrefix(ID_S5_BASE).toIntOrNull() != null)
    }

    fun isHttpProxyId(pid: String): Boolean {
        return pid == ID_HTTP_BASE ||
            (pid.startsWith(ID_HTTP_BASE) && pid.removePrefix(ID_HTTP_BASE).toIntOrNull() != null)
    }

    fun isAppRoutedViaSocks5(uid: Int): Boolean {
        return pamSet.any { it.uid == uid && it.proxyId == ID_S5_BASE }
    }

    fun isAppRoutedViaSocks5Profile(uid: Int, endpointId: Int): Boolean {
        val pid = s5ProxyId(endpointId)
        return pamSet.any { it.uid == uid && (it.proxyId == pid || it.proxyId == ID_S5_BASE) }
    }

    fun isAppRoutedViaHttp(uid: Int): Boolean {
        return pamSet.any { it.uid == uid && it.proxyId == ID_HTTP_BASE }
    }

    fun isAppRoutedViaHttpProfile(uid: Int, endpointId: Int): Boolean {
        val pid = httpProxyId(endpointId)
        return pamSet.any { it.uid == uid && (it.proxyId == pid || it.proxyId == ID_HTTP_BASE) }
    }

    fun isAppRoutedViaOrbot(uid: Int): Boolean {
        return pamSet.any { it.uid == uid && it.proxyId == ID_ORBOT_BASE }
    }

    // user-facing name for a proxy id: wireguard config name, custom profile name, or proxy type
    fun proxyDisplayName(pid: String): String {
        if (pid == ID_S5_BASE) return AppConfig.ProxyType.SOCKS5.name
        if (pid == ID_HTTP_BASE) return AppConfig.ProxyType.HTTP.name
        if (isS5ProxyId(pid)) {
            val name = proxyNamesMap[pid]
            return if (!name.isNullOrBlank() && !name.equals(AppConfig.ProxyType.SOCKS5.name, true)) {
                "${AppConfig.ProxyType.SOCKS5.name} ($name)"
            } else {
                AppConfig.ProxyType.SOCKS5.name
            }
        }
        if (isHttpProxyId(pid)) {
            val name = proxyNamesMap[pid]
            return if (!name.isNullOrBlank() && !name.equals(AppConfig.ProxyType.HTTP.name, true)) {
                "${AppConfig.ProxyType.HTTP.name} ($name)"
            } else {
                AppConfig.ProxyType.HTTP.name
            }
        }
        if (pid == ID_ORBOT_BASE || pid == ID_ORBOT_HTTP) return ORBOT_PROXY_NAME
        if (WireguardManager.isWgProxyId(pid)) {
            val id = pid.removePrefix(ID_WG_BASE).toIntOrNull() ?: return pid
            return WireguardManager.getConfigFilesById(id)?.name ?: pid
        }
        return pid
    }

    suspend fun migrateCustomSocks5IfNeeded() {
        appConfig.migrateMultiProxyIfNeeded()
    }

    fun trackedApps(): MutableSet<FirewallManager.AppInfoTuple> {
        return pamSet.map { FirewallManager.AppInfoTuple(it.uid, it.packageName) }.toMutableSet()
    }

    // ensure the proxyId="" base row exists for (uid, packageName). base row is what makes an
    // app visible in the "All Apps" pager query (proxyId = :proxyId OR proxyId = '') even when the
    // app is not assigned to any specific proxy.
    // Caller must hold pamMutex (all call sites are within withLock blocks).
    private suspend fun ensureBaseRowLocked(
        uid: Int,
        packageName: String,
        appName: String,
        workingSet: MutableSet<ProxyAppMapTuple>
    ): Boolean {
        val baseTuple = ProxyAppMapTuple(uid, packageName, "")
        if (workingSet.contains(baseTuple)) return false
        val pam = ProxyApplicationMapping(uid, packageName, appName, "", true, "")
        db.insert(pam)
        workingSet.add(baseTuple)
        Logger.i(LOG_TAG_PROXY, "ensureBaseRow: created base row for $packageName ($uid)")
        return true
    }

    private suspend fun ensureBaseRow(uid: Int, packageName: String, appName: String) {
        val baseTuple = ProxyAppMapTuple(uid, packageName, "")
        if (pamSet.contains(baseTuple)) return
        val updated = HashSet(pamSet)
        if (ensureBaseRowLocked(uid, packageName, appName, updated)) {
            pamSet = updated
        }
    }

    suspend fun setProxyIdForAllApps(proxyId: String, proxyName: String) {
        if (!isValidProxyPrefix(proxyId)) {
            Logger.e(LOG_TAG_PROXY, "Invalid proxy id: $proxyId")
            return
        }
        pamMutex.withLock {
            ensureLoadedLocked()
            // FirewallManager is the source of truth for "all apps"; iterate it instead of the
            // proxy cache (trackedApps) so that apps missing from the proxy mapping are also
            // backfilled.
            val toAdd = FirewallManager.getAllApps()
            val updated = HashSet(pamSet)
            var modified = false
            try {
                toAdd.forEach { app ->
                    val ai = FirewallManager.getAppInfoByUidAndPackage(app.uid, app.packageName)
                        ?: return@forEach

                    if (ai.tombstoneTs > 0L) return@forEach // skip uninstalled/tombstoned
                    // concurrently removed; will be reconciled on next refresh
                    // make sure the app is visible in app-lists even if not assigned to a proxy
                    if (ensureBaseRowLocked(app.uid, app.packageName, ai.appName, updated)) {
                        modified = true
                    }
                    val tuple = ProxyAppMapTuple(app.uid, app.packageName, proxyId)
                    if (!updated.contains(tuple)) {
                        val pam =
                            ProxyApplicationMapping(app.uid, app.packageName, ai.appName, proxyName, true, proxyId)
                        db.insert(pam)
                        updated.add(tuple)
                        modified = true
                    }
                }
                if (proxyName.isNotBlank()) {
                    proxyNamesMap = proxyNamesMap + (proxyId to proxyName)
                }
            } finally {
                if (modified) {
                    pamSet = updated
                }
            }
        }
        Logger.i(LOG_TAG_PROXY, "added proxy $proxyId to all apps")
    }

    suspend fun updateProxyNameForProxyId(proxyId: String, proxyName: String) {
        pamMutex.withLock {
            proxyNamesMap =
                if (proxyName.isNotBlank()) {
                    proxyNamesMap + (proxyId to proxyName)
                } else {
                    proxyNamesMap - proxyId
                }
            db.updateProxyNameForProxyId(proxyId, proxyName)
        }
    }

    suspend fun setProxyIdForUnselectedApps(proxyId: String, proxyName: String) {
        if (!isValidProxyPrefix(proxyId)) {
            Logger.e(LOG_TAG_PROXY, "Invalid proxy id: $proxyId")
            return
        }
        pamMutex.withLock {
            ensureLoadedLocked()
            // "remaining apps" = apps not routed by ANY proxy yet. Apps already assigned to
            // another proxy must be skipped, otherwise this call inserts new rows into
            // ProxyApplicationMapping for apps that never opted into this proxy.
            val toAdd = FirewallManager.getAllApps()
            val updated = HashSet(pamSet)
            val proxiedApps =
                updated
                    .asSequence()
                    .filter { it.proxyId.isNotEmpty() }
                    .map { it.uid to it.packageName }
                    .toHashSet()
            var modified = false
            try {
                toAdd.forEach { app ->
                    val ai =
                        FirewallManager.getAppInfoByUidAndPackage(app.uid, app.packageName) ?: return@forEach
                    if (ai.tombstoneTs > 0L) return@forEach // skip uninstalled/tombstoned
                    val appKey = app.uid to app.packageName
                    if (appKey in proxiedApps) return@forEach
                    // ensure visibility even if the base row was lost
                    if (ensureBaseRowLocked(app.uid, app.packageName, ai.appName, updated)) {
                        modified = true
                    }
                    val tuple = ProxyAppMapTuple(app.uid, app.packageName, proxyId)
                    val pam = ProxyApplicationMapping(app.uid, app.packageName, ai.appName, proxyName, true, proxyId)
                    db.insert(pam)
                    updated.add(tuple)
                    proxiedApps.add(appKey)
                    modified = true
                }
                if (proxyName.isNotBlank()) {
                    proxyNamesMap = proxyNamesMap + (proxyId to proxyName)
                }
            } finally {
                if (modified) {
                    pamSet = updated
                }
            }
        }
        Logger.i(LOG_TAG_PROXY, "added proxy $proxyId to unselected apps")
    }

    suspend fun setNoProxyForAllAppsForProxy(proxyId: String) {
        pamMutex.withLock {
            ensureLoadedLocked()
            proxyNamesMap = proxyNamesMap - proxyId
            // remove only this proxyId from every app
            val toRemove = pamSet.filter { it.proxyId == proxyId }.toSet()
            if (toRemove.isEmpty()) return@withLock
            pamSet = pamSet - toRemove
            // delete only the rows for this proxy from DB
            toRemove.forEach {
                db.deleteMapping(it.uid, it.packageName, it.proxyId)
            }
        }
        Logger.i(LOG_TAG_PROXY, "removed proxy $proxyId from all apps")
    }

    suspend fun removeProxyId(proxyId: String) {
        // alias to removing this proxy mapping from all apps
        setNoProxyForAllAppsForProxy(proxyId)
    }

    suspend fun getAppsCountForProxy(proxyId: String): Int {
        // return the count of apps that are part of the proxy
        return pamSet.count { it.proxyId == proxyId }
    }

    suspend fun deleteApps(m: Collection<FirewallManager.AppInfoTuple>) {
        pamMutex.withLock {
            ensureLoadedLocked()
            m.forEach { deleteAppLocked(it.uid, it.packageName) }
        }
    }

    suspend fun addApps(m: Collection<AppInfo?>) {
        pamMutex.withLock {
            ensureLoadedLocked()
            m.forEach { addNewAppLocked(it) }
        }
    }

    suspend fun updateApps(m: Collection<FirewallManager.AppInfoTuple>) {
        pamMutex.withLock {
            ensureLoadedLocked()
            m.forEach {
                val newInfo = FirewallManager.getAppInfoByPackage(it.packageName) ?: return@forEach
                if (newInfo.uid == it.uid) return@forEach // no change in uid

                updateAppLocked(newInfo.uid, it.packageName)
            }
        }
    }

    suspend fun updateApp(uid: Int, packageName: String) {
        pamMutex.withLock {
            ensureLoadedLocked()
            updateAppLocked(uid, packageName)
        }
    }

    private suspend fun updateAppLocked(uid: Int, packageName: String) {
        // filter only entries with a different uid; these are the stale ones
        val m = pamSet.filter { it.packageName == packageName && it.uid != uid }.toSet()
        if (m.isEmpty()) {
            // either already up-to-date or no entries at all
            if (pamSet.any { it.packageName == packageName }) {
                return
            }
            // No mapping exists for this package (the proxyId="" base row was lost).
            val ai = FirewallManager.getAppInfoByUidAndPackage(uid, packageName)
            if (ai == null) {
                Logger.w(LOG_TAG_PROXY, "updateApp: no map and no fw app for $packageName ($uid); skip")
                return
            }
            Logger.w(LOG_TAG_PROXY, "updateApp: map not found for $packageName; creating base row for uid=$uid")
            ensureBaseRow(uid, packageName, ai.appName)
            return
        }

        val oldUid = m.first().uid

        m.forEach { entry ->
            if (pamSet.any { it.uid == uid && it.packageName == packageName && it.proxyId == entry.proxyId && it != entry }) {
                db.deleteMapping(uid, packageName, entry.proxyId)
            }
        }

        db.updateUidForApp(oldUid, uid, packageName)

        val newTuples = m.map { ProxyAppMapTuple(uid, packageName, it.proxyId) }.toSet()
        pamSet = (pamSet - m) + newTuples

        Logger.i(LOG_TAG_PROXY, "updateApp: uid=$uid pkg=$packageName")
    }

    suspend fun addNewApp(appInfo: AppInfo?, proxyId: String = "", proxyName: String = "") {
        pamMutex.withLock {
            ensureLoadedLocked()
            addNewAppLocked(appInfo, proxyId, proxyName)
        }
    }

    private suspend fun addNewAppLocked(appInfo: AppInfo?, proxyId: String = "", proxyName: String = "") {
        if (appInfo == null) {
            Logger.e(LOG_TAG_PROXY, "AppInfo is null, cannot add to proxy")
            return
        }
        if (pamSet.any { it.uid == appInfo.uid && it.packageName == appInfo.packageName && it.proxyId == proxyId }) {
            Logger.i(LOG_TAG_PROXY, "App already exists in proxy mapping with proxyId=$proxyId: ${appInfo.appName}")
            return
        }
        val pam =
            ProxyApplicationMapping(
                appInfo.uid,
                appInfo.packageName,
                appInfo.appName,
                proxyName,
                true,
                proxyId
            )
        val pamTuple = ProxyAppMapTuple(appInfo.uid, appInfo.packageName, proxyId)
        pamSet = pamSet + pamTuple
        if (proxyId.isNotEmpty() && proxyName.isNotBlank()) {
            proxyNamesMap = proxyNamesMap + (proxyId to proxyName)
        }
        db.insert(pam)
        Logger.i(LOG_TAG_PROXY, "Adding app for mapping: ${pam.appName}, ${pam.uid}")
    }

    private fun deleteFromCache(uid: Int, packageName: String) {
        val toRemove = pamSet.filter { it.uid == uid && it.packageName == packageName }.toSet()
        if (toRemove.isNotEmpty()) {
            pamSet = pamSet - toRemove
        }
    }

    suspend fun deleteApp(uid: Int, packageName: String) {
        pamMutex.withLock {
            ensureLoadedLocked()
            deleteAppLocked(uid, packageName)
        }
    }

    // Caller must hold pamMutex.
    private suspend fun deleteAppLocked(uid: Int, packageName: String) {
        deleteFromCache(uid, packageName)
        db.deleteApp(uid, packageName)
        Logger.i(LOG_TAG_PROXY, "deleting app for mapping: $uid, $packageName")
    }

    suspend fun deleteAppIfNeeded(uid: Int, packageName: String) {
        pamMutex.withLock {
            ensureLoadedLocked()
            val fm = FirewallManager.getAppInfoByPackage(packageName)
            // if there is no app info for the package, then delete the app from the mapping
            if (fm == null) {
                deleteAppLocked(uid, packageName)
                return@withLock
            } else {
                // the app can be tombstoned, so do not delete the app from the mapping
                Logger.i(LOG_TAG_PROXY, "deleteAppIfNeeded: app($uid, $packageName) is available in firewall manager, not deleting, tombstone: ${fm.tombstoneTs}")
            }
        }
    }

    suspend fun deleteAppByPkgName(packageName: String) {
        pamMutex.withLock {
            ensureLoadedLocked()
            val toRemove = pamSet.filter { it.packageName == packageName }.toSet()
            if (toRemove.isEmpty()) {
                Logger.i(LOG_TAG_PROXY, "deleteAppByPkgName: app not found in proxy mapping: $packageName")
                return@withLock
            }
            pamSet = pamSet - toRemove
            // delete the app from the database
            db.deleteAppByPkgName(packageName)
            Logger.i(LOG_TAG_PROXY, "deleting app for mapping by package name: $packageName")
        }
    }

    suspend fun clear() {
        pamMutex.withLock {
            pamSet = emptySet()
            proxyNamesMap = emptyMap()
            db.deleteAll()
            Logger.d(LOG_TAG_PROXY, "deleting all apps for mapping")
        }
    }

    suspend fun tombstoneApp(oldUid: Int) {
        pamMutex.withLock {
            ensureLoadedLocked()
            val newUid = if (oldUid > 0) -1 * oldUid else oldUid
            if (newUid == oldUid) {
                Logger.w(LOG_TAG_PROXY, "no change in uid, not tombstoning: $oldUid")
                return@withLock
            }
            val entries = pamSet.filter { it.uid == oldUid }
            try {
                entries.forEach { tuple ->
                    db.deleteMapping(newUid, tuple.packageName, tuple.proxyId)
                }
                db.tombstoneApp(oldUid, newUid)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_PROXY, "tombstoneApp failed for oldUid=$oldUid; reloading cache", e)
                loadLocked()
                return@withLock
            }
            loadLocked()
            Logger.i(LOG_TAG_PROXY, "tombstoning app for mapping: $oldUid, $newUid, entries: ${entries.size}")
        }
    }

    fun isAnyAppSelected(proxyId: String): Boolean {
        return pamSet.any { it.proxyId == proxyId }
    }

    private fun isValidProxyPrefix(pid: String): Boolean {
        if (pid == ID_NONE || pid == "") return false
        return pid.startsWith(ID_ORBOT_BASE) ||
            pid.startsWith(ID_WG_BASE) ||
            pid.startsWith(ID_TCP_BASE) ||
            pid.startsWith(ID_S5_BASE) ||
            pid.startsWith(ID_HTTP_BASE) ||
            pid.startsWith(ID_RPN_WIN)
    }

    fun getAppCountForProxy(proxyId: String): Int {
        return pamSet.count { it.proxyId == proxyId }
    }

    fun isNotLocalAndRpnProxy(ipnProxyId: String): Boolean {
        if (ipnProxyId.isEmpty()) return false
        // check if the proxy id is not the base, block, exit, auto or ingress
        // all these are special cases and should not be considered as proxied traffic
        return ipnProxyId != Backend.Base &&
            ipnProxyId != Backend.Block &&
            ipnProxyId != Backend.Exit &&
            ipnProxyId != Backend.Auto &&
            ipnProxyId != Backend.Ingress &&
            !ipnProxyId.startsWith(Backend.RPN)
    }

    fun isLocalProxy(pid: String): Boolean {
        val id =
            if (pid.startsWith(Backend.CT)) pid.substringAfter(Backend.CT) else pid
        return id == Backend.Base || id == Backend.Block || id == Backend.Exit || id == Backend.Auto || id == Backend.Ingress
    }

    fun isAnyUserSetProxy(proxyId: String): Boolean {
        val pid =
            if (proxyId.startsWith(Backend.CT)) proxyId.substringAfter(Backend.CT) else proxyId

        return pid.startsWith(ID_WG_BASE) ||
                pid.startsWith(ID_ORBOT_BASE) ||
                pid.startsWith(ID_S5_BASE) ||
                pid.startsWith(ID_HTTP_BASE) ||
                pid.startsWith(Backend.RpnWin)
    }

    fun isRpnProxy(ipnProxyId: String): Boolean {
        if (ipnProxyId.isEmpty()) return false

        val pid = if (ipnProxyId.startsWith(Backend.CT)) ipnProxyId.substringAfter(Backend.CT) else ipnProxyId
        // check if the proxy id is not the base, block, exit, auto or ingress
        // all these are special cases and should not be considered as proxied traffic
        return pid.startsWith(Backend.RpnWin) || pid == Backend.Auto
    }

    data class ProxyStats(val routerStats: RouterStats?, val ip4: Boolean?, val ip6: Boolean?, val addr: String?)
    suspend fun stats(): String {
        val sb = StringBuilder()
        val proxies = buildList {
            add(Backend.Exit)
            add(Backend.Base)

            if (appConfig.isOrbotProxyEnabled()) {
                add(ID_ORBOT_BASE)
                if (AppConfig.ProxyType.of(appConfig.getOrbotProxyType()).isProxyTypeHttpSocks5()) {
                    add(ID_ORBOT_HTTP)
                }
            }
            if (appConfig.isCustomHttpProxyEnabled()) add(ID_HTTP_BASE)
            if (appConfig.isCustomSocks5Enabled()) add(ID_S5_BASE)
        }
        proxies.forEach {
            sb.append("$it\n")
            val stats = VpnController.getLocalProxyStatsById(it)
            val routerStats = stats?.routerStats
            sb.append("   ip4: ${stats?.ip4}\n")
            sb.append("   ip6: ${stats?.ip6}\n")
            sb.append("   since: ${getRelativeTimeSpan(routerStats?.since)}\n")
            sb.append("   addr: ${stats?.addr ?: "N/A"}\n\n")
        }

        val s5Id = runCatching { appConfig.getSocks5ProxyDetails()?.id }.getOrNull()
        val httpId = runCatching { appConfig.getHttpProxyDetails()?.id }.getOrNull()
        val s5Count = s5Id?.takeIf { it > 0 }?.let { getAppCountForProxy(s5ProxyId(it)) }
            ?: getAppCountForProxy(ID_S5_BASE)
        val httpCount = httpId?.takeIf { it > 0 }?.let { getAppCountForProxy(httpProxyId(it)) }
            ?: getAppCountForProxy(ID_HTTP_BASE)
        sb.append("apps: ${pamSet.size}\n")
        sb.append("socks5 apps: $s5Count\n")
        sb.append("http apps: $httpCount\n")
        sb.append("orbot apps: ${getAppCountForProxy(ID_ORBOT_BASE)}\n")
        sb.append("added wg:${WireguardManager.getNumberOfMappings()}\n")
        sb.append("active wgs: ${WireguardManager.getActiveWgCount()}\n")
        sb.append("isOneWgActive: ${WireguardManager.oneWireGuardEnabled()}\n")

        return sb.toString()
    }

    fun getProxyIdsForApp(uid: Int): Set<String> {
        return pamSet.filter { it.uid == uid && it.proxyId.isNotEmpty() }
            .map { it.proxyId }
            .toSet()
    }

    fun getProxyIdsForApp(uid: Int, packageName: String): Set<String> {
        return pamSet.filter { it.uid == uid && it.packageName == packageName && it.proxyId.isNotEmpty() }
            .map { it.proxyId }
            .toSet()
    }

    // returns false if the proxy id is invalid
    suspend fun addProxyToApp(uid: Int, packageName: String, proxyId: String, proxyName: String): Boolean {
        if (!isValidProxyPrefix(proxyId)) {
            Logger.e(LOG_TAG_PROXY, "cannot add invalid proxy id: $proxyId")
            return false
        }
        pamMutex.withLock {
            ensureLoadedLocked()
            val tuple = ProxyAppMapTuple(uid, packageName, proxyId)
            if (pamSet.contains(tuple)) return true
            pamSet = pamSet + tuple
            if (proxyName.isNotBlank()) {
                proxyNamesMap = proxyNamesMap + (proxyId to proxyName)
            }
            val appName = FirewallManager.getAppInfoByPackage(packageName)?.appName.orEmpty()
            val pam = ProxyApplicationMapping(uid, packageName, appName, proxyName, true, proxyId)
            db.insert(pam)
            return true
        }
    }

    suspend fun removeProxyFromApp(uid: Int, packageName: String, proxyId: String) {
        pamMutex.withLock {
            ensureLoadedLocked()
            val toRemove =
                pamSet.filter { it.uid == uid && it.packageName == packageName && it.proxyId == proxyId }.toSet()
            if (toRemove.isEmpty()) return@withLock
            pamSet = pamSet - toRemove
            db.deleteMapping(uid, packageName, proxyId)
        }
    }
}
