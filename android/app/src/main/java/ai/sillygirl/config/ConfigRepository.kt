package ai.sillygirl.config

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.appcompat.app.AppCompatDelegate
import java.security.SecureRandom

class ConfigRepository(context: Context) {

    companion object {
        const val PREFS_NAME = "sillygirl_config"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL = "model"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_MAX_STEPS = "max_steps"
        private const val KEY_REASONING_EFFORT = "reasoning_effort"
        private const val KEY_PERMISSION_MODE = "permission_mode"
        private const val KEY_API_PROVIDER = "api_provider"
        private const val KEY_DEBUG_MODE = "debug_mode"
        private const val KEY_CONTEXT_COMPRESSION_ENABLED = "context_compression_enabled"
        private const val KEY_AUTO_MEMORY_ENABLED = "auto_memory_enabled"
        private const val KEY_ACTIVE_PROFILE = "active_profile"
        private const val KEY_IM_REMOTE_ENABLED = "im_remote_enabled"
        private const val KEY_IM_SEND_STEP_SCREENSHOTS = "im_send_step_screenshots"
        private const val KEY_IM_PROGRESS_INTERVAL_SECONDS = "im_progress_interval_seconds"
        private const val KEY_IM_ANNOTATE_STEP_SCREENSHOTS = "im_annotate_step_screenshots"
        private const val KEY_IM_REASONING_EFFORT = "im_reasoning_effort"
        private const val KEY_IM_PERMISSION_MODE = "im_permission_mode"
        private const val KEY_IM_SESSION_MODE = "im_session_mode"
        internal const val KEY_IM_LAST_CONV_PREFIX = "im_last_conv_"
        const val IM_SESSION_CONTINUE = "continue"
        const val IM_SESSION_NEW = "new"
        private const val KEY_CHAT_STEP_SCREENSHOTS = "chat_step_screenshots_enabled"
        private const val KEY_TELEGRAM_BOT_TOKEN = "telegram_bot_token"
        private const val KEY_TELEGRAM_ALLOWED_CHAT_ID = "telegram_allowed_chat_id"
        private const val KEY_TELEGRAM_OFFSET = "telegram_offset"
        private const val KEY_FEISHU_APP_ID = "feishu_app_id"
        private const val KEY_FEISHU_APP_SECRET = "feishu_app_secret"
        private const val KEY_FEISHU_ALLOWED_OPEN_ID = "feishu_allowed_open_id"
        private const val KEY_FEISHU_TARGET_CHAT_ID = "feishu_target_chat_id"
        private const val KEY_QQ_APP_ID = "qq_app_id"
        private const val KEY_QQ_APP_SECRET = "qq_app_secret"
        private const val KEY_QQ_ALLOWED_OPEN_ID = "qq_allowed_open_id"
        private const val KEY_QQ_SANDBOX = "qq_sandbox"
        private const val KEY_DINGTALK_CLIENT_ID = "dingtalk_client_id"
        private const val KEY_DINGTALK_CLIENT_SECRET = "dingtalk_client_secret"
        private const val KEY_DINGTALK_ALLOWED_STAFF_ID = "dingtalk_allowed_staff_id"
        private const val KEY_BLACKLISTED_PACKAGES = "blacklisted_packages"
        private const val KEY_SUB_AGENT_MAX_DEPTH = "sub_agent_max_depth"
        private const val KEY_SUB_AGENT_MAX_PARALLEL = "sub_agent_max_parallel"
        private const val KEY_MAX_TOOL_CALLS_PER_TURN = "max_tool_calls_per_turn"

        private const val KEY_WEB_REMOTE_ENABLED = "web_remote_enabled"
        private const val KEY_BUILTIN_BROWSER_ENABLED = "builtin_browser_enabled"
        private const val KEY_WEB_REMOTE_PORT = "web_remote_port"
        private const val KEY_WEB_REMOTE_TOKEN = "web_remote_token"
        private const val KEY_WEB_REMOTE_FRP_ENABLED = "web_remote_frp_enabled"
        private const val KEY_WEB_REMOTE_FRP_SERVER_ADDR = "web_remote_frp_server_addr"
        private const val KEY_WEB_REMOTE_FRP_SERVER_PORT = "web_remote_frp_server_port"
        private const val KEY_WEB_REMOTE_FRP_TOKEN = "web_remote_frp_token"
        private const val KEY_WEB_REMOTE_FRP_REMOTE_PORT = "web_remote_frp_remote_port"
        private const val KEY_WEB_REMOTE_FRP_PROXY_NAME = "web_remote_frp_proxy_name"
        private const val KEY_WEB_REMOTE_FRP_TLS_ENABLED = "web_remote_frp_tls_enabled"
        private const val KEY_WEB_REMOTE_FRP_WSS_ENABLED = "web_remote_frp_wss_enabled"

        private const val KEY_VD_RESOLUTION = "vd_resolution"
        private const val KEY_VD_CUSTOM_WIDTH = "vd_custom_width"
        private const val KEY_VD_CUSTOM_HEIGHT = "vd_custom_height"
        private const val KEY_VD_DEFAULT_APP = "vd_default_app"
        private const val KEY_SOM_ANNOTATIONS_ENABLED = "som_annotations_enabled"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_FONT_SIZE = "font_size"
        private const val KEY_DISPLAY_SCALE = "display_scale"
        private const val KEY_HOME_RECENT_CONVERSATIONS_COUNT = "home_recent_conversations_count"
        private const val KEY_NOTIFICATION_LISTENER_ENABLED = "notification_listener_enabled"
        private const val KEY_NOTIFICATION_LISTENER_SCOPE = "notification_listener_scope"
        private const val KEY_NOTIFICATION_LISTENER_PACKAGES = "notification_listener_packages"
        private const val KEY_NOTIFICATION_LISTENER_RULE = "notification_listener_rule"
        private const val KEY_NOTIFICATION_LISTENER_MODE = "notification_listener_mode"
        private const val KEY_NOTIFICATION_LISTENER_IM_CHANNEL = "notification_listener_im_channel"
        private const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot"

        const val NOTIFICATION_SCOPE_ALL = "all"
        const val NOTIFICATION_SCOPE_SELECTED = "selected"
        const val NOTIFICATION_MODE_QUICK = "quick"
        const val NOTIFICATION_MODE_AGENT = "agent"
        const val NOTIFICATION_IM_CHANNEL_AUTO = "auto"
        const val NOTIFICATION_IM_CHANNEL_ALL = "all"

        const val THEME_MODE_SYSTEM = "system"
        const val THEME_MODE_LIGHT = "light"
        const val THEME_MODE_DARK = "dark"

        const val FONT_SIZE_SYSTEM = "system"
        const val FONT_SIZE_SMALL = "small"
        const val FONT_SIZE_STANDARD = "standard"
        const val FONT_SIZE_LARGE = "large"
        const val FONT_SIZE_XLARGE = "xlarge"

        const val DISPLAY_SCALE_SYSTEM = "system"
        const val DISPLAY_SCALE_COMPACT = "compact"
        const val DISPLAY_SCALE_SMALL = "small"
        const val DISPLAY_SCALE_STANDARD = "standard"
        const val DISPLAY_SCALE_LARGE = "large"
        const val DISPLAY_SCALE_XLARGE = "xlarge"

        const val DEFAULT_HOME_RECENT_CONVERSATIONS_COUNT = 6
        const val MIN_HOME_RECENT_CONVERSATIONS_COUNT = 0
        const val MAX_HOME_RECENT_CONVERSATIONS_COUNT = 20

        /** Read persisted font size preset without instantiating full ConfigRepository. */
        fun readFontSize(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return normalizeFontSize(prefs.getString(KEY_FONT_SIZE, FONT_SIZE_SYSTEM))
        }

        /** Read persisted display scale preset without instantiating full ConfigRepository. */
        fun readDisplayScale(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return normalizeDisplayScale(prefs.getString(KEY_DISPLAY_SCALE, DISPLAY_SCALE_SYSTEM))
        }

        /** Map font size preset to Configuration.fontScale, or null when following system. */
        fun fontScaleForPreset(preset: String): Float? = when (preset) {
            FONT_SIZE_SMALL -> 0.85f
            FONT_SIZE_STANDARD -> 1.0f
            FONT_SIZE_LARGE -> 1.15f
            FONT_SIZE_XLARGE -> 1.3f
            else -> null
        }

        /** Map display scale preset to densityDpi multiplier, or null when following system. */
        fun displayScaleFactorForPreset(preset: String): Float? = when (preset) {
            DISPLAY_SCALE_COMPACT -> 0.85f
            DISPLAY_SCALE_SMALL -> 0.92f
            DISPLAY_SCALE_STANDARD -> 1.0f
            DISPLAY_SCALE_LARGE -> 1.1f
            DISPLAY_SCALE_XLARGE -> 1.2f
            else -> null
        }

        /** Wrap a base Context with configured fontScale and densityDpi scale if overridden. */
        fun wrapContextWithUiScale(
            base: Context,
            fontSizePreset: String = readFontSize(base),
            displayScalePreset: String = readDisplayScale(base),
        ): Context {
            val fontScale = fontScaleForPreset(fontSizePreset)
            val displayFactor = displayScaleFactorForPreset(displayScalePreset)
            if (fontScale == null && displayFactor == null) return base

            val config = android.content.res.Configuration(base.resources.configuration).apply {
                if (displayFactor != null) {
                    val baseDpi = base.resources.displayMetrics.densityDpi
                    densityDpi = kotlin.math.round(baseDpi * displayFactor).toInt().coerceAtLeast(120)
                }
                if (fontScale != null) {
                    this.fontScale = fontScale
                }
            }
            return base.createConfigurationContext(config)
        }

        private fun normalizeFontSize(value: String?): String = when (value) {
            FONT_SIZE_SMALL, FONT_SIZE_STANDARD, FONT_SIZE_LARGE, FONT_SIZE_XLARGE -> value
            else -> FONT_SIZE_SYSTEM
        }

        private fun normalizeDisplayScale(value: String?): String = when (value) {
            DISPLAY_SCALE_COMPACT,
            DISPLAY_SCALE_SMALL,
            DISPLAY_SCALE_STANDARD,
            DISPLAY_SCALE_LARGE,
            DISPLAY_SCALE_XLARGE -> value
            else -> DISPLAY_SCALE_SYSTEM
        }

        const val DEFAULT_WEB_REMOTE_PORT = 6080
        const val DEFAULT_WEB_REMOTE_FRP_SERVER_PORT = 7000
        const val DEFAULT_WEB_REMOTE_FRP_REMOTE_PORT = 16080
        const val DEFAULT_WEB_REMOTE_FRP_PROXY_NAME = "sillygirl-web"

        /** Shared sentinel for an IM setting that follows the global value. */
        const val IM_INHERIT = "inherit"

        /** Telegram/Feishu progress updates are throttled to this interval. */
        const val DEFAULT_IM_PROGRESS_INTERVAL_SECONDS = 15
        const val MIN_IM_PROGRESS_INTERVAL_SECONDS = 1

        const val VD_RESOLUTION_DEVICE = "device"
        const val VD_RESOLUTION_CUSTOM = "custom"
        const val DEFAULT_VD_CUSTOM_WIDTH = 1080
        const val DEFAULT_VD_CUSTOM_HEIGHT = 1920

        private val WEB_TOKEN_LOCK = Any()

        /** Random 128-bit URL-safe token used to authenticate web remote clients. */
        fun generateWebRemoteToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return Base64.encodeToString(
                bytes,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
        }

        const val PROVIDER_OPENAI = "openai"
        const val PROVIDER_ANTHROPIC = "anthropic"
        const val PROVIDER_OLLAMA = "ollama"
        const val PROVIDER_KIMI = "kimi"
        const val PROVIDER_DEEPSEEK = "deepseek"
        const val DEFAULT_MODEL = "gpt-5.5"
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_ANTHROPIC_MODEL = "claude-sonnet-4-7-20250415"
        const val DEFAULT_ANTHROPIC_BASE_URL = "https://api.anthropic.com"
        const val DEFAULT_OLLAMA_MODEL = "gemma4:26b-a4b-it-q4_K_M"
        const val DEFAULT_OLLAMA_BASE_URL = "https://localhost:11434"
        const val DEFAULT_KIMI_MODEL = "kimi-k2.6"
        const val DEFAULT_KIMI_BASE_URL = "https://api.moonshot.cn/v1"
        const val DEFAULT_DEEPSEEK_MODEL = "deepseek-chat"
        const val DEFAULT_DEEPSEEK_BASE_URL = "https://api.deepseek.com/v1"
        const val DEFAULT_MAX_STEPS = 100

        /** Returns true if model or url matches any known provider default.
         *  SettingsActivity uses this to decide whether to auto-fill defaults when
         *  the provider spinner changes. */
        fun isDefaultModelOrUrl(model: String, url: String): Boolean =
            model in listOf(
                DEFAULT_MODEL,
                DEFAULT_ANTHROPIC_MODEL,
                DEFAULT_OLLAMA_MODEL,
                DEFAULT_KIMI_MODEL,
                DEFAULT_DEEPSEEK_MODEL,
            ) ||
            url in listOf(
                DEFAULT_BASE_URL,
                DEFAULT_ANTHROPIC_BASE_URL,
                DEFAULT_OLLAMA_BASE_URL,
                DEFAULT_KIMI_BASE_URL,
                DEFAULT_DEEPSEEK_BASE_URL,
            )
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val appContext: Context = context.applicationContext ?: context

    /** Migrate a preference stored as Int to String (for EditTextPreference compat). */
    private fun migrateIntToString(key: String, default: Int): Int {
        val value = prefs.getInt(key, default)
        prefs.edit().remove(key).putString(key, value.toString()).apply()
        return value
    }

    var activeProfileName: String
        get() = prefs.getString(KEY_ACTIVE_PROFILE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_PROFILE, value).apply()

    fun applyProfile(provider: String, apiKey: String, model: String, baseUrl: String, profileName: String) {
        prefs.edit()
            .putString(KEY_API_PROVIDER, provider)
            .putString(KEY_API_KEY, apiKey)
            .putString(KEY_MODEL, model)
            .putString(KEY_BASE_URL, baseUrl)
            .putString(KEY_ACTIVE_PROFILE, profileName)
            .apply()
    }

    var apiProvider: String
        get() = prefs.getString(KEY_API_PROVIDER, PROVIDER_OPENAI) ?: PROVIDER_OPENAI
        set(value) = prefs.edit().putString(KEY_API_PROVIDER, value).apply()

    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_API_KEY, value).apply()

