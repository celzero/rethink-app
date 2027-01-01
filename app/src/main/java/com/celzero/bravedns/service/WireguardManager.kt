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

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_PROXY
import android.content.Context
import android.os.Build
import android.text.format.DateUtils
import androidx.annotation.VisibleForTesting
import androidx.room.withTransaction
import com.celzero.bravedns.backup.BackupHelper
import com.celzero.bravedns.backup.BackupHelper.Companion.TEMP_WG_DIR
import com.celzero.bravedns.backup.WgRestoreManifest
import com.celzero.bravedns.backup.WgRestorePolicy
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.data.SsidItem
import com.celzero.bravedns.database.AppDatabase
import com.celzero.bravedns.database.ProxyApplicationMapping
import com.celzero.bravedns.database.ProxyApplicationMappingDAO
import com.celzero.bravedns.database.WgConfigFiles
import com.celzero.bravedns.database.WgConfigFilesImmutable
import com.celzero.bravedns.database.WgConfigFilesRepository
import com.celzero.bravedns.database.WgHopMap
import com.celzero.bravedns.database.WgHopMapRepository
import com.celzero.bravedns.service.ProxyManager.ID_RPN_WIN
import com.celzero.bravedns.service.ProxyManager.ID_WG_BASE
import com.celzero.bravedns.util.Constants.Companion.WIREGUARD_FOLDER_NAME
import com.celzero.bravedns.util.UIUtils.getRelativeTimeSpan
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.wireguard.Config
import com.celzero.bravedns.wireguard.Peer
import com.celzero.bravedns.wireguard.WgHopManager
import com.celzero.bravedns.wireguard.WgInterface
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.RouterStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet

object WireguardManager : KoinComponent {

    private val db: WgConfigFilesRepository by inject()
    private val wgHopMapDb: WgHopMapRepository by inject()
    private val applicationContext: Context by inject()
    private val appConfig: AppConfig by inject()
    private val persistentState: PersistentState by inject()

    // 120 sec + 5 sec buffer
    const val WG_HANDSHAKE_TIMEOUT = 125 * DateUtils.SECOND_IN_MILLIS
    const val WG_UPTIME_THRESHOLD = 5 * DateUtils.SECOND_IN_MILLIS

    const val NOTIF_CHANNEL_ID_WIREGUARD_ALERTS = "WireGuard_Alerts"

    // contains db values of wg configs (db stores path of the config file)
    private var mappings: CopyOnWriteArraySet<WgConfigFilesImmutable> = CopyOnWriteArraySet()

    // contains parsed wg configs
    private val configs: CopyOnWriteArraySet<Config> = CopyOnWriteArraySet()

    // mutex for the migration so that concurrent load() calls
    // do not race while decrypting and overwriting the same files
    private val migrationMutex = Mutex()

    // mutex serializing restore reconciliation, load() pending-manifest checks, and mutations;
    // never reuse migrationMutex because load(forceRefresh = true) inside restore may acquire it
    private val restoreMutex = Mutex()

    internal suspend fun <T> withRestoreLock(block: suspend () -> T): T = restoreMutex.withLock {
        block()
    }
    // retrieve last added config id
    private var lastAddedConfigId = 0


    // invalid config id
    const val INVALID_CONF_ID = -1

    const val WARP_ID = 1
    const val WARP_NAME = "WARP"

    const val SEC_WARP_ID = 0
    const val SEC_WARP_NAME = "SEC_WARP"

    private val initJob: Job

