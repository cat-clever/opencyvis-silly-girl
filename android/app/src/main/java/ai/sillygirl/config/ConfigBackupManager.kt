package ai.sillygirl.config

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import ai.sillygirl.AppIconManager
import ai.sillygirl.db.AppDatabase
import ai.sillygirl.db.BundledSkills
import ai.sillygirl.db.ChatMessageEntity
import ai.sillygirl.db.ConversationEntity
import ai.sillygirl.db.GlobalMemoryEntity
import ai.sillygirl.db.OpenVpnProfileEntity
import ai.sillygirl.db.ProxyProfileEntity
import ai.sillygirl.db.ProxySubscriptionEntity
import ai.sillygirl.db.RoutineEntity
import ai.sillygirl.db.SkillEntity
import ai.sillygirl.db.SkillRepository
import ai.sillygirl.proxy.DualProxyVpnService
import ai.sillygirl.proxy.OvpnParser
import ai.sillygirl.proxy.ProxyRepository
import ai.sillygirl.proxy.ProxySecretCrypto
import ai.sillygirl.proxy.VpnConnectionState
import ai.sillygirl.proxy.VpnStatusStore
import ai.sillygirl.soul.SoulIcon
import ai.sillygirl.soul.SoulStore
import ai.sillygirl.ui.MessageType
import ai.sillygirl.update.AppUpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Full configuration backup & restore for seamless device migration.
 *
 * Exports and restores:
 * - All configuration SharedPreferences (main settings, AI profiles, sub-agents,
 *   IM channels, Web Remote & FRP, notification forwarding, security/blacklist,
 *   appearance/icon, ACP servers, browser settings, sandbox mirrors/DNS/mounts)
 * - File-backed configs (MCP servers, browser bookmarks, active SOUL.md & Soul library,
 *   user-installed skills and their scripts/assets)
 * - Room DB user configs (Global Memories, Routines/Schedules, Conversations & messages,
 *   and user Skills metadata)
 *
 * Device-bound wireless ADB pairing keys (`adb_key`, `adb_connection`,
 * `setup_progress`) are intentionally excluded because ADB pairing is tied
 * to each physical device's wireless debugging daemon.
 */
object ConfigBackupManager {

    const val BACKUP_FORMAT = "sillygirl_config_backup"
    const val BACKUP_VERSION = 1

    private const val ZIP_ENTRY_MANIFEST = "manifest.json"
    private const val ZIP_ENTRY_PAYLOAD = "config.enc"
    private const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val KDF_ITERATIONS = 120_000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"

    class DecryptionException(message: String, cause: Throwable? = null) : Exception(message, cause)

    /**
     * All SharedPreferences files included in full migration backups.
     */
    val BACKUP_PREFS_NAMES = listOf(
        ConfigRepository.PREFS_NAME, // "sillygirl_config": AI, IM, Web Remote, FRP, Security, SubAgents, UI, etc.
        "sillygirl_profiles",        // Saved AI provider profiles
        "sillygirl_acp_servers",     // Remote ACP server configs
        "browser_settings",          // Built-in browser preferences
        "mirror_settings",           // Linux sandbox apt/apk/pip/npm mirrors
        "container_network",         // Linux sandbox DNS config
        "sillygirl_external_mounts", // External mounted folder entries
    )

    private const val FILE_MCP_SERVERS = "alpine-rootfs/var/sillygirl/mcp-servers/servers.json"
    private const val FILE_BROWSER_BOOKMARKS = "browser_bookmarks.json"
    private const val FILE_SOUL_MD = "sillygirl-global/memory/SOUL.md"
    private const val FILE_SOUL_ICON = "sillygirl-global/memory/${SoulIcon.SIDECAR_NAME}"
    private const val FILE_PROXY_SELECTION_STATE = "mihomo/selection_state.json"
    private const val DIR_SOUL_LIBRARY = "sillygirl-global/memory/souls"
    private const val DIR_SKILLS = "sillygirl-global/skills"
    private const val MAX_SKILL_FILE_BYTES = 4 * 1024 * 1024
    private const val MAX_SKILL_TOTAL_BYTES = 32 * 1024 * 1024
    private const val MAX_SKILL_FILES = 200

    data class BackupSummary(
        val formatVersion: Int,
        val exportedAt: Long,
        val appVersion: String,
        val prefFilesCount: Int,
        val totalPrefKeys: Int,
        val aiProfilesCount: Int,
        val acpServersCount: Int,
        val mcpServersCount: Int,
        val hasSoul: Boolean,
        val soulLibraryFilesCount: Int,
        val memoriesCount: Int,
        val routinesCount: Int,
        val bookmarksCount: Int,
        val skillsCount: Int = 0,
        val internalTunnelsCount: Int = 0,
        val proxyNodesCount: Int = 0,
        val proxySubscriptionsCount: Int = 0,
        val hasProxyState: Boolean = false,
        val conversationsCount: Int = 0,
        val messagesCount: Int = 0,
    )