    var model: String
        get() = prefs.getString(KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(value) = prefs.edit().putString(KEY_MODEL, value).apply()

    var baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL
        set(value) = prefs.edit().putString(KEY_BASE_URL, value).apply()

    var maxSteps: Int
        get() {
            return try {
                prefs.getString(KEY_MAX_STEPS, null)?.toIntOrNull()
                    ?: migrateIntToString(KEY_MAX_STEPS, DEFAULT_MAX_STEPS)
            } catch (_: ClassCastException) {
                migrateIntToString(KEY_MAX_STEPS, DEFAULT_MAX_STEPS)
            }
        }
        set(value) = prefs.edit().putString(KEY_MAX_STEPS, value.toString()).apply()

    /** Global reasoning depth for agent model calls. */
    var reasoningEffort: ReasoningEffort
        get() = ReasoningEffort.fromStorage(
            prefs.getString(KEY_REASONING_EFFORT, ReasoningEffort.DEFAULT.storageValue)
        )
        set(value) = prefs.edit()
            .putString(KEY_REASONING_EFFORT, value.storageValue)
            .apply()

    /**
     * Default autonomy level for new conversations. The home composer can
     * temporarily override this per conversation without changing the
     * preference.
     */
    var permissionMode: PermissionMode
        get() = PermissionMode.fromStorage(
            prefs.getString(KEY_PERMISSION_MODE, PermissionMode.DEFAULT.storageValue)
        )
        set(value) = prefs.edit()
            .putString(KEY_PERMISSION_MODE, value.storageValue)
            .apply()

    var debugMode: Boolean
        get() = prefs.getBoolean(KEY_DEBUG_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_DEBUG_MODE, value).apply()

    /** Automatically fold older conversation steps into summary blocks. On by default. */
    var contextCompressionEnabled: Boolean
        get() = prefs.getBoolean(KEY_CONTEXT_COMPRESSION_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_CONTEXT_COMPRESSION_ENABLED, value).apply()

    /**
     * After a task completes, run a small tool-free LLM pass that extracts
     * durable user preferences and confirmed facts from the conversation into
     * global memory. Mirrors OpenMinis' proactive memory behaviour. On by default.
     */
    var autoMemoryEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_MEMORY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_MEMORY_ENABLED, value).apply()