    init {
        initJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                load(forceRefresh = false)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_PROXY, "err loading wg configs during init: ${e.message}")
            }
        }
    }

    @VisibleForTesting
    internal suspend fun awaitInit() {
        initJob.join()
    }

    private fun pendingManifestFile(): File =
        File(
            BackupHelper.getWgPreserveDir(applicationContext),
            BackupHelper.WG_RESTORE_MANIFEST_FILE
        )

    private suspend fun repopulateDbMappingsFromDb() {
        val dbLastId = db.getLastAddedConfigId()
        lastAddedConfigId = maxOf(lastAddedConfigId, dbLastId)
        val m = db.getWgConfigs().map { it.toImmutable() }
        configs.clear()
        mappings = CopyOnWriteArraySet(m)
    }

    suspend fun load(forceRefresh: Boolean): Int =
        loadInternal(forceRefresh = forceRefresh, checkPendingManifest = true)

    private suspend fun loadInternal(
        forceRefresh: Boolean,
        checkPendingManifest: Boolean
    ): Int = withContext(Dispatchers.IO) {
        // Skip loading while an unresolved restore manifest/state exists so mismatched live .conf files
        // and rolled-back DB rows are never paired together before performRestore() resolves state.
        if (checkPendingManifest) {
            val skipLoading = restoreMutex.withLock {
                // Never touch preserveDir or query _wg_restore_state while a DB swap is in progress.
                if (BackupHelper.isRestoreDbSwapInProgress) {
                    Logger.w(
                        LOG_TAG_PROXY,
                        "load: restore DB swap in progress; skipping .conf loading and preserveDir check"
                    )
                    return@withLock true
                }
                val preserveDir = BackupHelper.getWgPreserveDir(applicationContext)
                val manifestExists = pendingManifestFile().exists()
                val appDb = runCatching { getKoin().getOrNull<AppDatabase>() }.getOrNull()
                val phase = if (manifestExists || appDb != null) {
                    queryWgRestorePhase(appDb)
                } else {
                    WgRestorePhase.IDLE
                }
                if (manifestExists && phase == WgRestorePhase.IDLE) {
                    Logger.w(
                        LOG_TAG_PROXY,
                        "load: orphan ${BackupHelper.WG_RESTORE_MANIFEST_FILE} with $WG_RESTORE_STATE_TABLE phase IDLE; cleaning preserve dir and $TEMP_WG_DIR and continuing load"
                    )
                    deleteDirQuietly(preserveDir)
                    deleteDirQuietly(File(applicationContext.filesDir, TEMP_WG_DIR))
                    if (preserveDir.exists()) {
                        Logger.w(
                            LOG_TAG_PROXY,
                            "load: failed removing orphan preserve dir: ${preserveDir.path}"
                        )
                    }
                    return@withLock false
                }
                val restorePending =
                    phase == WgRestorePhase.PENDING ||
                        phase == WgRestorePhase.COMMITTED ||
                        (manifestExists && phase == WgRestorePhase.ERROR)
                if (restorePending) {
                    // Keep DB-backed ID counter and mappings initialized while restore is pending so
                    // addConfig()/addInterface() cannot collide with existing rows and lockdown checks
                    // in getAllPossibleConfigIdsForApp() remain enforced. Only skip reading/activating
                    // .conf files so mismatched files and DB rows are never paired prematurely.
                    repopulateDbMappingsFromDb()
                    Logger.w(
                        LOG_TAG_PROXY,
                        "load: restore phase $phase (manifest=$manifestExists); loaded ${mappings.size} mappings and skipped .conf loading until restore resolves"
                    )
                    true
                } else {
                    false
                }
            }
            if (skipLoading) {
                return@withContext configs.size
            }
        }

        // migration: old encrypted wg configs to plain text files.
        // must run before any config read so that the rest of this always uses plaintext files
        migrateEncryptedConfigsIfNeeded()

        if (!forceRefresh && configs.isNotEmpty()) {
            Logger.i(LOG_TAG_PROXY, "configs already loaded; returning...")
            return@withContext configs.size
        }
        // go through all files in the wireguard directory and load them
        // parse the files as those are now plain text
        // increment the id by 1, as the first config id is 0
        val dbLastId = db.getLastAddedConfigId()
        lastAddedConfigId = maxOf(lastAddedConfigId, dbLastId)
        val m = db.getWgConfigs().map { it.toImmutable() }
        mappings = CopyOnWriteArraySet(m)
        for (it in mappings) {
            var current = it
            val canonicalFile = File(getConfigFilePath(), getConfigFileName(it.id))
            val storedExists = it.configPath.isNotBlank() && File(it.configPath).exists()
            val path = if (!storedExists && it.configPath != canonicalFile.absolutePath && canonicalFile.exists()) {
                val rebased = it.copy(configPath = canonicalFile.absolutePath)
                mappings.remove(it)
                mappings.add(rebased)
                // Update only configPath so a concurrent disableConfig() is not overwritten
                // by stale isActive/oneWireGuard flags from the initial snapshot.
                db.updateConfigPath(rebased.id, canonicalFile.absolutePath)
                current = rebased
                canonicalFile.absolutePath
            } else {
                it.configPath
            }
            // Convert any remaining encrypted files (e.g., after a downgrade/upgrade cycle)
            // to plaintext before parsing. Missing or undecryptable files are marked inactive.
            if (!ensurePlaintextConfigFile(path)) {
                Logger.w(LOG_TAG_PROXY, "wg config missing or undecryptable: $path")
                if (current.isActive) {
                    val inactive = current.copy(isActive = false, oneWireGuard = false)
                    mappings.remove(current)
                    mappings.add(inactive)
                    db.disableConfig(current.id)
                    VpnController.removeWireGuardProxy(current.id)
                }
                continue
            }
            val config = try {
                val bytes = WireguardConfigFileManager.read(File(path))
                Config.parse(ByteArrayInputStream(bytes))
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "Config parse failure for wg config: $path", e)
                continue
            }
            if (config == null) {
                Logger.e(LOG_TAG_PROXY, "err loading wg config: $path, invalid config")
                // TODO: delete the warp config from the wireguard directory, now part of rpn proxy
                // below code should be removed post v055o
                if ((it.id == WARP_ID && it.name == WARP_NAME) || (it.id == SEC_WARP_ID && it.name == SEC_WARP_NAME)) {
                    if (checkPendingManifest) {
                        deleteConfig(it.id)
                    } else {
                        deleteConfigLocked(it.id)
                    }
                }
                continue
            }
            if (configs.none { i -> i.getId() == it.id }) {
                val c =
                    Config.Builder()
                        .setId(it.id)
                        .setName(it.name)
                        .setInterface(config.getInterface())
                        .addPeers(config.getPeers())
                        .build()
                Logger.d(LOG_TAG_PROXY, "read wg config: ${it.id}, ${it.name}")
                configs.add(c)
            }
        }
        // Recovery path above (and any other non-disableConfig deactivation) can leave the
        // persisted wireguard flag on with no config actually active; sync it to reality
        // so the proxy card and related UI do not report a WireGuard that is not running.
        if (mappings.none { it.isActive } && appConfig.isWireGuardEnabled()) {
            Logger.w(LOG_TAG_PROXY, "no active wg configs but wireguard enabled; resetting wg flag")
            appConfig.removeProxy(AppConfig.ProxyType.WIREGUARD, AppConfig.ProxyProvider.WIREGUARD)
        } else if (mappings.any { it.isActive } && !persistentState.wireguardEnabled) {
            appConfig.addProxy(AppConfig.ProxyType.WIREGUARD, AppConfig.ProxyProvider.WIREGUARD)
        }
        configs.size
    }

    /**
     * migration that converts encrypted wg config files created by older app versions into plain
     * text files. files already containing a valid Interface section are skipped,
     * completion is tracked by [PersistentState.wireguardPlainFileMigrationDone].
     * TODO: better way to find whether the file is encrypted other than reading like this
     * but adding this as it is one time thing
     *
     * if a file cannot be decrypted (keystore invalidated, corrupted keyset, etc.) the
     * config is marked inactive in the database and removed from the tunnel so the app
     * continues to work. The encrypted file is deleted to prevent repeated failures.
     */
    private suspend fun migrateEncryptedConfigsIfNeeded() {
        if (persistentState.wireguardPlainFileMigrationDone) {
            return
        }

        migrationMutex.withLock {
            // Double-check after acquiring the lock; another caller may have finished migration.
            if (persistentState.wireguardPlainFileMigrationDone) {
                return@withLock
            }

            Logger.i(LOG_TAG_PROXY, "migrate: starting encrypted wg config migration")
            val configs = db.getWgConfigs()
            var migratedCount = 0
            var failedCount = 0

            configs.forEach { entry ->
                val file = resolveConfigFile(entry.id, entry.configPath)
                if (!file.exists()) {
                    Logger.w(LOG_TAG_PROXY, "migrate: file missing for config ${entry.id}: ${entry.configPath}")
                    return@forEach
                }

                if (WireguardConfigFileManager.isPlaintextConfig(file)) {
                    Logger.v(LOG_TAG_PROXY, "migrate: config ${entry.id} is already plaintext")
                    return@forEach
                }

                try {
                    val bytes = EncryptedFileManager.readByteArray(applicationContext, file)
                    file.writeBytes(bytes)
                    migratedCount++
                    Logger.i(LOG_TAG_PROXY, "migrate: converted encrypted config ${entry.id} to plaintext")
                } catch (e: EncryptionException) {
                    failedCount++
                    Logger.e(LOG_TAG_PROXY, "migrate: failed to decrypt config ${entry.id}, marking inactive", e)
                    if (entry.isActive) {
                        db.disableConfig(entry.id)
                        VpnController.removeWireGuardProxy(entry.id)
                    }
                    // rmv the unreadable encrypted file so further loads will not retry it.
                    if (file.exists() && !file.delete()) {
                        Logger.w(LOG_TAG_PROXY, "migrate: could not delete unreadable file ${file.absolutePath}")
                    }
                } catch (e: Exception) {
                    failedCount++
                    Logger.e(LOG_TAG_PROXY, "migrate: unexpected error for config ${entry.id}, marking inactive", e)
                    if (entry.isActive) {
                        db.disableConfig(entry.id)
                        VpnController.removeWireGuardProxy(entry.id)
                    }
                    // rmv the unreadable file so further loads will not retry it.
                    if (file.exists() && !file.delete()) {
                        Logger.w(LOG_TAG_PROXY, "migrate: could not delete unreadable file ${file.absolutePath}")
                    }
                }
            }

            persistentState.wireguardPlainFileMigrationDone = true
            Logger.i(LOG_TAG_PROXY, "migrate: wg config migration complete: migrated=$migratedCount, failed=$failedCount")
        }
    }

    /**
     * Ensures the file at [path] is a plaintext WireGuard config.
     *
     * If the file exists but is not plaintext (e.g., created by an older app version after a
     * downgrade/upgrade cycle), it is decrypted in place using [EncryptedFileManager].
     *
     * @return true if the file exists and is plaintext (either originally or after decryption),
     *         false if the file is missing or could not be decrypted.
     */
    private suspend fun ensurePlaintextConfigFile(path: String): Boolean {
        val file = File(path)
        if (!file.exists()) return false
        if (WireguardConfigFileManager.isPlaintextConfig(file)) return true

        return try {
            Logger.i(LOG_TAG_PROXY, "found encrypted wg config at $path, decrypting in place")
            val bytes = EncryptedFileManager.readByteArray(applicationContext, file)
            file.writeBytes(bytes)
            Logger.i(LOG_TAG_PROXY, "decrypted wg config in place: $path")
            true
        } catch (e: EncryptionException) {
            Logger.e(LOG_TAG_PROXY, "failed to decrypt wg config at $path", e)
            false
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "unexpected error decrypting wg config at $path", e)
            false
        }
    }

    // remove this post v055o,  sometimes the db update does not delete the entry, so adding this
    // as precaution.
    suspend fun deleteResidueWgs() {
        val wgs = db.getWarpSecWarpConfig()
        if (wgs.isEmpty()) {
            Logger.i(LOG_TAG_PROXY, "no residue wg configs to delete")
            return
        }
        wgs.forEach {
            if (it.name == SEC_WARP_NAME || it.name == WARP_NAME) {
                Logger.i(LOG_TAG_PROXY, "deleting residue wg config: ${it.id}, ${it.name}")
                deleteConfig(it.id)
            }
        }
    }

    private fun clearLoadedConfigs() {
        configs.clear()
        mappings.clear()
    }

    fun getConfigById(id: Int): Config? {
        val config = configs.find { it.getId() == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "getConfigById: wg not found: $id, ${configs.size}")
        }
        return config
    }

    fun getConfigFilesById(id: Int): WgConfigFilesImmutable? {
        val config = mappings.find { it.id == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "getConfigFilesById: wg not found: $id, ${configs.size}")
        }
        return config
    }

    fun isAnyWgActive(): Boolean {
        return mappings.any { it.isActive }
    }

    fun isAdvancedWgActive(): Boolean {
        return mappings.any { it.isActive && !it.oneWireGuard }
    }

    fun getAllMappings(): List<WgConfigFilesImmutable> {
        return mappings.toList()
    }

    suspend fun getAllMappingsFromDb(): List<WgConfigFilesImmutable> {
        return db.getWgConfigs().map { it.toImmutable() }
    }

    fun getNumberOfMappings(): Int {
        return mappings.size
    }

    fun getActiveWgCount() = mappings.count { it.isActive }

    fun getActiveConfigs(): List<Config> {
        val m = mappings.filter { it.isActive }
        val l = mutableListOf<Config>()
        m.forEach {
            val config = configs.find { it1 -> it1.getId() == it.id }
            if (config != null) {
                l.add(config)
            }
        }
        return l
    }

    fun isConfigActive(configId: String): Boolean {
        try {
            val id = configId.split(ID_WG_BASE).last().toIntOrNull() ?: return false
            val mapping = mappings.find { it.id == id }
            if (mapping != null) {
                return mapping.isActive
            }
            return false
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "err while checking active config: ${e.message}")
        }
        return false
    }

    suspend fun enableConfig(unmapped: WgConfigFilesImmutable) {
        io {
            val map = mappings.find { it.id == unmapped.id }
            if (map == null) {
                Logger.e(
                    LOG_TAG_PROXY,
                    "enableConfig: wg not found, id: ${unmapped.id}, ${mappings.size}"
                )
                return@io
            }

            val config = configs.find { it.getId() == map.id }
            if (config == null) {
                Logger.w(LOG_TAG_PROXY, "config not found: ${map.id}")
                return@io
            }

            mappings.remove(map)
            val newMap =
                WgConfigFilesImmutable(
                    map.id,
                    map.name,
                    map.configPath,
                    map.serverResponse,
                    true,
                    map.isCatchAll,
                    map.isLockdown,
                    map.oneWireGuard,
                    map.useOnlyOnMetered,
                    map.isDeletable,
                    map.ssidEnabled,
                    map.ssids,
                    map.isSplitProxy
                )
            mappings.add(newMap)
            val dbMap = WgConfigFiles.fromImmutable(newMap)
            db.update(dbMap)
            val proxyType = AppConfig.ProxyType.WIREGUARD
            val proxyProvider = AppConfig.ProxyProvider.WIREGUARD
            appConfig.addProxy(proxyType, proxyProvider)
            VpnController.addWireGuardProxy(ID_WG_BASE + map.id)
            Logger.i(LOG_TAG_PROXY, "enable wg config: ${map.id}, ${map.name}")
        }
    }

    fun canEnableProxy(): Boolean {
        return appConfig.canEnableProxy()
    }

    // socks5 in simple mode already takes every app, so one-wg and catch-all can't be turned on
    fun isSocks5AllAppsOn(): Boolean {
        return appConfig.isCustomSocks5AllApps()
    }

    fun canEnableProxy(id: Int): Boolean {
        if (!canEnableProxy()) return false

        val config = getConfigById(id) ?: return false
        val wgInterface = config.getInterface()
        val peers = config.getPeers()

        try {
            val privateKey = wgInterface?.getKeyPair()?.getPrivateKey()?.base64()
            val peerKeys = peers?.map { it.getPublicKey().base64() }?.toSet() ?: emptySet()

            val duplicate = getActiveConfigs().any { active ->
                if (active.getId() == id) return@any false
                val activePrivateKey =
                    active.getInterface()?.getKeyPair()?.getPrivateKey()?.base64()
                val privateKeyMatches = privateKey != null && activePrivateKey == privateKey
                val activePeerKeys =
                    active.getPeers()?.map { it.getPublicKey().base64() }?.toSet() ?: emptySet()
                val peerKeyMatches = peerKeys.any { it in activePeerKeys }
                privateKeyMatches && peerKeyMatches
            }
            if (duplicate) {
                Logger.i(
                    LOG_TAG_PROXY,
                    "cannot enable wg: keys overlap with an active config, id: $id"
                )
                return false
            }
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "canEnableProxy: err while comparing keys, id: $id", e)
            return false
        }
        return true
    }

    fun isValidConfig(id: Int): Boolean {
        val config = configs.find { it.getId() == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "canEnableConfig: wg not found, id: ${id}, ${configs.size}")
            return false
        }
        return true
    }

    fun isAnyOtherOneWgEnabled(id: Int): Boolean {
        return mappings.any { it.oneWireGuard && it.isActive && it.id != id }
    }

    // disables every active One-WireGuard config except the one with id == currentId
    suspend fun disableOtherOneWireGuardConfigs(currentId: Int) {
        val others = mappings.filter { it.oneWireGuard && it.isActive && it.id != currentId }
        if (others.isEmpty()) return
        Logger.i(
            LOG_TAG_PROXY,
            "disable other one-wg configs: ${others.map { it.id }}, keep: $currentId"
        )
        others.forEach {
            disableConfig(it)
            updateOneWireGuardConfig(it.id, false)
        }
    }

    fun canDisableConfig(map: WgConfigFilesImmutable): Boolean {
        return when {
            map.isCatchAll -> false // cannot disable catch-all
            WgHopManager.isWgEitherHopOrSrc(map.id) -> false // cannot disable hop/via
            else -> true // safe to disable
        }
    }

    fun canDisableAllActiveConfigs(): Boolean {
        mappings.forEach {
            if (it.isActive && it.isCatchAll) {
                return false
            }
        }
        return true
    }

    fun getConfigName(id: Int): String {
        val config = configs.find { it.getId() == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "getConfigName: wg not found, id: ${id}, ${configs.size}")
            return ""
        }
        return config.getName()
    }

    suspend fun disableAllActiveConfigs() {
        val activeConfigs = mappings.filter { it.isActive }
        activeConfigs.forEach {
            disableConfig(it)
            updateOneWireGuardConfig(it.id, false)
        }
    }

    fun disableConfig(unmapped: WgConfigFilesImmutable) {
        val m = mappings.find { it.id == unmapped.id }
        if (m == null) {
            Logger.e(
                LOG_TAG_PROXY,
                "disableConfig: wg not found, id: ${unmapped.id}, ${mappings.size}"
            )
            return
        }

        val config = configs.find { it.getId() == unmapped.id }
        if (config == null) {
            Logger.w(LOG_TAG_PROXY, "config not found: ${unmapped.id}")
            return
        }

        // disable the config, update to db, cache and tunnel
        // also update mappings https://pl.kotl.in/g0mVapn4x
        mappings.remove(m)
        val newMap =
            WgConfigFilesImmutable(
                m.id,
                m.name,
                m.configPath,
                m.serverResponse,
                false, // confirms with db.disableConfig query
                m.isCatchAll,
                m.isLockdown,
                false, // confirms with db.disableConfig query
                m.useOnlyOnMetered,
                m.isDeletable,
                m.ssidEnabled,
                m.ssids,
                m.isSplitProxy
            )
        mappings.add(newMap)

        io { db.disableConfig(newMap.id) }
        if (mappings.none { it.isActive }) {
            val proxyType = AppConfig.ProxyType.WIREGUARD
            val proxyProvider = AppConfig.ProxyProvider.WIREGUARD
            appConfig.removeProxy(proxyType, proxyProvider)
        }
        // directly remove the proxy from the tunnel, instead of calling updateTun
        io { VpnController.removeWireGuardProxy(newMap.id) }
        Logger.i(LOG_TAG_PROXY, "disable wg config: ${newMap.id}, ${newMap.name}")
        return
    }

    // pair - first: proxyId, second - can proceed for next check
    private fun canUseConfig(
        idStr: String,
        type: String,
        usesMobileNw: Boolean,
        isWifiActive: Boolean,
        hasActiveNetwork: Boolean,
        ssid: String
    ): Boolean {
        if (idStr.isEmpty()) {
            return false
        }
        val id = convertStringIdToId(idStr)
        val config = if (id == INVALID_CONF_ID) null else mappings.find { it.id == id }

        if (config == null) {
            Logger.d(LOG_TAG_PROXY, "config null($idStr) no need to proceed, return empty")
            return false
        }

        val lockdown = config.isLockdown

        if (lockdown && isEligibleForNetwork(id, usesMobileNw, isWifiActive, hasActiveNetwork, ssid, config.useOnlyOnMetered, config.ssidEnabled, config.ssids)) {
            Logger.d(LOG_TAG_PROXY, "lockdown wg for $type => return $idStr")
            return true // no need to proceed further for lockdown
        }

        // check if the config is active and if it can be used on this network
        if (config.isActive && isEligibleForNetwork(id, usesMobileNw, isWifiActive, hasActiveNetwork, ssid, config.useOnlyOnMetered, config.ssidEnabled, config.ssids)) {
            Logger.d(LOG_TAG_PROXY, "active wg for $type => add $idStr")
            return true
        }

        Logger.v(LOG_TAG_PROXY, "wg for $type not active or not eligible nw, return empty, for id: $idStr, usesMtrdNw: $usesMobileNw, ssid: $ssid")
        return false
    }

    fun isAnyProxyLockdown(proxies: List<String>): Boolean {
        var lockdown = false
        proxies.forEach { it ->
            val confId = convertStringIdToId(it)
            val conf = mappings.find { it.id == confId }
            lockdown = conf?.isLockdown ?: false
            if (lockdown) return true
        }

        return lockdown
    }

    fun isOneWgSplitProxy(id: Int): Boolean {
        return mappings.find { it.id == id }?.isSplitProxy ?: false
    }

    private fun isLockdownConfig(idStr: String): Boolean {
        val confId = convertStringIdToId(idStr)
        val conf = mappings.find { it.id == confId }
        return conf?.isLockdown ?: false
    }

    // no need to check for app excluded from proxy here, expected to call this fn after that
    suspend fun getAllPossibleConfigIdsForApp(
        uid: Int,
        ip: String,
        port: Int,
        domain: String,
        usesMobileNw: Boolean,
        ssid: String,
        default: String,
        isWifiActive: Boolean = !usesMobileNw,
        hasActiveNetwork: Boolean = true
    ): List<String> {
        val proxyIds: MutableList<String> = mutableListOf()

        if (oneWireGuardEnabled()) {
            val id = getOneWireGuardProxyId()
            if (id == null || id == INVALID_CONF_ID) {
                Logger.e(LOG_TAG_PROXY, "canAdd: one-wg not found, id: $id, return empty")
                return emptyList()
            }

            proxyIds.add(ID_WG_BASE + id)
            // add default only when this is a split proxy.
            // The reason why this check is in place is, if the proxy is not split
            // proxy but adding default without this check can cause ip leaks if the proxy is
            // not up and running.
            // now split proxy is calculated on every proxyAdded/updated callback
            val isSplitProxy = mappings.find { it.id == id }?.isSplitProxy ?: false
            if (isSplitProxy && default.isNotEmpty()) proxyIds.add(default)
            Logger.i(LOG_TAG_PROXY, "one-wg enabled, return $proxyIds")
            return proxyIds
        }

        // collect all proxy-ids for this uid and keep only WireGuard ones (wgX)
        val allProxyIdsForApp = ProxyManager.getProxyIdsForApp(uid)
        val wgProxyIdsForApp = allProxyIdsForApp.filter { isWgProxyId(it) }

        // app-specific configs may be empty if the app is not configured
        if (wgProxyIdsForApp.isNotEmpty()) {
            for (pid in wgProxyIdsForApp) {
                val canUse = canUseConfig(pid, "app($uid)", usesMobileNw, isWifiActive, hasActiveNetwork, ssid)
                if (canUse) {
                    proxyIds.add(pid)
                }
            }
        }

        // if any of the app-specific config is a lockdown config but none of them can be
        // used on this network, then the traffic must be blocked; lockdown overrides the
        // catch-all configs and the default proxy
        if (wgProxyIdsForApp.any { isLockdownConfig(it) } && proxyIds.none { isLockdownConfig(it) }) {
            Logger.i(LOG_TAG_PROXY, "lockdown wg for app($uid) not eligible on this nw, return block")
            return listOf(Backend.Block)
        }

        // if any of the chosen proxy is lockdown, then no need to proceed further
        if (isAnyProxyLockdown(proxyIds)) {
            Logger.i(LOG_TAG_PROXY, "lockdown wg for app($uid) => return $proxyIds")
            return proxyIds
        }

        // once the app-specific config is added, check if any catch-all config is enabled
        // if catch-all config is enabled, then add the config id to the list
        val cac = mappings.filter { it.isActive && it.isCatchAll }
        cac.forEach {
            if (isEligibleForNetwork(it.id, usesMobileNw, isWifiActive, hasActiveNetwork, ssid, it.useOnlyOnMetered, it.ssidEnabled, it.ssids) &&
                !proxyIds.contains(ID_WG_BASE + it.id)
            ) {
                proxyIds.add(ID_WG_BASE + it.id)
                Logger.i(
                    LOG_TAG_PROXY,
                    "catch-all config is active: ${it.id}, ${it.name} => add ${ID_WG_BASE + it.id}"
                )
            }
        }

        if (proxyIds.isEmpty()) {
            Logger.i(
                LOG_TAG_PROXY,
                "no proxy ids found for $uid, $ip, $port, $domain; returning $default"
            )
            return if (default.isEmpty()) emptyList() else listOf(default)
        }

        // see if any id is part of lockdown, if so, then return the list, cac's can have lockdown
        val isAnyIdLockdown = proxyIds.any { id ->
            val confId = convertStringIdToId(id)
            val conf = mappings.find { it.id == confId }
            conf?.isLockdown ?: false
        }

        // add the default proxy to the end, will not be true for any id is set to lockdown
        if (default.isNotEmpty() && !isAnyIdLockdown) proxyIds.add(default)

        // the proxyIds list will contain the ip-app specific, domain-app specific, app specific,
        // universal ip, universal domain, catch-all and default configs in the order of priority
        // the go-tun will check the routing based on the order of the list
        Logger.i(LOG_TAG_PROXY, "returning proxy ids for $uid, $ip, $port, $domain: $proxyIds")
        return proxyIds
    }

    fun isWgProxyId(pid: String): Boolean {
        if (pid.startsWith(ID_RPN_WIN, ignoreCase = true)) return false
        if (!pid.startsWith(ID_WG_BASE, ignoreCase = true)) return false
        val suffix = pid.removePrefix(ID_WG_BASE)
        return suffix.isNotEmpty() && suffix.toIntOrNull() != null
    }


    private fun isEligibleForNetwork(
        id: Int,
        usesMobileNw: Boolean,
        isWifiActive: Boolean,
        hasActiveNetwork: Boolean,
        ssid: String,
        mobileOnlySetting: Boolean,
        ssidEnabled: Boolean,
        configuredSsids: String? = null
    ): Boolean {
        if (persistentState.wgTaskerAutomationEnabled) return true
        if (!mobileOnlySetting && !ssidEnabled) return true

        val ssids =
            configuredSsids
                ?: mappings.find { it.id == id }?.ssids
                ?: run {
                    Logger.e(LOG_TAG_PROXY, "isEligibleForNetwork: wg not found, id: $id, ${mappings.size}")
                    return mobileOnlySetting && usesMobileNw
                }

        return ProxyAutomationEvaluator.evaluate(
            mobileOnly = mobileOnlySetting,
            isMobileActive = usesMobileNw,
            ssidBased = ssidEnabled,
            isWifiActive = isWifiActive,
            hasActiveNetwork = hasActiveNetwork,
            configuredSsids = ssids,
            ssid = ssid,
            matchesSsidList = ::matchesSsidList
        ).canResume
    }

    private fun matchesWildcard(pattern: String, text: String): Boolean {
        // Convert wildcard pattern to regex
        // * matches any sequence of characters
        // ? matches any single character
        val regexPattern = pattern
            .replace(".", "\\.")  // Escape dots
            .replace("*", ".*")   // Convert * to .*
            .replace("?", ".")    // Convert ? to .

        return try {
            text.matches(Regex(regexPattern, RegexOption.IGNORE_CASE)) || text.contains(pattern, ignoreCase = true)
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "Invalid wildcard pattern: $pattern, error: ${e.message}")
            false
        }
    }

    fun matchesSsidList(ssidList: String, ssid: String): Boolean {
        val ssidItems = SsidItem.parseStorageList(ssidList)
        if (ssidItems.isEmpty()) { // treat empty as match all
            return true
        }

        // Fail closed when a non-empty SSID rule list is evaluated with an unknown/empty SSID.
        if (ssid.isEmpty()) {
            return false
        }

        // Separate EQUAL items from NOT_EQUAL items
        val equalItems = ssidItems.filter { it.type.isEqual }
        val notEqualItems = ssidItems.filter { !it.type.isEqual }

        // Check NOT_EQUAL items first - if any match, return false
        val notEqualMatch = notEqualItems.any { ssidItem ->
            when {
                ssidItem.type.isExact -> {
                    ssidItem.name.equals(ssid, ignoreCase = true)
                }
                else -> { // wildcard
                    matchesWildcard(ssidItem.name, ssid)
                }
            }
        }

        if (notEqualMatch) {
            return false
        }

        // If there are only NOT_EQUAL items and none matched, return true
        if (equalItems.isEmpty() && notEqualItems.isNotEmpty()) {
            return true
        }

        // Check EQUAL items (exact or wildcard)
        return equalItems.any { ssidItem ->
            when {
                ssidItem.type.isExact -> {
                    ssidItem.name.equals(ssid, ignoreCase = true)
                }
                else -> { // wildcard
                    matchesWildcard(ssidItem.name, ssid)
                }
            }
        }
    }

    private fun convertStringIdToId(id: String): Int {
        return try {
            val configId = id.substring(ID_WG_BASE.length)
            configId.toIntOrNull() ?: INVALID_CONF_ID
        } catch (_: Exception) {
            Logger.i(LOG_TAG_PROXY, "err converting string id to int: $id")
            INVALID_CONF_ID
        }
    }

    suspend fun addConfig(config: Config?, name: String = ""): Config? {
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "err adding config")
            return null
        }
        return restoreMutex.withLock {
            if (!ensureRestoreReconciledForMutationLocked()) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "addConfig: blocked while WireGuard restore reconciliation is pending"
                )
                return@withLock null
            }
            // increment the id and add the config
            lastAddedConfigId += 1
            val id = lastAddedConfigId
            val n = name.ifEmpty { "${Backend.WG}$id" }
            val cfg =
                Config.Builder()
                    .setId(id)
                    .setName(n)
                    .setInterface(config.getInterface())
                    .addPeers(config.getPeers())
                    .build()
            writeConfigAndUpdateDb(cfg)
            Logger.d(LOG_TAG_PROXY, "config added: ${config.getId()}, ${config.getName()}")
            config
        }
    }

    suspend fun addOrUpdateInterface(
        configId: Int,
        configName: String,
        wgInterface: WgInterface
    ): Config? {
        return restoreMutex.withLock {
            if (!ensureRestoreReconciledForMutationLocked()) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "addOrUpdateInterface: blocked while WireGuard restore reconciliation is pending"
                )
                return@withLock null
            }
            if (configId <= 0) {
                addInterface(configName, wgInterface)
            } else {
                updateInterface(configId, configName, wgInterface)
            }
        }
    }

    private suspend fun addInterface(configName: String, wgInterface: WgInterface): Config {
        // create a new config and add the interface
        lastAddedConfigId += 1
        val id = lastAddedConfigId
        val name = configName.ifEmpty { "wg$id" }
        val cfg = Config.Builder().setId(id).setName(name).setInterface(wgInterface).build()
        writeConfigAndUpdateDb(cfg)
        Logger.d(LOG_TAG_PROXY, "interface added for config: $id, $name")
        return cfg
    }

    private suspend fun updateInterface(
        configId: Int,
        configName: String,
        wgInterface: WgInterface
    ): Config? {
        val cfg: Config
        // update the interface for the config
        val config = configs.find { it.getId() == configId }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "updateInterface: wg not found, id: $configId, ${configs.size}")
            return null
        }
        cfg =
            Config.Builder()
                .setId(config.getId())
                .setName(configName)
                .setInterface(wgInterface)
                .addPeers(config.getPeers())
                .build()
        Logger.i(LOG_TAG_PROXY, "updating interface for config: $configId, ${config.getName()}")
        val cfgId = ID_WG_BASE + configId
        if (configName != config.getName()) {
            ProxyManager.updateProxyNameForProxyId(cfgId, configName)
        }
        writeConfigAndUpdateDb(cfg)
        return cfg
    }

    private fun getConfigFileName(id: Int): String {
        return "wg$id.conf"
    }

    suspend fun deleteConfig(id: Int) {
        restoreMutex.withLock {
            if (!ensureRestoreReconciledForMutationLocked()) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "deleteConfig($id): blocked while WireGuard restore reconciliation is pending"
                )
                return@withLock
            }
            deleteConfigLocked(id)
        }
    }

    private suspend fun deleteConfigLocked(id: Int) {
        val cf = mappings.find { it.id == id }
        Logger.i(LOG_TAG_PROXY, "deleteConfig start: $id, ${cf?.name}, ${cf?.configPath}")

        // delete the config file
        val config = configs.find { it.getId() == id }
        if (cf?.isActive == true) {
            Logger.e(LOG_TAG_PROXY, "wg config is active for id: $id")
            if (config == null) {
                VpnController.removeWireGuardProxy(id)
                db.disableConfig(id)
            } else {
                disableConfig(cf)
            }
        }

        withContext(Dispatchers.IO) {
            val fileName = getConfigFileName(id)
            val file = File(getConfigFilePath(), fileName)
            WireguardConfigFileManager.delete(file)
            // delete the config from the database
            db.deleteConfig(id)
            val proxyId = ID_WG_BASE + id
            ProxyManager.removeProxyId(proxyId)
            mappings.remove(mappings.find { it.id == id })
            if (config != null) configs.remove(config)
            WgHopManager.handleWgDelete(id)
            wgHopMapDb.deleteBySrcOrHop(proxyId)
            removeLegacyRestoreInstalledId(id)
        }
    }

    suspend fun deleteAllConfigs() {
        restoreMutex.withLock {
            if (!ensureRestoreReconciledForMutationLocked()) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "deleteAllConfigs: blocked while WireGuard restore reconciliation is pending"
                )
                return@withLock
            }
            val allIds = (db.getWgConfigs().map { it.id } + mappings.map { it.id } + configs.map { it.getId() }).distinct()
            allIds.forEach { id ->
                deleteConfigLocked(id)
            }
            clearLegacyRestoreInstalledIds()
            val tempDir = File(applicationContext.filesDir, TEMP_WG_DIR)
            if (tempDir.exists() && !Utilities.deleteRecursive(tempDir)) {
                tempDir.deleteRecursively()
            }
            wgHopMapDb.deleteAllWgMappings()
            appConfig.removeProxy(AppConfig.ProxyType.WIREGUARD, AppConfig.ProxyProvider.WIREGUARD)
        }
    }

    suspend fun updateLockdownConfig(id: Int, isLockdown: Boolean) {
        val config = configs.find { it.getId() == id }
        val map = mappings.find { it.id == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "updateLockdownConfig: wg not found, id: $id, ${configs.size}")
            return
        }
        Logger.i(LOG_TAG_PROXY, "updating lockdown for config: $id, ${config.getPeers()}")
        db.updateLockdownConfig(id, isLockdown)
        val m = mappings.find { it.id == id } ?: return
        mappings.remove(m)
        mappings.add(
            WgConfigFilesImmutable(
                id,
                config.getName(),
                m.configPath,
                m.serverResponse,
                m.isActive,
                m.isCatchAll,
                isLockdown, // just updating lockdown field
                m.oneWireGuard,
                m.useOnlyOnMetered,
                m.isDeletable,
                m.ssidEnabled,
                m.ssids,
                m.isSplitProxy
            )
        )
        if (map?.isActive == true) {
            VpnController.addWireGuardProxy(id = ID_WG_BASE + config.getId())
            VpnController.notifyConnectionMonitor()
        }
    }


    suspend fun updateCatchAllConfig(id: Int, isEnabled: Boolean) {
        val config = configs.find { it.getId() == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "updateCatchAllConfig: wg not found, id: $id, ${configs.size}")
            return
        }
        Logger.i(LOG_TAG_PROXY, "updating catch all for config: $id, ${config.getName()}")
        db.updateCatchAllConfig(id, isEnabled)
        val m = mappings.find { it.id == id } ?: return
        mappings.remove(m)
        val newMap =
            WgConfigFilesImmutable(
                id,
                config.getName(),
                m.configPath,
                m.serverResponse,
                m.isActive,
                isEnabled, // just updating catch all field
                m.isLockdown,
                m.oneWireGuard,
                m.useOnlyOnMetered,
                m.isDeletable,
                m.ssidEnabled,
                m.ssids,
                m.isSplitProxy
            )
        mappings.add(newMap)

        enableConfig(newMap) // catch all should be always enabled
    }

    suspend fun updateOneWireGuardConfig(id: Int, owg: Boolean) {
        val config = configs.find { it.getId() == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "update one wg: id($id) not found, size: ${configs.size}")
            return
        }
        Logger.i(LOG_TAG_PROXY, "update one wg, id: $id, ${config.getName()} to $owg")
        db.updateOneWireGuardConfig(id, owg)
        val m = mappings.find { it.id == id } ?: return
        mappings.remove(m)
        mappings.add(
            WgConfigFilesImmutable(
                id,
                config.getName(),
                m.configPath,
                m.serverResponse,
                m.isActive,
                m.isCatchAll,
                m.isLockdown,
                owg, // updating just one wireguard field
                m.useOnlyOnMetered,
                m.isDeletable,
                m.ssidEnabled,
                m.ssids,
                m.isSplitProxy
            )
        )
    }

    suspend fun updateUseOnMobileNetworkConfig(id: Int, useMobileNw: Boolean) {
        val config = configs.find { it.getId() == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "update useMobileNw: wg not found, id: $id, ${configs.size}")
            return
        }
        Logger.i(LOG_TAG_PROXY, "updating useMobileNw as $useMobileNw for config: $id, ${config.getName()}")
        db.updateMobileConfig(id, useMobileNw)
        val m = mappings.find { it.id == id } ?: return
        mappings.remove(m)
        val newMap =
            WgConfigFilesImmutable(
                id,
                config.getName(),
                m.configPath,
                m.serverResponse,
                m.isActive,
                m.isCatchAll,
                m.isLockdown,
                m.oneWireGuard,
                useMobileNw, // just updating useMobileNw
                m.isDeletable,
                m.ssidEnabled,
                m.ssids,
                m.isSplitProxy
            )
        mappings.add(newMap)
        if (m.isActive) {
            VpnController.addWireGuardProxy(id = ID_WG_BASE + id)
            // Refresh proxies to immediately pause/resume based on new mobile-only setting and current network
            VpnController.refreshOrPauseOrResumeOrReAddProxies("wg:mobileOnly")
        }
    }

    suspend fun updateSplitProxyInfo(wgId: String, isSplitProxy: Boolean) {
        val id = convertStringIdToId(wgId)
        val config = configs.find { it.getId() == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "update split proxy: wg not found, id: $id, ${configs.size}")
            return
        }

        // no need to update the database, maintain this only in mappings as the data is
        // calculated from firestack, required during request (flow) processing
        val m = mappings.find { it.id == id } ?: return
        mappings.remove(m)
        val newMap =
            WgConfigFilesImmutable(
                id,
                config.getName(),
                m.configPath,
                m.serverResponse,
                m.isActive,
                m.isCatchAll,
                m.isLockdown,
                m.oneWireGuard,
                m.useOnlyOnMetered,
                m.isDeletable,
                m.ssidEnabled,
                m.ssids,
                isSplitProxy
            )
        mappings.add(newMap)
    }

    suspend fun updateSsidEnabled(id: Int, ssidEnabled: Boolean) {
        val config = configs.find { it.getId() == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "update ssid: wg not found, id: $id, ${configs.size}")
            return
        }
        val m = mappings.find { it.id == id } ?: return
        // this can be disabled/enabled multiple times, based on the user permission so check
        // before updating
        if (m.ssidEnabled == ssidEnabled) {
            Logger.i(LOG_TAG_PROXY, "ssidEnabled is already $ssidEnabled for config: $id, ${config.getName()}")
            return
        }

        db.updateSsidEnabled(id, ssidEnabled)
        mappings.remove(m)
        val newMap =
            WgConfigFilesImmutable(
                id,
                config.getName(),
                m.configPath,
                m.serverResponse,
                m.isActive,
                m.isCatchAll,
                m.isLockdown,
                m.oneWireGuard,
                m.useOnlyOnMetered,
                m.isDeletable,
                ssidEnabled, // just updating ssidEnabled
                m.ssids,
                m.isSplitProxy
            )
        mappings.add(newMap)
        Logger.i(LOG_TAG_PROXY, "updated ssidEnabled as $ssidEnabled for config: $id, ${config.getName()}")
        if (m.isActive) {
            // trigger connection monitor to update the SSID info
            if (ssidEnabled) VpnController.notifyConnectionMonitor(enforcePolicyChange = true)
            VpnController.addWireGuardProxy(id = ID_WG_BASE + id)
            // Refresh proxies to immediately pause/resume based on new ssid setting and current network
            VpnController.refreshOrPauseOrResumeOrReAddProxies("wg:ssidEnabled")
        }
    }

    suspend fun updateSsids(id: Int, ssids: String) {
        val config = configs.find { it.getId() == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "update ssids: wg not found, id: $id, ${configs.size}")
            return
        }
        Logger.i(LOG_TAG_PROXY, "updating ssids as $ssids for config: $id, ${config.getName()}")
        db.updateSsids(id, ssids)
        val m = mappings.find { it.id == id } ?: return
        mappings.remove(m)
        val newMap =
            WgConfigFilesImmutable(
                id,
                config.getName(),
                m.configPath,
                m.serverResponse,
                m.isActive,
                m.isCatchAll,
                m.isLockdown,
                m.oneWireGuard,
                m.useOnlyOnMetered,
                m.isDeletable,
                m.ssidEnabled,
                ssids, // just updating ssids
                m.isSplitProxy
            )
        mappings.add(newMap)
        if (m.isActive) {
            VpnController.addWireGuardProxy(id = ID_WG_BASE + id)
            // Refresh proxies to immediately pause/resume based on new ssid setting and current network
            VpnController.refreshOrPauseOrResumeOrReAddProxies("wg:ssids")
        }
    }

    suspend fun addPeer(id: Int, peer: Peer) {
        // add the peer to the config
        val cfg: Config
        val config = configs.find { it.getId() == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "addPeer: wg not found, id: $id, ${configs.size}")
            return
        }
        val peers = config.getPeers() ?: mutableListOf()
        val newPeers = peers.toMutableList()
        newPeers.add(peer)
        cfg =
            Config.Builder()
                .setId(config.getId())
                .setName(config.getName())
                .setInterface(config.getInterface())
                .addPeers(newPeers)
                .build()
        Logger.i(LOG_TAG_PROXY, "adding peer for config: $id, ${cfg.getName()}, ${newPeers.size}")
        writeConfigAndUpdateDb(cfg)
    }

    suspend fun deletePeer(id: Int, peer: Peer) {
        // delete the peer from the config
        val cfg: Config
        val config = configs.find { it.getId() == id }
        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "deletePeer: wg not found, id: $id, ${configs.size}")
            return
        }
        val peers = config.getPeers()?.toMutableList()
        if (peers == null) {
            Logger.e(LOG_TAG_PROXY, "peers not found for config: $id")
            return
        }
        val isRemoved =
            peers.removeIf {
                it.getPublicKey() == peer.getPublicKey() &&
                    it.getEndpoint() == peer.getEndpoint() &&
                    it.getAllowedIps() == peer.getAllowedIps() &&
                    it.getPreSharedKey() == peer.getPreSharedKey() &&
                    it.persistentKeepalive == peer.persistentKeepalive
            }
        Logger.d(
            LOG_TAG_PROXY,
            "new peers: ${peers.size}, ${peer.getPublicKey().base64()} is removed? $isRemoved"
        )
        cfg =
            Config.Builder()
                .setId(config.getId())
                .setName(config.getName())
                .setInterface(config.getInterface())
                .addPeers(peers)
                .build()
        Logger.i(LOG_TAG_PROXY, "deleting peer for config: $id, ${cfg.getName()}")
        writeConfigAndUpdateDb(cfg)
    }

    private fun addOrUpdateConfig(cfg: Config) {
        val existing = configs.find { it.getId() == cfg.getId() }
        if (existing != null) configs.remove(existing)
        configs.add(cfg)
    }

    private suspend fun writeConfigAndUpdateDb(cfg: Config, serverResponse: String = "") {
        // write the contents to a plain text file
        val parsedCfg = cfg.toWgQuickString()
        val fileName = getConfigFileName(cfg.getId())
        try {
            WireguardConfigFileManager.write(applicationContext, parsedCfg, fileName)
        } catch (e: java.io.IOException) {
            // I/O failure - cannot save config
            Logger.e(LOG_TAG_PROXY, "I/O failure writing wg config: ${cfg.getId()}", e)
            throw e // Bubble up to caller
        }
        val path = getConfigFilePath() + fileName
        Logger.i(LOG_TAG_PROXY, "writing wg config to file: $path")
        val file = db.isConfigAdded(cfg.getId())
        if (file == null) {
            val wgf =
                WgConfigFiles(
                    cfg.getId(),
                    cfg.getName(),
                    path,
                    serverResponse,
                    isActive = false,
                    isCatchAll = false,
                    isLockdown = false,
                    oneWireGuard = false,
                    useOnlyOnMetered = false,
                    isDeletable = true,
                    ssidEnabled = false,
                    ssids = ""
                )
            db.insert(wgf)
            addOrUpdateConfigFileMapping(cfg, null, path, serverResponse)
        } else {
            file.name = cfg.getName()
            file.configPath = path
            file.serverResponse = serverResponse
            db.update(file)
            addOrUpdateConfigFileMapping(cfg, file.toImmutable(), path, serverResponse)
        }
        addOrUpdateConfig(cfg)
        if (file?.isActive == true) {
            VpnController.addWireGuardProxy(id = ID_WG_BASE + cfg.getId(), force = true)
        }
    }

    private fun addOrUpdateConfigFileMapping(
        cfg: Config,
        file: WgConfigFilesImmutable?,
        path: String,
        serverResponse: String
    ) {
        if (file == null) {
            val wgf =
                WgConfigFilesImmutable(
                    cfg.getId(),
                    cfg.getName(),
                    path,
                    serverResponse,
                    isActive = false,
                    isCatchAll = false,
                    isLockdown = false,
                    oneWireGuard = false,
                    isDeletable = true,
                    useOnlyOnMetered = false,
                    ssidEnabled = false,
                    ssids = "",
                    isSplitProxy = false
                )
            mappings.add(wgf)
        } else {
            val configFile = mappings.find { it.id == cfg.getId() }
            mappings.remove(configFile)
            mappings.add(file)
        }
    }

    data class WgStats(val routerStats: RouterStats?, val mtu: Long?, val ip4: Boolean?, val ip6: Boolean?, val addr: String?)
    suspend fun stats(): String {
        val sb = StringBuilder()
        mappings.filter { it.isActive }.forEach {
            val id = ID_WG_BASE + it.id
            val stats = VpnController.getWireGuardStats(id)
            val routerStats = stats?.routerStats
            sb.append("   id: ${it.id}, name: ${it.name}\n")
            sb.append("   always-on? ${it.isCatchAll}\n")
            sb.append("   lockdown? ${it.isLockdown}\n")
            sb.append("   mobile-only? ${it.useOnlyOnMetered}\n")
            sb.append("   ssid-only? ${it.ssidEnabled}")
            if (it.ssidEnabled) {
                sb.append(", ssids: ${it.ssids}")
            }
            sb.append("\n")
            sb.append("   ifaddr: ${routerStats?.addrs}").append("\n")
            sb.append("   mtu: ${stats?.mtu}\n")
            sb.append("   status: ${routerStats?.status}\n")
            sb.append("   status-reason: ${routerStats?.statusReason}\n")
            sb.append("   ip4: ${stats?.ip4}\n")
            sb.append("   ip6: ${stats?.ip6}\n")
            sb.append("   rx: ${routerStats?.rx}\n")
            sb.append("   tx: ${routerStats?.tx}\n")
            sb.append("   lastRx: ${getRelativeTimeSpan(routerStats?.lastRx)}\n")
            sb.append("   lastTx: ${getRelativeTimeSpan(routerStats?.lastTx)}\n")
            sb.append("   lastGoodRx: ${getRelativeTimeSpan(routerStats?.lastGoodRx)}\n")
            sb.append("   lastGoodTx: ${getRelativeTimeSpan(routerStats?.lastGoodTx)}\n")
            sb.append("   lastRxErr: ${routerStats?.lastRxErr}\n")
            sb.append("   lastTxErr: ${routerStats?.lastTxErr}\n")
            sb.append("   lastOk: ${getRelativeTimeSpan(routerStats?.lastOK)}\n")
            sb.append("   lastOpen: ${getRelativeTimeSpan(routerStats?.lastOpen)}\n")
            sb.append("   hdl: ${routerStats?.hdl}\n")
            sb.append("   since: ${getRelativeTimeSpan(routerStats?.since)}\n")
            sb.append("   addr: ${stats?.addr ?: "N/A"}\n")
            sb.append("   errRx: ${routerStats?.errRx}\n")
            sb.append("   errTx: ${routerStats?.errTx}\n")
            sb.append("   extra: ${routerStats?.extra}\n")
        }
        if (sb.isEmpty()) {
            sb.append("   N/A\n")
        }
        val s = sb.toString()
        Logger.d(LOG_TAG_PROXY, "wg stats: $s")
        return sb.toString()
    }

    private fun getConfigFilePath(): String {
        return applicationContext.filesDir.absolutePath +
                File.separator +
                WIREGUARD_FOLDER_NAME +
                File.separator
    }

    internal fun resolveConfigFile(id: Int, storedPath: String): File {
        val canonicalFile = File(getConfigFilePath(), getConfigFileName(id))
        return when {
            storedPath.isNotBlank() && File(storedPath).exists() -> File(storedPath)
            canonicalFile.exists() -> canonicalFile
            else -> canonicalFile
        }
    }

    fun getPeers(id: Int): MutableList<Peer> {
        return configs.find { it.getId() == id }?.getPeers()?.toMutableList() ?: mutableListOf()
    }

    fun hasPendingWgRestoreManifest(context: Context): Boolean {
        return File(
            BackupHelper.getWgPreserveDir(context),
            BackupHelper.WG_RESTORE_MANIFEST_FILE
        ).exists()
    }

    suspend fun reconcilePendingRestoreIfNeeded(): Boolean = withContext(Dispatchers.IO) {
        restoreMutex.withLock {
            if (BackupHelper.isRestoreDbSwapInProgress) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "reconcilePendingRestoreIfNeeded: restore DB swap in progress; deferring reconciliation"
                )
                return@withLock false
            }
            val preserveDir = BackupHelper.getWgPreserveDir(applicationContext)
            val manifestExists = pendingManifestFile().exists()
            val appDb = runCatching { getKoin().getOrNull<AppDatabase>() }.getOrNull()
            val phase = if (manifestExists || appDb != null) {
                queryWgRestorePhase(appDb)
            } else {
                WgRestorePhase.IDLE
            }
            if (!manifestExists && phase == WgRestorePhase.IDLE) {
                return@withLock false
            }
            if (manifestExists && phase == WgRestorePhase.IDLE) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "reconcilePendingRestoreIfNeeded: orphan ${BackupHelper.WG_RESTORE_MANIFEST_FILE} with $WG_RESTORE_STATE_TABLE phase IDLE; cleaning preserve dir and $TEMP_WG_DIR"
                )
                deleteDirQuietly(preserveDir)
                deleteDirQuietly(File(applicationContext.filesDir, TEMP_WG_DIR))
                return@withLock false
            }
            if (phase == WgRestorePhase.ERROR) {
                Logger.e(
                    LOG_TAG_PROXY,
                    "reconcilePendingRestoreIfNeeded: unable to read $WG_RESTORE_STATE_TABLE; retaining preserve dir for retry"
                )
                return@withLock false
            }
            Logger.i(
                LOG_TAG_PROXY,
                "reconcilePendingRestoreIfNeeded: restore phase=$phase (manifest=$manifestExists); running WG-only restore recovery"
            )
            restoreProcessRetrieveWireGuardConfigsLocked()
        }
    }

    @VisibleForTesting
    internal suspend fun ensureRestoreReconciledForMutation(): Boolean = restoreMutex.withLock {
        ensureRestoreReconciledForMutationLocked()
    }

    private suspend fun ensureRestoreReconciledForMutationLocked(): Boolean {
        if (BackupHelper.isRestoreDbSwapInProgress) {
            return reconcilePendingRestoreIfNeededLocked()
        }
        val manifestExists = pendingManifestFile().exists()
        val appDb = runCatching { getKoin().getOrNull<AppDatabase>() }.getOrNull()
        val phase = if (manifestExists || appDb != null) {
            queryWgRestorePhase(appDb)
        } else {
            WgRestorePhase.IDLE
        }
        if (!manifestExists && phase == WgRestorePhase.IDLE) {
            return true
        }
        return reconcilePendingRestoreIfNeededLocked()
    }

    private suspend fun reconcilePendingRestoreIfNeededLocked(): Boolean {
        if (BackupHelper.isRestoreDbSwapInProgress) {
            Logger.w(
                LOG_TAG_PROXY,
                "reconcilePendingRestoreIfNeeded: restore DB swap in progress; deferring reconciliation"
            )
            return false
        }
        val manifestExists = pendingManifestFile().exists()
        val appDb = runCatching { getKoin().getOrNull<AppDatabase>() }.getOrNull()
        val phase = if (manifestExists || appDb != null) {
            queryWgRestorePhase(appDb)
        } else {
            WgRestorePhase.IDLE
        }
        if (!manifestExists && phase == WgRestorePhase.IDLE) {
            return true
        }
        if (manifestExists && phase == WgRestorePhase.IDLE) {
            Logger.w(
                LOG_TAG_PROXY,
                "reconcilePendingRestoreIfNeeded: orphan ${BackupHelper.WG_RESTORE_MANIFEST_FILE} with $WG_RESTORE_STATE_TABLE phase IDLE; cleaning preserve dir and $TEMP_WG_DIR"
            )
            deleteDirQuietly(BackupHelper.getWgPreserveDir(applicationContext))
            deleteDirQuietly(File(applicationContext.filesDir, TEMP_WG_DIR))
            if (pendingManifestFile().exists()) {
                Logger.e(
                    LOG_TAG_PROXY,
                    "reconcilePendingRestoreIfNeeded: failed deleting orphan preserve dir; blocking mutation"
                )
                return false
            }
            return true
        }
        if (phase == WgRestorePhase.ERROR) {
            Logger.e(
                LOG_TAG_PROXY,
                "reconcilePendingRestoreIfNeeded: unable to read $WG_RESTORE_STATE_TABLE; blocking mutation"
            )
            return false
        }
        Logger.i(
            LOG_TAG_PROXY,
            "reconcilePendingRestoreIfNeeded: restore phase=$phase (manifest=$manifestExists); running WG-only restore recovery"
        )
        return restoreProcessRetrieveWireGuardConfigsLocked()
    }

    suspend fun restoreProcessRetrieveWireGuardConfigs(): Boolean = restoreMutex.withLock {
        restoreProcessRetrieveWireGuardConfigsLocked()
    }

    private suspend fun restoreProcessRetrieveWireGuardConfigsLocked(): Boolean {
        val count = db.getWgConfigs().size
        Logger.i(LOG_TAG_PROXY, "restoreProcessRetrieveWireGuardConfigs: db wg entries count: $count")
        clearLoadedConfigs()
        val restored = performRestoreLocked()
        if (!restored) {
            try {
                repopulateDbMappingsFromDb()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "restoreProcessRetrieveWireGuardConfigs: failed repopulating DB mappings: ${e.message}"
                )
            }
            Logger.w(LOG_TAG_PROXY, "restoreProcessRetrieveWireGuardConfigs: restore failed; skipping reload to avoid partial state")
            return false
        }
        // Caller already holds restoreMutex; skip re-acquiring it to avoid reentrant deadlock.
        val loadedCount = loadInternal(forceRefresh = true, checkPendingManifest = false)
        Logger.i(LOG_TAG_PROXY, "restoreProcessRetrieveWireGuardConfigs: completed, loaded $loadedCount configs")
        return true
    }

    private fun hopRepoOrNull(): WgHopMapRepository? =
        runCatching { getKoin().getOrNull<WgHopMapRepository>() }.getOrNull()

    internal data class WgKeyIdentity(
        val privateKey: String,
        val peerPublicKeys: Set<String>
    )

    internal fun extractWgKeyIdentity(confText: String): WgKeyIdentity? {
        var currentSection = ""
        var privateKey = ""
        val peerPublicKeys = mutableSetOf<String>()

        for (rawLine in confText.lineSequence()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                currentSection = line.substring(1, line.length - 1).trim().lowercase(Locale.ROOT)
                continue
            }
            val eqIdx = line.indexOf('=')
            if (eqIdx <= 0) continue
            val key = line.substring(0, eqIdx).trim().lowercase(Locale.ROOT)
            val value = line.substring(eqIdx + 1).trim()
            if (currentSection == "interface" && key == "privatekey") {
                privateKey = value
            } else if (currentSection == "peer" && key == "publickey" && value.isNotEmpty()) {
                peerPublicKeys.add(value)
            }
        }

        return if (privateKey.isBlank()) null else WgKeyIdentity(privateKey, peerPublicKeys.toSet())
    }

    internal fun disambiguateWgName(baseName: String, existingLowerNames: MutableSet<String>): String {
        val baseLower = baseName.lowercase(Locale.ROOT)
        if (baseLower !in existingLowerNames) {
            existingLowerNames.add(baseLower)
            return baseName
        }
        var candidate = "$baseName (imported)"
        var counter = 2
        while (candidate.lowercase(Locale.ROOT) in existingLowerNames) {
            candidate = "$baseName (imported $counter)"
            counter++
        }
        existingLowerNames.add(candidate.lowercase(Locale.ROOT))
        return candidate
    }

    @VisibleForTesting
    internal const val LEGACY_RESTORE_INSTALLED_IDS_FILE = "_wg_legacy_restore_installed_ids"

    internal fun legacyRestoreInstalledIdsFile(): File {
        return File(applicationContext.filesDir, LEGACY_RESTORE_INSTALLED_IDS_FILE)
    }

    internal fun writeLegacyRestoreInstalledIds(ids: Set<Int>) {
        val marker = legacyRestoreInstalledIdsFile()
        if (ids.isEmpty()) {
            marker.delete()
            return
        }
        val tmp = File(marker.parentFile, "${marker.name}.tmp")
        tmp.writeText(ids.sorted().joinToString("\n"))
        if (!tmp.renameTo(marker)) {
            marker.writeText(ids.sorted().joinToString("\n"))
            tmp.delete()
        }
    }

    internal fun readLegacyRestoreInstalledIds(): Set<Int> {
        val marker = legacyRestoreInstalledIdsFile()
        if (!marker.exists()) return emptySet()
        return try {
            marker.readLines()
                .mapNotNull { it.trim().toIntOrNull() }
                .toSet()
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "readLegacyRestoreInstalledIds: failed to read marker: ${e.message}")
            emptySet()
        }
    }

    internal fun clearLegacyRestoreInstalledIds() {
        val marker = legacyRestoreInstalledIdsFile()
        if (marker.exists()) {
            marker.delete()
        }
    }

    internal fun removeLegacyRestoreInstalledId(id: Int) {
        val current = readLegacyRestoreInstalledIds()
        if (id !in current) return
        writeLegacyRestoreInstalledIds(current - id)
    }

    @VisibleForTesting
    internal fun atomicWriteBytes(targetFile: File, bytes: ByteArray) {
        val parentDir = targetFile.parentFile
            ?: throw IOException("invalid target path (no parent): ${targetFile.absolutePath}")
        if (!parentDir.exists() && !parentDir.mkdirs() && !parentDir.exists()) {
            throw IOException("unable to create parent directory: ${parentDir.absolutePath}")
        }
        val tmpFile = File.createTempFile("${targetFile.name}.", ".tmp", parentDir)
        var moved = false
        try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            moveAtomically(tmpFile, targetFile)
            moved = true
        } finally {
            if (!moved && tmpFile.exists() && !tmpFile.delete()) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "atomicWriteBytes: failed to delete temp file: ${tmpFile.absolutePath}"
                )
            }
        }
    }

    @VisibleForTesting
    internal suspend fun performRestore(): Boolean = restoreMutex.withLock {
        performRestoreLocked()
    }

    private suspend fun performRestoreLocked(): Boolean {
        try {
            val preserveDir = BackupHelper.getWgPreserveDir(applicationContext)
            val manifestFile = File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE)
            val tempDir = File(applicationContext.filesDir, TEMP_WG_DIR)
            val appDb = runCatching { getKoin().getOrNull<AppDatabase>() }.getOrNull()

            if (!manifestFile.exists()) {
                if (appDb != null) {
                    when (queryWgRestorePhase(appDb)) {
                        WgRestorePhase.COMMITTED -> {
                            Logger.i(
                                LOG_TAG_PROXY,
                                "performRestore: resuming COMMITTED cleanup without manifest"
                            )
                            val surviving = db.getWgConfigs()
                            val validIds = surviving.map { it.id }.toSet()
                            runCatching { ProxyManager.load() }
                            cleanupStaleConfigFiles(validIds)
                            deleteDirQuietly(tempDir)
                            return finishRestoreCleanup(preserveDir, manifestFile, appDb)
                        }
                        WgRestorePhase.ERROR -> {
                            Logger.e(
                                LOG_TAG_PROXY,
                                "performRestore: unable to read $WG_RESTORE_STATE_TABLE; aborting restore"
                            )
                            return false
                        }
                        WgRestorePhase.PENDING -> {
                            Logger.w(
                                LOG_TAG_PROXY,
                                "performRestore: $WG_RESTORE_STATE_TABLE is PENDING but manifest is missing; clearing state and running legacy restore"
                            )
                            if (!clearWgRestoreState(appDb)) {
                                return false
                            }
                        }
                        WgRestorePhase.IDLE -> Unit
                    }
                }
                return performLegacyRestore()
            }

            val phase = queryWgRestorePhase(appDb)
            when (phase) {
                WgRestorePhase.ERROR -> {
                    Logger.e(
                        LOG_TAG_PROXY,
                        "performRestore: unable to read $WG_RESTORE_STATE_TABLE; retaining manifest for retry"
                    )
                    return false
                }
                WgRestorePhase.IDLE -> {
                    Logger.w(
                        LOG_TAG_PROXY,
                        "performRestore: orphan ${BackupHelper.WG_RESTORE_MANIFEST_FILE} found while $WG_RESTORE_STATE_TABLE is IDLE; deleting preserve dir and $TEMP_WG_DIR"
                    )
                    deleteDirQuietly(preserveDir)
                    if (manifestFile.exists()) {
                        Logger.e(
                            LOG_TAG_PROXY,
                            "performRestore: failed deleting orphan preserve dir; retaining for retry"
                        )
                        return false
                    }
                    // Leftover staged TEMP_WG_DIR files belong to the aborted/rolled-back restore
                    // and must never fall through into performLegacyRestore().
                    deleteDirQuietly(tempDir)
                    return true
                }
                WgRestorePhase.PENDING, WgRestorePhase.COMMITTED -> Unit
            }

            if (phase == WgRestorePhase.COMMITTED) {
                Logger.i(
                    LOG_TAG_PROXY,
                    "performRestore: resuming cleanup for COMMITTED restore without re-merging DB"
                )
                val surviving = db.getWgConfigs()
                val validIds = surviving.map { it.id }.toSet()
                runCatching { ProxyManager.load() }
                cleanupStaleConfigFiles(validIds)
                runCatching {
                    if (manifestFile.exists()) {
                        BackupHelper.parseWgRestoreManifest(manifestFile.readText(Charsets.UTF_8))
                            ?.let { reconcileProxyState(surviving, it) }
                    }
                }.onFailure { ex ->
                    Logger.w(
                        LOG_TAG_PROXY,
                        "performRestore: unable to parse manifest during COMMITTED proxy reconciliation: ${ex.message}"
                    )
                }
                deleteDirQuietly(tempDir)
                return finishRestoreCleanup(preserveDir, manifestFile, appDb)
            }

            // Let I/O errors propagate so the outer handler retains preserveDir for retry
            // instead of treating an unreadable manifest as invalid and falling back.
            val manifestText = manifestFile.readText(Charsets.UTF_8)
            val manifest = BackupHelper.parseWgRestoreManifest(manifestText)
            if (manifest == null) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "performRestore: invalid wg restore manifest, deleting preserve dir and falling back to legacy restore"
                )
                if (!finishRestoreCleanup(preserveDir, manifestFile, appDb)) {
                    return false
                }
                return performLegacyRestore()
            }

            Logger.i(
                LOG_TAG_PROXY,
                "performRestore: applying policy ${manifest.policy} (preserved=${manifest.configs.size}, hops=${manifest.hops.size}, wgExcluded=${manifest.wgExcludedBackup})"
            )

            when (manifest.policy) {
                WgRestorePolicy.REPLACE -> {
                    if (!performLegacyRestore()) {
                        return false
                    }
                    val surviving = db.getWgConfigs()
                    cleanupStaleConfigFiles(surviving.map { it.id }.toSet())
                    if (surviving.none { it.isActive } &&
                        persistentState.proxyProvider == AppConfig.ProxyProvider.WIREGUARD.name
                    ) {
                        persistentState.proxyProvider = AppConfig.ProxyProvider.NONE.name
                        persistentState.proxyType = AppConfig.ProxyType.NONE.name
                    }
                    if (tempDir.exists() &&
                        tempDir.listFiles()?.none { it.name.endsWith(".conf") } == true
                    ) {
                        deleteDirQuietly(tempDir)
                    }
                    return finishRestoreCleanup(preserveDir, manifestFile, appDb)
                }

                WgRestorePolicy.KEEP_CURRENT -> {
                    val hopRepo = hopRepoOrNull()
                    val mappingDao = appDb?.wgApplicationMappingDao()
                    val backupDbConfs = db.getWgConfigs()
                    val backupHops =
                        hopRepo?.getAll()?.filter { isWgProxyId(it.src) || isWgProxyId(it.hop) }
                            ?: emptyList()
                    val backupAppMappings =
                        mappingDao?.getWgAppMapping()?.filter { isWgProxyId(it.proxyId) }
                            ?: emptyList()

                    // Stage preserved plan and files before clearing backup tables so a failure
                    // leaves both the database and live .conf files recoverable.
                    val plan = preparePreservedConfigsAndHops(manifest, preserveDir)
                    val replayedIds = plan.entities.map { it.id }.toSet()
                    val fileBackup = stageAndInstallConfigFiles(plan.filesToWrite)

                    val applyKeepDbChanges: suspend () -> Unit = {
                        db.deleteOnAppRestore()
                        hopRepo?.getAll()?.forEach { hop ->
                            if (isWgProxyId(hop.src) || isWgProxyId(hop.hop)) {
                                hopRepo.delete(hop)
                            }
                        }
                        clearWgAppMappings(mappingDao)
                        for (entity in plan.entities) {
                            db.insert(entity)
                        }
                        for (hop in plan.hops) {
                            hopRepo?.insert(hop)
                        }
                        if (mappingDao != null) {
                            for (mapping in plan.appMappings) {
                                mappingDao.insert(mapping)
                            }
                        }
                        if (appDb != null) {
                            val sqlDb = appDb.openHelper.writableDatabase
                            sqlDb.execSQL(SQL_CREATE_WG_RESTORE_STATE)
                            sqlDb.execSQL(SQL_UPSERT_WG_RESTORE_COMMITTED)
                        }
                    }

                    var committed = false
                    try {
                        if (appDb != null) {
                            appDb.withTransaction {
                                applyKeepDbChanges()
                            }
                        } else {
                            applyKeepDbChanges()
                        }
                        committed = true
                    } finally {
                        if (!committed) {
                            val postPhase = if (appDb != null) {
                                queryWgRestorePhase(appDb)
                            } else {
                                WgRestorePhase.IDLE
                            }
                            if (postPhase == WgRestorePhase.IDLE || postPhase == WgRestorePhase.PENDING) {
                                restoreLiveFileBackup(fileBackup)
                                if (appDb == null) {
                                    backupDbConfs.forEach { runCatching { db.insert(it) } }
                                    backupHops.forEach { runCatching { hopRepo?.insert(it) } }
                                    backupAppMappings.forEach { runCatching { mappingDao?.insert(it) } }
                                }
                            }
                        }
                    }

                    syncProxyCacheAfterRestore(backupDbConfs, replayedIds)
                    cleanupStaleConfigFiles(replayedIds)
                    reconcileProxyState(db.getWgConfigs(), manifest)
                    deleteDirQuietly(tempDir)
                    return finishRestoreCleanup(preserveDir, manifestFile, appDb)
                }

                WgRestorePolicy.MERGE_INACTIVE -> {
                    val hopRepo = hopRepoOrNull()
                    val backupDbConfs = db.getWgConfigs().sortedBy { it.id }
                    val backupHops =
                        hopRepo?.getAll()?.filter { isWgProxyId(it.src) || isWgProxyId(it.hop) }
                            ?: emptyList()
                    val pairedBackupConfs = backupDbConfs.mapNotNull { cfg ->
                        val confFile = findTempConfFile(tempDir, cfg.id)
                        if (confFile != null && confFile.exists()) {
                            cfg to confFile.readBytes()
                        } else {
                            Logger.w(
                                LOG_TAG_PROXY,
                                "performRestore(MERGE_INACTIVE): missing .conf for backup entry ${cfg.id}/${cfg.name}, skipping"
                            )
                            null
                        }
                    }

                    // Stage all preserved and merged records in memory before mutating the DB
                    // so a merge failure cannot leave backup configs deleted and unmerged.
                    val mappingDao = appDb?.wgApplicationMappingDao()
                    val backupAppMappings =
                        mappingDao?.getWgAppMapping()?.filter { isWgProxyId(it.proxyId) }
                            ?: emptyList()
                    val preservedPlan = preparePreservedConfigsAndHops(manifest, preserveDir)
                    val existingKeys = mutableSetOf<WgKeyIdentity>()
                    val existingLowerNames = mutableSetOf<String>()
                    preservedPlan.confTexts.values.forEach { confText ->
                        extractWgKeyIdentity(confText)?.let { existingKeys.add(it) }
                    }
                    preservedPlan.entities.forEach { cfg ->
                        existingLowerNames.add(cfg.name.lowercase(Locale.ROOT))
                    }

                    val filesToWrite = LinkedHashMap<String, String>()
                    filesToWrite.putAll(preservedPlan.filesToWrite)

                    val replayedIds = preservedPlan.entities.map { it.id }.toSet()
                    val finalIds = replayedIds.toMutableSet()
                    var nextId = maxOf(replayedIds.maxOrNull() ?: 1, 1) + 1
                    val idRemap = mutableMapOf<Int, Int>()
                    val mergedEntities = mutableListOf<WgConfigFiles>()

                    for ((backupCfg, confBytes) in pairedBackupConfs) {
                        val confText = confBytes.toString(Charsets.UTF_8)
                        val keyId = extractWgKeyIdentity(confText)
                        if (keyId != null && keyId in existingKeys) {
                            Logger.i(
                                LOG_TAG_PROXY,
                                "performRestore(MERGE_INACTIVE): skipping exact-key duplicate ${backupCfg.id}/${backupCfg.name}"
                            )
                            continue
                        }
                        val newId = nextId++
                        val finalName = disambiguateWgName(backupCfg.name, existingLowerNames)
                        val fileName = getConfigFileName(newId)
                        filesToWrite[fileName] = confText
                        val canonicalFile = File(getConfigFilePath(), fileName)
                        val merged = WgConfigFiles(
                            id = newId,
                            name = finalName,
                            configPath = canonicalFile.absolutePath,
                            serverResponse = backupCfg.serverResponse,
                            isActive = false,
                            isCatchAll = false,
                            isLockdown = false,
                            oneWireGuard = false,
                            useOnlyOnMetered = backupCfg.useOnlyOnMetered,
                            isDeletable = backupCfg.isDeletable,
                            ssidEnabled = backupCfg.ssidEnabled,
                            ssids = backupCfg.ssids
                        ).apply { modifiedTs = backupCfg.modifiedTs }
                        mergedEntities.add(merged)
                        idRemap[backupCfg.id] = newId
                        if (keyId != null) existingKeys.add(keyId)
                        finalIds.add(newId)
                    }

                    val mergedHops = mutableListOf<WgHopMap>()
                    for (h in backupHops) {
                        val oldSrc = extractWgNumericId(h.src)
                        val oldHop = extractWgNumericId(h.hop)
                        if (oldSrc != null && oldHop != null) {
                            val newSrc = idRemap[oldSrc]
                            val newHop = idRemap[oldHop]
                            if (newSrc != null && newHop != null) {
                                mergedHops.add(
                                    WgHopMap(
                                        0,
                                        "$ID_WG_BASE$newSrc",
                                        "$ID_WG_BASE$newHop",
                                        false,
                                        ""
                                    )
                                )
                            }
                        }
                    }

                    // Stage new .conf files outside the live directory first, then install with
                    // compensating rollback so a partial write never leaves mismatched live files.
                    val fileBackup = stageAndInstallConfigFiles(filesToWrite)

                    val applyDbChanges: suspend () -> Unit = {
                        db.deleteOnAppRestore()
                        hopRepo?.getAll()?.forEach { hop ->
                            if (isWgProxyId(hop.src) || isWgProxyId(hop.hop)) {
                                hopRepo.delete(hop)
                            }
                        }
                        // Deliberately remove backup wg* app mappings before replaying preserved
                        // local mappings so no backup row can point at a local tunnel sharing an ID.
                        clearWgAppMappings(mappingDao)
                        for (entity in preservedPlan.entities) {
                            db.insert(entity)
                        }
                        for (hop in preservedPlan.hops) {
                            hopRepo?.insert(hop)
                        }
                        if (mappingDao != null) {
                            for (mapping in preservedPlan.appMappings) {
                                mappingDao.insert(mapping)
                            }
                        }
                        for (merged in mergedEntities) {
                            db.insert(merged)
                        }
                        for (hop in mergedHops) {
                            hopRepo?.insert(hop)
                        }
                        if (appDb != null) {
                            val sqlDb = appDb.openHelper.writableDatabase
                            sqlDb.execSQL(SQL_CREATE_WG_RESTORE_STATE)
                            sqlDb.execSQL(SQL_UPSERT_WG_RESTORE_COMMITTED)
                        }
                    }

                    var committed = false
                    try {
                        if (appDb != null) {
                            appDb.withTransaction {
                                applyDbChanges()
                            }
                        } else {
                            applyDbChanges()
                        }
                        committed = true
                    } finally {
                        if (!committed) {
                            val postPhase = if (appDb != null) {
                                queryWgRestorePhase(appDb)
                            } else {
                                WgRestorePhase.IDLE
                            }
                            if (postPhase == WgRestorePhase.IDLE || postPhase == WgRestorePhase.PENDING) {
                                restoreLiveFileBackup(fileBackup)
                                if (appDb == null) {
                                    // Best-effort rollback when no Room AppDatabase is bound (e.g. unit tests)
                                    backupDbConfs.forEach { runCatching { db.insert(it) } }
                                    backupHops.forEach { runCatching { hopRepo?.insert(it) } }
                                    backupAppMappings.forEach { runCatching { mappingDao?.insert(it) } }
                                }
                            }
                        }
                    }

                    syncProxyCacheAfterRestore(backupDbConfs, replayedIds)
                    cleanupStaleConfigFiles(finalIds)
                    reconcileProxyState(db.getWgConfigs(), manifest)
                    deleteDirQuietly(tempDir)
                    return finishRestoreCleanup(preserveDir, manifestFile, appDb)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "performRestore: err restoring wg configs, ${e.message}", e)
            return false
        }
    }

    private data class LiveFileBackup(
        val originalContents: Map<String, ByteArray?>
    )

    private suspend fun stageAndInstallConfigFiles(
        filesToWrite: Map<String, String>
    ): LiveFileBackup {
        val stageDir = File(applicationContext.filesDir, "temp_wireguard_stage")
        deleteDirQuietly(stageDir)
        stageDir.mkdirs()

        val originalContents = LinkedHashMap<String, ByteArray?>()
        val liveDir = WireguardConfigFileManager.getConfigDirectory(applicationContext)
        try {
            // Stage every file outside the live directory before mutating any live file.
            for ((fileName, confText) in filesToWrite) {
                WireguardConfigFileManager.write(File(stageDir, fileName), confText)
            }
            for ((fileName, _) in filesToWrite) {
                val target = File(liveDir, fileName)
                originalContents[fileName] = if (target.exists()) target.readBytes() else null
            }
            for ((fileName, confText) in filesToWrite) {
                WireguardConfigFileManager.write(applicationContext, confText, fileName)
            }
            return LiveFileBackup(originalContents)
        } catch (t: Throwable) {
            restoreLiveFileBackup(LiveFileBackup(originalContents))
            throw t
        } finally {
            deleteDirQuietly(stageDir)
        }
    }

    private fun restoreLiveFileBackup(backup: LiveFileBackup) {
        val liveDir = File(getConfigFilePath())
        for ((fileName, previousBytes) in backup.originalContents) {
            val target = File(liveDir, fileName)
            runCatching {
                if (previousBytes == null) {
                    if (target.exists()) target.delete()
                } else {
                    target.parentFile?.mkdirs()
                    target.writeBytes(previousBytes)
                }
            }.onFailure { ex ->
                Logger.w(LOG_TAG_PROXY, "restoreLiveFileBackup: failed restoring $fileName: ${ex.message}")
            }
        }
    }

    @VisibleForTesting
    internal fun moveAtomically(source: File, target: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
                return
            } catch (e: AtomicMoveNotSupportedException) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "moveAtomically: ATOMIC_MOVE unsupported for ${target.absolutePath}, falling back to REPLACE_EXISTING: ${e.message}"
                )
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
                return
            }
        }
        // API 23-25 fallback: POSIX rename(2) via File.renameTo replaces target atomically on same FS.
        if (!source.renameTo(target)) {
            throw IOException("renameTo failed: ${source.absolutePath} -> ${target.absolutePath}")
        }
    }

    private fun clearWgAppMappings(mappingDao: ProxyApplicationMappingDAO?) {
        mappingDao?.getWgAppMapping()?.forEach { mapping ->
            if (isWgProxyId(mapping.proxyId)) {
                mappingDao.delete(mapping)
            }
        }
    }

    private suspend fun syncProxyCacheAfterRestore(
        backupConfs: List<WgConfigFiles>,
        replayedIds: Set<Int>
    ) {
        // Never invoke removeProxyId() for IDs preserved in this restore, because it deletes
        // rows matching that proxyId from both cache and DB.
        backupConfs.forEach { cfg ->
            if (cfg.id !in replayedIds) {
                ProxyManager.removeProxyId("$ID_WG_BASE${cfg.id}")
            }
        }
        runCatching { ProxyManager.load() }
            .onFailure { ex ->
                Logger.w(LOG_TAG_PROXY, "syncProxyCacheAfterRestore: ProxyManager.load() failed: ${ex.message}")
            }
    }

    internal const val WG_RESTORE_STATE_TABLE = "_wg_restore_state"
    internal const val SQL_CREATE_WG_RESTORE_STATE =
        "CREATE TABLE IF NOT EXISTS _wg_restore_state (id INTEGER PRIMARY KEY CHECK (id = 1), phase TEXT NOT NULL)"
    internal const val SQL_UPSERT_WG_RESTORE_PENDING =
        "INSERT OR REPLACE INTO _wg_restore_state (id, phase) VALUES (1, 'PENDING')"
    internal const val SQL_UPSERT_WG_RESTORE_COMMITTED =
        "INSERT OR REPLACE INTO _wg_restore_state (id, phase) VALUES (1, 'COMMITTED')"
    internal const val SQL_DROP_WG_RESTORE_STATE =
        "DROP TABLE IF EXISTS _wg_restore_state"

    internal enum class WgRestorePhase { IDLE, PENDING, COMMITTED, ERROR }

    internal fun stampWgRestorePending(appDb: AppDatabase?): Boolean {
        if (appDb == null) return false
        return try {
            val sqlDb = appDb.openHelper.writableDatabase
            sqlDb.execSQL(SQL_CREATE_WG_RESTORE_STATE)
            sqlDb.execSQL(SQL_UPSERT_WG_RESTORE_PENDING)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(
                LOG_TAG_PROXY,
                "stampWgRestorePending: failed stamping PENDING state: ${e.message}"
            )
            false
        }
    }

    internal fun queryWgRestorePhase(appDb: AppDatabase?): WgRestorePhase {
        if (appDb == null) return WgRestorePhase.ERROR
        return try {
            val sqlDb = appDb.openHelper.writableDatabase
            val hasTable = sqlDb.query(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
                arrayOf(WG_RESTORE_STATE_TABLE)
            ).use { it.moveToFirst() }
            if (!hasTable) return WgRestorePhase.IDLE
            sqlDb.query(
                "SELECT phase FROM $WG_RESTORE_STATE_TABLE WHERE id = 1"
            ).use { cursor ->
                if (!cursor.moveToFirst()) return@use WgRestorePhase.IDLE
                when (cursor.getString(0)) {
                    "PENDING" -> WgRestorePhase.PENDING
                    "COMMITTED" -> WgRestorePhase.COMMITTED
                    else -> {
                        Logger.w(
                            LOG_TAG_PROXY,
                            "queryWgRestorePhase: unexpected phase '${cursor.getString(0)}'"
                        )
                        WgRestorePhase.ERROR
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(
                LOG_TAG_PROXY,
                "queryWgRestorePhase: failed reading $WG_RESTORE_STATE_TABLE: ${e.message}"
            )
            WgRestorePhase.ERROR
        }
    }

    internal fun clearWgRestoreState(appDb: AppDatabase?): Boolean {
        if (appDb == null) return false
        return try {
            appDb.openHelper.writableDatabase.execSQL(SQL_DROP_WG_RESTORE_STATE)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(
                LOG_TAG_PROXY,
                "clearWgRestoreState: failed dropping $WG_RESTORE_STATE_TABLE: ${e.message}"
            )
            false
        }
    }

    private fun extractWgNumericId(pid: String): Int? {
        if (!isWgProxyId(pid)) return null
        return pid.substring(ID_WG_BASE.length).toIntOrNull()
    }

    private fun findTempConfFile(tempDir: File, id: Int): File? {
        val primary = File(tempDir, "$id.conf")
        if (primary.exists()) return primary
        val fallback = File(tempDir, getConfigFileName(id))
        return if (fallback.exists()) fallback else null
    }

    private suspend fun clearBackupWgTables(
        backupConfs: List<WgConfigFiles>,
        hopRepo: WgHopMapRepository?
    ) {
        backupConfs.forEach { ProxyManager.removeProxyId("$ID_WG_BASE${it.id}") }
        db.deleteOnAppRestore()
        hopRepo?.getAll()?.forEach { hop ->
            if (isWgProxyId(hop.src) || isWgProxyId(hop.hop)) {
                hopRepo.delete(hop)
            }
        }
    }

    private data class PreservedReplayPlan(
        val entities: List<WgConfigFiles>,
        val confTexts: Map<Int, String>,
        val filesToWrite: Map<String, String>,
        val hops: List<WgHopMap>,
        val appMappings: List<ProxyApplicationMapping>
    )

    private fun preparePreservedConfigsAndHops(
        manifest: WgRestoreManifest,
        preserveDir: File
    ): PreservedReplayPlan {
        val entities = mutableListOf<WgConfigFiles>()
        val confTexts = linkedMapOf<Int, String>()
        val filesToWrite = linkedMapOf<String, String>()
        val replayedIds = mutableSetOf<Int>()
        for (entry in manifest.configs) {
            val preservedFile =
                if (entry.confFileName.isNotBlank()) File(preserveDir, entry.confFileName) else null
            val canonicalFile = File(getConfigFilePath(), getConfigFileName(entry.id))
            val legacyFile = if (entry.configPath.isNotBlank()) File(entry.configPath) else null
            val sourceFile = when {
                preservedFile != null && preservedFile.isFile -> preservedFile
                canonicalFile.isFile -> canonicalFile
                legacyFile != null && legacyFile.isFile -> legacyFile
                else -> null
            }
            if (sourceFile == null) {
                Logger.e(
                    LOG_TAG_PROXY,
                    "replayPreservedConfigs: missing conf file for preserved config ${entry.id}/${entry.name}"
                )
                throw IllegalStateException("missing preserved conf for ${entry.id}")
            }
            val confText = sourceFile.readBytes().toString(Charsets.UTF_8)
            val fileName = getConfigFileName(entry.id)
            val targetPath = File(getConfigFilePath(), fileName).absolutePath
            val entity = WgConfigFiles(
                id = entry.id,
                name = entry.name,
                configPath = targetPath,
                serverResponse = entry.serverResponse,
                isActive = entry.isActive,
                isCatchAll = entry.isCatchAll,
                isLockdown = entry.isLockdown,
                oneWireGuard = entry.oneWireGuard,
                useOnlyOnMetered = entry.useOnlyOnMetered,
                isDeletable = entry.isDeletable,
                ssidEnabled = entry.ssidEnabled,
                ssids = entry.ssids
            ).apply { modifiedTs = entry.modifiedTs }
            entities.add(entity)
            confTexts[entry.id] = confText
            filesToWrite[fileName] = confText
            replayedIds.add(entry.id)
        }

        val hops = mutableListOf<WgHopMap>()
        for (h in manifest.hops) {
            val srcOk = !isWgProxyId(h.src) || extractWgNumericId(h.src) in replayedIds
            val hopOk = !isWgProxyId(h.hop) || extractWgNumericId(h.hop) in replayedIds
            if (srcOk && hopOk) {
                hops.add(WgHopMap(0, h.src, h.hop, h.isActive, h.status))
            }
        }
        val appMappings =
            if (manifest.appMappings.isNotEmpty() && replayedIds.isNotEmpty()) {
                manifest.appMappings
                    .filter { extractWgNumericId(it.proxyId) in replayedIds }
                    .map { m ->
                        ProxyApplicationMapping(
                            uid = m.uid,
                            packageName = m.packageName,
                            appName = m.appName,
                            proxyName = m.proxyName,
                            isActive = m.isActive,
                            proxyId = m.proxyId
                        )
                    }
            } else {
                emptyList()
            }
        return PreservedReplayPlan(
            entities = entities,
            confTexts = confTexts,
            filesToWrite = filesToWrite,
            hops = hops,
            appMappings = appMappings
        )
    }

    private suspend fun replayPreservedConfigsAndHops(
        manifest: WgRestoreManifest,
        preserveDir: File,
        hopRepo: WgHopMapRepository?
    ): Map<Int, Pair<WgConfigFiles, String>> {
        val plan = preparePreservedConfigsAndHops(manifest, preserveDir)
        val replayed = linkedMapOf<Int, Pair<WgConfigFiles, String>>()
        for ((fileName, confText) in plan.filesToWrite) {
            WireguardConfigFileManager.write(applicationContext, confText, fileName)
        }
        for (entity in plan.entities) {
            db.insert(entity)
            val confText = plan.confTexts[entity.id].orEmpty()
            replayed[entity.id] = entity to confText
        }
        for (hop in plan.hops) {
            hopRepo?.insert(hop)
        }
        if (plan.appMappings.isNotEmpty()) {
            val appDb = runCatching { getKoin().getOrNull<AppDatabase>() }.getOrNull()
            val mappingDao = appDb?.wgApplicationMappingDao()
            if (mappingDao != null) {
                for (mapping in plan.appMappings) {
                    mappingDao.insert(mapping)
                }
            }
        }
        return replayed
    }

    private suspend fun cleanupStaleConfigFiles(validIds: Set<Int>) {
        val configDir = WireguardConfigFileManager.getConfigDirectory(applicationContext)
        val files = configDir.listFiles() ?: return
        val regex = Regex("^wg(\\d+)\\.conf$")
        for (file in files) {
            val match = regex.matchEntire(file.name) ?: continue
            val id = match.groupValues[1].toIntOrNull() ?: continue
            if (id !in validIds) {
                WireguardConfigFileManager.delete(file)
            }
        }
    }

    private fun reconcileProxyState(configs: List<WgConfigFiles>, manifest: WgRestoreManifest) {
        val backupProvider = persistentState.proxyProvider
        val canRestoreLocalWg =
            backupProvider == AppConfig.ProxyProvider.NONE.name ||
                backupProvider == AppConfig.ProxyProvider.ORBOT.name
        if (configs.any { it.isActive } &&
            manifest.localProxyProvider == AppConfig.ProxyProvider.WIREGUARD.name &&
            canRestoreLocalWg
        ) {
            persistentState.proxyProvider = AppConfig.ProxyProvider.WIREGUARD.name
            persistentState.proxyType = manifest.localProxyType
        } else if (configs.none { it.isActive } &&
            persistentState.proxyProvider == AppConfig.ProxyProvider.WIREGUARD.name
        ) {
            persistentState.proxyProvider = AppConfig.ProxyProvider.NONE.name
            persistentState.proxyType = AppConfig.ProxyType.NONE.name
        }
    }

    // Restore state lifecycle:
    // PENDING -> COMMITTED -> CLEANED (row/table dropped in finishRestoreCleanup)
    private fun finishRestoreCleanup(
        preserveDir: File,
        manifestFile: File,
        appDb: AppDatabase? = null
    ): Boolean {
        if (appDb != null && !clearWgRestoreState(appDb)) {
            Logger.e(
                LOG_TAG_PROXY,
                "finishRestoreCleanup: failed to drop $WG_RESTORE_STATE_TABLE; retaining manifest for retry"
            )
            return false
        }
        deleteDirQuietly(preserveDir)
        if (manifestFile.exists() && !manifestFile.delete()) {
            Logger.e(
                LOG_TAG_PROXY,
                "performRestore: failed to remove ${BackupHelper.WG_RESTORE_MANIFEST_FILE}; retaining restore state for retry"
            )
            return false
        }
        return true
    }

    private fun deleteDirQuietly(dir: File) {
        if (!dir.exists()) return
        if (!Utilities.deleteRecursive(dir)) {
            dir.deleteRecursively()
        }
    }

    private suspend fun performLegacyRestore(): Boolean {
        try {
            // during restore process, plain text wg configs are present in the temp dir
            // move the files to the wireguard directory and load the configs
            val tempDir = File(applicationContext.filesDir, TEMP_WG_DIR)
            val dbconfs = db.getWgConfigs()

            val tempFiles = tempDir.listFiles()?.filter { it.name.endsWith(".conf") } ?: emptyList()
            Logger.i(
                LOG_TAG_PROXY,
                "performRestore: temp dir .conf files: ${tempFiles.size} (${tempFiles.joinToString { it.name }}), db size: ${dbconfs.size}"
            )

            if (tempFiles.isEmpty() && dbconfs.isEmpty()) {
                if (tempDir.exists() && !Utilities.deleteRecursive(tempDir)) {
                    tempDir.deleteRecursively()
                }
                clearLegacyRestoreInstalledIds()
                Logger.i(LOG_TAG_PROXY, "performRestore: no temp files and no db entries, nothing to restore")
                return true
            }

            if (tempFiles.isEmpty()) {
                // Clean up an empty leftover temp dir (e.g. interrupted cleanup after a
                // successful restore), then preserve only rows that THIS restore proved it
                // installed (never bind to a pre-existing same-ID live wg<id>.conf).
                if (tempDir.exists()) {
                    val isResidueDeleted = Utilities.deleteRecursive(tempDir)
                    if (!isResidueDeleted) {
                        tempDir.deleteRecursively()
                    }
                }
                val provenInstalledIds = readLegacyRestoreInstalledIds()
                val missingConfigs = dbconfs.filter { c ->
                    c.id !in provenInstalledIds || !resolveConfigFile(c.id, c.configPath).exists()
                }
                if (missingConfigs.isEmpty()) {
                    Logger.i(
                        LOG_TAG_PROXY,
                        "performRestore: no temp .conf files and all ${dbconfs.size} configs have restore proof and exist; keeping restored configs enabled"
                    )
                    return true
                }
                Logger.w(
                    LOG_TAG_PROXY,
                    "performRestore: db has ${dbconfs.size} entries and no temp .conf files found; disabling ${missingConfigs.size} unmatched/unproven configs"
                )
                missingConfigs.forEach { c ->
                    db.disableConfig(c.id)
                    if (c.isActive) {
                        VpnController.removeWireGuardProxy(c.id)
                    }
                }
                return true
            }

            if (dbconfs.isEmpty()) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "performRestore: ${tempFiles.size} temp .conf files found but db has 0 entries. Files cannot be restored without db metadata. Preserving temp files for manual recovery."
                )
                return true
            }

            val restoredIds = mutableSetOf<Int>()
            val matchedFileNames = mutableSetOf<String>()
            var hadFailure = false

            suspend fun deleteOrphanedConfig(id: Int) {
                val proxyId = ID_WG_BASE + id
                db.deleteConfig(id)
                ProxyManager.removeProxyId(proxyId)
                WgHopManager.handleWgDelete(id)
                wgHopMapDb.deleteBySrcOrHop(proxyId)
            }

            dbconfs.forEach { c ->
                // for each database entry, check for $id.conf or fallback wg$id.conf in tempDir
                // move the file to the canonical wireguard directory path
                val primaryFile = File(tempDir, "${c.id}.conf")
                val fallbackFile = File(tempDir, getConfigFileName(c.id))
                val file = when {
                    primaryFile.exists() -> primaryFile
                    fallbackFile.exists() -> fallbackFile
                    else -> primaryFile
                }
                if (file.exists()) {
                    Logger.i(LOG_TAG_PROXY, "performRestore: file exists: ${file.absolutePath} (${file.length()} bytes), proceed restore for config ${c.id}/${c.name}")
                } else {
                    Logger.w(LOG_TAG_PROXY, "performRestore: no matching wg file for db entry ${c.id}/${c.name}, expected: ${primaryFile.absolutePath} or ${fallbackFile.absolutePath}, deleting config entry")
                    deleteOrphanedConfig(c.id)
                    return@forEach
                }
                // Rebase configPath to the canonical files/wireguard/wg<id>.conf path so restores
                // across Android user IDs, work profiles, or package variants succeed cleanly.
                val targetFile = File(getConfigFilePath(), getConfigFileName(c.id))
                if (targetFile.parentFile == null) {
                    hadFailure = true
                    Logger.e(LOG_TAG_PROXY, "performRestore: wg restore failed, invalid path: ${targetFile.absolutePath}")
                    return@forEach
                }
                try {
                    val bytes = file.readBytes()
                    Logger.i(LOG_TAG_PROXY, "performRestore: read ${bytes.size} bytes from ${file.name}")
                    atomicWriteBytes(targetFile, bytes)
                    if (c.configPath != targetFile.absolutePath) {
                        c.configPath = targetFile.absolutePath
                        db.update(c)
                    }
                    restoredIds.add(c.id)
                    matchedFileNames.add(file.name)
                    Logger.i(LOG_TAG_PROXY, "performRestore: restored wg config: ${c.id}, ${c.name} -> ${targetFile.absolutePath}")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    hadFailure = true
                    Logger.e(
                        LOG_TAG_PROXY,
                        "performRestore: failure restoring wg config: ${c.id}, ${c.name}, err: ${e.message}",
                        e
                    )
                }
            }

            // Persist durable proof of which IDs THIS restore actually installed before
            // removing tempDir so an empty-temp replay never binds to unrelated pre-existing files.
            writeLegacyRestoreInstalledIds(restoredIds)

            if (hadFailure) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "performRestore: legacy restore failed for one or more configs (restored=${restoredIds.size}/${dbconfs.size}); preserving temp dir for retry"
                )
                return false
            }

            // identify files that were not matched to any db entry
            val unmatchedFiles = tempFiles.filter { it.name !in matchedFileNames }.map { it.name }

            if (unmatchedFiles.isNotEmpty()) {
                Logger.w(
                    LOG_TAG_PROXY,
                    "performRestore: ${unmatchedFiles.size} temp .conf files unmatched to any db entry: ${unmatchedFiles.joinToString()}. Preserving temp dir for manual recovery."
                )
                // do not delete temp dir, unmatched files may be needed
                return true
            }

            Logger.i(LOG_TAG_PROXY, "performRestore: successfully restored ${restoredIds.size} configs, cleaning up temp dir")
            val isResidueDeleted = Utilities.deleteRecursive(tempDir)
            if (isResidueDeleted) {
                Logger.i(LOG_TAG_PROXY, "deleted residue temp wg files: ${tempDir.absolutePath}")
            } else {
                Logger.w(
                    LOG_TAG_PROXY,
                    "failed to delete residue temp wg files: ${tempDir.absolutePath}"
                )
                tempDir.deleteRecursively()
            }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "performRestore: err restoring wg configs, ${e.message}", e)
            return false
        }
    }

    fun oneWireGuardEnabled(): Boolean {
        return mappings.any { it.oneWireGuard && it.isActive }
    }

    fun getActiveSsidEnabledConfigs(): List<WgConfigFilesImmutable> {
        return mappings.filter { it.ssidEnabled && it.isActive }
    }

    fun getOneWireGuardProxyId(): Int? {
        return mappings.find { it.oneWireGuard && it.isActive }?.id
    }

    fun getActiveCatchAllConfig(): List<WgConfigFilesImmutable> {
        return mappings.filter { it.isActive && it.isCatchAll }
    }

    private fun io(f: suspend () -> Unit) {
        CoroutineScope(Dispatchers.IO).launch { f() }
    }
}