    /**
     * Exports all portable configuration into a pretty-printed JSON string.
     */
    suspend fun exportToJson(
        context: Context,
        includeDatabase: Boolean = true,
    ): String = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val root = JSONObject().apply {
            put("format", BACKUP_FORMAT)
            put("version", BACKUP_VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("appVersion", AppUpdateManager.currentVersionName(appContext))
        }

        // 1. SharedPreferences
        val prefsObj = JSONObject()
        for (name in BACKUP_PREFS_NAMES) {
            val prefs = appContext.getSharedPreferences(name, Context.MODE_PRIVATE)
            val serialized = serializeSharedPreferences(prefs)
            if (serialized.length() > 0) {
                prefsObj.put(name, serialized)
            }
        }
        root.put("sharedPreferences", prefsObj)

        // 2. File-backed configs
        val filesObj = JSONObject()
        readTextFileIfPresent(File(appContext.filesDir, FILE_MCP_SERVERS))?.let {
            filesObj.put("mcp_servers", it)
        }
        readTextFileIfPresent(File(appContext.filesDir, FILE_BROWSER_BOOKMARKS))?.let {
            filesObj.put("browser_bookmarks", it)
        }
        readTextFileIfPresent(File(appContext.filesDir, FILE_SOUL_MD))?.let {
            filesObj.put("soul_md", it)
        }
        readTextFileIfPresent(File(appContext.filesDir, FILE_SOUL_ICON))?.let {
            filesObj.put("soul_icon", it)
        }
        readTextFileIfPresent(File(appContext.filesDir, FILE_PROXY_SELECTION_STATE))?.let {
            filesObj.put("proxy_selection_state", it)
        }
        val soulsDir = File(appContext.filesDir, DIR_SOUL_LIBRARY)
        if (soulsDir.isDirectory) {
            val libObj = JSONObject()
            soulsDir.listFiles()
                ?.filter { it.isFile && isSafeFileName(it.name) }
                ?.sortedBy { it.name }
                ?.forEach { file ->
                    readTextFileIfPresent(file)?.let { content ->
                        libObj.put(file.name, content)
                    }
                }
            if (libObj.length() > 0) {
                filesObj.put("soul_library", libObj)
            }
        }
        root.put("files", filesObj)

        // 3. Room DB (Memories & Routines) + User Skills (files + DB metadata)
        var dbSkillsById: Map<String, SkillEntity> = emptyMap()
        if (includeDatabase) {
            try {
                val db = AppDatabase.getInstance(appContext)
                val memories = db.globalMemoryDao().getAll()
                val memoriesArr = JSONArray()
                for (m in memories) {
                    memoriesArr.put(serializeMemory(m))
                }
                root.put("memories", memoriesArr)

                val routines = db.routineDao().getAllRoutines()
                val routinesArr = JSONArray()
                for (r in routines) {
                    routinesArr.put(serializeRoutine(r))
                }
                root.put("routines", routinesArr)

                dbSkillsById = db.skillDao().getAll().associateBy { it.id }

                val openVpnProfiles = db.openVpnProfileDao().getAll()
                val openVpnArr = JSONArray()
                for (ovpn in openVpnProfiles) {
                    openVpnArr.put(serializeOpenVpnProfile(ovpn))
                }
                root.put("openvpnProfiles", openVpnArr)

                val proxyProfiles = db.proxyProfileDao().getAll()
                val proxyProfilesArr = JSONArray()
                for (p in proxyProfiles) {
                    proxyProfilesArr.put(serializeProxyProfile(p))
                }
                root.put("proxyProfiles", proxyProfilesArr)

                val proxySubscriptions = db.proxySubscriptionDao().getAll()
                val proxySubsArr = JSONArray()
                for (sub in proxySubscriptions) {
                    proxySubsArr.put(serializeProxySubscription(sub))
                }
                root.put("proxySubscriptions", proxySubsArr)

                val chatDao = db.chatDao()
                val conversations = chatDao.getAllConversations()
                val conversationsArr = JSONArray()
                for (conv in conversations) {
                    val messages = chatDao.getMessages(conv.id)
                    conversationsArr.put(serializeConversation(conv, messages))
                }
                root.put("conversations", conversationsArr)
            } catch (_: Exception) {
                // Keep export resilient even if DB is unavailable in isolated unit tests.
            }
        }

        val skillsArr = exportUserSkills(appContext, dbSkillsById)
        root.put("skills", skillsArr)

        root.toString(2)
    }

    /**
     * Generates a readable, high-entropy random backup key (e.g. `SG-XXXX-XXXX-XXXX-XXXX`).
     */
    fun generateRandomKey(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val random = SecureRandom()
        return (1..4).joinToString("-", prefix = "SG-") {
            (1..4).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        }
    }

    /**
     * Exports all portable configuration into a password/key-encrypted ZIP archive:
     * - `manifest.json`: unencrypted metadata + KDF/AES-GCM parameters (no secrets)
     * - `config.enc`: GZIP-compressed JSON encrypted with AES-256-GCM
     */
    suspend fun exportToEncryptedZip(
        context: Context,
        passphrase: String,
        includeDatabase: Boolean = true,
    ): ByteArray = withContext(Dispatchers.IO) {
        val json = exportToJson(context, includeDatabase = includeDatabase)
        encryptJsonToZip(
            jsonString = json,
            passphrase = passphrase,
            appVersion = AppUpdateManager.currentVersionName(context.applicationContext),
        )
    }