    var imRemoteEnabled: Boolean
        get() = prefs.getBoolean(KEY_IM_REMOTE_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_IM_REMOTE_ENABLED, value).apply()

    // ── IM remote agent defaults ────────────────────────────────────────

    /**
     * Reasoning level for tasks started through an IM channel. Null means
     * "follow the global [reasoningEffort]".
     */
    var imReasoningEffort: ReasoningEffort?
        get() {
            val raw = prefs.getString(KEY_IM_REASONING_EFFORT, IM_INHERIT) ?: IM_INHERIT
            return ReasoningEffort.entries.firstOrNull { it.storageValue == raw }
        }
        set(value) = prefs.edit()
            .putString(KEY_IM_REASONING_EFFORT, value?.storageValue ?: IM_INHERIT)
            .apply()

    /**
     * Permission mode for tasks started through an IM channel. Null means
     * "follow the global [permissionMode]".
     */
    var imPermissionMode: PermissionMode?
        get() {
            val raw = prefs.getString(KEY_IM_PERMISSION_MODE, IM_INHERIT) ?: IM_INHERIT
            return PermissionMode.entries.firstOrNull { it.storageValue == raw }
        }
        set(value) = prefs.edit()
            .putString(KEY_IM_PERMISSION_MODE, value?.storageValue ?: IM_INHERIT)
            .apply()

