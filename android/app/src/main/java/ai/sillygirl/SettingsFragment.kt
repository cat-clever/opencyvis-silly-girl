package ai.sillygirl

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.CountDownTimer
import android.provider.Settings
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckedTextView
import android.widget.EditText
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import ai.sillygirl.config.ConfigBackupManager
import ai.sillygirl.config.ConfigRepository
import ai.sillygirl.config.ProfileRepository
import ai.sillygirl.config.SubAgentLimits
import ai.sillygirl.config.SubAgentRepository
import ai.sillygirl.display.VirtualDisplaySize
import ai.sillygirl.acp.AcpServerRepository
import ai.sillygirl.acp.AcpSettingsActivity
import ai.sillygirl.engine.DebugLogBuffer
import ai.sillygirl.engine.context.ContextCompressionStore
import ai.sillygirl.notification.NotificationLogStore
import ai.sillygirl.notification.NotificationMonitorService
import ai.sillygirl.remoteim.ImChannel
import ai.sillygirl.remoteim.ImPairingManager
import ai.sillygirl.remoteim.RemoteImControlService
import ai.sillygirl.remoteim.dingtalk.DingTalkChannel
import ai.sillygirl.remoteim.feishu.FeishuChannel
import ai.sillygirl.remoteim.feishu.FeishuRegistrationApi
import ai.sillygirl.remoteim.qq.QqChannel
import ai.sillygirl.remoteim.telegram.TelegramChannel
import ai.sillygirl.ui.AboutActivity
import ai.sillygirl.ui.AiProfilesActivity
import ai.sillygirl.ui.MemoryActivity
import ai.sillygirl.ui.SoulSettingsActivity
import ai.sillygirl.ui.SubAgentsActivity
import ai.sillygirl.update.AppUpdateManager
import ai.sillygirl.update.UpdateDialogController
import ai.sillygirl.webremote.FrpClientManager
import ai.sillygirl.webremote.FrpConfig
import ai.sillygirl.webremote.FrpConnectivityTester
import ai.sillygirl.webremote.LanAddress
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.Locale

class SettingsFragment : PreferenceFragmentCompat() {

    private lateinit var config: ConfigRepository
    private lateinit var profileRepo: ProfileRepository