    internal fun encryptJsonToZip(
        jsonString: String,
        passphrase: String,
        appVersion: String = "",
    ): ByteArray {
        val keyText = passphrase.trim()
        require(keyText.isNotEmpty()) { "Encryption key must not be empty" }

        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val secretKey = deriveAesKey(keyText, salt, KDF_ITERATIONS)

        val compressedPayload = gzipCompress(jsonString.toByteArray(Charsets.UTF_8))
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(compressedPayload)

        val manifest = JSONObject().apply {
            put("format", BACKUP_FORMAT)
            put("version", BACKUP_VERSION)
            put("encrypted", true)
            put("cipher", CIPHER_TRANSFORMATION)
            put("kdf", KDF_ALGORITHM)
            put("iterations", KDF_ITERATIONS)
            put("compression", "gzip")
            put("salt", Base64.getEncoder().encodeToString(salt))
            put("iv", Base64.getEncoder().encodeToString(iv))
            put("exportedAt", System.currentTimeMillis())
            put("appVersion", appVersion)
        }.toString(2).toByteArray(Charsets.UTF_8)

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry(ZIP_ENTRY_MANIFEST))
            zos.write(manifest)
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(ZIP_ENTRY_PAYLOAD))
            zos.write(ciphertext)
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    /**
     * Checks whether [bytes] begins with the ZIP local file header magic (`PK\x03\x04`).
     */
    fun isZipArchive(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()

    /**
     * Decrypts an encrypted backup ZIP produced by [exportToEncryptedZip] and returns
     * the underlying configuration JSON string.
     */
    fun decryptZipToJson(zipBytes: ByteArray, passphrase: String): Result<String> = runCatching {
        val keyText = passphrase.trim()
        if (keyText.isEmpty()) {
            throw DecryptionException("Decryption key is empty")
        }

        var manifestBytes: ByteArray? = null
        var payloadBytes: ByteArray? = null

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    when (entry.name) {
                        ZIP_ENTRY_MANIFEST -> manifestBytes = zis.readBytes()
                        ZIP_ENTRY_PAYLOAD -> payloadBytes = zis.readBytes()
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val manifestRaw = manifestBytes
            ?: throw DecryptionException("Missing $ZIP_ENTRY_MANIFEST in backup zip")
        val ciphertext = payloadBytes
            ?: throw DecryptionException("Missing $ZIP_ENTRY_PAYLOAD in backup zip")

        val manifest = JSONObject(String(manifestRaw, Charsets.UTF_8))
        val format = manifest.optString("format", "")
        if (format != BACKUP_FORMAT) {
            throw DecryptionException("Not a valid Silly Girl encrypted backup")
        }
        val iterations = manifest.optInt("iterations", KDF_ITERATIONS).coerceIn(10_000, 1_000_000)
        val salt = Base64.getDecoder().decode(manifest.getString("salt"))
        val iv = Base64.getDecoder().decode(manifest.getString("iv"))
        val compression = manifest.optString("compression", "gzip")

        val secretKey = deriveAesKey(keyText, salt, iterations)
        val plaintextCompressed = try {
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw DecryptionException("Invalid key or corrupted backup", e)
        } catch (e: Exception) {
            throw DecryptionException("Decryption failed: ${e.message}", e)
        }

        val jsonBytes = if (compression == "gzip") {
            gzipDecompress(plaintextCompressed)
        } else {
            plaintextCompressed
        }
        String(jsonBytes, Charsets.UTF_8)
    }

    private fun deriveAesKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance(KDF_ALGORITHM)
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, KEY_LENGTH_BITS)
        return try {
            SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun gzipCompress(data: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(data) }
        return baos.toByteArray()
    }

    private fun gzipDecompress(data: ByteArray): ByteArray =
        GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }

    /**
     * Parses and validates a backup JSON string and returns a human-readable summary
     * without mutating any local state.
     */
    fun inspectBackup(jsonString: String): Result<BackupSummary> = runCatching {
        val root = JSONObject(jsonString)
        val format = root.optString("format", "")
        require(format == BACKUP_FORMAT) { "Not a valid Silly Girl configuration backup" }
        val version = root.optInt("version", 0)
        require(version in 1..BACKUP_VERSION) { "Unsupported backup version: $version" }

        val prefsObj = root.optJSONObject("sharedPreferences") ?: JSONObject()
        var totalKeys = 0
        val prefNames = prefsObj.keys()
        while (prefNames.hasNext()) {
            val name = prefNames.next()
            totalKeys += prefsObj.optJSONObject(name)?.length() ?: 0
        }

        val aiProfilesCount = countJsonArrayInPref(prefsObj, "sillygirl_profiles", "profiles_json")
        val acpServersCount = countJsonArrayInPref(prefsObj, "sillygirl_acp_servers", "servers_json")

        val filesObj = root.optJSONObject("files") ?: JSONObject()
        val mcpServersCount = countMcpServers(filesObj.optString("mcp_servers", ""))
        val bookmarksCount = countJsonArrayText(filesObj.optString("browser_bookmarks", ""))
        val hasSoul = filesObj.has("soul_md") && filesObj.optString("soul_md", "").isNotBlank()
        val soulLibCount = filesObj.optJSONObject("soul_library")?.length() ?: 0
        val memoriesCount = root.optJSONArray("memories")?.length() ?: 0
        val routinesCount = root.optJSONArray("routines")?.length() ?: 0
        val skillsCount = root.optJSONArray("skills")?.length() ?: 0
        val openVpnCount = root.optJSONArray("openvpnProfiles")?.length() ?: 0
        var meshTunnelsCount = 0
        var proxyNodesCount = 0
        val proxyProfilesArr = root.optJSONArray("proxyProfiles")
        if (proxyProfilesArr != null) {
            for (i in 0 until proxyProfilesArr.length()) {
                val type = proxyProfilesArr.optJSONObject(i)?.optString("type", "")?.lowercase().orEmpty()
                if (type in ProxyRepository.MESH_TYPES) {
                    meshTunnelsCount++
                } else {
                    proxyNodesCount++
                }
            }
        }
        val proxySubscriptionsCount = root.optJSONArray("proxySubscriptions")?.length() ?: 0
        val hasProxyState = filesObj.has("proxy_selection_state") &&
            filesObj.optString("proxy_selection_state", "").isNotBlank()
        val conversationsArr = root.optJSONArray("conversations")
        val conversationsCount = conversationsArr?.length() ?: 0
        var messagesCount = 0
        if (conversationsArr != null) {
            for (i in 0 until conversationsArr.length()) {
                messagesCount += conversationsArr.optJSONObject(i)
                    ?.optJSONArray("messages")?.length() ?: 0
            }
        }

        BackupSummary(
            formatVersion = version,
            exportedAt = root.optLong("exportedAt", 0L),
            appVersion = root.optString("appVersion", ""),
            prefFilesCount = prefsObj.length(),
            totalPrefKeys = totalKeys,
            aiProfilesCount = aiProfilesCount,
            acpServersCount = acpServersCount,
            mcpServersCount = mcpServersCount,
            hasSoul = hasSoul,
            soulLibraryFilesCount = soulLibCount,
            memoriesCount = memoriesCount,
            routinesCount = routinesCount,
            bookmarksCount = bookmarksCount,
            skillsCount = skillsCount,
            internalTunnelsCount = openVpnCount + meshTunnelsCount,
            proxyNodesCount = proxyNodesCount,
            proxySubscriptionsCount = proxySubscriptionsCount,
            hasProxyState = hasProxyState,
            conversationsCount = conversationsCount,
            messagesCount = messagesCount,
        )
    }

    /**
     * Restores all settings, files, memories, and routines from [jsonString].
     */
    suspend fun importFromJson(
        context: Context,
        jsonString: String,
        includeDatabase: Boolean = true,
        applyRuntimeEffects: Boolean = true,
    ): Result<BackupSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val summary = inspectBackup(jsonString).getOrThrow()
            val root = JSONObject(jsonString)
            val appContext = context.applicationContext

            // 1. Restore SharedPreferences (only whitelisted pref files)
            val prefsObj = root.optJSONObject("sharedPreferences")
            if (prefsObj != null) {
                for (name in BACKUP_PREFS_NAMES) {
                    val entries = prefsObj.optJSONObject(name) ?: continue
                    val prefs = appContext.getSharedPreferences(name, Context.MODE_PRIVATE)
                    restoreSharedPreferences(prefs, entries)
                }
            }

            // 2. Restore file-backed configs
            val filesObj = root.optJSONObject("files")
            if (filesObj != null) {
                if (filesObj.has("mcp_servers")) {
                    writeTextFile(
                        File(appContext.filesDir, FILE_MCP_SERVERS),
                        filesObj.optString("mcp_servers", ""),
                    )
                }
                if (filesObj.has("browser_bookmarks")) {
                    writeTextFile(
                        File(appContext.filesDir, FILE_BROWSER_BOOKMARKS),
                        filesObj.optString("browser_bookmarks", ""),
                    )
                }
                if (filesObj.has("soul_md")) {
                    writeTextFile(
                        File(appContext.filesDir, FILE_SOUL_MD),
                        filesObj.optString("soul_md", ""),
                    )
                }
                if (filesObj.has("soul_icon")) {
                    writeTextFile(
                        File(appContext.filesDir, FILE_SOUL_ICON),
                        filesObj.optString("soul_icon", ""),
                    )
                }
                if (filesObj.has("proxy_selection_state")) {
                    writeTextFile(
                        File(appContext.filesDir, FILE_PROXY_SELECTION_STATE),
                        filesObj.optString("proxy_selection_state", ""),
                    )
                }
                val libObj = filesObj.optJSONObject("soul_library")
                if (libObj != null) {
                    val soulsDir = File(appContext.filesDir, DIR_SOUL_LIBRARY).apply { mkdirs() }
                    val keys = libObj.keys()
                    while (keys.hasNext()) {
                        val fileName = keys.next()
                        if (!isSafeFileName(fileName)) continue
                        writeTextFile(File(soulsDir, fileName), libObj.optString(fileName, ""))
                    }
                }
                if (applyRuntimeEffects) {
                    runCatching { SoulStore.refreshCache(appContext) }
                }
            }

            // 3. Restore Room DB (Memories & Routines) and User Skills (files + DB metadata)
            val db = if (includeDatabase) AppDatabase.getInstance(appContext) else null
            if (db != null) {
                val memoriesArr = root.optJSONArray("memories")
                if (memoriesArr != null) {
                    val dao = db.globalMemoryDao()
                    for (i in 0 until memoriesArr.length()) {
                        val item = memoriesArr.optJSONObject(i) ?: continue
                        val entity = deserializeMemory(item) ?: continue
                        val existing = dao.getByKey(entity.key)
                        if (existing != null) {
                            dao.update(entity.copy(id = existing.id))
                        } else {
                            dao.insert(entity)
                        }
                    }
                }

                val routinesArr = root.optJSONArray("routines")
                if (routinesArr != null) {
                    val dao = db.routineDao()
                    val existingByIdentity = dao.getAllRoutines()
                        .associateBy { "${it.category}|${it.name}" }
                    for (i in 0 until routinesArr.length()) {
                        val item = routinesArr.optJSONObject(i) ?: continue
                        val entity = deserializeRoutine(item) ?: continue
                        val existing = existingByIdentity["${entity.category}|${entity.name}"]
                        if (existing != null) {
                            if (existing.isSystemTask) {
                                // System scheduled tasks are immutable; only restore enabled state.
                                dao.setScheduleEnabled(existing.id, entity.scheduleEnabled)
                            } else {
                                dao.updateRoutine(entity.copy(id = existing.id))
                            }
                        } else if (!entity.isSystemTask) {
                            dao.insertRoutine(entity)
                        }
                    }
                }

                val openVpnArr = root.optJSONArray("openvpnProfiles")
                if (openVpnArr != null) {
                    val dao = db.openVpnProfileDao()
                    for (i in 0 until openVpnArr.length()) {
                        val item = openVpnArr.optJSONObject(i) ?: continue
                        val entity = deserializeOpenVpnProfile(item) ?: continue
                        // Re-encrypt password with the target device's AndroidKeyStore key
                        val secured = entity.copy(
                            password = ProxySecretCrypto.encrypt(entity.password),
                        )
                        dao.upsert(secured)
                    }
                }

                val proxyProfilesArr = root.optJSONArray("proxyProfiles")
                if (proxyProfilesArr != null) {
                    val dao = db.proxyProfileDao()
                    val entities = mutableListOf<ProxyProfileEntity>()
                    for (i in 0 until proxyProfilesArr.length()) {
                        val item = proxyProfilesArr.optJSONObject(i) ?: continue
                        deserializeProxyProfile(item)?.let { entities += it }
                    }
                    if (entities.isNotEmpty()) {
                        dao.upsertAll(entities)
                    }
                }

                val proxySubsArr = root.optJSONArray("proxySubscriptions")
                if (proxySubsArr != null) {
                    val dao = db.proxySubscriptionDao()
                    for (i in 0 until proxySubsArr.length()) {
                        val item = proxySubsArr.optJSONObject(i) ?: continue
                        val entity = deserializeProxySubscription(item) ?: continue
                        dao.upsert(entity)
                    }
                }

                val conversationsArr = root.optJSONArray("conversations")
                if (conversationsArr != null) {
                    val idMap = restoreConversations(db, conversationsArr)
                    remapImChannelConversationIds(appContext, db, idMap)
                }
            }

            val skillsArr = root.optJSONArray("skills")
            if (skillsArr != null) {
                restoreUserSkills(appContext, skillsArr, db)
            }

            // 4. Sync immediate runtime effects (theme, launcher icon, live dual-proxy hot reload)
            if (applyRuntimeEffects) {
                runCatching { AppIconManager.sync(appContext) }
                if (summary.hasProxyState ||
                    summary.internalTunnelsCount > 0 ||
                    summary.proxyNodesCount > 0 ||
                    summary.proxySubscriptionsCount > 0
                ) {
                    runCatching {
                        if (VpnStatusStore.read(appContext).state == VpnConnectionState.CONNECTED) {
                            DualProxyVpnService.reload(appContext)
                        }
                    }
                }
                val themeMode = ConfigRepository(appContext).themeMode
                withContext(Dispatchers.Main) {
                    applyThemeMode(themeMode)
                }
            }

            summary
        }
    }

    internal fun serializeSharedPreferences(prefs: SharedPreferences): JSONObject {
        val out = JSONObject()
        val all = prefs.all
        for ((key, value) in all) {
            if (value == null) continue
            val entry = JSONObject()
            when (value) {
                is String -> {
                    entry.put("type", "string")
                    entry.put("value", value)
                }
                is Boolean -> {
                    entry.put("type", "boolean")
                    entry.put("value", value)
                }
                is Int -> {
                    entry.put("type", "int")
                    entry.put("value", value)
                }
                is Long -> {
                    entry.put("type", "long")
                    entry.put("value", value)
                }
                is Float -> {
                    entry.put("type", "float")
                    entry.put("value", value.toDouble())
                }
                is Set<*> -> {
                    val arr = JSONArray()
                    value.filterIsInstance<String>().sorted().forEach { arr.put(it) }
                    entry.put("type", "string_set")
                    entry.put("value", arr)
                }
                else -> continue
            }
            out.put(key, entry)
        }
        return out
    }

    internal fun restoreSharedPreferences(prefs: SharedPreferences, entries: JSONObject) {
        val editor = prefs.edit().clear()
        val keys = entries.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val entry = entries.optJSONObject(key) ?: continue
            when (entry.optString("type", "")) {
                "string" -> editor.putString(key, entry.optString("value", ""))
                "boolean" -> editor.putBoolean(key, entry.optBoolean("value", false))
                "int" -> editor.putInt(key, entry.optInt("value", 0))
                "long" -> editor.putLong(key, entry.optLong("value", 0L))
                "float" -> editor.putFloat(key, entry.optDouble("value", 0.0).toFloat())
                "string_set" -> {
                    val arr = entry.optJSONArray("value")
                    val set = linkedSetOf<String>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            set += arr.optString(i, "")
                        }
                    }
                    editor.putStringSet(key, set)
                }
            }
        }
        editor.commit()
    }

    private fun serializeConversation(
        c: ConversationEntity,
        messages: List<ChatMessageEntity>,
    ): JSONObject = JSONObject().apply {
        val safeStatus = if (c.status == "running") "stopped" else c.status
        put("id", c.id)
        put("title", c.title)
        put("status", safeStatus)
        put("createdAt", c.createdAt)
        put("updatedAt", c.updatedAt)
        put("pinned", c.pinned)
        put("metricsJson", c.metricsJson ?: JSONObject.NULL)
        put("source", ConversationEntity.normalizeSource(c.source))
        val msgArr = JSONArray()
        for (m in messages) {
            if (m.type == MessageType.AGENT_SCREENSHOT.name && m.text.isBlank()) continue
            msgArr.put(serializeMessage(m))
        }
        put("messages", msgArr)
    }

    private fun serializeMessage(m: ChatMessageEntity): JSONObject = JSONObject().apply {
        put("type", m.type)
        put("text", m.text)
        put("timestamp", m.timestamp)
        put("source", ConversationEntity.normalizeSource(m.source))
        put("remoteChatId", m.remoteChatId ?: JSONObject.NULL)
    }

    private fun deserializeConversation(obj: JSONObject): ConversationEntity? {
        val title = obj.optString("title", "")
        val messagesArr = obj.optJSONArray("messages")
        if (title.isBlank() && (messagesArr == null || messagesArr.length() == 0)) return null
        val now = System.currentTimeMillis()
        val rawStatus = obj.optString("status", "completed").ifBlank { "completed" }
        val safeStatus = if (rawStatus == "running") "stopped" else rawStatus
        return ConversationEntity(
            id = 0L,
            title = title,
            status = safeStatus,
            createdAt = obj.optLong("createdAt", now),
            updatedAt = obj.optLong("updatedAt", now),
            pinned = obj.optBoolean("pinned", false),
            metricsJson = obj.optNullableString("metricsJson"),
            source = ConversationEntity.normalizeSource(obj.optString("source", ConversationEntity.SOURCE_LOCAL)),
        )
    }

    private fun deserializeMessage(obj: JSONObject, conversationId: Long): ChatMessageEntity? {
        val type = obj.optString("type", "").trim()
        if (type.isEmpty()) return null
        val text = obj.optString("text", "")
        if (type == MessageType.AGENT_SCREENSHOT.name && text.isBlank()) return null
        return ChatMessageEntity(
            id = 0L,
            conversationId = conversationId,
            type = type,
            text = text,
            timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
            source = ConversationEntity.normalizeSource(obj.optString("source", ConversationEntity.SOURCE_LOCAL)),
            remoteChatId = obj.optNullableString("remoteChatId"),
            imagePath = null,
        )
    }

    private fun restoreConversations(
        db: AppDatabase,
        conversationsArr: JSONArray,
    ): Map<Long, Long> {
        val idMap = linkedMapOf<Long, Long>()
        val chatDao = db.chatDao()
        db.runInTransaction {
            val existingByIdentity = chatDao.getAllConversations()
                .associateBy { "${it.createdAt}|${ConversationEntity.normalizeSource(it.source)}|${it.title}" }
                .toMutableMap()

            for (i in 0 until conversationsArr.length()) {
                val item = conversationsArr.optJSONObject(i) ?: continue
                val entity = deserializeConversation(item) ?: continue
                val oldId = item.optLong("id", 0L)
                val identity = "${entity.createdAt}|${entity.source}|${entity.title}"
                val existing = existingByIdentity[identity]

                val targetId = if (existing != null) {
                    chatDao.updateConversation(entity.copy(id = existing.id))
                    chatDao.deleteMessagesForConversation(existing.id)
                    existing.id
                } else {
                    val insertedId = chatDao.insertConversation(entity)
                    existingByIdentity[identity] = entity.copy(id = insertedId)
                    insertedId
                }

                if (oldId > 0L) {
                    idMap[oldId] = targetId
                }

                val messagesArr = item.optJSONArray("messages")
                if (messagesArr != null && messagesArr.length() > 0) {
                    val messages = ArrayList<ChatMessageEntity>(messagesArr.length())
                    for (j in 0 until messagesArr.length()) {
                        val msgObj = messagesArr.optJSONObject(j) ?: continue
                        deserializeMessage(msgObj, targetId)?.let { messages += it }
                    }
                    if (messages.isNotEmpty()) {
                        chatDao.insertMessages(messages)
                    }
                }
            }
        }
        return idMap
    }

    private fun remapImChannelConversationIds(
        appContext: Context,
        db: AppDatabase,
        idMap: Map<Long, Long>,
    ) {
        val prefs = appContext.getSharedPreferences(ConfigRepository.PREFS_NAME, Context.MODE_PRIVATE)
        val prefix = ConfigRepository.KEY_IM_LAST_CONV_PREFIX
        val chatDao = db.chatDao()
        var changed = false
        val editor = prefs.edit()
        for ((key, value) in prefs.all) {
            if (!key.startsWith(prefix)) continue
            val oldId = (value as? Number)?.toLong() ?: continue
            val newId = idMap[oldId]
            when {
                newId != null && newId != oldId -> {
                    editor.putLong(key, newId)
                    changed = true
                }
                newId == null && (oldId <= 0L || !chatDao.conversationExists(oldId)) -> {
                    editor.remove(key)
                    changed = true
                }
            }
        }
        if (changed) {
            editor.commit()
        }
    }

    private fun serializeMemory(m: GlobalMemoryEntity): JSONObject = JSONObject().apply {
        put("key", m.key)
        put("value", m.value)
        put("category", m.category)
        put("source", m.source)
        put("createdAt", m.createdAt)
        put("updatedAt", m.updatedAt)
        put("enabled", m.enabled)
    }

    private fun deserializeMemory(obj: JSONObject): GlobalMemoryEntity? {
        val key = obj.optString("key", "").trim()
        if (key.isEmpty()) return null
        val now = System.currentTimeMillis()
        return GlobalMemoryEntity(
            key = key,
            value = obj.optString("value", ""),
            category = obj.optString("category", ""),
            source = obj.optString("source", GlobalMemoryEntity.SOURCE_USER),
            createdAt = obj.optLong("createdAt", now),
            updatedAt = obj.optLong("updatedAt", now),
            enabled = obj.optBoolean("enabled", true),
        )
    }

    private fun serializeRoutine(r: RoutineEntity): JSONObject = JSONObject().apply {
        put("name", r.name)
        put("icon", r.icon)
        put("instruction", r.instruction)
        put("description", r.description ?: JSONObject.NULL)
        put("category", r.category)
        put("isPinned", r.isPinned)
        put("useCount", r.useCount)
        put("lastUsedAt", r.lastUsedAt ?: JSONObject.NULL)
        put("createdAt", r.createdAt)
        put("sortOrder", r.sortOrder)
        put("scheduleEnabled", r.scheduleEnabled)
        put("triggerType", r.triggerType ?: JSONObject.NULL)
        put("scheduleHour", r.scheduleHour ?: JSONObject.NULL)
        put("scheduleMinute", r.scheduleMinute ?: JSONObject.NULL)
        put("scheduleRepeatDays", r.scheduleRepeatDays ?: JSONObject.NULL)
        put("intervalMinutes", r.intervalMinutes ?: JSONObject.NULL)
        put("intervalStartHour", r.intervalStartHour ?: JSONObject.NULL)
        put("intervalEndHour", r.intervalEndHour ?: JSONObject.NULL)
        put("geoLatitude", r.geoLatitude ?: JSONObject.NULL)
        put("geoLongitude", r.geoLongitude ?: JSONObject.NULL)
        put("geoRadiusMeters", r.geoRadiusMeters?.toDouble() ?: JSONObject.NULL)
        put("geoTriggerOnEnter", r.geoTriggerOnEnter ?: JSONObject.NULL)
        put("geoLocationName", r.geoLocationName ?: JSONObject.NULL)
        put("lastTriggeredAt", r.lastTriggeredAt ?: JSONObject.NULL)
        put("nextTriggerAt", r.nextTriggerAt ?: JSONObject.NULL)
    }

    private fun serializeOpenVpnProfile(p: OpenVpnProfileEntity): JSONObject = JSONObject().apply {
        // Decrypt device-bound Keystore password so backups restore cleanly on new installs/devices
        // (the backup ZIP itself is protected with AES-256-GCM).
        val decryptedPassword = ProxySecretCrypto.decrypt(p.password)
        val normalizedKey = p.clientKey?.let { OvpnParser.normalizeClientKeyPem(it, p.clientCert) }
        put("id", p.id)
        put("name", p.name)
        put("server", p.server)
        put("port", p.port)
        put("proto", p.proto)
        put("cipher", p.cipher)
        put("dataCiphers", p.dataCiphers ?: JSONObject.NULL)
        put("auth", p.auth)
        put("compLzo", p.compLzo ?: JSONObject.NULL)
        put("username", p.username ?: JSONObject.NULL)
        put("password", decryptedPassword ?: JSONObject.NULL)
        put("caCert", p.caCert)
        put("clientCert", p.clientCert ?: JSONObject.NULL)
        put("clientKey", normalizedKey ?: JSONObject.NULL)
        put("tlsAuth", p.tlsAuth ?: JSONObject.NULL)
        put("keyDirection", p.keyDirection ?: JSONObject.NULL)
        put("tlsCrypt", p.tlsCrypt ?: JSONObject.NULL)
        put("tlsCryptV2", p.tlsCryptV2 ?: JSONObject.NULL)
        put("customDns", p.customDns ?: JSONObject.NULL)
        put("rawOvpnBackup", p.rawOvpnBackup ?: JSONObject.NULL)
        put("createdAt", p.createdAt)
        put("updatedAt", p.updatedAt)
    }

    private fun deserializeOpenVpnProfile(obj: JSONObject): OpenVpnProfileEntity? {
        val id = obj.optString("id", "").trim()
        val server = obj.optString("server", "").trim()
        val caCert = obj.optString("caCert", "").trim()
        if (id.isEmpty() || server.isEmpty() || caCert.isEmpty()) return null
        val now = System.currentTimeMillis()
        val clientCert = obj.optNullableString("clientCert")
        val clientKey = obj.optNullableString("clientKey")
            ?.let { OvpnParser.normalizeClientKeyPem(it, clientCert) }
        return OpenVpnProfileEntity(
            id = id,
            name = obj.optString("name", "").trim().ifBlank { server },
            server = server,
            port = obj.optInt("port", 1194).coerceIn(1, 65535),
            proto = obj.optString("proto", "udp").ifBlank { "udp" },
            cipher = obj.optString("cipher", "AES-256-GCM").ifBlank { "AES-256-GCM" },
            dataCiphers = obj.optNullableString("dataCiphers"),
            auth = obj.optString("auth", "SHA1").ifBlank { "SHA1" },
            compLzo = obj.optNullableString("compLzo"),
            username = obj.optNullableString("username"),
            password = obj.optNullableString("password"),
            caCert = caCert,
            clientCert = clientCert,
            clientKey = clientKey,
            tlsAuth = obj.optNullableString("tlsAuth"),
            keyDirection = obj.optNullableString("keyDirection"),
            tlsCrypt = obj.optNullableString("tlsCrypt"),
            tlsCryptV2 = obj.optNullableString("tlsCryptV2"),
            customDns = obj.optNullableString("customDns"),
            rawOvpnBackup = obj.optNullableString("rawOvpnBackup"),
            createdAt = obj.optLong("createdAt", now),
            updatedAt = obj.optLong("updatedAt", now),
        )
    }

    private fun serializeProxyProfile(p: ProxyProfileEntity): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("name", p.name)
        put("type", p.type)
        put("server", p.server)
        put("port", p.port)
        put("yamlSnippet", p.yamlSnippet)
        put("rawShareUri", p.rawShareUri ?: JSONObject.NULL)
        put("createdAt", p.createdAt)
        put("updatedAt", p.updatedAt)
    }

    private fun deserializeProxyProfile(obj: JSONObject): ProxyProfileEntity? {
        val id = obj.optString("id", "").trim()
        val name = obj.optString("name", "").trim()
        val type = obj.optString("type", "").trim()
        val yamlSnippet = obj.optString("yamlSnippet", "")
        if (id.isEmpty() || type.isEmpty() || yamlSnippet.isBlank()) return null
        val now = System.currentTimeMillis()
        return ProxyProfileEntity(
            id = id,
            name = name.ifBlank { type.uppercase() },
            type = type,
            server = obj.optString("server", ""),
            port = obj.optInt("port", 0),
            yamlSnippet = yamlSnippet,
            rawShareUri = obj.optNullableString("rawShareUri"),
            createdAt = obj.optLong("createdAt", now),
            updatedAt = obj.optLong("updatedAt", now),
        )
    }

    private fun serializeProxySubscription(s: ProxySubscriptionEntity): JSONObject = JSONObject().apply {
        put("id", s.id)
        put("name", s.name)
        put("url", s.url ?: JSONObject.NULL)
        put("rawYaml", s.rawYaml)
        put("nodeCount", s.nodeCount)
        put("groupCount", s.groupCount)
        put("ruleCount", s.ruleCount)
        put("primaryGroupName", s.primaryGroupName ?: JSONObject.NULL)
        put("uploadBytes", s.uploadBytes ?: JSONObject.NULL)
        put("downloadBytes", s.downloadBytes ?: JSONObject.NULL)
        put("totalBytes", s.totalBytes ?: JSONObject.NULL)
        put("expireTimestamp", s.expireTimestamp ?: JSONObject.NULL)
        put("lastUpdatedAt", s.lastUpdatedAt)
        put("createdAt", s.createdAt)
    }

    private fun deserializeProxySubscription(obj: JSONObject): ProxySubscriptionEntity? {
        val id = obj.optString("id", "").trim()
        val name = obj.optString("name", "").trim()
        val rawYaml = obj.optString("rawYaml", "")
        if (id.isEmpty() || rawYaml.isBlank()) return null
        val now = System.currentTimeMillis()
        return ProxySubscriptionEntity(
            id = id,
            name = name.ifBlank { "Subscription" },
            url = obj.optNullableString("url"),
            rawYaml = rawYaml,
            nodeCount = obj.optInt("nodeCount", 0),
            groupCount = obj.optInt("groupCount", 0),
            ruleCount = obj.optInt("ruleCount", 0),
            primaryGroupName = obj.optNullableString("primaryGroupName"),
            uploadBytes = obj.optNullableLong("uploadBytes"),
            downloadBytes = obj.optNullableLong("downloadBytes"),
            totalBytes = obj.optNullableLong("totalBytes"),
            expireTimestamp = obj.optNullableLong("expireTimestamp"),
            lastUpdatedAt = obj.optLong("lastUpdatedAt", now),
            createdAt = obj.optLong("createdAt", now),
        )
    }

    private fun deserializeRoutine(obj: JSONObject): RoutineEntity? {
        val name = obj.optString("name", "").trim()
        val instruction = obj.optString("instruction", "")
        if (name.isEmpty()) return null
        return RoutineEntity(
            name = name,
            icon = obj.optString("icon", "⚡"),
            instruction = instruction,
            description = obj.optNullableString("description"),
            category = obj.optString("category", "custom"),
            isPinned = obj.optBoolean("isPinned", false),
            useCount = obj.optInt("useCount", 0),
            lastUsedAt = obj.optNullableLong("lastUsedAt"),
            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
            sortOrder = obj.optInt("sortOrder", 0),
            scheduleEnabled = obj.optBoolean("scheduleEnabled", false),
            triggerType = obj.optNullableString("triggerType"),
            scheduleHour = obj.optNullableInt("scheduleHour"),
            scheduleMinute = obj.optNullableInt("scheduleMinute"),
            scheduleRepeatDays = obj.optNullableString("scheduleRepeatDays"),
            intervalMinutes = obj.optNullableInt("intervalMinutes"),
            intervalStartHour = obj.optNullableInt("intervalStartHour"),
            intervalEndHour = obj.optNullableInt("intervalEndHour"),
            geoLatitude = obj.optNullableDouble("geoLatitude"),
            geoLongitude = obj.optNullableDouble("geoLongitude"),
            geoRadiusMeters = obj.optNullableDouble("geoRadiusMeters")?.toFloat(),
            geoTriggerOnEnter = obj.optNullableBoolean("geoTriggerOnEnter"),
            geoLocationName = obj.optNullableString("geoLocationName"),
            lastTriggeredAt = obj.optNullableLong("lastTriggeredAt"),
            nextTriggerAt = obj.optNullableLong("nextTriggerAt"),
        )
    }

    private fun JSONObject.optNullableString(key: String): String? =
        if (has(key) && !isNull(key)) optString(key) else null

    private fun JSONObject.optNullableInt(key: String): Int? =
        if (has(key) && !isNull(key)) optInt(key) else null

    private fun JSONObject.optNullableLong(key: String): Long? =
        if (has(key) && !isNull(key)) optLong(key) else null

    private fun JSONObject.optNullableDouble(key: String): Double? =
        if (has(key) && !isNull(key)) optDouble(key) else null

    private fun JSONObject.optNullableBoolean(key: String): Boolean? =
        if (has(key) && !isNull(key)) optBoolean(key) else null

    private fun readTextFileIfPresent(file: File): String? =
        if (file.isFile) runCatching { file.readText(Charsets.UTF_8) }.getOrNull() else null

    private fun writeTextFile(file: File, content: String) {
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
    }

    private fun exportUserSkills(
        appContext: Context,
        dbSkillsById: Map<String, SkillEntity>,
    ): JSONArray {
        val skillsArr = JSONArray()
        val skillsRoot = File(appContext.filesDir, DIR_SKILLS)
        if (!skillsRoot.isDirectory) return skillsArr

        val now = System.currentTimeMillis()
        skillsRoot.listFiles()
            ?.filter { it.isDirectory && isSafeFileName(it.name) }
            ?.sortedBy { it.name }
            ?.forEach { folder ->
                val id = folder.name
                if (BundledSkills.isBundledId(id)) return@forEach
                val dbSkill = dbSkillsById[id]
                if (dbSkill?.source == SkillEntity.SOURCE_BUNDLED) return@forEach

                val filesObj = collectSkillFiles(folder)
                if (filesObj.length() == 0) return@forEach

                val entity = dbSkill ?: run {
                    val mdFile = File(folder, "SKILL.md")
                    val parsed = readTextFileIfPresent(mdFile)?.let {
                        runCatching { SkillRepository.parseSkillMd(it) }.getOrNull()
                    }
                    val updatedAt = mdFile.lastModified().takeIf { it > 0L }
                        ?: folder.lastModified().takeIf { it > 0L }
                        ?: now
                    SkillEntity(
                        id = id,
                        name = parsed?.name ?: id,
                        description = parsed?.description ?: "",
                        version = parsed?.version ?: "1.0.0",
                        source = SkillEntity.SOURCE_USER,
                        sourceUrl = null,
                        enabled = true,
                        useCount = 0,
                        lastUsedAt = null,
                        createdAt = updatedAt,
                        updatedAt = updatedAt,
                    )
                }
                skillsArr.put(serializeSkill(entity, filesObj))
            }
        return skillsArr
    }

    private fun collectSkillFiles(skillDir: File): JSONObject {
        val out = JSONObject()
        val canonicalRoot = runCatching { skillDir.canonicalPath }.getOrNull() ?: return out
        val canonicalPrefix = canonicalRoot + File.separator
        val encoder = Base64.getEncoder()
        var totalBytes = 0
        var fileCount = 0

        fun walk(dir: File, relativePrefix: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                val relPath = if (relativePrefix.isEmpty()) child.name else "$relativePrefix/${child.name}"
                if (!isSafeRelativePath(relPath)) continue
                val canonicalChild = runCatching { child.canonicalPath }.getOrNull() ?: continue
                if (!canonicalChild.startsWith(canonicalPrefix)) continue
                if (child.isDirectory) {
                    walk(child, relPath)
                } else if (child.isFile) {
                    if (fileCount >= MAX_SKILL_FILES) return
                    val size = child.length()
                    if (size > MAX_SKILL_FILE_BYTES) continue
                    val bytes = runCatching { child.readBytes() }.getOrNull() ?: continue
                    if (bytes.size > MAX_SKILL_FILE_BYTES) continue
                    if (totalBytes + bytes.size > MAX_SKILL_TOTAL_BYTES) continue
                    totalBytes += bytes.size
                    fileCount++
                    out.put(relPath, encoder.encodeToString(bytes))
                }
            }
        }

        walk(skillDir, "")
        return out
    }

    private fun restoreUserSkills(
        appContext: Context,
        skillsArr: JSONArray,
        db: AppDatabase?,
    ) {
        val skillsRoot = File(appContext.filesDir, DIR_SKILLS).apply { mkdirs() }
        val canonicalSkillsRoot = runCatching { skillsRoot.canonicalFile }.getOrNull() ?: return
        val decoder = Base64.getDecoder()
        val skillDao = db?.skillDao()

        for (i in 0 until skillsArr.length()) {
            val item = skillsArr.optJSONObject(i) ?: continue
            val id = item.optString("id", "").trim()
            if (!isSafeFileName(id) || BundledSkills.isBundledId(id)) continue
            val source = item.optString("source", SkillEntity.SOURCE_USER)
            if (source == SkillEntity.SOURCE_BUNDLED) continue

            val filesObj = item.optJSONObject("files") ?: continue
            val decodedFiles = linkedMapOf<String, ByteArray>()
            var totalBytes = 0
            var valid = true
            val keys = filesObj.keys()
            while (keys.hasNext()) {
                val rawPath = keys.next()
                val relPath = rawPath.replace('\\', '/')
                if (!isSafeRelativePath(relPath)) continue
                if (decodedFiles.size >= MAX_SKILL_FILES) {
                    valid = false
                    break
                }
                val encoded = filesObj.optString(rawPath, "")
                val bytes = runCatching { decoder.decode(encoded) }.getOrNull() ?: continue
                if (bytes.size > MAX_SKILL_FILE_BYTES) {
                    valid = false
                    break
                }
                totalBytes += bytes.size
                if (totalBytes > MAX_SKILL_TOTAL_BYTES) {
                    valid = false
                    break
                }
                decodedFiles[relPath] = bytes
            }
            if (!valid || decodedFiles.isEmpty()) continue

            val skillDir = File(skillsRoot, id)
            val canonicalSkillDir = runCatching { skillDir.canonicalFile }.getOrNull() ?: continue
            if (canonicalSkillDir.parentFile != canonicalSkillsRoot) continue

            if (skillDir.exists()) {
                skillDir.deleteRecursively()
            }
            if (!skillDir.mkdirs()) continue
            val canonicalPrefix = skillDir.canonicalPath + File.separator
            var writtenAny = false
            for ((relPath, bytes) in decodedFiles) {
                val target = File(skillDir, relPath)
                val canonicalTarget = runCatching { target.canonicalPath }.getOrNull() ?: continue
                if (!canonicalTarget.startsWith(canonicalPrefix)) continue
                target.parentFile?.mkdirs()
                target.writeBytes(bytes)
                writtenAny = true
            }
            if (!writtenAny) continue

            if (skillDao != null) {
                val entity = deserializeSkill(item, id)
                skillDao.upsert(entity)
            }
        }
    }

    private fun serializeSkill(s: SkillEntity, filesObj: JSONObject): JSONObject = JSONObject().apply {
        put("id", s.id)
        put("name", s.name)
        put("description", s.description)
        put("version", s.version)
        put("source", s.source)
        put("sourceUrl", s.sourceUrl ?: JSONObject.NULL)
        put("enabled", s.enabled)
        put("useCount", s.useCount)
        put("lastUsedAt", s.lastUsedAt ?: JSONObject.NULL)
        put("createdAt", s.createdAt)
        put("updatedAt", s.updatedAt)
        put("files", filesObj)
    }

    private fun deserializeSkill(obj: JSONObject, id: String): SkillEntity {
        val now = System.currentTimeMillis()
        val rawSource = obj.optString("source", SkillEntity.SOURCE_USER)
        val safeSource = if (rawSource == SkillEntity.SOURCE_BUNDLED) {
            SkillEntity.SOURCE_USER
        } else {
            rawSource.ifBlank { SkillEntity.SOURCE_USER }
        }
        return SkillEntity(
            id = id,
            name = obj.optString("name", "").trim().ifBlank { id },
            description = obj.optString("description", ""),
            version = obj.optString("version", "1.0.0").ifBlank { "1.0.0" },
            source = safeSource,
            sourceUrl = obj.optNullableString("sourceUrl"),
            enabled = obj.optBoolean("enabled", true),
            useCount = obj.optInt("useCount", 0),
            lastUsedAt = obj.optNullableLong("lastUsedAt"),
            createdAt = obj.optLong("createdAt", now),
            updatedAt = obj.optLong("updatedAt", now),
        )
    }

    internal fun isSafeFileName(name: String): Boolean =
        name.isNotBlank() &&
            !name.contains('/') &&
            !name.contains('\\') &&
            name != "." &&
            name != ".." &&
            !name.contains("..")

    internal fun isSafeRelativePath(path: String): Boolean {
        if (path.isBlank()) return false
        val normalized = path.replace('\\', '/')
        if (normalized.startsWith("/") || normalized.endsWith("/")) return false
        val parts = normalized.split('/')
        return parts.none { it.isBlank() || it == "." || it == ".." }
    }

    private fun countJsonArrayInPref(
        prefsObj: JSONObject,
        prefName: String,
        key: String,
    ): Int {
        val raw = prefsObj.optJSONObject(prefName)
            ?.optJSONObject(key)
            ?.optString("value", "")
            .orEmpty()
        return countJsonArrayText(raw)
    }

    private fun countJsonArrayText(raw: String): Int {
        if (raw.isBlank()) return 0
        return runCatching { JSONArray(raw).length() }.getOrDefault(0)
    }

    private fun countMcpServers(raw: String): Int {
        if (raw.isBlank()) return 0
        return runCatching {
            val obj = JSONObject(raw)
            obj.optJSONObject("mcpServers")?.length()
                ?: obj.optJSONArray("servers")?.length()
                ?: obj.length()
        }.getOrDefault(0)
    }

    private fun applyThemeMode(mode: String) {
        val nightMode = when (mode) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
    }
}