    var builtinBrowserEnabled: Boolean
        get() = prefs.getBoolean(KEY_BUILTIN_BROWSER_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_BUILTIN_BROWSER_ENABLED, value).apply()

    // ── Web remote desktop (noVNC-style browser access) ─────────────────

    var webRemoteEnabled: Boolean
        get() = prefs.getBoolean(KEY_WEB_REMOTE_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_WEB_REMOTE_ENABLED, value).apply()

    var webRemotePort: Int
        get() {
            val raw = try {
                prefs.getString(KEY_WEB_REMOTE_PORT, null)
            } catch (_: ClassCastException) {
                null
            }
            val parsed = raw?.toIntOrNull()
                ?: try {
                    prefs.getInt(KEY_WEB_REMOTE_PORT, DEFAULT_WEB_REMOTE_PORT)
                } catch (_: ClassCastException) {
                    DEFAULT_WEB_REMOTE_PORT
                }
            return parsed.coerceIn(1024, 65535)
        }
        set(value) = prefs.edit()
            .putString(KEY_WEB_REMOTE_PORT, value.coerceIn(1024, 65535).toString())
            .apply()

    /** Access token shown in the URL; generated on first read and then stable. */
    var webRemoteToken: String
        get() {
            val existing = prefs.getString(KEY_WEB_REMOTE_TOKEN, null)
            if (!existing.isNullOrBlank()) return existing
            synchronized(WEB_TOKEN_LOCK) {
                val again = prefs.getString(KEY_WEB_REMOTE_TOKEN, null)
                if (!again.isNullOrBlank()) return again
                val generated = generateWebRemoteToken()
                prefs.edit().putString(KEY_WEB_REMOTE_TOKEN, generated).apply()
                return generated
            }
        }
        set(value) = prefs.edit().putString(KEY_WEB_REMOTE_TOKEN, value).apply()

