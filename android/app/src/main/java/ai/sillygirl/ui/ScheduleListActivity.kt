package ai.sillygirl.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.location.LocationManager
import android.os.Bundle
import android.text.format.DateFormat
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import ai.sillygirl.BaseActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ai.sillygirl.R
import ai.sillygirl.db.AppDatabase
import ai.sillygirl.db.RoutineDao
import ai.sillygirl.db.RoutineEntity
import ai.sillygirl.schedule.ScheduleManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Settings › Scheduled tasks.
 *
 * A card-based overview of every routine that has a schedule attached, with
 * quick pause/resume, a rich create/edit sheet, and delete actions.
 */
class ScheduleListActivity : BaseActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var dao: RoutineDao
    private lateinit var adapter: ScheduleAdapter
    private lateinit var recycler: RecyclerView
    private lateinit var cardHero: View
    private lateinit var heroCount: TextView
    private lateinit var heroRunning: TextView
    private lateinit var heroNext: TextView
    private lateinit var countBadge: TextView
    private lateinit var scrollFilters: View
    private lateinit var pillAll: TextView
    private lateinit var pillActive: TextView
    private lateinit var pillPaused: TextView
    private lateinit var layoutEmpty: View
    private lateinit var emptyTitle: TextView
    private lateinit var emptySubtitle: TextView

    private var allTasks: List<RoutineEntity> = emptyList()
    private var filter = Filter.ALL
    private var pendingGeofenceId: Int? = null

    private enum class Filter { ALL, ACTIVE, PAUSED }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_schedule_list)

        dao = AppDatabase.getInstance(this).routineDao()

        recycler = findViewById(R.id.recycler)
        cardHero = findViewById(R.id.card_hero)
        heroCount = findViewById(R.id.hero_count)
        heroRunning = findViewById(R.id.hero_running)
        heroNext = findViewById(R.id.hero_next)
        countBadge = findViewById(R.id.text_count_badge)
        scrollFilters = findViewById(R.id.scroll_filters)
        pillAll = findViewById(R.id.pill_all)
        pillActive = findViewById(R.id.pill_active)
        pillPaused = findViewById(R.id.pill_paused)
        layoutEmpty = findViewById(R.id.layout_empty)
        emptyTitle = findViewById(R.id.text_empty_title)
        emptySubtitle = findViewById(R.id.text_empty_subtitle)

        adapter = ScheduleAdapter(
            onEdit = { task -> showTaskSheet(task) },
            onRunNow = { task -> runTaskNow(task) },
            onToggle = { task, checked -> onSwitchToggled(task, checked) },
            onMore = { anchor, task -> showMoreMenu(anchor, task) },
        )
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_add).setOnClickListener { showTaskSheet(null) }
        findViewById<View>(R.id.btn_empty_add).setOnClickListener { showTaskSheet(null) }

        pillAll.setOnClickListener { setFilter(Filter.ALL) }
        pillActive.setOnClickListener { setFilter(Filter.ACTIVE) }
        pillPaused.setOnClickListener { setFilter(Filter.PAUSED) }
    }

    override fun onResume() {
        super.onResume()
        loadTasks()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // List state
    // ---------------------------------------------------------------------

    private fun loadTasks() {
        scope.launch {
            val tasks = withContext(Dispatchers.IO) {
                val list = dao.getScheduledTasks()
                var registered = false
                for (task in list) {
                    if (task.scheduleEnabled && task.nextTriggerAt == null && task.triggerType != "geofence") {
                        ScheduleManager.register(this@ScheduleListActivity, task)
                        registered = true
                    }
                }
                if (registered) dao.getScheduledTasks() else list
            }
            allTasks = tasks.sortedWith(
                compareByDescending<RoutineEntity> { it.scheduleEnabled }
                    .thenBy { it.nextTriggerAt ?: Long.MAX_VALUE }
                    .thenByDescending { it.createdAt }
            )
            updateOverview()
            applyFilter()
        }
    }

    private fun updateOverview() {
        val total = allTasks.size
        val active = allTasks.count { it.scheduleEnabled }
        countBadge.text = total.toString()
        countBadge.visibility = if (total == 0) View.GONE else View.VISIBLE
        heroCount.text = getString(R.string.schedule_count_format, total)
        heroRunning.text = getString(R.string.schedule_running_format, active) +
            "  ·  " + getString(R.string.schedule_paused_format, total - active)

        val next = allTasks
            .filter { it.scheduleEnabled }
            .mapNotNull { it.nextTriggerAt }
            .minOrNull()
        heroNext.text = if (next != null) formatFriendlyTime(next)
        else getString(R.string.schedule_hero_none)
    }

    private fun setFilter(newFilter: Filter) {
        if (filter == newFilter) return
        filter = newFilter
        applyFilter()
    }

    private fun applyFilter() {
        val filtered = when (filter) {
            Filter.ALL -> allTasks
            Filter.ACTIVE -> allTasks.filter { it.scheduleEnabled }
            Filter.PAUSED -> allTasks.filter { !it.scheduleEnabled }
        }
        adapter.submitList(filtered)

        val hasTasks = allTasks.isNotEmpty()
        cardHero.visibility = if (hasTasks) View.VISIBLE else View.GONE
        scrollFilters.visibility = if (hasTasks) View.VISIBLE else View.GONE

        val showEmpty = filtered.isEmpty()
        recycler.visibility = if (showEmpty) View.GONE else View.VISIBLE
        layoutEmpty.visibility = if (showEmpty) View.VISIBLE else View.GONE
        if (showEmpty) {
            val filteredOut = hasTasks
            emptyTitle.setText(
                if (filteredOut) R.string.schedule_filter_empty else R.string.schedule_empty_title
            )
            emptySubtitle.visibility = if (filteredOut) View.GONE else View.VISIBLE
        }
        updateFilterPills()
    }

    private fun updateFilterPills() {
        stylePill(pillAll, filter == Filter.ALL)
        stylePill(pillActive, filter == Filter.ACTIVE)
        stylePill(pillPaused, filter == Filter.PAUSED)
    }

    private fun stylePill(pill: TextView, selected: Boolean) {
        pill.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (selected) R.color.home_primary else R.color.home_surface)
        )
        pill.setTextColor(
            ContextCompat.getColor(
                this,
                if (selected) R.color.home_on_primary else R.color.home_on_surface_variant
            )
        )
    }

    // ---------------------------------------------------------------------
    // Row actions
    // ---------------------------------------------------------------------

    private fun showMoreMenu(anchor: View, task: RoutineEntity) {
        if (task.isSystemTask) return
        PopupMenu(this, anchor).apply {
            menu.add(0, MENU_RUN_NOW, 0, R.string.schedule_run_now)
            menu.add(0, MENU_EDIT, 1, R.string.schedule_edit_action)
            menu.add(0, MENU_DELETE, 2, R.string.schedule_delete_action)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    MENU_RUN_NOW -> {
                        runTaskNow(task)
                        true
                    }
                    MENU_EDIT -> {
                        showTaskSheet(task)
                        true
                    }
                    MENU_DELETE -> {
                        confirmDelete(task)
                        true
                    }
                    else -> false
                }
            }
            show()
        }
    }

    private fun runTaskNow(task: RoutineEntity) {
        scope.launch {
            val started = withContext(Dispatchers.IO) {
                ScheduleManager.runNow(this@ScheduleListActivity, task)
            }
            if (started) {
                Toast.makeText(
                    this@ScheduleListActivity,
                    getString(R.string.schedule_run_now_started, displayName(task)),
                    Toast.LENGTH_SHORT,
                ).show()
                loadTasks()
            }
        }
    }

    private fun confirmDelete(task: RoutineEntity) {
        if (task.isSystemTask) return
        AlertDialog.Builder(this)
            .setTitle(R.string.schedule_delete_title)
            .setMessage(getString(R.string.schedule_delete_message, displayName(task)))
            .setPositiveButton(R.string.schedule_delete_confirm) { _, _ -> deleteTask(task) }
            .setNegativeButton(R.string.memory_dialog_cancel, null)
            .show()
    }

    private fun deleteTask(task: RoutineEntity) {
        if (task.isSystemTask) return
        scope.launch {
            withContext(Dispatchers.IO) {
                ScheduleManager.cancel(this@ScheduleListActivity, task.id)
                dao.deleteById(task.id)
            }
            Toast.makeText(this@ScheduleListActivity, R.string.schedule_deleted, Toast.LENGTH_SHORT).show()
            loadTasks()
        }
    }

    private fun onSwitchToggled(task: RoutineEntity, enabled: Boolean) {
        scope.launch {
            if (!enabled) {
                withContext(Dispatchers.IO) {
                    dao.updateRoutine(task.copy(scheduleEnabled = false, nextTriggerAt = null))
                    ScheduleManager.cancel(this@ScheduleListActivity, task.id)
                }
                loadTasks()
                return@launch
            }
            if (task.triggerType == "geofence" && !hasLocationPermission()) {
                withContext(Dispatchers.IO) {
                    dao.updateRoutine(task.copy(scheduleEnabled = false, nextTriggerAt = null))
                }
                pendingGeofenceId = task.id
                loadTasks()
                requestLocationPermission()
                return@launch
            }
            enableTask(task)
        }
    }

    private suspend fun enableTask(task: RoutineEntity) {
        if (task.triggerType == "geofence") {
            enableGeofenceTask(task)
            return
        }
        withContext(Dispatchers.IO) {
            val updated = task.copy(scheduleEnabled = true)
            dao.updateRoutine(updated)
            ScheduleManager.cancel(this@ScheduleListActivity, task.id)
            ScheduleManager.register(this@ScheduleListActivity, updated)
        }
        loadTasks()
    }

    private suspend fun enableGeofenceTask(task: RoutineEntity) {
        if (!hasLocationPermission()) {
            withContext(Dispatchers.IO) {
                dao.updateRoutine(task.copy(scheduleEnabled = false, nextTriggerAt = null))
            }
            pendingGeofenceId = task.id
            loadTasks()
            requestLocationPermission()
            return
        }

        val success = withContext(Dispatchers.IO) {
            val location = lastKnownLocation()
            if (location == null) {
                dao.updateRoutine(task.copy(scheduleEnabled = false, nextTriggerAt = null))
                false
            } else {
                val updated = task.copy(
                    scheduleEnabled = true,
                    geoLatitude = location.latitude,
                    geoLongitude = location.longitude,
                    geoRadiusMeters = task.geoRadiusMeters ?: 500f,
                    geoTriggerOnEnter = task.geoTriggerOnEnter ?: true,
                    nextTriggerAt = null,
                )
                dao.updateRoutine(updated)
                ScheduleManager.cancel(this@ScheduleListActivity, task.id)
                ScheduleManager.register(this@ScheduleListActivity, updated)
                true
            }
        }
        if (!success) {
            Toast.makeText(
                this@ScheduleListActivity,
                R.string.schedule_location_unavailable,
                Toast.LENGTH_SHORT,
            ).show()
        }
        loadTasks()
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestLocationPermission() {
        requestPermissions(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
            REQUEST_LOCATION,
        )
    }

    @SuppressLint("MissingPermission")
    private fun lastKnownLocation(): android.location.Location? {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        return try {
            lm.getLastKnownLocation(LocationManager.FUSED_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) {
            null
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_LOCATION) return

        val routineId = pendingGeofenceId ?: return
        pendingGeofenceId = null
        val granted = grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED

        scope.launch {
            if (granted) {
                val task = withContext(Dispatchers.IO) { dao.getById(routineId) }
                if (task != null) {
                    enableGeofenceTask(task)
                } else {
                    loadTasks()
                }
            } else {
                Toast.makeText(
                    this@ScheduleListActivity,
                    R.string.schedule_location_permission_needed,
                    Toast.LENGTH_SHORT,
                ).show()
                withContext(Dispatchers.IO) {
                    dao.getById(routineId)?.let {
                        dao.updateRoutine(it.copy(scheduleEnabled = false, nextTriggerAt = null))
                    }
                }
                loadTasks()
            }
        }
    }

    // ---------------------------------------------------------------------
    // Create / edit sheet
    // ---------------------------------------------------------------------

    private fun showTaskSheet(existing: RoutineEntity?) {
        if (existing?.isSystemTask == true) return
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_schedule_edit, null)
        val dialog = BottomSheetDialog(this)
        dialog.setContentView(view)
        val scrollSheet = view.findViewById<ScrollView>(R.id.scroll_sheet)
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, dp(20) + bottom)
            insets
        }
        dialog.setOnShowListener {
            dialog.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundResource(R.drawable.bg_schedule_sheet)
            dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            dialog.behavior.skipCollapsed = true
            scrollSheet.post {
                val maxHeight = (resources.displayMetrics.heightPixels * 0.55f).toInt()
                if (scrollSheet.height > maxHeight) {
                    scrollSheet.layoutParams = scrollSheet.layoutParams.apply {
                        height = maxHeight
                    }
                }
            }
        }
        view.findViewById<View>(R.id.btn_close).setOnClickListener { dialog.dismiss() }

        val title = view.findViewById<TextView>(R.id.text_sheet_title)
        val btnImport = view.findViewById<TextView>(R.id.btn_import)
        val containerEmoji = view.findViewById<LinearLayout>(R.id.container_emoji)
        val layoutName = view.findViewById<TextInputLayout>(R.id.layout_name)
        val editName = view.findViewById<TextInputEditText>(R.id.edit_name)
        val layoutInstruction = view.findViewById<TextInputLayout>(R.id.layout_instruction)
        val editInstruction = view.findViewById<TextInputEditText>(R.id.edit_instruction)
        val segDaily = view.findViewById<TextView>(R.id.seg_daily)
        val segWeekly = view.findViewById<TextView>(R.id.seg_weekly)
        val segInterval = view.findViewById<TextView>(R.id.seg_interval)
        val segGeofence = view.findViewById<TextView>(R.id.seg_geofence)
        val groupTime = view.findViewById<View>(R.id.group_time)
        val rowTime = view.findViewById<View>(R.id.row_time)
        val textTime = view.findViewById<TextView>(R.id.text_time)
        val groupDays = view.findViewById<View>(R.id.group_days)
        val containerDays = view.findViewById<LinearLayout>(R.id.container_days)
        val groupInterval = view.findViewById<View>(R.id.group_interval)
        val containerInterval = view.findViewById<LinearLayout>(R.id.container_interval)
        val groupGeofence = view.findViewById<View>(R.id.group_geofence)
        val layoutGeoName = view.findViewById<TextInputLayout>(R.id.layout_geo_name)
        val editGeoName = view.findViewById<TextInputEditText>(R.id.edit_geo_name)
        val segGeoEnter = view.findViewById<TextView>(R.id.seg_geo_enter)
        val segGeoLeave = view.findViewById<TextView>(R.id.seg_geo_leave)
        val switchEnabled = view.findViewById<SwitchMaterial>(R.id.switch_enabled)
        val btnSave = view.findViewById<MaterialButton>(R.id.btn_save)

        var baseRoutine: RoutineEntity? = existing
        var selectedIcon = existing?.icon?.takeIf { it.isNotBlank() } ?: "⏰"
        var triggerType = existing?.triggerType ?: "time"
        var hour = existing?.scheduleHour ?: 9
        var minute = existing?.scheduleMinute ?: 0
        val selectedDays = existing?.scheduleRepeatDays
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.filter { it in 1..7 }
            ?.toMutableSet()
            ?: mutableSetOf()
        var intervalMinutes = existing?.intervalMinutes ?: 30
        var geoOnEnter = existing?.geoTriggerOnEnter ?: true
        var savingEnabled = existing?.scheduleEnabled ?: true

        title.setText(if (existing != null) R.string.schedule_edit_title else R.string.schedule_new_title)
        btnImport.visibility = if (existing == null) View.VISIBLE else View.GONE
        editName.setText(existing?.let { displayName(it) } ?: "")
        editInstruction.setText(existing?.let { resolveString(it.instruction) } ?: "")
        editGeoName.setText(existing?.geoLocationName ?: "")

        tintSwitch(switchEnabled)
        switchEnabled.isChecked = savingEnabled
        switchEnabled.setOnCheckedChangeListener { _, checked -> savingEnabled = checked }

        // --- Icon picker -------------------------------------------------
        val emojiOptions = listOf(
            "⏰", "☕", "📧", "📅", "🌤️", "📰",
            "🏃", "🧘", "💊", "🛒", "🎵", "🌙",
        )
        val emojiViews = mutableListOf<Pair<String, TextView>>()

        fun refreshEmojiSelection() {
            emojiViews.forEach { (emoji, chip) ->
                val selected = emoji == selectedIcon
                chip.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(
                        this,
                        if (selected) R.color.home_primary else R.color.home_surface_variant,
                    )
                )
            }
        }

        fun renderEmojiPicker() {
            containerEmoji.removeAllViews()
            emojiViews.clear()
            val options = if (selectedIcon in emojiOptions) {
                emojiOptions
            } else {
                listOf(selectedIcon) + emojiOptions
            }
            options.forEach { emoji ->
                val chip = TextView(this).apply {
                    text = emoji
                    textSize = 20f
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                        marginEnd = dp(8)
                    }
                    setBackgroundResource(R.drawable.bg_schedule_emoji)
                    setOnClickListener {
                        selectedIcon = emoji
                        refreshEmojiSelection()
                    }
                }
                containerEmoji.addView(chip)
                emojiViews.add(emoji to chip)
            }
            refreshEmojiSelection()
        }

        fun renderDayChips() {
            containerDays.removeAllViews()
            val names = resources.getStringArray(R.array.schedule_weekdays_short)
            for (day in 1..7) {
                val selected = day in selectedDays
                val chip = TextView(this).apply {
                    text = names.getOrElse(day - 1) { day.toString() }
                    textSize = 12f
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                        if (day > 1) marginStart = dp(6)
                    }
                    setBackgroundResource(R.drawable.bg_schedule_segment)
                    backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(
                            this@ScheduleListActivity,
                            if (selected) R.color.home_primary else R.color.home_surface_variant,
                        )
                    )
                    setTextColor(
                        ContextCompat.getColor(
                            this@ScheduleListActivity,
                            if (selected) R.color.home_on_primary else R.color.home_on_surface_variant,
                        )
                    )
                    setOnClickListener {
                        if (day in selectedDays) {
                            if (selectedDays.size == 1) {
                                Toast.makeText(
                                    this@ScheduleListActivity,
                                    R.string.schedule_weekly_days_required,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            } else {
                                selectedDays.remove(day)
                                renderDayChips()
                            }
                        } else {
                            selectedDays.add(day)
                            renderDayChips()
                        }
                    }
                }
                containerDays.addView(chip)
            }
        }

        fun renderIntervalChips() {
            containerInterval.removeAllViews()
            listOf(15, 30, 60, 120, 240).forEach { mins ->
                val selected = mins == intervalMinutes
                val chip = TextView(this).apply {
                    text = getString(R.string.schedule_every_n_min, mins)
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setPadding(dp(14), 0, dp(14), 0)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        dp(38),
                    ).apply { marginEnd = dp(8) }
                    setBackgroundResource(R.drawable.bg_schedule_segment)
                    backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(
                            this@ScheduleListActivity,
                            if (selected) R.color.home_primary else R.color.home_surface_variant,
                        )
                    )
                    setTextColor(
                        ContextCompat.getColor(
                            this@ScheduleListActivity,
                            if (selected) R.color.home_on_primary else R.color.home_on_surface_variant,
                        )
                    )
                    setOnClickListener {
                        intervalMinutes = mins
                        renderIntervalChips()
                    }
                }
                containerInterval.addView(chip)
            }
        }

        fun styleSegment(segment: TextView, selected: Boolean) {
            segment.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    this,
                    if (selected) R.color.home_primary else R.color.home_surface_variant,
                )
            )
            segment.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (selected) R.color.home_on_primary else R.color.home_on_surface_variant,
                )
            )
        }

        fun refreshTriggerUi() {
            val isDaily = triggerType == "time" && selectedDays.isEmpty()
            val isWeekly = triggerType == "time" && selectedDays.isNotEmpty()
            styleSegment(segDaily, isDaily)
            styleSegment(segWeekly, isWeekly)
            styleSegment(segInterval, triggerType == "interval")
            styleSegment(segGeofence, triggerType == "geofence")

            groupTime.visibility = if (triggerType == "time") View.VISIBLE else View.GONE
            groupDays.visibility = if (isWeekly) View.VISIBLE else View.GONE
            groupInterval.visibility = if (triggerType == "interval") View.VISIBLE else View.GONE
            groupGeofence.visibility = if (triggerType == "geofence") View.VISIBLE else View.GONE

            textTime.text = "%02d:%02d".format(hour, minute)
            styleSegment(segGeoEnter, geoOnEnter)
            styleSegment(segGeoLeave, !geoOnEnter)

            if (triggerType == "time" && isWeekly) renderDayChips()
            if (triggerType == "interval") renderIntervalChips()
        }

        segDaily.setOnClickListener {
            triggerType = "time"
            selectedDays.clear()
            refreshTriggerUi()
        }
        segWeekly.setOnClickListener {
            triggerType = "time"
            if (selectedDays.isEmpty()) selectedDays.addAll(listOf(1, 2, 3, 4, 5))
            refreshTriggerUi()
        }
        segInterval.setOnClickListener {
            triggerType = "interval"
            refreshTriggerUi()
        }
        segGeofence.setOnClickListener {
            triggerType = "geofence"
            refreshTriggerUi()
        }
        segGeoEnter.setOnClickListener {
            geoOnEnter = true
            refreshTriggerUi()
        }
        segGeoLeave.setOnClickListener {
            geoOnEnter = false
            refreshTriggerUi()
        }

        rowTime.setOnClickListener {
            val is24Hour = DateFormat.is24HourFormat(this)
            val picker = MaterialTimePicker.Builder()
                .setTimeFormat(if (is24Hour) TimeFormat.CLOCK_24H else TimeFormat.CLOCK_12H)
                .setHour(hour)
                .setMinute(minute)
                .setTitleText(R.string.schedule_time_label)
                .build()
            picker.addOnPositiveButtonClickListener {
                hour = picker.hour
                minute = picker.minute
                textTime.text = "%02d:%02d".format(hour, minute)
            }
            picker.show(supportFragmentManager, "schedule-time")
        }

        btnImport.setOnClickListener {
            scope.launch {
                val routines = withContext(Dispatchers.IO) { dao.getAllRoutines() }
                val candidates = routines.filter {
                    it.triggerType == null &&
                        it.category != "debug" &&
                        !it.instruction.startsWith("action:")
                }
                if (candidates.isEmpty()) {
                    Toast.makeText(
                        this@ScheduleListActivity,
                        R.string.schedule_import_empty,
                        Toast.LENGTH_SHORT,
                    ).show()
                    return@launch
                }
                val labels = candidates.map { displayName(it) }.toTypedArray()
                AlertDialog.Builder(this@ScheduleListActivity)
                    .setTitle(R.string.schedule_import_title)
                    .setItems(labels) { _, which ->
                        val routine = candidates[which]
                        baseRoutine = routine
                        selectedIcon = routine.icon.ifBlank { selectedIcon }
                        triggerType = routine.triggerType ?: triggerType
                        editName.setText(displayName(routine))
                        editInstruction.setText(resolveString(routine.instruction))
                        layoutName.error = null
                        layoutInstruction.error = null
                        title.setText(R.string.schedule_edit_title)
                        btnImport.visibility = View.GONE
                        renderEmojiPicker()
                        refreshTriggerUi()
                    }
                    .setNegativeButton(R.string.memory_dialog_cancel, null)
                    .show()
            }
        }

        btnSave.setOnClickListener {
            val name = editName.text?.toString()?.trim().orEmpty()
            val instruction = editInstruction.text?.toString()?.trim().orEmpty()

            if (name.isEmpty()) {
                layoutName.error = getString(R.string.schedule_name_required)
                return@setOnClickListener
            }
            layoutName.error = null
            if (instruction.isEmpty()) {
                layoutInstruction.error = getString(R.string.schedule_instruction_required)
                return@setOnClickListener
            }
            layoutInstruction.error = null

            var locationName: String? = null
            if (triggerType == "geofence") {
                locationName = editGeoName.text?.toString()?.trim().orEmpty()
                if (locationName.isEmpty()) {
                    layoutGeoName.error = getString(R.string.schedule_geo_name_required)
                    return@setOnClickListener
                }
                layoutGeoName.error = null
            }

            val repeatDays = if (triggerType == "time" && selectedDays.isNotEmpty()) {
                selectedDays.sorted().joinToString(",")
            } else {
                null
            }
            val base = baseRoutine
            val template = base ?: RoutineEntity(
                name = name,
                icon = selectedIcon,
                instruction = instruction,
                description = null,
                category = "custom",
                isPinned = false,
                useCount = 0,
                lastUsedAt = null,
                createdAt = System.currentTimeMillis(),
                sortOrder = 100,
            )
            val routine = template.copy(
                name = preserveResourceKey(base?.name, name),
                icon = selectedIcon,
                instruction = preserveResourceKey(base?.instruction, instruction),
                scheduleEnabled = savingEnabled,
                triggerType = triggerType,
                scheduleHour = if (triggerType == "time") hour else null,
                scheduleMinute = if (triggerType == "time") minute else null,
                scheduleRepeatDays = repeatDays,
                intervalMinutes = if (triggerType == "interval") intervalMinutes else null,
                intervalStartHour = if (triggerType == "interval") base?.intervalStartHour else null,
                intervalEndHour = if (triggerType == "interval") base?.intervalEndHour else null,
                geoLatitude = if (triggerType == "geofence") base?.geoLatitude else null,
                geoLongitude = if (triggerType == "geofence") base?.geoLongitude else null,
                geoRadiusMeters = if (triggerType == "geofence") {
                    base?.geoRadiusMeters ?: 500f
                } else {
                    null
                },
                geoTriggerOnEnter = if (triggerType == "geofence") geoOnEnter else null,
                geoLocationName = if (triggerType == "geofence") locationName else null,
                nextTriggerAt = null,
            )

            dialog.dismiss()
            persistTask(routine)
        }

        renderEmojiPicker()
        refreshTriggerUi()
        dialog.show()
    }

    private fun persistTask(routine: RoutineEntity) {
        if (routine.isSystemTask) return
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                if (routine.id != 0) {
                    ScheduleManager.cancel(this@ScheduleListActivity, routine.id)
                    dao.updateRoutine(routine)
                }
                val id = if (routine.id == 0) {
                    dao.insertRoutine(routine).toInt()
                } else {
                    routine.id
                }
                dao.getById(id) ?: routine
            }
            if (routine.scheduleEnabled) {
                enableTask(saved)
            } else {
                loadTasks()
            }
            Toast.makeText(this@ScheduleListActivity, R.string.schedule_saved, Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------------
    // Formatting helpers
    // ---------------------------------------------------------------------

    private fun displayName(routine: RoutineEntity): String = resolveString(routine.name)

    private fun resolveString(value: String): String {
        val resId = resources.getIdentifier(value, "string", packageName)
        return if (resId != 0) getString(resId) else value
    }

    private fun preserveResourceKey(original: String?, typed: String): String {
        if (original == null) return typed
        val resId = resources.getIdentifier(original, "string", packageName)
        return if (resId != 0 && getString(resId) == typed) original else typed
    }

    private fun parseDays(raw: String?): List<Int> =
        raw?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.filter { it in 1..7 }
            ?: emptyList()

    private fun weekdayShort(isoDay: Int): String {
        val names = resources.getStringArray(R.array.schedule_weekdays_short)
        return names.getOrElse(isoDay - 1) { isoDay.toString() }
    }

    private fun buildTriggerText(routine: RoutineEntity): String = when (routine.triggerType) {
        "interval" -> {
            val every = getString(R.string.schedule_every_n_min, routine.intervalMinutes ?: 30)
            val start = routine.intervalStartHour
            val end = routine.intervalEndHour
            if (start != null && end != null) {
                "$every  ·  %02d:00–%02d:00".format(start, end)
            } else {
                every
            }
        }
        "geofence" -> {
            val location = routine.geoLocationName ?: "?"
            if (routine.geoTriggerOnEnter != false) {
                getString(R.string.schedule_geo_arrive, location)
            } else {
                getString(R.string.schedule_geo_leave, location)
            }
        }
        else -> {
            val time = "%02d:%02d".format(routine.scheduleHour ?: 0, routine.scheduleMinute ?: 0)
            val days = parseDays(routine.scheduleRepeatDays)
            val separator = if (Locale.getDefault().language == "zh") "、" else ", "
            when {
                days.isEmpty() -> time
                days.toSet() == setOf(1, 2, 3, 4, 5) ->
                    "${getString(R.string.schedule_weekdays)} $time"
                else -> days.joinToString(separator) { weekdayShort(it) } + " $time"
            }
        }
    }

    private fun buildNextText(routine: RoutineEntity): String {
        if (!routine.scheduleEnabled) return getString(R.string.schedule_paused_hint)
        if (routine.triggerType == "geofence") {
            val location = routine.geoLocationName ?: "?"
            return if (routine.geoTriggerOnEnter != false) {
                getString(R.string.schedule_geo_waiting_enter, location)
            } else {
                getString(R.string.schedule_geo_waiting_leave, location)
            }
        }
        routine.nextTriggerAt?.let {
            return getString(R.string.schedule_next, formatFriendlyTime(it))
        }
        routine.lastTriggeredAt?.let {
            return getString(R.string.schedule_last, formatFriendlyTime(it))
        }
        return getString(R.string.schedule_waiting_dispatch)
    }

    private fun formatFriendlyTime(ms: Long): String {
        val target = Calendar.getInstance().apply { timeInMillis = ms }
        val diffDays = (
            startOfDay(target).timeInMillis - startOfDay(Calendar.getInstance()).timeInMillis
            ) / DAY_MS
        val clock = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))
        val dayPart = when {
            diffDays == 0L -> getString(R.string.schedule_today)
            diffDays == 1L -> getString(R.string.schedule_tomorrow)
            diffDays in 2L..6L -> {
                val calDay = target.get(Calendar.DAY_OF_WEEK)
                val isoDay = if (calDay == Calendar.SUNDAY) 7 else calDay - 1
                getString(R.string.schedule_weekday_format, weekdayShort(isoDay))
            }
            else -> DateFormat.getMediumDateFormat(this).format(Date(ms))
        }
        return "$dayPart $clock"
    }

    private fun startOfDay(calendar: Calendar): Calendar =
        (calendar.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

    private fun tintSwitch(switch: SwitchMaterial) {
        val on = ContextCompat.getColor(this, R.color.home_status_running)
        val off = ContextCompat.getColor(this, R.color.home_outline_strong)
        switch.thumbTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.home_on_primary)
        )
        switch.trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(on, off),
        )
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------------------
    // Adapter
    // ---------------------------------------------------------------------

    private inner class ScheduleAdapter(
        private val onEdit: (RoutineEntity) -> Unit,
        private val onRunNow: (RoutineEntity) -> Unit,
        private val onToggle: (RoutineEntity, Boolean) -> Unit,
        private val onMore: (View, RoutineEntity) -> Unit,
    ) : RecyclerView.Adapter<ScheduleAdapter.ViewHolder>() {

        private var items: List<RoutineEntity> = emptyList()

        fun submitList(list: List<RoutineEntity>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_schedule_card, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(items[position])
        }

        override fun getItemCount(): Int = items.size

        inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val iconBg: View = itemView.findViewById(R.id.schedule_icon_bg)
            private val icon: TextView = itemView.findViewById(R.id.schedule_icon)
            private val name: TextView = itemView.findViewById(R.id.schedule_name)
            private val builtinBadge: TextView = itemView.findViewById(R.id.schedule_builtin_badge)
            private val status: TextView = itemView.findViewById(R.id.schedule_status)
            private val typePill: TextView = itemView.findViewById(R.id.schedule_type)
            private val trigger: TextView = itemView.findViewById(R.id.schedule_trigger)
            private val next: TextView = itemView.findViewById(R.id.schedule_next)
            private val runNow: TextView = itemView.findViewById(R.id.schedule_run_now)
            private val switch: SwitchMaterial = itemView.findViewById(R.id.schedule_switch)
            private val more: ImageButton = itemView.findViewById(R.id.schedule_more)

            fun bind(routine: RoutineEntity) {
                val ctx = itemView.context
                icon.text = routine.icon
                name.text = displayName(routine)
                trigger.text = buildTriggerText(routine)
                next.text = buildNextText(routine)

                val accentRes = when (routine.triggerType) {
                    "interval" -> R.color.home_tint_purple
                    "geofence" -> R.color.home_tint_teal
                    else -> R.color.home_tint_blue
                }
                val accent = ContextCompat.getColor(ctx, accentRes)
                iconBg.backgroundTintList =
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(accent, 30))
                typePill.setTextColor(accent)
                typePill.backgroundTintList =
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(accent, 24))
                typePill.setText(
                    when (routine.triggerType) {
                        "interval" -> R.string.schedule_type_interval
                        "geofence" -> R.string.schedule_type_geofence
                        else -> if (routine.scheduleRepeatDays.isNullOrBlank()) {
                            R.string.schedule_type_daily
                        } else {
                            R.string.schedule_type_weekly
                        }
                    }
                )

                if (routine.scheduleEnabled) {
                    val green = ContextCompat.getColor(ctx, R.color.home_status_running)
                    status.setText(R.string.schedule_status_active)
                    status.setTextColor(green)
                    status.backgroundTintList =
                        ColorStateList.valueOf(ColorUtils.setAlphaComponent(green, 26))
                } else {
                    val orange = ContextCompat.getColor(ctx, R.color.home_status_paused)
                    status.setText(R.string.schedule_paused)
                    status.setTextColor(orange)
                    status.backgroundTintList =
                        ColorStateList.valueOf(ColorUtils.setAlphaComponent(orange, 26))
                }

                val contentAlpha = if (routine.scheduleEnabled) 1f else 0.55f
                iconBg.alpha = contentAlpha
                name.alpha = contentAlpha
                typePill.alpha = contentAlpha
                trigger.alpha = contentAlpha
                next.alpha = contentAlpha

                if (routine.isSystemTask) {
                    val mutedText = ContextCompat.getColor(ctx, R.color.home_on_surface_variant)
                    val mutedBg = ContextCompat.getColor(ctx, R.color.home_surface_variant)
                    builtinBadge.visibility = View.VISIBLE
                    builtinBadge.setTextColor(mutedText)
                    builtinBadge.backgroundTintList = ColorStateList.valueOf(mutedBg)
                    builtinBadge.alpha = contentAlpha
                } else {
                    builtinBadge.visibility = View.GONE
                }

                val primary = ContextCompat.getColor(ctx, R.color.home_primary)
                runNow.setTextColor(primary)
                runNow.backgroundTintList =
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 26))
                runNow.contentDescription = ctx.getString(
                    R.string.schedule_run_now_content_description,
                    name.text,
                )
                runNow.setOnClickListener { onRunNow(routine) }

                tintSwitch(switch)
                switch.contentDescription = ctx.getString(
                    R.string.schedule_toggle_content_description,
                    name.text,
                )
                switch.setOnCheckedChangeListener(null)
                switch.isChecked = routine.scheduleEnabled
                switch.setOnCheckedChangeListener { _, checked -> onToggle(routine, checked) }

                if (routine.isSystemTask) {
                    more.visibility = View.GONE
                    more.setOnClickListener(null)
                    itemView.setOnClickListener(null)
                    itemView.isClickable = false
                    itemView.isFocusable = false
                } else {
                    more.visibility = View.VISIBLE
                    more.contentDescription = ctx.getString(
                        R.string.schedule_more_content_description,
                        name.text,
                    )
                    more.setOnClickListener { onMore(it, routine) }
                    itemView.isClickable = true
                    itemView.isFocusable = true
                    itemView.setOnClickListener { onEdit(routine) }
                }
            }
        }
    }

    private companion object {
        private const val REQUEST_LOCATION = 4201
        private const val MENU_RUN_NOW = 0
        private const val MENU_EDIT = 1
        private const val MENU_DELETE = 2
        private const val DAY_MS = 86_400_000L
    }
}