    /**
     * Always resolve the process-wide instance. A cached field goes stale when
     * RemoteImControlService restarts and recreates the manager, which made
     * pairing codes land in a different instance than the one the QQ/Telegram
     * router uses.
     */
    private val pairingManager: ImPairingManager
        get() = App.imPairingManager ?: ImPairingManager(config).also {
            App.imPairingManager = it
        }
    private val registrationApi = FeishuRegistrationApi()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var telegramCountdownJob: Job? = null
    private var qrPollingJob: Job? = null
    private var manualConfigVisible = false
    private var updateController: UpdateDialogController? = null
    private var pendingExportKey: String? = null

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val key = pendingExportKey
        pendingExportKey = null
        if (uri != null && !key.isNullOrBlank()) {
            performConfigExport(uri, key)
        }
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            handleSelectedImportFile(uri)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Keep the last card above the gesture/navigation bar. The settings
        // window is edge-to-edge, so the list must add the bottom inset itself.
        listView.clipToPadding = true
        ViewCompat.setOnApplyWindowInsetsListener(listView) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val extra = (16 * resources.displayMetrics.density).toInt()
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, bottom + extra)
            insets
        }
        ViewCompat.requestApplyInsets(listView)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = "sillygirl_config"
        preferenceManager.sharedPreferencesMode = android.content.Context.MODE_PRIVATE

        migrateIntKeys()
        setPreferencesFromResource(R.xml.settings_root, rootKey)

        config = ConfigRepository(requireContext())
        profileRepo = ProfileRepository(config, requireContext())
        profileRepo.ensureMigrated()

        if (App.imPairingManager == null) {
            App.imPairingManager = ImPairingManager(config)
        }

        setupProfilePreference()
        setupSoulPreference()
        setupTextSummaries()
        setupContextCompressionPreference()
        setupMemoryPreference()
        setupBrowserPreferences()
        setupSkillsPreference()
        setupSubAgentPreferences()
        setupPermissionModePreference()
        setupImAgentPreferences()
        setupNotificationListenerPreferences()
        setupBlacklistPreference()
        setupQrScanPreference()
        setupManualConfigToggle()
        setupPairingPreferences()
        setupImChannelServicePreferences()
        setupUnpairPreferences()
        setupWebRemotePreferences()
        setupVirtualDisplayPreferences()
        setupAccessibilityAndSomPreferences()
        setupBackendPreferences()
        setupSandboxPreference()
        setupStoragePreferences()
        setupThemeModePreference()
        setupFontSizePreference()
        setupDisplayScalePreference()
        setupAppIconPreference()
        setupHomeRecentCountPreference()
        setupStartupPreferences()
        setupDebugLogsPreference()
        setupAcpPreference()
        setupProxyVpnPreference()
        setupBackupPreferences()
        setupVersionInfo()
        refreshPairStatus("telegram")
        refreshPairStatus("feishu")
        refreshPairStatus("qq")
        refreshPairStatus("dingtalk")
        refreshAllImServiceStatuses()

        // Poll pairing status so UI updates when pairing happens via IM
        scope.launch {
            while (true) {
                delay(2000)
                refreshPairStatus("telegram")
                refreshPairStatus("feishu")
                refreshPairStatus("qq")
                refreshPairStatus("dingtalk")
                refreshAllImServiceStatuses()
                refreshWebRemoteSummary()
                refreshProxyVpnSummary()
            }
        }
    }

    /** Migrate Int-stored SharedPreferences values to String so EditTextPreference doesn't crash. */
    private fun migrateIntKeys() {
        val prefs = preferenceManager.sharedPreferences ?: return
        val editor = prefs.edit()
        for (key in listOf("max_steps")) {
            try {
                val v = prefs.getInt(key, Int.MIN_VALUE)
                if (v != Int.MIN_VALUE) {
                    editor.remove(key).putString(key, v.toString())
                }
            } catch (_: ClassCastException) {
                // Already a String
            }
        }
        editor.apply()
    }

    // --- Provider Profiles ---

    private fun setupProfilePreference() {
        val pref = findPreference<Preference>("subscreen_profile") ?: return
        refreshProfileSummary(pref)
        pref.onPreferenceClickListener = Preference.OnPreferenceClickListener {
            startActivity(Intent(requireContext(), AiProfilesActivity::class.java))
            true
        }
    }

    private fun refreshProfileSummary(pref: Preference? = null) {
        val active = config.activeProfileName
        val model = config.model
        val summary = when {
            active.isNotEmpty() && model.isNotEmpty() ->
                getString(R.string.pref_profile_summary_active_model, active, model)
            active.isNotEmpty() ->
                getString(R.string.pref_profile_summary_active, active)
            else ->
                getString(R.string.pref_profile_summary_none)
        }
        (pref ?: findPreference<Preference>("subscreen_profile"))?.let {
            it.summary = summary
        }
    }

    // --- Text summaries (SimpleSummaryProvider for plain, custom mask for secrets) ---

    private fun setupTextSummaries() {
        val simpleProvider = EditTextPreference.SimpleSummaryProvider.getInstance()

        // Plain text fields — show value as summary
        for (key in listOf("feishu_app_id", "qq_app_id", "dingtalk_client_id",
                           "telegram_allowed_chat_id", "feishu_allowed_open_id",
                           "qq_allowed_open_id", "dingtalk_allowed_staff_id")) {
            findPreference<EditTextPreference>(key)?.summaryProvider = simpleProvider
        }

        // Sensitive fields — show masked value
        val maskProvider = Preference.SummaryProvider<EditTextPreference> { pref ->
            val v = pref.text
            if (v.isNullOrBlank()) getString(R.string.pref_not_set)
            else if (v.length <= 8) "••••"
            else "${v.take(4)}••••${v.takeLast(4)}"
        }
        for (key in listOf("telegram_bot_token", "feishu_app_secret",
                           "qq_app_secret", "dingtalk_client_secret")) {
            findPreference<EditTextPreference>(key)?.summaryProvider = maskProvider
        }
    }

    // --- Context compression (toggle is persisted by the preference itself) ---

    private fun setupContextCompressionPreference() {
        findPreference<Preference>("view_context_compression")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                showContextCompressionDialog()
                true
            }
        refreshContextCompressionSummary()
    }

    private fun refreshContextCompressionSummary() {
        val pref = findPreference<Preference>("view_context_compression") ?: return
        val snapshot = ContextCompressionStore.latest()
        pref.summary = if (snapshot == null || snapshot.blocks.isEmpty()) {
            getString(R.string.pref_context_view_summary)
        } else {
            getString(
                R.string.context_compressions,
                snapshot.blocks.size
            ) + " · " + getString(
                R.string.context_usage,
                formatTokenCount(snapshot.estimatedTokens),
                formatTokenCount(snapshot.contextLimitTokens),
                snapshot.usagePercent
            )
        }
    }

    private fun showContextCompressionDialog() {
        val snapshot = ContextCompressionStore.latest()
        val ctx = requireContext()
        val textView = TextView(ctx).apply {
            setPadding(56, 36, 56, 24)
            textSize = 14f
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(ctx).apply { addView(textView) }

        val body = StringBuilder()
        if (snapshot == null) {
            body.append(
                getString(
                    if (config.contextCompressionEnabled) R.string.context_status_enabled
                    else R.string.context_status_disabled
                )
            )
            body.append("\n\n").append(getString(R.string.context_status_none))
            body.append("\n\n").append(getString(R.string.context_no_blocks))
        } else {
            body.append(
                getString(
                    if (snapshot.enabled) R.string.context_status_enabled
                    else R.string.context_status_disabled
                )
            )
            body.append(" · ").append(
                getString(
                    if (snapshot.running) R.string.context_status_running
                    else R.string.context_status_last_run
                )
            )
            body.append("\n\n").append(
                getString(
                    R.string.context_usage,
                    formatTokenCount(snapshot.estimatedTokens),
                    formatTokenCount(snapshot.contextLimitTokens),
                    snapshot.usagePercent
                )
            )
            body.append("\n").append(
                getString(
                    R.string.context_usage_trigger,
                    formatTokenCount(snapshot.triggerTokens)
                )
            )
            body.append("\n").append(
                getString(R.string.context_compressions, snapshot.blocks.size)
            )
            snapshot.lastCompressedAt?.let { timestamp ->
                val time = android.text.format.DateFormat.getTimeFormat(ctx)
                    .format(Date(timestamp))
                body.append("\n").append(
                    getString(R.string.context_last_compressed, time)
                )
            }

            if (snapshot.blocks.isEmpty()) {
                body.append("\n\n").append(getString(R.string.context_no_blocks))
            } else {
                for (block in snapshot.blocks) {
                    body.append("\n\n").append(
                        getString(
                            R.string.context_block_header,
                            block.index,
                            block.sourceMessageCount,
                            formatTokenCount(block.sourceTokens),
                            formatTokenCount(block.summaryTokens)
                        )
                    )
                    if (block.usedFallback) {
                        body.append(" ").append(getString(R.string.context_block_fallback))
                    }
                    body.append("\n").append(block.summary)
                    if (block.sourcePreview.isNotBlank()) {
                        body.append("\n\n").append(
                            getString(
                                R.string.context_block_preview,
                                block.sourcePreview.trim().take(500)
                            )
                        )
                    }
                }
            }
        }
        textView.text = body.toString()

        AlertDialog.Builder(ctx)
            .setTitle(R.string.pref_context_view_title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun formatTokenCount(tokens: Int): String =
        if (tokens >= 1_000) String.format(Locale.getDefault(), "%.1fk", tokens / 1000.0)
        else tokens.toString()

    // --- Manage Memory ---

    private fun setupMemoryPreference() {
        findPreference<Preference>("manage_memory")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                startActivity(Intent(requireContext(), MemoryActivity::class.java))
                true
            }

        findPreference<Preference>("scheduled_tasks")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                startActivity(Intent(requireContext(), ai.sillygirl.ui.ScheduleListActivity::class.java))
                true
            }
    }

    private fun setupBrowserPreferences() {
        val ctx = requireContext()
        val switchPref = findPreference<SwitchPreferenceCompat>("builtin_browser_enabled")
        switchPref?.isChecked = config.builtinBrowserEnabled
        switchPref?.setOnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
            config.builtinBrowserEnabled = enabled
            CoroutineScope(Dispatchers.IO).launch {
                runCatching {
                    ai.sillygirl.db.SkillRepository(ctx)
                        .setEnabledById(ai.sillygirl.db.BundledSkills.BROWSER_USE_ID, enabled)
                }
            }
            val service = App.agentService
            if (service != null) {
                service.setBuiltinBrowserMcpEnabled(enabled)
            } else {
                ai.sillygirl.mcp.McpServerStore(ctx)
                    .setEnabled(ai.sillygirl.mcp.McpServerStore.BUILTIN_BROWSER_NAME, enabled)
            }
            true
        }

        findPreference<Preference>("browser_settings_nav")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                startActivity(Intent(ctx, ai.sillygirl.ui.BrowserSettingsActivity::class.java))
                true
            }
    }

    private fun setupSkillsPreference() {
        findPreference<Preference>("manage_skills")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                startActivity(Intent(requireContext(), ai.sillygirl.ui.SkillsActivity::class.java))
                true
            }
    }

    private fun setupPermissionModePreference() {
        val pref = findPreference<ListPreference>("permission_mode") ?: return
        // Keep the list in sync with ConfigRepository's default even before the
        // preference has ever been written (ask-first).
        pref.value = config.permissionMode.storageValue
    }

    private fun setupImAgentPreferences() {
        findPreference<ListPreference>("im_reasoning_effort")?.value =
            config.imReasoningEffort?.storageValue ?: ConfigRepository.IM_INHERIT
        findPreference<ListPreference>("im_permission_mode")?.value =
            config.imPermissionMode?.storageValue ?: ConfigRepository.IM_INHERIT

        val intervalPref = findPreference<EditTextPreference>("im_progress_interval_seconds")
        intervalPref?.text = config.imProgressIntervalSeconds.toString()
        intervalPref?.summaryProvider = Preference.SummaryProvider<EditTextPreference> { pref ->
            val seconds = pref.text?.toIntOrNull()
                ?: ConfigRepository.DEFAULT_IM_PROGRESS_INTERVAL_SECONDS
            getString(R.string.pref_im_progress_interval_value, seconds)
        }
        intervalPref?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val parsed = (newValue as? String)?.trim()?.toIntOrNull()
            if (parsed == null || parsed < ConfigRepository.MIN_IM_PROGRESS_INTERVAL_SECONDS) {
                Toast.makeText(
                    requireContext(),
                    R.string.pref_im_progress_interval_invalid,
                    Toast.LENGTH_SHORT
                ).show()
                return@OnPreferenceChangeListener false
            }
            config.imProgressIntervalSeconds = parsed
            intervalPref.text = config.imProgressIntervalSeconds.toString()
            false
        }
    }

    private fun setupNotificationListenerPreferences() {
        val enabledPref = findPreference<SwitchPreferenceCompat>("notification_listener_enabled")
        val permPref = findPreference<Preference>("notification_listener_permission")
        val scopePref = findPreference<ListPreference>("notification_listener_scope")
        val appsPref = findPreference<Preference>("notification_listener_apps")
        val modePref = findPreference<ListPreference>("notification_listener_mode")
        val imChannelPref = findPreference<ListPreference>("notification_listener_im_channel")
        val rulePref = findPreference<EditTextPreference>("notification_listener_rule")

        enabledPref?.setOnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as Boolean
            config.notificationListenerEnabled = enabled
            if (enabled) {
                if (!NotificationMonitorService.isNotificationAccessGranted(requireContext())) {
                    openNotificationListenerSettings()
                } else if (
                    !config.imRemoteEnabled &&
                    config.notificationListenerMode != ConfigRepository.NOTIFICATION_MODE_AGENT
                ) {
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.pref_notification_listener_need_im_hint),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            refreshNotificationListenerSummary(enabledOverride = enabled)
            true
        }

        permPref?.onPreferenceClickListener = Preference.OnPreferenceClickListener {
            openNotificationListenerSettings()
            true
        }

        scopePref?.value = config.notificationListenerScope
        scopePref?.setOnPreferenceChangeListener { _, newValue ->
            val scopeValue = newValue as String
            config.notificationListenerScope = scopeValue
            refreshNotificationListenerSummary(scopeOverride = scopeValue)
            true
        }

        appsPref?.onPreferenceClickListener = Preference.OnPreferenceClickListener {
            showAppMultiSelectDialog(
                title = getString(R.string.pref_notification_listener_apps_title),
                currentSelection = config.notificationListenerPackages,
            ) { selected ->
                config.notificationListenerPackages = selected
                refreshNotificationListenerSummary()
            }
            true
        }

        modePref?.value = config.notificationListenerMode
        modePref?.setOnPreferenceChangeListener { _, newValue ->
            val modeValue = newValue as String
            config.notificationListenerMode = modeValue
            refreshNotificationListenerSummary(modeOverride = modeValue)
            true
        }

        imChannelPref?.value = config.notificationListenerImChannel
        imChannelPref?.setOnPreferenceChangeListener { _, newValue ->
            val channelValue = newValue as String
            config.notificationListenerImChannel = channelValue
            refreshNotificationListenerSummary(imChannelOverride = channelValue)
            true
        }

        rulePref?.setOnPreferenceChangeListener { pref, newValue ->
            val rule = (newValue as? String)?.trim().orEmpty()
            config.notificationListenerRule = rule
            pref.summary = rule.ifBlank {
                getString(R.string.pref_notification_listener_rule_summary_empty)
            }
            true
        }

        findPreference<Preference>("notification_listener_logs")?.setOnPreferenceClickListener {
            showNotificationLogsDialog()
            true
        }

        refreshNotificationListenerSummary()
    }

    private fun showNotificationLogsDialog() {
        val ctx = context ?: return
        val entries = NotificationLogStore.readAll(ctx)
        val isZh = resources.configuration.locales[0]?.language == "zh"
        val text = if (entries.isEmpty()) {
            getString(R.string.pref_notification_listener_logs_empty)
        } else {
            NotificationLogStore.formatForDisplay(entries, isZh)
        }

        val padH = (20 * resources.displayMetrics.density).toInt()
        val padV = (12 * resources.displayMetrics.density).toInt()
        val tv = android.widget.TextView(ctx).apply {
            this.text = text
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(padH, padV, padH, padV)
        }
        val scroll = android.widget.ScrollView(ctx).apply {
            addView(tv)
        }

        val builder = AlertDialog.Builder(ctx)
            .setTitle(R.string.pref_notification_listener_logs_title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)

        if (entries.isNotEmpty()) {
            builder.setNeutralButton(R.string.pref_notification_listener_logs_clear) { _, _ ->
                NotificationLogStore.clear(ctx)
                refreshNotificationListenerSummary()
                Toast.makeText(ctx, R.string.pref_notification_listener_logs_cleared, Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    private fun openNotificationListenerSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (e: Exception) {
            Toast.makeText(requireContext(), e.message ?: "Unable to open settings", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshNotificationListenerSummary(
        enabledOverride: Boolean? = null,
        scopeOverride: String? = null,
        modeOverride: String? = null,
        imChannelOverride: String? = null,
    ) {
        val ctx = context ?: return
        val enabled = enabledOverride ?: config.notificationListenerEnabled
        val scopeValue = scopeOverride ?: config.notificationListenerScope
        val modeValue = modeOverride ?: config.notificationListenerMode
        val imChannelValue = imChannelOverride ?: config.notificationListenerImChannel
        val hasPerm = NotificationMonitorService.isNotificationAccessGranted(ctx)
        val selectedPkgs = config.notificationListenerPackages

        findPreference<Preference>("notification_listener_permission")?.summary = getString(
            if (hasPerm) R.string.pref_notification_listener_permission_granted
            else R.string.pref_notification_listener_permission_missing
        )

        val appsPref = findPreference<Preference>("notification_listener_apps")
        appsPref?.isEnabled = scopeValue == ConfigRepository.NOTIFICATION_SCOPE_SELECTED
        appsPref?.summary = formatPackageSetSummary(
            selectedPkgs,
            getString(R.string.pref_notification_listener_apps_empty),
        )

        val imChannelPref = findPreference<ListPreference>("notification_listener_im_channel")
        imChannelPref?.isVisible = modeValue != ConfigRepository.NOTIFICATION_MODE_AGENT
        if (imChannelPref != null) {
            val baseEntries = resources.getStringArray(R.array.notification_listener_im_channel_entries)
            val values = resources.getStringArray(R.array.notification_listener_im_channel_values)
            val pairedSuffix = getString(R.string.pref_notification_listener_im_channel_paired_suffix)
            val unpairedSuffix = getString(R.string.pref_notification_listener_im_channel_unpaired_suffix)
            val displayEntries = Array<CharSequence>(values.size) { idx ->
                val ch = values[idx]
                val base = baseEntries.getOrElse(idx) { ch }
                if (ch in imChannelIds) {
                    base + if (pairingManager.isPaired(ch)) pairedSuffix else unpairedSuffix
                } else {
                    base
                }
            }
            val selectedValue = if (imChannelValue in values) {
                imChannelValue
            } else {
                ConfigRepository.NOTIFICATION_IM_CHANNEL_AUTO
            }
            val selectedIdx = values.indexOf(selectedValue).coerceAtLeast(0)
            imChannelPref.entries = displayEntries
            imChannelPref.entryValues = values
            imChannelPref.value = selectedValue
            imChannelPref.summary = displayEntries.getOrElse(selectedIdx) { selectedValue }
        }

        val rulePref = findPreference<EditTextPreference>("notification_listener_rule")
        val rule = config.notificationListenerRule.trim()
        rulePref?.summary = rule.ifBlank {
            getString(R.string.pref_notification_listener_rule_summary_empty)
        }

        val logCount = NotificationLogStore.readAll(ctx).size
        findPreference<Preference>("notification_listener_logs")?.summary = if (logCount == 0) {
            getString(R.string.pref_notification_listener_logs_empty)
        } else {
            getString(R.string.pref_notification_listener_logs_count, logCount)
        }

        findPreference<Preference>("subscreen_notification_listener")?.summary = when {
            !enabled -> getString(R.string.pref_notification_listener_summary_off)
            !hasPerm -> getString(R.string.pref_notification_listener_summary_no_perm)
            scopeValue == ConfigRepository.NOTIFICATION_SCOPE_SELECTED ->
                getString(R.string.pref_notification_listener_summary_selected, selectedPkgs.size)
            else -> getString(R.string.pref_notification_listener_summary_all)
        }
    }

    private fun setupBlacklistPreference() {
        val pref = findPreference<Preference>("manage_blacklist") ?: return
        updateBlacklistSummary(pref)
        pref.onPreferenceClickListener = Preference.OnPreferenceClickListener {
            showBlacklistDialog()
            true
        }
    }

    private fun updateBlacklistSummary(pref: Preference) {
        pref.summary = formatPackageSetSummary(
            config.blacklistedPackages,
            getString(R.string.pref_app_blacklist_none),
        )
    }

    private fun formatPackageSetSummary(packages: Set<String>, emptyText: String): String {
        if (packages.isEmpty()) return emptyText
        val pm = requireContext().packageManager
        return packages.take(3).map { pkg ->
            try { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }
            catch (_: Exception) { pkg }
        }.joinToString(", ") + if (packages.size > 3) " (+${packages.size - 3})" else ""
    }

    private fun showBlacklistDialog() {
        showAppMultiSelectDialog(
            title = getString(R.string.pref_app_blacklist),
            currentSelection = config.blacklistedPackages,
        ) { selected ->
            config.blacklistedPackages = selected
            findPreference<Preference>("manage_blacklist")?.let(::updateBlacklistSummary)
        }
    }

    private fun showAppMultiSelectDialog(
        title: String,
        currentSelection: Set<String>,
        onConfirmed: (Set<String>) -> Unit,
    ) {
        val pm = requireContext().packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchableApps = pm.queryIntentActivities(mainIntent, 0)
            .map { it.activityInfo }
            .filter { it.packageName != requireContext().packageName }
            .distinctBy { it.packageName }
            .sortedBy { pm.getApplicationLabel(it.applicationInfo).toString().lowercase() }

        val labels = launchableApps.map { pm.getApplicationLabel(it.applicationInfo).toString() }
            .toTypedArray()
        val packages = launchableApps.map { it.packageName }
        val checkedItems = packages.map { it in currentSelection }.toBooleanArray()

        android.app.AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setMultiChoiceItems(labels, checkedItems) { _, which, isChecked ->
                checkedItems[which] = isChecked
            }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val selected = packages.filterIndexed { i, _ -> checkedItems[i] }.toSet()
                onConfirmed(selected)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // --- QR Scan Registration ---

    private fun setupQrScanPreference() {
        findPreference<Preference>("feishu_qr_scan")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                startQrRegistration()
                true
            }
    }

    private fun startQrRegistration() {
        scope.launch {
            // Step 1: init
            val initResult = registrationApi.init()
            val nonce = when (initResult) {
                is FeishuRegistrationApi.InitResult.Success -> initResult.nonce
                is FeishuRegistrationApi.InitResult.Error -> {
                    Toast.makeText(requireContext(),
                        getString(R.string.feishu_qr_error, initResult.message),
                        Toast.LENGTH_LONG).show()
                    return@launch
                }
            }

            // Step 2: begin
            val beginResult = registrationApi.begin(nonce)
            when (beginResult) {
                is FeishuRegistrationApi.BeginResult.Success -> {
                    showQrCodeDialog(beginResult.userCode, beginResult.deviceCode, beginResult.expiresIn)
                }
                is FeishuRegistrationApi.BeginResult.Error -> {
                    Toast.makeText(requireContext(),
                        getString(R.string.feishu_qr_error, beginResult.message),
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showQrCodeDialog(userCode: String, deviceCode: String, expiresIn: Int) {
        val qrUrl = "https://open.feishu.cn/page/launcher?user_code=$userCode"
        val bitmap = generateQrBitmap(qrUrl, 512) ?: run {
            Toast.makeText(requireContext(), R.string.feishu_qr_network_error, Toast.LENGTH_SHORT).show()
            return
        }

        val dialogView = LayoutInflater.from(requireContext())
            .inflate(R.layout.dialog_qr_code, null)
        val qrImage = dialogView.findViewById<ImageView>(R.id.qr_image)
        val timerText = dialogView.findViewById<TextView>(R.id.qr_timer)
        qrImage.setImageBitmap(bitmap)

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.feishu_qr_dialog_title)
            .setView(dialogView)
            .setNegativeButton(android.R.string.cancel) { d, _ ->
                qrPollingJob?.cancel()
                d.dismiss()
            }
            .setCancelable(false)
            .show()

        // Countdown timer
        val totalMs = expiresIn * 1000L
        object : CountDownTimer(totalMs, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                val sec = (millisUntilFinished / 1000).toInt()
                timerText.text = getString(R.string.feishu_qr_time_remaining, sec / 60, sec % 60)
            }
            override fun onFinish() {
                timerText.text = getString(R.string.feishu_qr_timeout)
                qrPollingJob?.cancel()
            }
        }.start()

        // Step 3: poll
        qrPollingJob?.cancel()
        qrPollingJob = scope.launch {
            var pollInterval = 5000L
            while (true) {
                delay(pollInterval)
                val pollResult = withContext(Dispatchers.IO) { registrationApi.poll(deviceCode) }
                when (pollResult) {
                    is FeishuRegistrationApi.PollResult.Success -> {
                        // Save credentials
                        config.feishuAppId = pollResult.clientId
                        config.feishuAppSecret = pollResult.clientSecret
                        // Auto-pair
                        if (pollResult.openId.isNotEmpty()) {
                            config.feishuAllowedOpenId = pollResult.openId
                        }
                        // Enable remote IM if not already on
                        if (!config.imRemoteEnabled) {
                            config.imRemoteEnabled = true
                        }
                        // Update UI
                        findPreference<EditTextPreference>("feishu_app_id")?.text = pollResult.clientId
                        findPreference<EditTextPreference>("feishu_app_secret")?.text = pollResult.clientSecret
                        refreshPairStatus("feishu")
                        dialog.dismiss()
                        Toast.makeText(requireContext(), R.string.feishu_qr_success, Toast.LENGTH_LONG).show()
                        // Restart service to pick up new credentials
                        RemoteImControlService.restart(requireContext())
                        return@launch
                    }
                    is FeishuRegistrationApi.PollResult.Pending -> {
                        // Still waiting, continue polling
                    }
                    is FeishuRegistrationApi.PollResult.SlowDown -> {
                        pollInterval = (pollInterval * 2).coerceAtMost(15000L)
                    }
                    is FeishuRegistrationApi.PollResult.Error -> {
                        dialog.dismiss()
                        Toast.makeText(requireContext(),
                            getString(R.string.feishu_qr_error, pollResult.message),
                            Toast.LENGTH_LONG).show()
                        return@launch
                    }
                }
            }
        }
    }

    private fun generateQrBitmap(content: String, size: Int): Bitmap? {
        return try {
            val hints = mapOf(EncodeHintType.MARGIN to 1)
            val bitMatrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
            for (x in 0 until size) {
                for (y in 0 until size) {
                    bitmap.setPixel(x, y, if (bitMatrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                }
            }
            bitmap
        } catch (e: Exception) {
            null
        }
    }

    // --- Manual Config Toggle ---

    private fun setupManualConfigToggle() {
        val togglePref = findPreference<Preference>("feishu_manual_config") ?: return
        val appIdPref = findPreference<EditTextPreference>("feishu_app_id") ?: return
        val appSecretPref = findPreference<EditTextPreference>("feishu_app_secret") ?: return

        togglePref.onPreferenceClickListener = Preference.OnPreferenceClickListener {
            manualConfigVisible = !manualConfigVisible
            appIdPref.isVisible = manualConfigVisible
            appSecretPref.isVisible = manualConfigVisible
            true
        }

        appIdPref.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            view?.post { maybeStartFeishuService(newValue as? String, null) }
            true
        }
        appSecretPref.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            view?.post { maybeStartFeishuService(null, newValue as? String) }
            true
        }
    }

    private fun maybeStartFeishuService(pendingAppId: String?, pendingSecret: String?) {
        val appId = pendingAppId ?: config.feishuAppId
        val secret = pendingSecret ?: config.feishuAppSecret
        if (appId.isNotBlank() && secret.isNotBlank()) {
            if (!config.imRemoteEnabled) {
                config.imRemoteEnabled = true
                findPreference<androidx.preference.SwitchPreferenceCompat>("im_remote_enabled")?.isChecked = true
            }
            RemoteImControlService.restart(requireContext())
        }
        refreshPairStatus("feishu")
    }

    // --- Pairing: Generate Code ---

    private fun setupPairingPreferences() {
        findPreference<Preference>("telegram_generate_code")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                generateAndShowCode("telegram")
                true
            }

        findPreference<Preference>("qq_generate_code")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                generateAndShowCode("qq")
                true
            }

        findPreference<Preference>("dingtalk_generate_code")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                generateAndShowCode("dingtalk")
                true
            }

        // Channel credentials are read when the remote-IM service starts, so restart
        // it when they change (same behaviour as the Feishu manual config flow).
        for (key in listOf(
            "telegram_bot_token",
            "qq_app_id", "qq_app_secret", "qq_sandbox",
            "dingtalk_client_id", "dingtalk_client_secret"
        )) {
            findPreference<Preference>(key)?.onPreferenceChangeListener =
                Preference.OnPreferenceChangeListener { _, _ ->
                    RemoteImControlService.restart(requireContext())
                    true
                }
        }
    }

    private fun generateAndShowCode(channelId: String) {
        val code = pairingManager.generateCode(channelId)
        val channelName = when (channelId) {
            "telegram" -> "Telegram"
            "qq" -> "QQ"
            "dingtalk" -> getString(R.string.pref_dingtalk_title)
            else -> "Feishu"
        }

        AlertDialog.Builder(requireContext())
            .setTitle(R.string.pairing_code_dialog_title)
            .setMessage(getString(R.string.pairing_code_dialog_message, code, channelName))
            .setPositiveButton(android.R.string.ok, null)
            .show()

        startCodeCountdown(channelId)
    }

    private fun startCodeCountdown(channelId: String) {
        telegramCountdownJob?.cancel()

        telegramCountdownJob = scope.launch {
            while (true) {
                delay(5_000)
                if (pairingManager.currentCode(channelId) == null) {
                    refreshPairStatus(channelId)
                    break
                }
            }
        }
    }

    // --- Pairing: Unpair ---

    private fun setupUnpairPreferences() {
        findPreference<Preference>("telegram_unpair")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                pairingManager.unpair("telegram")
                refreshPairStatus("telegram")
                Toast.makeText(requireContext(), R.string.im_unpair_success, Toast.LENGTH_SHORT)
                    .show()
                true
            }

        findPreference<Preference>("feishu_unpair")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                pairingManager.unpair("feishu")
                refreshPairStatus("feishu")
                Toast.makeText(requireContext(), R.string.im_unpair_success, Toast.LENGTH_SHORT)
                    .show()
                true
            }

        findPreference<Preference>("qq_unpair")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                pairingManager.unpair("qq")
                refreshPairStatus("qq")
                Toast.makeText(requireContext(), R.string.im_unpair_success, Toast.LENGTH_SHORT)
                    .show()
                true
            }

        findPreference<Preference>("dingtalk_unpair")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                pairingManager.unpair("dingtalk")
                refreshPairStatus("dingtalk")
                Toast.makeText(requireContext(), R.string.im_unpair_success, Toast.LENGTH_SHORT)
                    .show()
                true
            }
    }

    // --- Pairing: Status display ---

    private fun refreshPairStatus(channelId: String) {
        val statusPref = findPreference<Preference>("${channelId}_pair_status") ?: return
        val unpairPref = findPreference<Preference>("${channelId}_unpair") ?: return

        val paired = pairingManager.isPaired(channelId)
        if (paired) {
            val id = when (channelId) {
                "telegram" -> config.telegramAllowedChatId
                "feishu" -> config.feishuAllowedOpenId
                "qq" -> config.qqAllowedOpenId
                "dingtalk" -> config.dingtalkAllowedStaffId
                else -> ""
            }
            statusPref.summary = getString(R.string.im_paired_with, id)
            unpairPref.isVisible = true
        } else {
            if (channelId == "feishu" && config.feishuAppId.isNotBlank()) {
                statusPref.summary = getString(R.string.feishu_pair_auto_hint)
            } else {
                statusPref.summary = getString(R.string.im_not_paired)
            }
            unpairPref.isVisible = false
        }
    }

    // --- Unified IM channel service management (Telegram / Feishu / QQ / DingTalk) ---

    private val imChannelIds = listOf("telegram", "feishu", "qq", "dingtalk")

    private fun setupImChannelServicePreferences() {
        for (channelId in imChannelIds) {
            findPreference<Preference>("${channelId}_toggle_service")?.onPreferenceClickListener =
                Preference.OnPreferenceClickListener {
                    toggleImChannelService(channelId)
                    true
                }
            findPreference<Preference>("${channelId}_restart_service")?.onPreferenceClickListener =
                Preference.OnPreferenceClickListener {
                    startOrRestartImChannel(channelId, isRestart = true)
                    true
                }
        }
    }

    private fun isImChannelConfigured(channelId: String): Boolean = when (channelId) {
        "telegram" -> config.telegramBotToken.isNotBlank()
        "feishu" -> config.feishuAppId.isNotBlank() && config.feishuAppSecret.isNotBlank()
        "qq" -> config.qqAppId.isNotBlank() && config.qqAppSecret.isNotBlank()
        "dingtalk" -> config.dingtalkClientId.isNotBlank() && config.dingtalkClientSecret.isNotBlank()
        else -> false
    }

    private fun createImChannel(channelId: String): ImChannel = when (channelId) {
        "telegram" -> TelegramChannel(config)
        "feishu" -> FeishuChannel(config)
        "qq" -> QqChannel(config)
        "dingtalk" -> DingTalkChannel(config)
        else -> throw IllegalArgumentException("Unknown IM channel: $channelId")
    }

    private fun imChannelDisplayName(channelId: String): String = when (channelId) {
        "telegram" -> getString(R.string.pref_telegram_title)
        "feishu" -> getString(R.string.pref_feishu_title)
        "qq" -> getString(R.string.pref_qq_title)
        "dingtalk" -> getString(R.string.pref_dingtalk_title)
        else -> channelId
    }

    private fun toggleImChannelService(channelId: String) {
        val manager = App.imChannelManager
        val isRunning = manager?.get(channelId) != null
        if (isRunning) {
            stopImChannel(channelId)
        } else {
            startOrRestartImChannel(channelId, isRestart = false)
        }
    }

    private fun stopImChannel(channelId: String) {
        val ctx = context ?: return
        val name = imChannelDisplayName(channelId)
        config.setImChannelEnabled(channelId, false)
        val manager = App.imChannelManager
        if (manager == null) {
            refreshImChannelServiceStatus(channelId)
            return
        }
        scope.launch {
            withContext(Dispatchers.IO) {
                manager.stopChannel(channelId)
            }
            val current = context ?: return@launch
            Toast.makeText(
                current,
                getString(R.string.im_service_stopped_toast, name),
                Toast.LENGTH_SHORT
            ).show()
            refreshImChannelServiceStatus(channelId)
        }
    }

    private fun startOrRestartImChannel(channelId: String, isRestart: Boolean) {
        val ctx = context ?: return
        val name = imChannelDisplayName(channelId)
        if (!isImChannelConfigured(channelId)) {
            Toast.makeText(
                ctx,
                getString(R.string.im_service_not_configured_toast, name),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        config.setImChannelEnabled(channelId, true)
        if (!config.imRemoteEnabled) {
            config.imRemoteEnabled = true
            findPreference<SwitchPreferenceCompat>("im_remote_enabled")?.isChecked = true
        }

        val toastRes = if (isRestart) R.string.im_service_restarting else R.string.im_service_starting
        Toast.makeText(ctx, getString(toastRes, name), Toast.LENGTH_SHORT).show()

        val manager = App.imChannelManager
        if (manager == null) {
            RemoteImControlService.start(ctx)
            return
        }

        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                manager.restartChannel(channelId) { createImChannel(channelId) }
            }
            val current = context ?: return@launch
            if (!ok) {
                Toast.makeText(
                    current,
                    getString(R.string.im_service_start_failed, name),
                    Toast.LENGTH_SHORT
                ).show()
            }
            refreshImChannelServiceStatus(channelId)
        }
    }

    private fun refreshAllImServiceStatuses() {
        for (channelId in imChannelIds) {
            refreshImChannelServiceStatus(channelId)
        }
    }

    private fun dotLabel(text: String, colorRes: Int): CharSequence {
        val ctx = context ?: return text
        val color = ContextCompat.getColor(ctx, colorRes)
        return android.text.SpannableString("● $text").apply {
            setSpan(
                android.text.style.ForegroundColorSpan(color),
                0,
                1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }

    private fun refreshImChannelServiceStatus(channelId: String) {
        if (!isAdded) return
        val configured = isImChannelConfigured(channelId)
        val manager = App.imChannelManager
        val isRunning = manager?.get(channelId) != null
        val isConnected = manager?.isConnected(channelId) == true

        val (detailText, statusColorRes) = when {
            !configured -> {
                val txt = when (channelId) {
                    "qq" -> getString(R.string.qq_service_status_not_configured)
                    "dingtalk" -> getString(R.string.dingtalk_service_status_not_configured)
                    else -> getString(R.string.im_service_status_not_configured)
                }
                txt to R.color.settings_summary
            }
            !config.imRemoteEnabled ->
                getString(R.string.im_service_status_remote_im_off) to R.color.home_tint_red
            !isRunning ->
                getString(R.string.im_service_status_stopped) to R.color.home_tint_red
            isConnected -> {
                val txt = when (channelId) {
                    "qq" -> getString(R.string.qq_service_status_connected)
                    "dingtalk" -> getString(R.string.dingtalk_service_status_connected)
                    else -> getString(R.string.im_service_status_connected)
                }
                txt to R.color.home_tint_green
            }
            else -> {
                val txt = when (channelId) {
                    "qq" -> getString(R.string.qq_service_status_disconnected)
                    "dingtalk" -> getString(R.string.dingtalk_service_status_disconnected)
                    else -> getString(R.string.im_service_status_disconnected)
                }
                txt to R.color.home_tint_red
            }
        }

        findPreference<Preference>("${channelId}_service_status")?.let { pref ->
            val styled = dotLabel(detailText, statusColorRes)
            if (pref.summary?.toString() != styled.toString()) pref.summary = styled
        }

        findPreference<Preference>("${channelId}_toggle_service")?.let { togglePref ->
            val rawTitle = getString(
                if (isRunning) R.string.pref_im_service_stop_title
                else R.string.pref_im_service_start_title
            )
            val dotColor = if (isRunning) R.color.home_tint_red else R.color.home_tint_green
            val styledTitle = dotLabel(rawTitle, dotColor)
            val newSummary = getString(
                if (isRunning) R.string.pref_im_service_stop_summary
                else R.string.pref_im_service_start_summary
            )
            if (togglePref.title?.toString() != styledTitle.toString()) togglePref.title = styledTitle
            if (togglePref.summary != newSummary) togglePref.summary = newSummary
        }

        // Also show a concise live status badge on the channel row in Remote IM Control
        findPreference<Preference>("subscreen_$channelId")?.let { rowPref ->
            val (badgeText, badgeColor) = when {
                !configured -> getString(R.string.im_channel_badge_not_configured) to R.color.settings_summary
                !config.imRemoteEnabled || !isRunning -> getString(R.string.im_channel_badge_stopped) to R.color.home_tint_red
                isConnected -> getString(R.string.im_channel_badge_connected) to R.color.home_tint_green
                else -> getString(R.string.im_channel_badge_disconnected) to R.color.home_tint_red
            }
            val styledBadge = dotLabel(badgeText, badgeColor)
            if (rowPref.summary?.toString() != styledBadge.toString()) rowPref.summary = styledBadge
        }
    }

    // --- Backend status and revoke ---

    private fun refreshBackendStatus() {
        val statusPref = findPreference<Preference>("backend_status") ?: return
        val revokePref = findPreference<Preference>("backend_revoke") ?: return

        val backendName = App.agentService?.activeBackendName
        statusPref.summary = when (backendName) {
            "system"     -> getString(R.string.pref_backend_system)
            "shizuku"    -> getString(R.string.pref_backend_shizuku)
            "adb-direct" -> getString(R.string.pref_backend_adb)
            null, "none" -> getString(R.string.pref_backend_not_connected)
            else         -> backendName
        }
        revokePref.isVisible = (backendName != null && backendName != "none")
    }

    private fun setupSandboxPreference() {
        findPreference<Preference>("sandbox_settings")?.setOnPreferenceClickListener {
            startActivity(
                Intent(requireContext(), ai.sillygirl.sandbox.SandboxSettingsActivity::class.java)
            )
            true
        }
    }

    private fun setupStoragePreferences() {
        findPreference<Preference>("storage_overview")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), ai.sillygirl.storage.StorageActivity::class.java))
            true
        }
        findPreference<Preference>("shared_folders")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), ai.sillygirl.storage.SharedFoldersActivity::class.java))
            true
        }
        findPreference<Preference>("mounted_folders")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), ai.sillygirl.storage.MountedFoldersActivity::class.java))
            true
        }
        findPreference<SwitchPreferenceCompat>("chat_step_screenshots_enabled")?.let { pref ->
            pref.isChecked = config.chatStepScreenshotsEnabled
            pref.setOnPreferenceChangeListener { _, value ->
                config.chatStepScreenshotsEnabled = value as Boolean
                true
            }
        }
        findPreference<Preference>("chat_media_clear")?.setOnPreferenceClickListener {
            showClearChatMediaDialog()
            true
        }
        refreshChatMediaSummary()
        refreshMountSummary()
    }

    private fun refreshChatMediaSummary() {
        val pref = findPreference<Preference>("chat_media_clear") ?: return
        val appContext = requireContext().applicationContext
        scope.launch {
            val usage = withContext(Dispatchers.IO) {
                ai.sillygirl.storage.ConversationMediaStore.usage(appContext)
            }
            pref.summary = if (usage.count == 0) {
                getString(R.string.pref_chat_media_clear_empty)
            } else {
                getString(
                    R.string.pref_chat_media_clear_summary,
                    usage.count,
                    android.text.format.Formatter.formatFileSize(appContext, usage.bytes)
                )
            }
        }
    }

    private fun showClearChatMediaDialog() {
        val appContext = requireContext().applicationContext
        val usage = ai.sillygirl.storage.ConversationMediaStore.usage(appContext)
        if (usage.count == 0) {
            Toast.makeText(
                requireContext(),
                R.string.pref_chat_media_clear_empty,
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val size = android.text.format.Formatter.formatFileSize(appContext, usage.bytes)
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.pref_chat_media_clear_confirm_title)
            .setMessage(getString(R.string.pref_chat_media_clear_confirm, size))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                scope.launch {
                    val cleared = withContext(Dispatchers.IO) {
                        val before = ai.sillygirl.storage.ConversationMediaStore.usage(appContext)
                        ai.sillygirl.db.ChatHistoryRepository(appContext).clearStepScreenshots()
                        before
                    }
                    Toast.makeText(
                        requireContext(),
                        getString(
                            R.string.pref_chat_media_cleared,
                            android.text.format.Formatter.formatFileSize(appContext, cleared.bytes)
                        ),
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshChatMediaSummary()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refreshMountSummary() {
        val pref = findPreference<Preference>("mounted_folders") ?: return
        val count = runCatching {
            ai.sillygirl.sandbox.ExternalMountStore(requireContext()).entries().size
        }.getOrDefault(0)
        pref.summary = if (count == 0) {
            getString(R.string.pref_storage_mounts_summary)
        } else {
            getString(R.string.pref_storage_mounts_summary_count, count)
        }
    }

    // ── Web remote desktop ──────────────────────────────────────────────

    private fun setupWebRemotePreferences() {
        val enabledPref = findPreference<androidx.preference.SwitchPreferenceCompat>("web_remote_enabled")
        val portPref = findPreference<EditTextPreference>("web_remote_port")
        val urlPref = findPreference<Preference>("web_remote_url")
        val copyPref = findPreference<Preference>("web_remote_copy")
        val qrPref = findPreference<Preference>("web_remote_qr")
        val resetPref = findPreference<Preference>("web_remote_reset_token")

        enabledPref?.isChecked = config.webRemoteEnabled
        enabledPref?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as? Boolean ?: false
            config.webRemoteEnabled = enabled
            if (enabled) {
                startWebRemoteFromSettings()
            } else {
                App.agentService?.stopWebRemote()
            }
            refreshWebRemoteSummary()
            true
        }

        portPref?.text = config.webRemotePort.toString()
        portPref?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val parsed = (newValue as? String)?.trim()?.toIntOrNull()
            if (parsed == null || parsed !in 1024..65535) {
                Toast.makeText(
                    requireContext(),
                    R.string.web_remote_port_invalid,
                    Toast.LENGTH_SHORT
                ).show()
                return@OnPreferenceChangeListener false
            }
            config.webRemotePort = parsed
            portPref.text = parsed.toString()
            if (config.webRemoteEnabled) {
                val service = App.agentService
                if (service != null) {
                    service.restartWebRemote()
                    Toast.makeText(requireContext(), R.string.web_remote_restarted, Toast.LENGTH_SHORT).show()
                } else {
                    startWebRemoteFromSettings()
                }
            }
            refreshWebRemoteSummary()
            false
        }

        urlPref?.setOnPreferenceClickListener {
            copyWebRemoteUrl()
            true
        }
        copyPref?.setOnPreferenceClickListener {
            copyWebRemoteUrl()
            true
        }
        qrPref?.setOnPreferenceClickListener {
            showWebRemoteQr()
            true
        }
        resetPref?.setOnPreferenceClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.pref_web_remote_reset_token_title)
                .setMessage(R.string.web_remote_reset_confirm)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    config.regenerateWebRemoteToken()
                    if (config.webRemoteEnabled && App.agentService?.isWebRemoteRunning == true) {
                        App.agentService?.restartWebRemote()
                    }
                    Toast.makeText(requireContext(), R.string.web_remote_token_reset, Toast.LENGTH_SHORT).show()
                    refreshWebRemoteSummary()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }

        setupWebRemoteFrpPreferences()
        refreshWebRemoteSummary()
    }

    private fun setupWebRemoteFrpPreferences() {
        val frpEnabledPref = findPreference<SwitchPreferenceCompat>("web_remote_frp_enabled")
        val serverAddrPref = findPreference<EditTextPreference>("web_remote_frp_server_addr")
        val serverPortPref = findPreference<EditTextPreference>("web_remote_frp_server_port")
        val tokenPref = findPreference<EditTextPreference>("web_remote_frp_token")
        val remotePortPref = findPreference<EditTextPreference>("web_remote_frp_remote_port")
        val proxyNamePref = findPreference<EditTextPreference>("web_remote_frp_proxy_name")
        val tlsPref = findPreference<SwitchPreferenceCompat>("web_remote_frp_tls_enabled")
        val wssPref = findPreference<SwitchPreferenceCompat>("web_remote_frp_wss_enabled")
        val testPref = findPreference<Preference>("web_remote_frp_test")

        frpEnabledPref?.isChecked = config.webRemoteFrpEnabled
        frpEnabledPref?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as? Boolean ?: false
            if (enabled && config.webRemoteFrpServerAddr.isBlank()) {
                Toast.makeText(
                    requireContext(),
                    R.string.web_remote_frp_addr_empty,
                    Toast.LENGTH_SHORT,
                ).show()
                return@OnPreferenceChangeListener false
            }
            config.webRemoteFrpEnabled = enabled
            App.agentService?.syncWebRemoteFrp()
            refreshWebRemoteSummary()
            true
        }

        serverAddrPref?.text = config.webRemoteFrpServerAddr
        serverAddrPref?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val addr = (newValue as? String)?.trim().orEmpty()
            config.webRemoteFrpServerAddr = addr
            serverAddrPref.text = addr
            if (addr.isBlank() && config.webRemoteFrpEnabled) {
                config.webRemoteFrpEnabled = false
                frpEnabledPref?.isChecked = false
            }
            App.agentService?.syncWebRemoteFrp()
            refreshWebRemoteSummary()
            false
        }

        serverPortPref?.text = config.webRemoteFrpServerPort.toString()
        serverPortPref?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val parsed = (newValue as? String)?.trim()?.toIntOrNull()
            if (parsed == null || parsed !in 1..65535) {
                Toast.makeText(requireContext(), R.string.web_remote_frp_port_invalid, Toast.LENGTH_SHORT).show()
                return@OnPreferenceChangeListener false
            }
            config.webRemoteFrpServerPort = parsed
            serverPortPref.text = parsed.toString()
            App.agentService?.syncWebRemoteFrp()
            refreshWebRemoteSummary()
            false
        }

        tokenPref?.text = config.webRemoteFrpToken
        tokenPref?.setOnBindEditTextListener { editText ->
            editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        tokenPref?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val token = (newValue as? String).orEmpty()
            config.webRemoteFrpToken = token
            tokenPref.text = token
            App.agentService?.syncWebRemoteFrp()
            refreshWebRemoteSummary()
            false
        }

        remotePortPref?.text = config.webRemoteFrpRemotePort.toString()
        remotePortPref?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val parsed = (newValue as? String)?.trim()?.toIntOrNull()
            if (parsed == null || parsed !in 1..65535) {
                Toast.makeText(requireContext(), R.string.web_remote_frp_port_invalid, Toast.LENGTH_SHORT).show()
                return@OnPreferenceChangeListener false
            }
            config.webRemoteFrpRemotePort = parsed
            remotePortPref.text = parsed.toString()
            App.agentService?.syncWebRemoteFrp()
            refreshWebRemoteSummary()
            false
        }

        proxyNamePref?.text = config.webRemoteFrpProxyName
        proxyNamePref?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val name = (newValue as? String)?.trim().orEmpty()
                .ifEmpty { ConfigRepository.DEFAULT_WEB_REMOTE_FRP_PROXY_NAME }
            config.webRemoteFrpProxyName = name
            proxyNamePref.text = name
            App.agentService?.syncWebRemoteFrp()
            refreshWebRemoteSummary()
            false
        }

        tlsPref?.isChecked = config.webRemoteFrpTlsEnabled
        tlsPref?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as? Boolean ?: false
            config.webRemoteFrpTlsEnabled = enabled
            App.agentService?.syncWebRemoteFrp()
            refreshWebRemoteSummary()
            true
        }

        wssPref?.isChecked = config.webRemoteFrpWssEnabled
        wssPref?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as? Boolean ?: false
            config.webRemoteFrpWssEnabled = enabled
            App.agentService?.syncWebRemoteFrp()
            refreshWebRemoteSummary()
            true
        }

        testPref?.setOnPreferenceClickListener {
            testWebRemoteFrpConnectivity()
            true
        }
    }

    private fun currentFrpConfigFromPrefs(): FrpConfig = FrpConfig(
        serverAddr = config.webRemoteFrpServerAddr,
        serverPort = config.webRemoteFrpServerPort,
        token = config.webRemoteFrpToken,
        remotePort = config.webRemoteFrpRemotePort,
        localPort = config.webRemotePort,
        proxyName = config.webRemoteFrpProxyName,
        tlsEnabled = config.webRemoteFrpTlsEnabled,
        wssEnabled = config.webRemoteFrpWssEnabled,
    )

    private fun testWebRemoteFrpConnectivity() {
        val frpConfig = currentFrpConfigFromPrefs()
        if (frpConfig.serverAddr.isBlank()) {
            Toast.makeText(requireContext(), R.string.web_remote_frp_addr_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val testPref = findPreference<Preference>("web_remote_frp_test")
        testPref?.isEnabled = false
        testPref?.summary = getString(R.string.web_remote_frp_testing)

        val service = App.agentService
        val alreadyConnectedSameConfig = service != null &&
            service.frpState == FrpClientManager.State.CONNECTED &&
            service.frpActiveConfig == frpConfig

        scope.launch {
            val result = FrpConnectivityTester(requireContext().applicationContext)
                .test(frpConfig, alreadyConnectedSameConfig = alreadyConnectedSameConfig)
            if (!isAdded) return@launch

            testPref?.isEnabled = true
            testPref?.summary = getString(R.string.pref_web_remote_frp_test_summary)

            val message = when {
                result.validationError != null -> getString(R.string.web_remote_frp_addr_empty)
                result.success -> getString(
                    R.string.web_remote_frp_test_success,
                    frpConfig.serverAddr,
                    frpConfig.serverPort,
                    result.tcpLatencyMs ?: 0L,
                    frpConfig.remotePort,
                )
                !result.tcpReachable -> getString(
                    R.string.web_remote_frp_test_tcp_fail,
                    frpConfig.serverAddr,
                    frpConfig.serverPort,
                    result.errorMessage ?: "unknown error",
                )
                else -> getString(
                    R.string.web_remote_frp_test_handshake_fail,
                    frpConfig.serverAddr,
                    frpConfig.serverPort,
                    result.tcpLatencyMs ?: 0L,
                    result.errorMessage ?: "unknown error",
                )
            }

            AlertDialog.Builder(requireContext())
                .setTitle(R.string.web_remote_frp_test_result_title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun startWebRemoteFromSettings() {
        val service = App.agentService
        if (service != null) {
            if (!service.startWebRemote()) {
                Toast.makeText(
                    requireContext(),
                    getString(
                        R.string.pref_web_remote_url_error,
                        service.webRemoteError ?: "unknown error"
                    ),
                    Toast.LENGTH_LONG
                ).show()
            }
        } else {
            ContextCompat.startForegroundService(
                requireContext(),
                Intent(requireContext(), AgentService::class.java)
                    .setAction(AgentService.ACTION_START_WEB_REMOTE)
            )
        }
    }

    private data class WebRemoteEndpoint(val label: String, val url: String)

    private fun refreshWebRemoteSummary() {
        refreshWebRemoteFrpSummary()
        val pref = findPreference<Preference>("web_remote_url") ?: return
        if (!config.webRemoteEnabled) {
            pref.summary = getString(R.string.pref_web_remote_url_not_running)
            return
        }
        val service = App.agentService
        if (service == null || !service.isWebRemoteRunning) {
            val error = service?.webRemoteError
            if (error != null) {
                pref.summary = getString(R.string.pref_web_remote_url_error, error)
                return
            }
            val endpoints = webRemoteEndpoints()
            pref.summary = if (endpoints.isEmpty()) {
                getString(R.string.pref_web_remote_url_not_running)
            } else {
                buildString {
                    append(getString(R.string.pref_web_remote_url_not_running))
                    for (endpoint in endpoints.take(3)) {
                        append('\n').append(endpoint.label)
                    }
                }
            }
            return
        }
        val endpoints = webRemoteEndpoints()
        pref.summary = if (endpoints.isEmpty()) {
            getString(R.string.pref_web_remote_url_no_network)
        } else {
            buildString {
                append(getString(R.string.pref_web_remote_running_choose))
                for (endpoint in endpoints.take(3)) {
                    append('\n').append(endpoint.label)
                }
                if (endpoints.size > 3) append("\n…")
            }
        }
    }

    private fun refreshWebRemoteFrpSummary() {
        val subscreen = findPreference<Preference>("subscreen_web_remote_frp")
        val statusPref = findPreference<Preference>("web_remote_frp_status")
        val serverAddrPref = findPreference<EditTextPreference>("web_remote_frp_server_addr")
        val serverPortPref = findPreference<EditTextPreference>("web_remote_frp_server_port")
        val tokenPref = findPreference<EditTextPreference>("web_remote_frp_token")
        val remotePortPref = findPreference<EditTextPreference>("web_remote_frp_remote_port")
        val proxyNamePref = findPreference<EditTextPreference>("web_remote_frp_proxy_name")

        val addr = config.webRemoteFrpServerAddr
        serverAddrPref?.summary = addr.ifEmpty {
            getString(R.string.pref_web_remote_frp_server_addr_summary)
        }
        serverPortPref?.summary = config.webRemoteFrpServerPort.toString()
        tokenPref?.summary = if (config.webRemoteFrpToken.isEmpty()) {
            getString(R.string.pref_web_remote_frp_token_summary)
        } else {
            getString(R.string.web_remote_frp_token_set)
        }
        remotePortPref?.summary = config.webRemoteFrpRemotePort.toString()
        proxyNamePref?.summary = config.webRemoteFrpProxyName

        val statusText = if (!config.webRemoteFrpEnabled) {
            getString(R.string.web_remote_frp_status_disabled)
        } else if (!config.webRemoteEnabled || App.agentService?.isWebRemoteRunning != true) {
            getString(R.string.web_remote_frp_status_waiting_web)
        } else {
            val service = App.agentService
            when (service?.frpState) {
                FrpClientManager.State.CONNECTED -> getString(
                    R.string.web_remote_frp_status_connected,
                    addr,
                    config.webRemoteFrpRemotePort,
                )
                FrpClientManager.State.CONNECTING -> getString(
                    R.string.web_remote_frp_status_connecting,
                    addr,
                    config.webRemoteFrpServerPort,
                )
                FrpClientManager.State.ERROR -> getString(
                    R.string.web_remote_frp_status_error,
                    service.frpError ?: "unknown error",
                )
                else -> getString(R.string.web_remote_frp_status_disabled)
            }
        }
        statusPref?.summary = statusText
        subscreen?.summary = statusText
    }

    private fun webRemoteEndpoints(): List<WebRemoteEndpoint> {
        val token = config.webRemoteToken
        if (token.isBlank()) return emptyList()
        val port = config.webRemotePort
        val lan = LanAddress.ipv4Entries().map { entry ->
            WebRemoteEndpoint(
                label = "${LanAddress.interfaceLabel(entry.interfaceName)} · ${entry.address}:$port",
                url = "http://${entry.address}:$port/?token=$token",
            )
        }
        val frpConfig = currentFrpConfigFromPrefs()
        val frpEndpoint = if (config.webRemoteFrpEnabled) {
            frpConfig.publicUrl(token)?.let { url ->
                WebRemoteEndpoint(
                    label = "FRP · ${frpConfig.serverAddr}:${frpConfig.remotePort}",
                    url = url,
                )
            }
        } else {
            null
        }
        return if (frpEndpoint != null) listOf(frpEndpoint) + lan else lan
    }

    private fun showWebRemoteEndpointChooser(onPick: (WebRemoteEndpoint) -> Unit) {
        val endpoints = webRemoteEndpoints()
        if (endpoints.isEmpty()) {
            Toast.makeText(requireContext(), R.string.web_remote_no_address, Toast.LENGTH_SHORT).show()
            return
        }
        if (endpoints.size == 1) {
            onPick(endpoints.first())
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.pref_web_remote_choose_address)
            .setItems(endpoints.map { it.label }.toTypedArray()) { _, which ->
                onPick(endpoints[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun copyWebRemoteUrl() {
        showWebRemoteEndpointChooser { endpoint ->
            val clipboard = requireContext()
                .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Silly Girl web remote", endpoint.url))
            Toast.makeText(requireContext(), R.string.web_remote_copied, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showWebRemoteQr() {
        showWebRemoteEndpointChooser { endpoint -> showWebRemoteQr(endpoint.url) }
    }

    private fun showWebRemoteQr(url: String) {
        val bitmap = generateQrBitmap(url, 512)
        if (bitmap == null) {
            Toast.makeText(requireContext(), R.string.web_remote_qr_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val dialogView = LayoutInflater.from(requireContext())
            .inflate(R.layout.dialog_qr_code, null)
        dialogView.findViewById<ImageView>(R.id.qr_image).setImageBitmap(bitmap)
        dialogView.findViewById<TextView>(R.id.qr_instruction).text =
            getString(R.string.pref_web_remote_qr_instruction)
        dialogView.findViewById<TextView>(R.id.qr_timer).text = url

        AlertDialog.Builder(requireContext())
            .setTitle(R.string.pref_web_remote_qr_title)
            .setView(dialogView)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // ── Virtual display resolution ──────────────────────────────────────

    private fun setupVirtualDisplayPreferences() {
        setupVdDefaultAppPreference()

        val resolutionPref = findPreference<ListPreference>("vd_resolution") ?: return
        val widthPref = findPreference<EditTextPreference>("vd_custom_width")
        val heightPref = findPreference<EditTextPreference>("vd_custom_height")

        resolutionPref.value = config.vdResolution
        updateVdCustomVisibility(config.vdResolution, widthPref, heightPref)
        refreshVdSizeSummary()

        resolutionPref.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val mode = newValue as? String ?: return@OnPreferenceChangeListener false
            config.vdResolution = mode
            updateVdCustomVisibility(mode, widthPref, heightPref)
            refreshVdSizeSummary()
            if (mode == ConfigRepository.VD_RESOLUTION_CUSTOM) {
                // The custom width/height rows are only meaningful in this mode.
                heightPref?.text = config.vdCustomHeight.toString()
                widthPref?.text = config.vdCustomWidth.toString()
            }
            applyVdSizeChange()
            true
        }

        bindVdDimension(widthPref, isWidth = true)
        bindVdDimension(heightPref, isWidth = false)
    }

    private fun setupVdDefaultAppPreference() {
        val pref = findPreference<Preference>("vd_default_app") ?: return
        refreshVdDefaultAppSummary(pref)
        pref.onPreferenceClickListener = Preference.OnPreferenceClickListener {
            showVdDefaultAppDialog(pref)
            true
        }
    }

    private fun refreshVdDefaultAppSummary(pref: Preference) {
        val pkg = config.vdDefaultApp
        if (pkg.isBlank()) {
            pref.summary = getString(R.string.pref_vd_default_app_none)
            return
        }
        val pm = requireContext().packageManager
        pref.summary = try {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            getString(R.string.pref_vd_default_app_uninstalled, pkg)
        }
    }

    private fun showVdDefaultAppDialog(pref: Preference) {
        val ctx = context ?: return
        val pm = ctx.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchableApps = pm.queryIntentActivities(mainIntent, 0)
            .map { it.activityInfo }
            .filter { it.packageName != ctx.packageName }
            .distinctBy { it.packageName }
            .sortedBy { pm.getApplicationLabel(it.applicationInfo).toString().lowercase() }

        val packages = listOf("") + launchableApps.map { it.packageName }
        val labels = (
            listOf(getString(R.string.pref_vd_default_app_none)) +
            launchableApps.map { pm.getApplicationLabel(it.applicationInfo).toString() }
        ).toTypedArray()

        val currentPkg = config.vdDefaultApp
        val checkedIndex = packages.indexOf(currentPkg).takeIf { it >= 0 } ?: 0

        AlertDialog.Builder(ctx)
            .setTitle(R.string.pref_vd_default_app_dialog_title)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                config.vdDefaultApp = packages[which]
                refreshVdDefaultAppSummary(pref)
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun setupAccessibilityAndSomPreferences() {
        findPreference<Preference>("accessibility_service_status")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.pref_accessibility_status_disabled),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                true
            }

        val somPref = findPreference<SwitchPreferenceCompat>("som_annotations_enabled")
        somPref?.isChecked = config.somAnnotationsEnabled
        somPref?.setOnPreferenceChangeListener { _, newValue ->
            config.somAnnotationsEnabled = newValue as Boolean
            true
        }

        refreshAccessibilityStatus()
    }

    private fun refreshAccessibilityStatus() {
        val pref = findPreference<Preference>("accessibility_service_status") ?: return
        val ctx = context ?: return
        val enabledInSettings = ai.sillygirl.accessibility.VdAccessibilityService
            .isAccessibilityServiceEnabled(ctx)
        val connected = ai.sillygirl.accessibility.VdAccessibilityService.instance != null
        pref.summary = when {
            enabledInSettings && connected ->
                getString(R.string.pref_accessibility_status_connected)
            enabledInSettings ->
                getString(R.string.pref_accessibility_status_enabled_disconnected)
            else ->
                getString(R.string.pref_accessibility_status_disabled)
        }
    }

    private fun updateVdCustomVisibility(
        mode: String,
        widthPref: EditTextPreference?,
        heightPref: EditTextPreference?,
    ) {
        val custom = mode == ConfigRepository.VD_RESOLUTION_CUSTOM
        widthPref?.isVisible = custom
        heightPref?.isVisible = custom
    }

    private fun refreshVdSizeSummary() {
        val parent = findPreference<Preference>("subscreen_vd_size") ?: return
        val list = findPreference<ListPreference>("vd_resolution")
        parent.summary = when (config.vdResolution) {
            ConfigRepository.VD_RESOLUTION_DEVICE -> {
                val dm = resources.displayMetrics
                getString(
                    R.string.pref_vd_size_follow_phone,
                    dm.widthPixels,
                    dm.heightPixels
                )
            }
            ConfigRepository.VD_RESOLUTION_CUSTOM ->
                "${config.vdCustomWidth} × ${config.vdCustomHeight}"
            else -> list?.entry?.toString() ?: config.vdResolution
        }
    }

    private fun bindVdDimension(pref: EditTextPreference?, isWidth: Boolean) {
        if (pref == null) return
        pref.text = (if (isWidth) config.vdCustomWidth else config.vdCustomHeight).toString()
        pref.summaryProvider = Preference.SummaryProvider<EditTextPreference> {
            val value = it.text?.toIntOrNull()
                ?: (if (isWidth) {
                    ConfigRepository.DEFAULT_VD_CUSTOM_WIDTH
                } else {
                    ConfigRepository.DEFAULT_VD_CUSTOM_HEIGHT
                })
            "$value px"
        }
        pref.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val parsed = (newValue as? String)?.trim()?.toIntOrNull()
            if (parsed == null ||
                parsed < VirtualDisplaySize.MIN_DIMENSION ||
                parsed > VirtualDisplaySize.MAX_DIMENSION
            ) {
                Toast.makeText(requireContext(), R.string.vd_size_invalid, Toast.LENGTH_SHORT).show()
                return@OnPreferenceChangeListener false
            }
            val width = if (isWidth) parsed else config.vdCustomWidth
            val height = if (isWidth) config.vdCustomHeight else parsed
            if (width.toLong() * height.toLong() > VirtualDisplaySize.MAX_PIXELS) {
                Toast.makeText(requireContext(), R.string.vd_size_invalid, Toast.LENGTH_SHORT).show()
                return@OnPreferenceChangeListener false
            }
            if (isWidth) config.vdCustomWidth = parsed else config.vdCustomHeight = parsed
            pref.text = parsed.toString()
            refreshVdSizeSummary()
            if (config.vdResolution == ConfigRepository.VD_RESOLUTION_CUSTOM) {
                applyVdSizeChange()
            }
            false
        }
    }

    private fun applyVdSizeChange() {
        val applied = App.agentService?.applyVirtualDisplayResolutionChange() == true
        Toast.makeText(
            requireContext(),
            if (applied) R.string.vd_size_applied else R.string.vd_size_applies_next,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun setupBackendPreferences() {
        val statusPref = findPreference<Preference>("backend_status") ?: return
        val revokePref = findPreference<Preference>("backend_revoke") ?: return

        refreshBackendStatus()

        statusPref.setOnPreferenceClickListener {
            val name = App.agentService?.activeBackendName
            if (name == "system") {
                Toast.makeText(requireContext(), R.string.backend_system_fixed, Toast.LENGTH_SHORT).show()
                return@setOnPreferenceClickListener true
            }
            val intent = android.content.Intent(requireContext(),
                ai.sillygirl.backend.SetupActivity::class.java)
            if (name != null && name != "none" && name != "system") {
                intent.putExtra(
                    ai.sillygirl.backend.SetupActivity.EXTRA_FORCE_METHOD_CHOOSER,
                    true
                )
            }
            startActivity(intent)
            true
        }

        revokePref.setOnPreferenceClickListener {
            android.app.AlertDialog.Builder(requireContext())
                .setTitle(R.string.pref_backend_revoke_title)
                .setMessage(R.string.backend_revoke_dialog_message)
                .setPositiveButton(R.string.backend_revoke_confirm) { _, _ ->
                    App.agentService?.revokeBackend()
                    refreshBackendStatus()
                    Toast.makeText(requireContext(), R.string.backend_disconnected, Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }
    }

    // --- Theme mode ---

    private fun setupThemeModePreference() {
        val pref = findPreference<ListPreference>("theme_mode") ?: return
        pref.value = config.themeMode
        pref.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val mode = newValue as? String ?: return@OnPreferenceChangeListener false
            config.themeMode = mode
            config.applyThemeMode(mode)
            true
        }
    }

    // --- Font size ---

    private fun setupFontSizePreference() {
        val pref = findPreference<ListPreference>("font_size") ?: return
        pref.value = config.fontSize
        pref.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val size = newValue as? String ?: return@OnPreferenceChangeListener false
            if (size != config.fontSize) {
                config.fontSize = size
                activity?.recreate()
            }
            true
        }
    }

    // --- Display scale ---

    private fun setupDisplayScalePreference() {
        val pref = findPreference<ListPreference>("display_scale") ?: return
        pref.value = config.displayScale
        pref.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val scale = newValue as? String ?: return@OnPreferenceChangeListener false
            if (scale != config.displayScale) {
                config.displayScale = scale
                activity?.recreate()
            }
            true
        }
    }

    // --- App icon ---

    private fun setupAppIconPreference() {
        val pref = findPreference<Preference>("app_icon") ?: return
        updateAppIconSummary()
        pref.onPreferenceClickListener = Preference.OnPreferenceClickListener {
            showAppIconDialog()
            true
        }
    }

    private fun setupHomeRecentCountPreference() {
        val pref = findPreference<EditTextPreference>("home_recent_conversations_count") ?: return
        val min = ConfigRepository.MIN_HOME_RECENT_CONVERSATIONS_COUNT
        val max = ConfigRepository.MAX_HOME_RECENT_CONVERSATIONS_COUNT
        val default = ConfigRepository.DEFAULT_HOME_RECENT_CONVERSATIONS_COUNT
        pref.setOnBindEditTextListener { editText ->
            editText.inputType = InputType.TYPE_CLASS_NUMBER
            editText.setSelection(editText.text?.length ?: 0)
        }
        pref.text = config.homeRecentConversationsCount.coerceIn(min, max).toString()
        pref.summaryProvider = Preference.SummaryProvider<EditTextPreference> {
            val value = it.text?.toIntOrNull()?.coerceIn(min, max) ?: default
            if (value == 0) {
                getString(R.string.pref_home_recent_count_summary_hidden)
            } else {
                getString(R.string.pref_home_recent_count_summary, value)
            }
        }
        pref.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val parsed = (newValue as? String)?.trim()?.toIntOrNull() ?: default
            val clamped = parsed.coerceIn(min, max)
            config.homeRecentConversationsCount = clamped
            pref.text = clamped.toString()
            false
        }
    }

    private fun updateAppIconSummary() {
        val pref = findPreference<Preference>("app_icon") ?: return
        val names = resources.getStringArray(R.array.app_icon_names)
        val index = AppIconManager.selected(requireContext()) - 1
        pref.summary = names.getOrNull(index) ?: getString(R.string.pref_app_icon_title)
    }

    private fun showAppIconDialog() {
        val ctx = requireContext()
        val names = resources.getStringArray(R.array.app_icon_names)
        val iconRes = intArrayOf(
            R.mipmap.ic_launcher_v1,
            R.mipmap.ic_launcher_v2,
            R.mipmap.ic_launcher_v3,
            R.mipmap.ic_launcher_v4,
            R.mipmap.ic_launcher_v5,
            R.mipmap.ic_launcher_v6,
            R.mipmap.ic_launcher_v7,
            R.mipmap.ic_launcher_v8,
        )
        val iconSize = (44 * resources.displayMetrics.density).toInt()
        val adapter = object : BaseAdapter() {
            override fun getCount() = names.size
            override fun getItem(position: Int) = position
            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView as? CheckedTextView
                    ?: LayoutInflater.from(ctx)
                        .inflate(R.layout.item_app_icon, parent, false) as CheckedTextView
                view.text = names[position]
                ContextCompat.getDrawable(ctx, iconRes[position])?.let { drawable ->
                    drawable.setBounds(0, 0, iconSize, iconSize)
                    view.setCompoundDrawables(drawable, null, null, null)
                }
                return view
            }
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.app_icon_dialog_title)
            .setSingleChoiceItems(adapter, AppIconManager.selected(ctx) - 1) { dialog, which ->
                AppIconManager.set(ctx, which + 1)
                updateAppIconSummary()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // --- Backup & Migration ---

    private fun setupBackupPreferences() {
        findPreference<Preference>("export_all_config")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                showExportKeyDialog()
                true
            }

        findPreference<Preference>("import_all_config")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                importBackupLauncher.launch(
                    arrayOf("application/zip", "application/json", "application/octet-stream", "*/*")
                )
                true
            }
    }

    private fun showExportKeyDialog() {
        val ctx = requireContext()
        val dp = resources.displayMetrics.density
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt(), (4 * dp).toInt())
        }
        val hintText = TextView(ctx).apply {
            text = getString(R.string.backup_export_dialog_message)
            textSize = 13.5f
            setLineSpacing(0f, 1.2f)
        }
        val keyInput = EditText(ctx).apply {
            hint = getString(R.string.backup_key_input_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine(true)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (14 * dp).toInt()
            }
        }
        container.addView(hintText)
        container.addView(keyInput)

        val dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.backup_export_dialog_title)
            .setView(container)
            .setPositiveButton(R.string.backup_export_choose_location, null)
            .setNeutralButton(R.string.backup_generate_random_key, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val generated = ConfigBackupManager.generateRandomKey()
                keyInput.setText(generated)
                keyInput.setSelection(generated.length)
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SillyGirl Backup Key", generated))
                Toast.makeText(ctx, R.string.backup_key_generated_copied, Toast.LENGTH_SHORT).show()
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val key = keyInput.text?.toString()?.trim().orEmpty()
                if (key.length < 4) {
                    keyInput.error = getString(R.string.backup_key_too_short)
                    return@setOnClickListener
                }
                pendingExportKey = key
                dialog.dismiss()
                val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                exportBackupLauncher.launch("sillygirl-backup-$ts.zip")
            }
        }
        dialog.show()
    }

    private fun performConfigExport(uri: android.net.Uri, key: String) {
        val ctx = context ?: return
        scope.launch {
            try {
                val zipBytes = ConfigBackupManager.exportToEncryptedZip(ctx, key)
                withContext(Dispatchers.IO) {
                    ctx.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(zipBytes)
                        out.flush()
                    } ?: error("Cannot open output stream")
                }
                if (isAdded) {
                    AlertDialog.Builder(ctx)
                        .setTitle(R.string.backup_export_success)
                        .setMessage(getString(R.string.backup_export_success_remember_key, key))
                        .setPositiveButton(android.R.string.ok, null)
                        .setNeutralButton(R.string.backup_copy_key) { _, _ ->
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("SillyGirl Backup Key", key))
                            Toast.makeText(ctx, R.string.backup_key_copied, Toast.LENGTH_SHORT).show()
                        }
                        .show()
                }
            } catch (e: Exception) {
                if (isAdded) {
                    AlertDialog.Builder(ctx)
                        .setTitle(R.string.backup_export_failed_title)
                        .setMessage(e.message ?: e.javaClass.simpleName)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }
    }

    private fun handleSelectedImportFile(uri: android.net.Uri) {
        val ctx = context ?: return
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("Cannot read selected file")
                }
                if (!isAdded) return@launch
                if (ConfigBackupManager.isZipArchive(bytes)) {
                    showImportDecryptKeyDialog(bytes)
                } else {
                    val json = String(bytes, Charsets.UTF_8)
                    previewAndConfirmConfigImport(json)
                }
            } catch (e: Exception) {
                if (isAdded) {
                    AlertDialog.Builder(ctx)
                        .setTitle(R.string.backup_import_failed_title)
                        .setMessage(e.message ?: e.javaClass.simpleName)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }
    }

    private fun showImportDecryptKeyDialog(zipBytes: ByteArray, errorHint: String? = null) {
        val ctx = context ?: return
        val dp = resources.displayMetrics.density
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt(), (4 * dp).toInt())
        }
        val promptText = TextView(ctx).apply {
            text = errorHint ?: getString(R.string.backup_import_enter_key_message)
            textSize = 13.5f
            if (errorHint != null) {
                setTextColor(ContextCompat.getColor(ctx, R.color.color_danger))
            }
        }
        val keyInput = EditText(ctx).apply {
            hint = getString(R.string.backup_key_input_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine(true)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (12 * dp).toInt()
            }
        }
        container.addView(promptText)
        container.addView(keyInput)

        val dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.backup_import_enter_key_title)
            .setView(container)
            .setPositiveButton(R.string.backup_decrypt_and_preview, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val key = keyInput.text?.toString()?.trim().orEmpty()
                if (key.isEmpty()) {
                    keyInput.error = getString(R.string.backup_key_too_short)
                    return@setOnClickListener
                }
                dialog.dismiss()
                scope.launch {
                    val decrypted = withContext(Dispatchers.IO) {
                        ConfigBackupManager.decryptZipToJson(zipBytes, key)
                    }
                    if (!isAdded) return@launch
                    decrypted.onSuccess { json ->
                        previewAndConfirmConfigImport(json)
                    }.onFailure {
                        showImportDecryptKeyDialog(
                            zipBytes,
                            getString(R.string.backup_decrypt_wrong_key),
                        )
                    }
                }
            }
        }
        dialog.show()
    }

    private fun previewAndConfirmConfigImport(json: String) {
        val ctx = context ?: return
        val summary = ConfigBackupManager.inspectBackup(json).getOrElse { err ->
            AlertDialog.Builder(ctx)
                .setTitle(R.string.backup_import_invalid_title)
                .setMessage(
                    getString(
                        R.string.backup_import_invalid_message,
                        err.message ?: err.javaClass.simpleName,
                    )
                )
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }

        val timeStr = if (summary.exportedAt > 0L) {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                .format(Date(summary.exportedAt))
        } else {
            "-"
        }
        val versionStr = summary.appVersion.ifBlank { "-" }
        val message = getString(
            R.string.backup_import_confirm_message,
            timeStr,
            versionStr,
            summary.totalPrefKeys,
            summary.aiProfilesCount,
            summary.acpServersCount,
            summary.mcpServersCount,
            summary.soulLibraryFilesCount + if (summary.hasSoul) 1 else 0,
            summary.memoriesCount,
            summary.routinesCount,
            summary.bookmarksCount,
            summary.skillsCount,
            summary.internalTunnelsCount,
            summary.proxyNodesCount,
            summary.proxySubscriptionsCount,
            summary.conversationsCount,
            summary.messagesCount,
        )

        AlertDialog.Builder(ctx)
            .setTitle(R.string.backup_import_confirm_title)
            .setMessage(message)
            .setPositiveButton(R.string.backup_import_confirm_action) { _, _ ->
                performConfigImport(json)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun performConfigImport(json: String) {
        val ctx = context ?: return
        scope.launch {
            val result = ConfigBackupManager.importFromJson(ctx, json)
            if (!isAdded) return@launch
            result.onSuccess {
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.backup_import_success_title)
                    .setMessage(R.string.backup_import_success_message)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        activity?.recreate()
                    }
                    .setOnDismissListener {
                        activity?.recreate()
                    }
                    .show()
            }.onFailure { err ->
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.backup_import_failed_title)
                    .setMessage(err.message ?: err.javaClass.simpleName)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    // --- About & Update ---

    private fun setupVersionInfo() {
        val versionSummary = "v${AppUpdateManager.currentVersionName(requireContext())}"
        findPreference<Preference>("subscreen_about")?.summary = versionSummary

        val aboutPref = findPreference<Preference>("about_app")
        aboutPref?.summary = versionSummary
        aboutPref?.onPreferenceClickListener = Preference.OnPreferenceClickListener {
            startActivity(Intent(requireContext(), AboutActivity::class.java))
            true
        }

        val updatePref = findPreference<Preference>("check_update")
        updatePref?.onPreferenceClickListener = Preference.OnPreferenceClickListener {
            val controller = updateController
                ?: UpdateDialogController(requireActivity(), scope).also { updateController = it }
            controller.checkForUpdate(showCheckingDialog = true) { _, summary ->
                if (isAdded) {
                    updatePref.summary = summary ?: getString(R.string.pref_check_update_summary)
                }
            }
            true
        }
    }

    // --- Refresh from deep link import ---

    fun refreshFromConfig() {
        refreshPairStatus("telegram")
        refreshPairStatus("feishu")
        refreshPairStatus("qq")
        refreshPairStatus("dingtalk")
        refreshAllImServiceStatuses()
        refreshProfileSummary()
    }

    override fun onResume() {
        super.onResume()
        val barTitle = preferenceScreen?.title?.takeIf { it.isNotBlank() }
            ?: getString(R.string.action_settings)
        (activity as? androidx.appcompat.app.AppCompatActivity)?.supportActionBar?.title = barTitle
        findPreference<SwitchPreferenceCompat>("im_remote_enabled")?.isChecked = config.imRemoteEnabled
        refreshProfileSummary()
        refreshSoulSummary()
        refreshBackendStatus()
        refreshContextCompressionSummary()
        refreshSubAgentSummary()
        refreshWebRemoteSummary()
        refreshMountSummary()
        refreshNotificationListenerSummary()
        refreshAccessibilityStatus()
        refreshAllImServiceStatuses()
        refreshDebugLogsSummary()
        refreshAcpSummary()
        refreshProxyVpnSummary()
        refreshBatteryOptimizationStatus()
        updateController?.resumePendingInstallIfPermitted()
    }

    private fun setupStartupPreferences() {
        val autoStartPref = findPreference<SwitchPreferenceCompat>("auto_start_on_boot")
        autoStartPref?.isChecked = config.autoStartOnBoot
        autoStartPref?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            config.autoStartOnBoot = newValue as? Boolean ?: false
            true
        }

        findPreference<Preference>("oem_auto_start_settings")?.setOnPreferenceClickListener {
            try {
                ai.sillygirl.backend.OemHelper.openAutoStartSettings(requireContext())
            } catch (_: Exception) {
                Toast.makeText(
                    requireContext(),
                    R.string.pref_startup_open_settings_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
            true
        }

        findPreference<Preference>("battery_optimization_settings")?.setOnPreferenceClickListener {
            openBatteryOptimizationSettings()
            true
        }

        refreshBatteryOptimizationStatus()
    }

    private fun refreshBatteryOptimizationStatus() {
        val pref = findPreference<Preference>("battery_optimization_settings") ?: return
        val ctx = context ?: return
        val pm = ctx.getSystemService(android.os.PowerManager::class.java)
        val ignoring = pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true
        pref.summary = getString(
            if (ignoring) R.string.pref_battery_optimization_unrestricted
            else R.string.pref_battery_optimization_restricted
        )
    }

    private fun openBatteryOptimizationSettings() {
        val ctx = requireContext()
        val pm = ctx.getSystemService(android.os.PowerManager::class.java)
        val ignoring = pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true
        val intent = if (!ignoring) {
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:${ctx.packageName}")
            )
        } else {
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(ctx, R.string.pref_startup_open_settings_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupAcpPreference() {
        val listener = Preference.OnPreferenceClickListener {
            startActivity(Intent(requireContext(), AcpSettingsActivity::class.java))
            true
        }
        findPreference<Preference>("manage_acp_servers_ai")?.onPreferenceClickListener = listener
        findPreference<Preference>("manage_acp_servers")?.onPreferenceClickListener = listener
        refreshAcpSummary()
    }

    private fun refreshAcpSummary() {
        val servers = AcpServerRepository(requireContext()).load()
        val summary = if (servers.isEmpty()) {
            getString(R.string.acp_pref_summary_empty)
        } else {
            getString(R.string.acp_pref_summary_count, servers.size)
        }
        findPreference<Preference>("manage_acp_servers_ai")?.summary = summary
        findPreference<Preference>("manage_acp_servers")?.summary = summary
    }

    private fun setupProxyVpnPreference() {
        findPreference<Preference>("proxy_vpn_settings")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                startActivity(Intent(requireContext(), ai.sillygirl.proxy.ProxyDashboardActivity::class.java))
                true
            }
        refreshProxyVpnSummary()
    }

    private fun refreshProxyVpnSummary() {
        val pref = findPreference<Preference>("proxy_vpn_settings") ?: return
        val ctx = context ?: return
        val status = ai.sillygirl.proxy.VpnStatusStore.read(ctx)
        pref.summary = when (status.state) {
            ai.sillygirl.proxy.VpnConnectionState.CONNECTED -> {
                val active = listOfNotNull(
                    status.activeOpenVpnName?.let { "OpenVPN: $it" },
                    status.activeProxyName?.let { "Proxy: $it" },
                ).joinToString(" · ").ifBlank { getString(R.string.proxy_notif_connected) }
                getString(R.string.pref_proxy_vpn_summary_connected, active)
            }
            ai.sillygirl.proxy.VpnConnectionState.CONNECTING ->
                getString(R.string.pref_proxy_vpn_summary_connecting)
            ai.sillygirl.proxy.VpnConnectionState.PAUSED ->
                getString(R.string.pref_proxy_vpn_summary_paused)
            ai.sillygirl.proxy.VpnConnectionState.ERROR ->
                getString(R.string.pref_proxy_vpn_summary_error, status.errorMessage ?: "Unknown")
            ai.sillygirl.proxy.VpnConnectionState.DISCONNECTED ->
                getString(R.string.pref_proxy_vpn_summary_off)
        }
    }

    private fun setupDebugLogsPreference() {
        findPreference<Preference>("view_debug_logs")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                showDebugLogsDialog()
                true
            }
        refreshDebugLogsSummary()
    }

    private fun refreshDebugLogsSummary() {
        val pref = findPreference<Preference>("view_debug_logs") ?: return
        val count = DebugLogBuffer.size()
        pref.summary = if (count > 0) {
            getString(R.string.pref_debug_logs_summary_count, count)
        } else {
            getString(R.string.pref_debug_logs_summary)
        }
    }

    private fun showDebugLogsDialog() {
        val ctx = requireContext()
        val text = DebugLogBuffer.formatText()
        val display = text.ifBlank { getString(R.string.debug_logs_empty) }
        val textView = TextView(ctx).apply {
            setPadding(48, 32, 48, 24)
            textSize = 11.5f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            this.text = display
        }
        val scroll = ScrollView(ctx).apply {
            addView(textView)
            post { fullScroll(View.FOCUS_DOWN) }
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.debug_logs_dialog_title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.debug_logs_copy) { _, _ ->
                if (text.isNotBlank()) {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("sillygirl_debug_logs", text))
                    Toast.makeText(ctx, R.string.debug_logs_copied, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.debug_logs_clear) { _, _ ->
                DebugLogBuffer.clear()
                refreshDebugLogsSummary()
                Toast.makeText(ctx, R.string.debug_logs_cleared, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun setupSoulPreference() {
        findPreference<Preference>("manage_soul")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                startActivity(Intent(requireContext(), SoulSettingsActivity::class.java))
                true
            }
        refreshSoulSummary()
    }

    private fun refreshSoulSummary() {
        val pref = findPreference<Preference>("manage_soul") ?: return
        val ctx = context ?: return
        ai.sillygirl.soul.SoulStore.refreshCache(ctx)
        val meta = ai.sillygirl.soul.SoulStore.cachedMetadata.value
        val name = meta.name.ifBlank { ai.sillygirl.soul.SoulMetadata.defaultName() }
        val style = meta.style.trim()
        pref.summary = if (style.isNotEmpty()) "$name · $style" else name
    }

    // ── Sub agents ──────────────────────────────────────────────────────

    private fun setupSubAgentPreferences() {
        findPreference<Preference>("manage_sub_agents")?.let { pref ->
            pref.onPreferenceClickListener = Preference.OnPreferenceClickListener {
                startActivity(Intent(requireContext(), SubAgentsActivity::class.java))
                true
            }
        }
        refreshSubAgentSummary()

        bindSubAgentLimitPreference(
            key = "sub_agent_max_depth",
            default = SubAgentLimits.DEFAULT_MAX_DEPTH,
            min = SubAgentLimits.MIN_MAX_DEPTH,
            max = SubAgentLimits.MAX_MAX_DEPTH,
            summaryRes = R.string.pref_sub_agent_depth_summary,
            getter = { config.maxSubAgentDepth },
            setter = { config.maxSubAgentDepth = it },
        )
        bindSubAgentLimitPreference(
            key = "sub_agent_max_parallel",
            default = SubAgentLimits.DEFAULT_MAX_PARALLEL,
            min = SubAgentLimits.MIN_MAX_PARALLEL,
            max = SubAgentLimits.MAX_MAX_PARALLEL,
            summaryRes = R.string.pref_sub_agent_parallel_summary,
            getter = { config.maxParallelSubAgents },
            setter = { config.maxParallelSubAgents = it },
        )
        bindSubAgentLimitPreference(
            key = "max_tool_calls_per_turn",
            default = SubAgentLimits.DEFAULT_MAX_TOOL_CALLS_PER_TURN,
            min = SubAgentLimits.MIN_TOOL_CALLS_PER_TURN,
            max = SubAgentLimits.MAX_TOOL_CALLS_PER_TURN,
            summaryRes = R.string.pref_tool_calls_summary,
            getter = { config.maxToolCallsPerTurn },
            setter = { config.maxToolCallsPerTurn = it },
        )
    }

    private fun refreshSubAgentSummary() {
        val pref = findPreference<Preference>("manage_sub_agents") ?: return
        val count = SubAgentRepository(requireContext()).load().size
        pref.summary = getString(R.string.pref_manage_sub_agents_summary_count, count)
    }

    /**
     * Numeric settings are stored as Strings (EditTextPreference's format),
     * while [ConfigRepository] exposes clamped Ints. The listener writes the
     * clamped value back and returns false so the raw text is never persisted.
     */
    private fun bindSubAgentLimitPreference(
        key: String,
        default: Int,
        min: Int,
        max: Int,
        summaryRes: Int,
        getter: () -> Int,
        setter: (Int) -> Unit,
    ) {
        val pref = findPreference<EditTextPreference>(key) ?: return
        pref.text = getter().coerceIn(min, max).toString()
        pref.summaryProvider = Preference.SummaryProvider<EditTextPreference> {
            val value = it.text?.toIntOrNull()?.coerceIn(min, max) ?: default
            "${getString(summaryRes)} ($value)"
        }
        pref.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            val parsed = (newValue as? String)?.trim()?.toIntOrNull() ?: default
            val clamped = parsed.coerceIn(min, max)
            setter(clamped)
            pref.text = clamped.toString()
            false
        }
    }

    override fun onDestroy() {
        updateController?.cancel()
        qrPollingJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }
}