    fun regenerateWebRemoteToken(): String {
        val token = generateWebRemoteToken()
        webRemoteToken = token
        return token
    }

    // ── Web remote FRP tunnel ──────────────────────────────────────────

    var webRemoteFrpEnabled: Boolean
        get() = prefs.getBoolean(KEY_WEB_REMOTE_FRP_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_WEB_REMOTE_FRP_ENABLED, value).apply()

    var webRemoteFrpServerAddr: String
        get() = prefs.getString(KEY_WEB_REMOTE_FRP_SERVER_ADDR, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_WEB_REMOTE_FRP_SERVER_ADDR, value.trim()).apply()

    var webRemoteFrpServerPort: Int
        get() = intPreference(
            KEY_WEB_REMOTE_FRP_SERVER_PORT,
            DEFAULT_WEB_REMOTE_FRP_SERVER_PORT,
            1,
            65535,
        )
        set(value) = setIntPreference(KEY_WEB_REMOTE_FRP_SERVER_PORT, value, 1, 65535)

    var webRemoteFrpToken: String
        get() = prefs.getString(KEY_WEB_REMOTE_FRP_TOKEN, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_WEB_REMOTE_FRP_TOKEN, value).apply()

    var webRemoteFrpRemotePort: Int
        get() = intPreference(
            KEY_WEB_REMOTE_FRP_REMOTE_PORT,
            DEFAULT_WEB_REMOTE_FRP_REMOTE_PORT,
            1,
            65535,
        )
        set(value) = setIntPreference(KEY_WEB_REMOTE_FRP_REMOTE_PORT, value, 1, 65535)

    var webRemoteFrpProxyName: String
        get() = prefs.getString(KEY_WEB_REMOTE_FRP_PROXY_NAME, DEFAULT_WEB_REMOTE_FRP_PROXY_NAME)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_WEB_REMOTE_FRP_PROXY_NAME
        set(value) = prefs.edit()
            .putString(
                KEY_WEB_REMOTE_FRP_PROXY_NAME,
                value.trim().ifEmpty { DEFAULT_WEB_REMOTE_FRP_PROXY_NAME },
            )
            .apply()

    var webRemoteFrpTlsEnabled: Boolean
        get() = prefs.getBoolean(KEY_WEB_REMOTE_FRP_TLS_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_WEB_REMOTE_FRP_TLS_ENABLED, value).apply()

    var webRemoteFrpWssEnabled: Boolean
        get() = prefs.getBoolean(KEY_WEB_REMOTE_FRP_WSS_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_WEB_REMOTE_FRP_WSS_ENABLED, value).apply()

    // ── Virtual display resolution ─────────────────────────────────────

    /** `device`, a `WIDTHxHEIGHT` preset, or `custom`. */
    var vdResolution: String
        get() = prefs.getString(KEY_VD_RESOLUTION, VD_RESOLUTION_DEVICE)
            ?: VD_RESOLUTION_DEVICE
        set(value) = prefs.edit().putString(KEY_VD_RESOLUTION, value).apply()

    var vdCustomWidth: Int
        get() = readIntString(KEY_VD_CUSTOM_WIDTH, DEFAULT_VD_CUSTOM_WIDTH)
        set(value) = prefs.edit().putString(KEY_VD_CUSTOM_WIDTH, value.toString()).apply()

    var vdCustomHeight: Int
        get() = readIntString(KEY_VD_CUSTOM_HEIGHT, DEFAULT_VD_CUSTOM_HEIGHT)
        set(value) = prefs.edit().putString(KEY_VD_CUSTOM_HEIGHT, value.toString()).apply()

    /** Package name of the app to launch when opening a standby virtual display; empty = system desktop. */
    var vdDefaultApp: String
        get() = prefs.getString(KEY_VD_DEFAULT_APP, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_VD_DEFAULT_APP, value.trim()).apply()

