package ai.sillygirl.proxy

import android.util.Log
import org.json.JSONObject

/**
 * JNI bridge to `libmihomo_jni.so`, which dynamically loads `libmihomo.so`
 * (built from `android/mihomo-bridge/` via Go `c-shared`).
 *
 * Uses runtime `dlopen` so the Android app compiles and runs cleanly even
 * before `libmihomo.so` is compiled for a target ABI, returning a clear error
 * message when attempting to start the core without the Go shared library.
 */
object MihomoNative {
    private const val TAG = "MihomoNative"

    data class TrafficStats(
        val uploadSpeedBytes: Long = 0L,
        val downloadSpeedBytes: Long = 0L,
        val uploadTotalBytes: Long = 0L,
        val downloadTotalBytes: Long = 0L,
    )

    @Volatile
    private var jniLoaded = false

    @Volatile
    private var protectHandler: ((Int) -> Boolean)? = null

    init {
        // Preload libmihomo.so into the app linker namespace when bundled so dlopen() always finds it.
        runCatching { System.loadLibrary("mihomo") }
            .onFailure { Log.i(TAG, "libmihomo.so preload skipped: ${it.message}") }
        try {
            System.loadLibrary("mihomo_jni")
            jniLoaded = true
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "libmihomo_jni.so failed to load: ${e.message}")
            jniLoaded = false
        }
    }

    fun setProtectHandler(handler: ((Int) -> Boolean)?) {
        protectHandler = handler
        if (jniLoaded) {
            runCatching { nativeInitProtectCallback() }
                .onFailure { Log.e(TAG, "nativeInitProtectCallback failed: ${it.message}") }
        }
    }

    /**
     * Invoked from `mihomo_jni.c` whenever Go's `dialer.DefaultSocketHook`
     * creates an outbound socket that must bypass the Android VpnService TUN.
     */
    @JvmStatic
    @Suppress("unused")
    fun onProtectSocket(fd: Int): Int {
        val handler = protectHandler ?: return 0
        return try {
            if (handler(fd)) 1 else 0
        } catch (e: Exception) {
            Log.w(TAG, "protect($fd) threw: ${e.message}")
            0
        }
    }

    fun isCoreAvailable(): Boolean {
        if (!jniLoaded) return false
        return runCatching { nativeIsCoreAvailable() }.getOrDefault(false)
    }

    fun getCoreVersion(): String {
        if (!jniLoaded) return ""
        return runCatching { nativeGetCoreVersion() }.getOrDefault("")
    }

    /**
     * Starts mihomo core with the given working directory, YAML configuration,
     * and Android TUN file descriptor. Returns null on success or an error message.
     */
    fun startCore(homeDir: String, configYaml: String, tunFd: Int): String? {
        if (!jniLoaded) return "JNI 桥接库 libmihomo_jni.so 未加载"
        val errBytes = nativeStartCore(
            homeDir.toByteArray(Charsets.UTF_8),
            configYaml.toByteArray(Charsets.UTF_8),
            tunFd,
        )
        return errBytes?.toString(Charsets.UTF_8)
    }

    /**
     * Hot-reloads YAML configuration without closing the VpnService TUN fd.
     * Returns null on success or an error message.
     */
    fun reloadConfig(configYaml: String): String? {
        if (!jniLoaded) return "JNI 桥接库 libmihomo_jni.so 未加载"
        val errBytes = nativeReloadConfig(configYaml.toByteArray(Charsets.UTF_8))
        return errBytes?.toString(Charsets.UTF_8)
    }

    fun stopCore() {
        if (!jniLoaded) return
        runCatching { nativeStopCore() }
            .onFailure { Log.w(TAG, "nativeStopCore failed: ${it.message}") }
    }

    fun notifyNetworkChanged() {
        if (!jniLoaded) return
        runCatching { nativeNotifyNetworkChanged() }
            .onFailure { Log.w(TAG, "nativeNotifyNetworkChanged failed: ${it.message}") }
    }

    fun getTrafficStats(): TrafficStats {
        if (!jniLoaded) return TrafficStats()
        val raw = runCatching { nativeGetTrafficStats() }.getOrNull() ?: return TrafficStats()
        return try {
            val json = JSONObject(raw)
            TrafficStats(
                uploadSpeedBytes = json.optLong("upSpeed", 0L),
                downloadSpeedBytes = json.optLong("downSpeed", 0L),
                uploadTotalBytes = json.optLong("upTotal", 0L),
                downloadTotalBytes = json.optLong("downTotal", 0L),
            )
        } catch (_: Exception) {
            TrafficStats()
        }
    }

    fun getProxyGroupsJson(): String {
        if (!jniLoaded) return "[]"
        val bytes = runCatching { nativeGetProxyGroups() }.getOrNull() ?: return "[]"
        return bytes.toString(Charsets.UTF_8).ifBlank { "[]" }
    }

    fun selectProxyGroup(groupName: String, proxyName: String): String? {
        if (!jniLoaded) return "JNI 桥接库未加载"
        return runCatching {
            nativeSelectProxyGroup(
                groupName.toByteArray(Charsets.UTF_8),
                proxyName.toByteArray(Charsets.UTF_8),
            )?.toString(Charsets.UTF_8)
        }.getOrElse { it.message ?: "切换策略组失败" }
    }

    fun setDebugLogEnabled(enabled: Boolean) {
        if (!jniLoaded) return
        runCatching { nativeSetDebugLogEnabled(enabled) }
            .onFailure { Log.w(TAG, "nativeSetDebugLogEnabled failed: ${it.message}") }
    }

    fun testProxyDelay(proxyName: String, testUrl: String, timeoutMs: Int = 5000): Int {
        if (!jniLoaded) return -1
        val raw = runCatching {
            nativeTestProxyDelay(
                proxyName.toByteArray(Charsets.UTF_8),
                testUrl.toByteArray(Charsets.UTF_8),
                timeoutMs,
            )?.toString(Charsets.UTF_8)
        }.getOrNull() ?: return -1
        return runCatching { JSONObject(raw).optInt("delay", -1) }.getOrDefault(-1)
    }

    fun testGroupDelays(groupName: String, testUrl: String, timeoutMs: Int = 5000): Map<String, Int> {
        if (!jniLoaded) return emptyMap()
        val raw = runCatching {
            nativeTestGroupDelays(
                groupName.toByteArray(Charsets.UTF_8),
                testUrl.toByteArray(Charsets.UTF_8),
                timeoutMs,
            )?.toString(Charsets.UTF_8)
        }.getOrNull() ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = linkedMapOf<String, Int>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.optInt(k, -1)
            }
            map
        }.getOrDefault(emptyMap())
    }

    private external fun nativeIsCoreAvailable(): Boolean
    private external fun nativeGetCoreVersion(): String
    private external fun nativeInitProtectCallback(): Boolean
    private external fun nativeStartCore(homeDirUtf8: ByteArray, configYamlUtf8: ByteArray, tunFd: Int): ByteArray?
    private external fun nativeReloadConfig(configYamlUtf8: ByteArray): ByteArray?
    private external fun nativeStopCore()
    private external fun nativeNotifyNetworkChanged()
    private external fun nativeGetTrafficStats(): String?
    private external fun nativeGetProxyGroups(): ByteArray?
    private external fun nativeSelectProxyGroup(groupNameUtf8: ByteArray, proxyNameUtf8: ByteArray): ByteArray?
    private external fun nativeSetDebugLogEnabled(enabled: Boolean)
    private external fun nativeTestProxyDelay(proxyNameUtf8: ByteArray, testUrlUtf8: ByteArray, timeoutMs: Int): ByteArray?
    private external fun nativeTestGroupDelays(groupNameUtf8: ByteArray, testUrlUtf8: ByteArray, timeoutMs: Int): ByteArray?
}