    /** Whether Set-of-Marks (SoM) bounding boxes and IDs are drawn onto screenshots. */
    var somAnnotationsEnabled: Boolean
        get() = prefs.getBoolean(KEY_SOM_ANNOTATIONS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SOM_ANNOTATIONS_ENABLED, value).apply()

    private fun readIntString(key: String, default: Int): Int {
        val raw = try {
            prefs.getString(key, null)
        } catch (_: ClassCastException) {
            null
        }
        return raw?.toIntOrNull() ?: default
    }

    var imSendStepScreenshots: Boolean
        get() = prefs.getBoolean(KEY_IM_SEND_STEP_SCREENSHOTS, false)
        set(value) = prefs.edit().putBoolean(KEY_IM_SEND_STEP_SCREENSHOTS, value).apply()

    /** Minimum seconds between Telegram/Feishu progress updates (QQ is excluded). */
    var imProgressIntervalSeconds: Int
        get() = readIntString(
            KEY_IM_PROGRESS_INTERVAL_SECONDS,
            DEFAULT_IM_PROGRESS_INTERVAL_SECONDS,
        ).coerceAtLeast(MIN_IM_PROGRESS_INTERVAL_SECONDS)
        set(value) = prefs.edit()
            .putString(
                KEY_IM_PROGRESS_INTERVAL_SECONDS,
                value.coerceAtLeast(MIN_IM_PROGRESS_INTERVAL_SECONDS).toString(),
            )
            .apply()

    /**
     * Persist a screenshot of each step and show it in the in-app transcript.
     * Paths only — these frames never enter the LLM conversation context.
     */
    var chatStepScreenshotsEnabled: Boolean
        get() = prefs.getBoolean(KEY_CHAT_STEP_SCREENSHOTS, true)
        set(value) = prefs.edit().putBoolean(KEY_CHAT_STEP_SCREENSHOTS, value).apply()

    /** Draw Set-of-Marks on virtual-display screenshots forwarded to Remote IM. */
    var imAnnotateStepScreenshots: Boolean
        get() = prefs.getBoolean(KEY_IM_ANNOTATE_STEP_SCREENSHOTS, false)
        set(value) = prefs.edit().putBoolean(KEY_IM_ANNOTATE_STEP_SCREENSHOTS, value).apply()

    /**
     * Whether Remote IM messages continue the last conversation of that channel
     * ([IM_SESSION_CONTINUE], default) or start a new conversation every time ([IM_SESSION_NEW]).
     */
    var imSessionMode: String
        get() = when (prefs.getString(KEY_IM_SESSION_MODE, IM_SESSION_CONTINUE)) {
            IM_SESSION_NEW -> IM_SESSION_NEW
            else -> IM_SESSION_CONTINUE
        }
        set(value) {
            val normalized = if (value == IM_SESSION_NEW) IM_SESSION_NEW else IM_SESSION_CONTINUE
            prefs.edit().putString(KEY_IM_SESSION_MODE, normalized).apply()
        }

    fun getImChannelConversationId(channelId: String): Long? {
        val id = prefs.getLong("$KEY_IM_LAST_CONV_PREFIX$channelId", -1L)
        return if (id > 0L) id else null
    }

    fun setImChannelConversationId(channelId: String, conversationId: Long?) {
        val editor = prefs.edit()
        val key = "$KEY_IM_LAST_CONV_PREFIX$channelId"
        if (conversationId != null && conversationId > 0L) {
            editor.putLong(key, conversationId)
        } else {
            editor.remove(key)
        }
        editor.apply()
    }

    var telegramBotToken: String
        get() = prefs.getString(KEY_TELEGRAM_BOT_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TELEGRAM_BOT_TOKEN, value).apply()

    var telegramAllowedChatId: String
        get() = prefs.getString(KEY_TELEGRAM_ALLOWED_CHAT_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TELEGRAM_ALLOWED_CHAT_ID, value).apply()

    var telegramOffset: Long
        get() = prefs.getLong(KEY_TELEGRAM_OFFSET, 0L)
        set(value) = prefs.edit().putLong(KEY_TELEGRAM_OFFSET, value).apply()

    var feishuAppId: String
        get() = prefs.getString(KEY_FEISHU_APP_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FEISHU_APP_ID, value).apply()

    var feishuAppSecret: String
        get() = prefs.getString(KEY_FEISHU_APP_SECRET, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FEISHU_APP_SECRET, value).apply()

    var feishuAllowedOpenId: String
        get() = prefs.getString(KEY_FEISHU_ALLOWED_OPEN_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FEISHU_ALLOWED_OPEN_ID, value).apply()

    var feishuTargetChatId: String
        get() = prefs.getString(KEY_FEISHU_TARGET_CHAT_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FEISHU_TARGET_CHAT_ID, value).apply()

    var feishuLastProcessedMsgTime: Long
        get() = prefs.getLong("feishu_last_processed_msg_time", 0L)
        set(value) = prefs.edit().putLong("feishu_last_processed_msg_time", value).apply()

    var qqAppId: String
        get() = prefs.getString(KEY_QQ_APP_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_QQ_APP_ID, value).apply()

    var qqAppSecret: String
        get() = prefs.getString(KEY_QQ_APP_SECRET, "") ?: ""
        set(value) = prefs.edit().putString(KEY_QQ_APP_SECRET, value).apply()

    var qqAllowedOpenId: String
        get() = prefs.getString(KEY_QQ_ALLOWED_OPEN_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_QQ_ALLOWED_OPEN_ID, value).apply()

    var qqSandbox: Boolean
        get() = prefs.getBoolean(KEY_QQ_SANDBOX, false)
        set(value) = prefs.edit().putBoolean(KEY_QQ_SANDBOX, value).apply()

    var dingtalkClientId: String
        get() = prefs.getString(KEY_DINGTALK_CLIENT_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DINGTALK_CLIENT_ID, value).apply()

    var dingtalkClientSecret: String
        get() = prefs.getString(KEY_DINGTALK_CLIENT_SECRET, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DINGTALK_CLIENT_SECRET, value).apply()

    var dingtalkAllowedStaffId: String
        get() = prefs.getString(KEY_DINGTALK_ALLOWED_STAFF_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DINGTALK_ALLOWED_STAFF_ID, value).apply()

    /**
     * Per-channel runtime toggle (defaults to true so configured channels
     * auto-start when Remote IM is enabled, while manually stopped channels
     * stay stopped across service restarts).
     */
    fun isImChannelEnabled(channelId: String): Boolean =
        prefs.getBoolean("im_channel_enabled_$channelId", true)

    fun setImChannelEnabled(channelId: String, enabled: Boolean) {
        prefs.edit().putBoolean("im_channel_enabled_$channelId", enabled).apply()
    }

    var blacklistedPackages: Set<String>
        get() = prefs.getString(KEY_BLACKLISTED_PACKAGES, "")!!
            .split(",").filter { it.isNotBlank() }.toSet()
        set(value) = prefs.edit().putString(KEY_BLACKLISTED_PACKAGES, value.joinToString(",")).apply()

    var notificationListenerEnabled: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_LISTENER_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFICATION_LISTENER_ENABLED, value).apply()

    var notificationListenerScope: String
        get() = prefs.getString(KEY_NOTIFICATION_LISTENER_SCOPE, NOTIFICATION_SCOPE_ALL)
            ?: NOTIFICATION_SCOPE_ALL
        set(value) = prefs.edit().putString(KEY_NOTIFICATION_LISTENER_SCOPE, value).apply()

    var notificationListenerPackages: Set<String>
        get() = (prefs.getString(KEY_NOTIFICATION_LISTENER_PACKAGES, "") ?: "")
            .split(",").filter { it.isNotBlank() }.toSet()
        set(value) = prefs.edit()
            .putString(KEY_NOTIFICATION_LISTENER_PACKAGES, value.joinToString(",")).apply()

    var notificationListenerRule: String
        get() = prefs.getString(KEY_NOTIFICATION_LISTENER_RULE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_NOTIFICATION_LISTENER_RULE, value).apply()

    var notificationListenerMode: String
        get() = prefs.getString(KEY_NOTIFICATION_LISTENER_MODE, NOTIFICATION_MODE_QUICK)
            ?: NOTIFICATION_MODE_QUICK
        set(value) = prefs.edit().putString(KEY_NOTIFICATION_LISTENER_MODE, value).apply()

    var notificationListenerImChannel: String
        get() = prefs.getString(KEY_NOTIFICATION_LISTENER_IM_CHANNEL, NOTIFICATION_IM_CHANNEL_AUTO)
            ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: NOTIFICATION_IM_CHANNEL_AUTO
        set(value) = prefs.edit()
            .putString(
                KEY_NOTIFICATION_LISTENER_IM_CHANNEL,
                value.trim().lowercase().ifEmpty { NOTIFICATION_IM_CHANNEL_AUTO },
            )
            .apply()

    private fun intPreference(key: String, default: Int, min: Int, max: Int): Int {
        val raw = try {
            prefs.getString(key, null)
        } catch (_: ClassCastException) {
            // Earlier builds may have written an Int for this key.
            try {
                val legacy = prefs.getInt(key, default)
                prefs.edit().putString(key, legacy.toString()).apply()
                legacy.toString()
            } catch (_: ClassCastException) {
                default.toString()
            }
        }
        return (raw?.toIntOrNull() ?: default).coerceIn(min, max)
    }

    private fun setIntPreference(key: String, value: Int, min: Int, max: Int) {
        prefs.edit().putString(key, value.coerceIn(min, max).toString()).apply()
    }

    /**
     * How many sub-agent levels may be nested. 0 disables delegation.
     *
     * The main agent runs at depth 0; its children are depth 1. At depth ==
     * maxDepth a sub agent can no longer delegate.
     */
    var maxSubAgentDepth: Int
        get() = intPreference(
            KEY_SUB_AGENT_MAX_DEPTH,
            SubAgentLimits.DEFAULT_MAX_DEPTH,
            SubAgentLimits.MIN_MAX_DEPTH,
            SubAgentLimits.MAX_MAX_DEPTH,
        )
        set(value) = setIntPreference(
            KEY_SUB_AGENT_MAX_DEPTH,
            value,
            SubAgentLimits.MIN_MAX_DEPTH,
            SubAgentLimits.MAX_MAX_DEPTH,
        )

    /** How many sub agents of one parent conversation may run at once. */
    var maxParallelSubAgents: Int
        get() = intPreference(
            KEY_SUB_AGENT_MAX_PARALLEL,
            SubAgentLimits.DEFAULT_MAX_PARALLEL,
            SubAgentLimits.MIN_MAX_PARALLEL,
            SubAgentLimits.MAX_MAX_PARALLEL,
        )
        set(value) = setIntPreference(
            KEY_SUB_AGENT_MAX_PARALLEL,
            value,
            SubAgentLimits.MIN_MAX_PARALLEL,
            SubAgentLimits.MAX_MAX_PARALLEL,
        )

    /**
     * How many tool calls one model turn may dispatch in parallel. Default 10,
     * matching OpenMinis's toolsPerTurn.
     */
    var maxToolCallsPerTurn: Int
        get() = intPreference(
            KEY_MAX_TOOL_CALLS_PER_TURN,
            SubAgentLimits.DEFAULT_MAX_TOOL_CALLS_PER_TURN,
            SubAgentLimits.MIN_TOOL_CALLS_PER_TURN,
            SubAgentLimits.MAX_TOOL_CALLS_PER_TURN,
        )
        set(value) = setIntPreference(
            KEY_MAX_TOOL_CALLS_PER_TURN,
            value,
            SubAgentLimits.MIN_TOOL_CALLS_PER_TURN,
            SubAgentLimits.MAX_TOOL_CALLS_PER_TURN,
        )

    fun subAgentConfig(): SubAgentConfig = SubAgentConfig(
        roster = SubAgentRepository(appContext).load(),
        maxDepth = maxSubAgentDepth,
        maxParallel = maxParallelSubAgents,
        maxToolCallsPerTurn = maxToolCallsPerTurn,
    )

    /** Persisted UI theme preference: "system", "light", or "dark". */
    var themeMode: String
        get() = prefs.getString(KEY_THEME_MODE, THEME_MODE_SYSTEM) ?: THEME_MODE_SYSTEM
        set(value) {
            val normalized = when (value) {
                THEME_MODE_LIGHT, THEME_MODE_DARK -> value
                else -> THEME_MODE_SYSTEM
            }
            prefs.edit().putString(KEY_THEME_MODE, normalized).apply()
        }

    /** Persisted UI font size preset: "system", "small", "standard", "large", or "xlarge". */
    var fontSize: String
        get() = normalizeFontSize(prefs.getString(KEY_FONT_SIZE, FONT_SIZE_SYSTEM))
        set(value) {
            prefs.edit().putString(KEY_FONT_SIZE, normalizeFontSize(value)).apply()
        }

    /** Persisted UI display scale preset: "system", "compact", "small", "standard", "large", or "xlarge". */
    var displayScale: String
        get() = normalizeDisplayScale(prefs.getString(KEY_DISPLAY_SCALE, DISPLAY_SCALE_SYSTEM))
        set(value) {
            prefs.edit().putString(KEY_DISPLAY_SCALE, normalizeDisplayScale(value)).apply()
        }

    /** Number of recent conversations shown on the homepage (0 hides the list and shows pixel pets). */
    var homeRecentConversationsCount: Int
        get() = intPreference(
            KEY_HOME_RECENT_CONVERSATIONS_COUNT,
            DEFAULT_HOME_RECENT_CONVERSATIONS_COUNT,
            MIN_HOME_RECENT_CONVERSATIONS_COUNT,
            MAX_HOME_RECENT_CONVERSATIONS_COUNT,
        )
        set(value) = setIntPreference(
            KEY_HOME_RECENT_CONVERSATIONS_COUNT,
            value,
            MIN_HOME_RECENT_CONVERSATIONS_COUNT,
            MAX_HOME_RECENT_CONVERSATIONS_COUNT,
        )

    /** Whether background services should start automatically when the device boots. */
    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean(KEY_AUTO_START_ON_BOOT, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_START_ON_BOOT, value).apply()

    /** Apply the configured (or given) day/night mode via AppCompatDelegate. */
    fun applyThemeMode(mode: String = themeMode) {
        val nightMode = when (mode) {
            THEME_MODE_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            THEME_MODE_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
    }
}
