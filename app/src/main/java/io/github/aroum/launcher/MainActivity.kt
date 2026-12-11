package io.github.aroum.launcher

import io.github.aroum.android.common.BackupStreams
import io.github.aroum.android.common.FileDigests
import io.github.aroum.android.common.FileImports
import io.github.aroum.android.common.SfntFonts
import io.github.aroum.android.common.ThemeJson.Variant
import io.github.aroum.android.common.ThemeSelection
import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.provider.CalendarContract
import java.time.Instant
import android.app.Activity
import android.content.res.ColorStateList
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.res.Configuration
import android.graphics.Typeface
import android.util.Base64
import android.widget.ScrollView
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.AlarmClock
import android.provider.Settings
import android.text.TextWatcher
import android.text.Editable
import android.text.format.DateFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import android.os.Handler
import android.os.Looper
import android.text.method.LinkMovementMethod
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import org.json.JSONObject
import java.util.Date
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private enum class Page { HOME, APPS, SETTINGS, NOTE }

    private val launcher by lazy { requireNotNull(getSystemService(LauncherApps::class.java)) }
    private val preferences by lazy { getSharedPreferences("launcher", MODE_PRIVATE) }
    private val weatherWorker = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS, java.util.concurrent.LinkedBlockingQueue(),
    )
    private var queuedCitySearch: Runnable? = null
    private val weatherCache by lazy { getSharedPreferences("weather_cache", MODE_PRIVATE) }
    private var homeWeather: TextView? = null
    private var weatherLoading = false
    private var lastAttempt: Triple<Pair<City, WeatherProvider>, Long, Boolean>? = null
    private var started = false
    @Volatile private var citySearchId = 0
    private var weatherCacheLoaded = false
    private var cachedWeather: CurrentWeather? = null
    private var cachedCityRaw: String? = null
    private var cachedCity: City? = null
    private val city: City? get() {
        val raw = preferences.getString("weather_city", null)
        if (raw == cachedCityRaw) return cachedCity
        cachedCityRaw = raw
        cachedCity = raw?.let { runCatching { City.read(JSONObject(it)) }.getOrNull() }
        return cachedCity
    }
    private val noteFile by lazy { AtomicFile(File(filesDir, "note.md")) }
    private val ui = Handler(Looper.getMainLooper())
    private var noteText = ""
    private var noteLoaded = false
    private var noteDirty = false
    private var pendingNoteEdit: Editable? = null
    private var restoring = false
    private var notePreview = false
    private var noteCursor = 0
    private val saveNote = Runnable { persistNote() }
    private val fontsDir by lazy { File(filesDir, "fonts") }
    private val worker = BackgroundWork()

    private lateinit var screen: LinearLayout
    private var page = Page.HOME
    private var apps = emptyList<LauncherActivityInfo>()
    private var refreshResults: (() -> Unit)? = null
    private class DrawerEntry(
        val app: LauncherActivityInfo,
        val appName: String,
        val normalizedName: String,
        val nameTokens: List<String>,
        val normalizedLabel: String,
        val labelTokens: List<String>,
        val appGroup: String?,
        val launchCount: Int,
        val displayWithGroup: CharSequence,
    )

    private var drawerSnapshot = emptyList<DrawerEntry>()
    private var drawerSnapshotByFrequency = emptyList<DrawerEntry>()
    private var drawerSnapshotDirty = true
    private var cachedNoteRender: Triple<String, Int, CharSequence>? = null
    private var activeNoteView: TextView? = null
    private var calendarView: TextView? = null
    private var observingCalendar = false
    private var calendarRead = false
    private var calendarRefreshPending = false
    private var dayEvents = emptyList<CalendarEntry>()
    private val canReadCalendar get() = checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
    private val selectedCalendars get() = preferences.getStringSet("calendars", null)
    private var calendarLoadFailed = false
    private val weatherProvider get() = WeatherProvider.entries[
        preferences.getInt("weather_provider", 0).coerceIn(WeatherProvider.entries.indices)
    ]
    private val weatherInterval get() = preferences.getInt("weather_minutes", DEFAULT_WEATHER_MINUTES) * 60_000L
    private val calendarObserver = object : ContentObserver(ui) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val collection = uri?.pathSegments?.firstOrNull()
            if (collection != "events" && collection != "instances") invalidateCalendarIds()
            refreshCalendar()
        }
    }
    private val refreshAtEventEnd = Runnable { refreshCalendar() }
    private var clock: TextView? = null
    private var date: TextView? = null
    private var homeNoteScroll: ScrollView? = null
    private var pinMoving = false
    private var homeReturnStarted: Long? = null
    private var appLaunchStarted: Long? = null

    private fun timingStart(): Long? =
        if (enabled("debug_performance")) android.os.SystemClock.elapsedRealtime() else null

    private fun recordTiming(stage: String, start: Long?) {
        if (start == null || !enabled("debug_performance")) return
        val elapsed = android.os.SystemClock.elapsedRealtime() - start
        if (performanceTimings.size == 100) performanceTimings.removeFirst()
        performanceTimings.addLast("$stage: $elapsed ms")
    }

    private var appliedWindowBackground: Int? = null
    private var downInNoteScroll = false
    private var downNoteScrollY = 0
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var activeGroup: String? = null
    private val hidden get() = preferences.getStringSet("hidden", emptySet()).orEmpty()
    private val collator by lazy { java.text.Collator.getInstance() }
    private val groups: List<String> get() {
        val all = preferences.getStringSet("groups", emptySet()).orEmpty()
        val saved = decodeGroupOrder(preferences.getString("group_order", "").orEmpty(), all).filter { it in all }.distinct()
        return saved + (all - saved.toSet()).sorted()
    }
    private fun name(app: LauncherActivityInfo) = preferences.getString("alias:${key(app)}", null) ?: app.label.toString()
    private var palette = CustomTheme.builtIn(true)
    private val themeTextColor get() = palette.color("text")
    private var customTypeface: Typeface? = null
    private val selectedTypeface: Typeface get() = when (activeFontId()) {
        "mono" -> Typeface.MONOSPACE
        "system" -> Typeface.DEFAULT
        else -> customTypeface ?: Typeface.DEFAULT
    }
    private val maxPins get() = preferences.getInt("max_pins", DEFAULT_MAX_PINS).coerceIn(MAX_PINS_RANGE)
    private val pins get() = preferences.getString("pins", "").orEmpty().split('|').filter { it.isNotEmpty() }
    private var appCallbackRegistered = false
    private var appIndexDirty = true
    private var appVisualsChanged = false
    private var appIconGeneration = 0

    private val changes = object : LauncherApps.Callback() {
        override fun onPackageAdded(name: String, user: android.os.UserHandle) = packagesChanged(listOf(name), user)
        override fun onPackageRemoved(name: String, user: android.os.UserHandle) = packagesChanged(listOf(name), user)
        override fun onPackageChanged(name: String, user: android.os.UserHandle) = packagesChanged(listOf(name), user)
        override fun onPackagesAvailable(names: Array<String>, user: android.os.UserHandle, replacing: Boolean) =
            packagesChanged(names.asList(), user)
        override fun onPackagesUnavailable(names: Array<String>, user: android.os.UserHandle, replacing: Boolean) =
            packagesChanged(names.asList(), user)
    }

    private fun packagesChanged(names: List<String>, user: android.os.UserHandle) {
        if (user != Process.myUserHandle()) return
        appIconGeneration++
        for (id in icons.snapshot().keys) if (id.substringBefore('/') in names) icons.remove(id)
        pendingIconViews.keys.removeAll { it.substringBefore('/') in names }
        deferredIconViews.entries.removeAll { it.value.componentName.packageName in names }
        appVisualsChanged = true
        appIndexDirty = true
        if (started) indexApps()
    }
    private val timeChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_TIMEZONE_CHANGED) invalidateClockFormats()
            updateClock()
            updateWeather()
            if (intent.action != Intent.ACTION_TIME_TICK) refreshCalendar()
        }
    }

    override fun onCreate(state: Bundle?) {
        CrashReporter.install(this)
        super.onCreate(state)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        setContentView(R.layout.screen)
        screen = findViewById(R.id.screen)
        ViewCompat.setOnApplyWindowInsetsListener(screen) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            val gutter = dimension(R.dimen.screen_gutter)
            val spacing = dimension(R.dimen.screen_spacing)
            view.setPadding(bars.left + gutter, bars.top + spacing, bars.right + gutter, bars.bottom + spacing)
            insets
        }
        ViewCompat.requestApplyInsets(screen)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                ::returnHome,
            )
        }
        if (state?.getBoolean("settings_open") == true) {
            section = Section.values().firstOrNull { it.name == state.getString("settings_section") }
            show(Page.SETTINGS)
        } else show(Page.HOME)
        worker.submit(PRIORITY_LOW) { CrashReporter.recoverSystemExit(this) }
        noteWorker.execute {
            val loaded = runCatching {
                val pending = preferences.getString(PENDING_RESTORE_NOTE, null)
                if (pending == null) readNote() else {
                    runCatching { persistNoteFile(pending) }
                    pending
                }
            }
            documentUi {
                loadActiveFontAsync()
                loaded.onSuccess {
                    noteText = it
                    noteLoaded = true
                    if (page == Page.HOME || page == Page.NOTE) show(page)
                }.onFailure { toast(R.string.note_error) }
            }
        }
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putBoolean("settings_open", page == Page.SETTINGS)
        state.putString("settings_section", section?.name)
    }

    override fun onPostResume() {
        super.onPostResume()
        val homeStarted = homeReturnStarted ?: timingStart()
        homeReturnStarted = null
        if (page == Page.HOME && homeStarted != null && screen.isHardwareAccelerated) {
            screen.viewTreeObserver.registerFrameCommitCallback {
                recordTiming("Home to frame submitted", homeStarted)
            }
            screen.invalidate()
        }
        val held = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_HOME) == true
        } else {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.resolveActivity(homeIntent, 0)?.activityInfo?.packageName == packageName
        }
        if (!held && !preferences.getBoolean("home_offer_seen", false)) {
            dialogBuilder().setMessage(R.string.home_offer)
                .setPositiveButton(R.string.home_role) { _, _ -> requestHomeRole() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            preferences.edit().putBoolean("home_offer_seen", true).apply()
        }
    }

    private fun requestHomeRole() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val role = getSystemService(RoleManager::class.java)
            if (role != null && role.isRoleAvailable(RoleManager.ROLE_HOME) && !role.isRoleHeld(RoleManager.ROLE_HOME)) {
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(role.createRequestRoleIntent(RoleManager.ROLE_HOME), 21)
                    return
                } catch (_: android.content.ActivityNotFoundException) {
                    // Some system images only expose the default-app settings.
                }
            }
        }
        open(Intent(Settings.ACTION_HOME_SETTINGS))
    }

    override fun onStart() {
        homeReturnStarted = timingStart()
        invalidateClockFormats()
        super.onStart()
        started = true
        if (!appCallbackRegistered) {
            launcher.registerCallback(changes, ui)
            appCallbackRegistered = true
        }
        registerReceiver(timeChanges, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
        })
        if (appIndexDirty) indexApps()
        updateClock()
        updateWeather()
        if (page == Page.HOME && enabled("show_calendar", canReadCalendar)) observeCalendar()
        else unobserveCalendar()
    }

    override fun onPause() {
        recordTiming("App launch to irbit pause", appLaunchStarted)
        appLaunchStarted = null
        super.onPause()
    }

    override fun onStop() {
        persistNote()
        started = false
        citySearchId++
        queuedCitySearch?.let(weatherWorker::remove)
        queuedCitySearch = null
        ui.removeCallbacks(refreshAtEventEnd)
        unobserveCalendar()
        ui.removeCallbacks(indexRunnable)
        unregisterReceiver(timeChanges)
        super.onStop()
    }

    override fun onDestroy() {
        if (appCallbackRegistered) launcher.unregisterCallback(changes)
        restoreDialog?.dismiss()
        persistNote()
        weatherWorker.shutdownNow()
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (homeReturnStarted == null) homeReturnStarted = timingStart()
        show(Page.HOME)
    }

    // Android 13 and newer dispatch Back through OnBackInvokedDispatcher.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Legacy Back callback for Android 10–12")
    override fun onBackPressed() {
        returnHome()
    }

    private fun returnHome() {
        if (page == Page.HOME && pinMoving) {
            pinMoving = false
            show(Page.HOME)
        } else if (page == Page.SETTINGS && section != null) openSection(null)
        else if (page != Page.HOME) show(Page.HOME)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (restoring) return true
        if (page == Page.HOME && !pinMoving && event.pointerCount == 1) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                downX = event.x
                downY = event.y
                downAt = event.eventTime
                val scroll = homeNoteScroll
                downInNoteScroll = scroll != null && scroll.visibility == View.VISIBLE && isPointInside(scroll, downX, downY)
                downNoteScrollY = scroll?.scrollY ?: 0
            }
            if (event.actionMasked == MotionEvent.ACTION_UP && event.eventTime - downAt <= 650) {
                val dx = event.x - downX
                val dy = event.y - downY
                val scroll = homeNoteScroll
                val noteScrolled = downInNoteScroll && scroll != null && (
                    scroll.scrollY != downNoteScrollY ||
                        (dy < 0 && scroll.canScrollVertically(1)) ||
                        (dy > 0 && scroll.canScrollVertically(-1))
                    )
                val action = when {
                    -dy > dp(64) && -dy > kotlin.math.abs(dx) && !noteScrolled -> verticalSwipeAction("gesture_up", GESTURE_APPS)
                    dy > dp(64) && dy > kotlin.math.abs(dx) && !noteScrolled -> verticalSwipeAction("gesture_down", GESTURE_NOTIFICATIONS)
                    dx > dp(64) && dx > kotlin.math.abs(dy) && downX > dp(24) -> preferences.getInt("gesture_right", GESTURE_NOTE)
                    -dx > dp(64) && -dx > kotlin.math.abs(dy) && downX < screen.width - dp(24) -> preferences.getInt("gesture_left", GESTURE_NONE)
                    else -> null
                }
                if (action != null && action != GESTURE_NONE) {
                    val cancel = MotionEvent.obtain(event)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    performGesture(action)
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun verticalSwipeAction(key: String, defaultAction: Int): Int {
        val action = preferences.getInt(key, defaultAction)
        return when {
            action != GESTURE_SPLIT_SHADE -> action
            downX < screen.width / 2f -> GESTURE_NOTIFICATIONS
            else -> GESTURE_QUICK_SETTINGS
        }
    }

    private fun show(destination: Page) {
        if (restoring && destination == Page.NOTE) return
        val opening = destination != page
        val homeBuildStarted = if (destination == Page.HOME) timingStart() else null
        if (page == Page.NOTE) persistNote()
        if (destination != Page.APPS) {
            getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(screen.windowToken, 0)
        }
        ui.removeCallbacks(refreshAtEventEnd)
        if (destination != Page.HOME) unobserveCalendar()
        if (destination != Page.SETTINGS) section = null
        if (destination != Page.HOME) pinMoving = false
        page = destination
        refreshResults = null
        activeNoteView = null
        clock = null
        date = null
        homeNoteScroll = null
        homeWeather = null
        calendarView = null
        screen.removeAllViews()
        screen.setOnLongClickListener(null)
        screen.isLongClickable = false
        val nextKey = paletteCacheKey()
        if (nextKey != cachedPaletteKey) {
            palette = resolvePalette()
            material = MaterialPalette(palette)
            cachedPaletteKey = nextKey
            drawerSnapshotDirty = true
        }
        val background = palette.color("background")
        val opacity = preferences.getInt("wallpaper_opacity", 75).coerceIn(0, 100) * 255 / 100
        val showWallpaper = enabled("wallpaper") && opacity < 255
        val wallpaperFlag = android.view.WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER
        if (showWallpaper) window.addFlags(wallpaperFlag) else window.clearFlags(wallpaperFlag)
        val windowColor = if (showWallpaper) (background and 0xffffff) or (opacity shl 24) else background
        if (appliedWindowBackground != windowColor) {
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(windowColor))
            appliedWindowBackground = windowColor
        }
        @Suppress("DEPRECATION")
        if (android.os.Build.VERSION.SDK_INT < 35) window.navigationBarColor = material.surface
        WindowCompat.getInsetsController(window, screen).apply {
            isAppearanceLightStatusBars = !palette.dark
            isAppearanceLightNavigationBars = !palette.dark
        }
        val hideStatus = android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN
        if (destination == Page.HOME && !enabled("show_status", true)) window.addFlags(hideStatus)
        else window.clearFlags(hideStatus)
        WindowCompat.getInsetsController(window, window.decorView).let { controller ->
            if (destination == Page.HOME && !enabled("show_status", true)) {
                controller.hide(WindowInsetsCompat.Type.statusBars())
            } else {
                controller.show(WindowInsetsCompat.Type.statusBars())
            }

            val isLight = !palette.dark
            controller.isAppearanceLightStatusBars = isLight
            controller.isAppearanceLightNavigationBars = isLight
        }
        when (page) {
            Page.HOME -> home()
            Page.APPS -> drawer()
            Page.SETTINGS -> settings()
            Page.NOTE -> noteEditor()
        }
        recordTiming("Build Home views", homeBuildStarted)
        if (opening && page != Page.HOME && !showWallpaper && enabled("animations", true) &&
            android.animation.ValueAnimator.areAnimatorsEnabled()
        ) {
            animateOpening(page)
        }
    }

    private fun animateOpening(destination: Page) {
        val horizontal = if (destination == Page.NOTE) -dp(24).toFloat() else 0f
        val vertical = when (destination) {
            Page.APPS -> dp(32).toFloat()
            Page.SETTINGS -> dp(12).toFloat()
            else -> 0f
        }
        val easing = android.view.animation.DecelerateInterpolator()
        for (index in 0 until screen.childCount) {
            screen.getChildAt(index).apply {
                alpha = 0.45f
                translationX = horizontal
                translationY = vertical
                animate().alpha(1f).translationX(0f).translationY(0f)
                    .setDuration(220).setInterpolator(easing).start()
            }
        }
    }

    private fun divider(container: LinearLayout) {
        container.addView(View(this).apply { setBackgroundColor(palette.color("divider")) },
            LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(3); bottomMargin = dp(3) })
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun home() {
        screen.setOnLongClickListener {
            performGesture(preferences.getInt("gesture_hold", GESTURE_SETTINGS))
            true
        }
        clock = label("", moduleSize("font_size_clock", 32)).apply {
            minHeight = 0
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setOnClickListener { openClock() }
        }
        date = label("", moduleSize("font_size_date", 18)).apply {
            minHeight = 0
            setOnClickListener { openCalendar() }
        }
        val showClock = enabled("show_clock", true)
        val showDate = enabled("show_date", true)
        val weatherCity = city?.takeIf { enabled("show_weather", true) }
        val showWeather = weatherCity != null
        val combineDateTime = showClock && showDate && enabled("combine_date_time")
        if (showClock || showWeather) {
            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (combineDateTime) {
                val dateTime = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(clock, LinearLayout.LayoutParams(-1, -2))
                    addView(date, LinearLayout.LayoutParams(-1, -2))
                }
                headerRow.addView(dateTime, LinearLayout.LayoutParams(0, -2, 1f))
            } else if (showClock) {
                headerRow.addView(clock, LinearLayout.LayoutParams(-2, -2))
            }
            if (weatherCity != null) {
                homeWeather = label(weatherText(), moduleSize("font_size_weather", 32)).apply {
                    contentDescription = weatherText(useIcon = false)
                    minHeight = 0
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    if (showClock) {
                        gravity = Gravity.END or Gravity.CENTER_VERTICAL
                        setPadding(dp(12), 0, 0, 0)
                    }
                    setOnClickListener {
                        open(Intent(Intent.ACTION_VIEW, Uri.parse(weatherProvider.forecastUrl(weatherCity))))
                    }
                }
                headerRow.addView(
                    homeWeather,
                    if (showClock) LinearLayout.LayoutParams(0, -2, 1f) else LinearLayout.LayoutParams(-1, -2),
                )
                updateWeather()
            }
            screen.addView(headerRow)
            divider(screen)
        }
        if (showDate && !combineDateTime) {
            screen.addView(date)
        }
        updateClock()
        if (enabled("show_calendar", canReadCalendar)) {
            calendarView = label("", moduleSize("font_size_calendar", 18)).apply {
                maxLines = 10
                ellipsize = android.text.TextUtils.TruncateAt.END
                setOnClickListener { if (canReadCalendar) openCalendar() else openSection(Section.HOME) }
            }
            screen.addView(calendarView)
            drawCalendar()
            observeCalendar()
        } else {
            unobserveCalendar()
        }
        var preview: TextView? = null
        var previewScroll: ScrollView? = null
        if (noteLoaded && enabled("show_note", true)) {
            divider(screen)
            if (noteText.isBlank()) {
                action(getString(R.string.note_edit), moduleSize("font_size_note", 18)) { show(Page.NOTE) }
            } else {
                preview = noteView(moduleSize("font_size_note", 18)).apply {
                    minHeight = 0
                    setOnLongClickListener { show(Page.NOTE); true }
                }
                previewScroll = styledScrollView(preview).also {
                    homeNoteScroll = it
                    screen.addView(it, LinearLayout.LayoutParams(-1, -2))
                }
            }
        }
        val largeText = resources.configuration.fontScale >= 1.5f
        if (!largeText) screen.addView(Space(this), LinearLayout.LayoutParams(1, 0, 1f))
        val pinnedApps = pins.mapNotNull { id -> apps.firstOrNull { key(it) == id } }.take(maxPins)
        val pinColumns = preferences.getInt("pin_columns", 1).coerceIn(1, 4)
        if (pinnedApps.isNotEmpty()) divider(screen)
        val pinSize = moduleSize("font_size_pins", 18)
        val pinCells = mutableListOf<Pair<String, View>>()
        fun attachPinBehavior(cell: View, app: LauncherActivityInfo) {
            val appId = key(app)
            pinCells += appId to cell
            if (!pinMoving) {
                cell.setOnClickListener { launch(app) }
                cell.setOnLongClickListener { appMenu(app); true }
                return
            }
            cell.background = material.shape(material.surfaceBar, dimension(R.dimen.field_radius).toFloat())
            var startX = 0f
            var startY = 0f
            cell.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = event.rawX
                        startY = event.rawY
                        view.alpha = 0.65f
                        view.scaleX = 1.04f
                        view.scaleY = 1.04f
                        view.elevation = dp(6).toFloat()
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        view.translationX = event.rawX - startX
                        view.translationY = event.rawY - startY
                        for ((otherId, otherView) in pinCells) {
                            if (otherId == appId) continue
                            otherView.alpha = if (isPointInside(otherView, event.rawX, event.rawY)) 0.4f else 1f
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val target = if (event.actionMasked == MotionEvent.ACTION_UP) {
                            pinCells.firstOrNull { (otherId, otherView) ->
                                otherId != appId && isPointInside(otherView, event.rawX, event.rawY)
                            }?.first
                        } else null
                        if (target != null) {
                            val updated = pins.toMutableList()
                            val from = updated.indexOf(appId)
                            val to = updated.indexOf(target)
                            if (from >= 0 && to >= 0) {
                                updated.removeAt(from)
                                updated.add(to, appId)
                                preferences.edit().putString("pins", updated.joinToString("|")).apply()
                                show(Page.HOME)
                            }
                        } else {
                            view.translationX = 0f
                            view.translationY = 0f
                            view.alpha = 1f
                            view.scaleX = 1f
                            view.scaleY = 1f
                            view.elevation = 0f
                            pinCells.forEach { (_, v) -> v.alpha = 1f }
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        if (pinColumns == 1) {
            pinnedApps.forEach { app ->
                val cell = action(name(app), pinSize) { launch(app) }.apply {
                    if (pinMoving) setPadding(dp(12), dp(4), dp(12), dp(4))
                    bindIcon(this, app)
                }
                attachPinBehavior(cell, app)
            }
        } else {
            pinnedApps.chunked(pinColumns).forEach { rowApps ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                rowApps.forEach { app ->
                    val cell = label(name(app), pinSize).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(if (pinMoving) dp(8) else 0, 0, dp(8), 0)
                        bindIcon(this, app)
                    }
                    attachPinBehavior(cell, app)
                    row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply {
                        if (pinMoving) {
                            marginEnd = dp(4)
                            bottomMargin = dp(4)
                        }
                    })
                }
                repeat(pinColumns - rowApps.size) {
                    row.addView(Space(this), LinearLayout.LayoutParams(0, 0, 1f))
                }
                screen.addView(row)
            }
        }
        if (pinMoving && pinnedApps.isNotEmpty()) {
            screen.addView(label(getString(R.string.done), pinSize).apply {
                gravity = Gravity.CENTER
                setTextColor(material.primary)
                background = material.ripple(material.surfaceBar, dimension(R.dimen.field_radius).toFloat())
                setOnClickListener {
                    pinMoving = false
                    show(Page.HOME)
                }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        if (!largeText) {
            val calendar = calendarView
            val note = preview
            val noteScroll = previewScroll
            screen.post {
                if (page == Page.HOME && (noteScroll?.parent === screen || calendar?.parent === screen || fixedOverflow())) {
                    val space = screen.height - screen.paddingTop - screen.paddingBottom
                    val children = (0 until screen.childCount).map(screen::getChildAt)
                    val fixed = children.filter { it !is Space && it !== noteScroll && it !== calendar }.sumOf { it.measuredHeight }
                    if (fixed > space * 85 / 100) {
                        wrapHomeInScroll(preview, previewScroll)
                        return@post
                    }
                    val calendarLines = if (calendar != null) {
                        val available = (space - fixed).coerceAtLeast(0) / calendar.lineHeight.coerceAtLeast(1)
                        val lines = available.coerceIn(1, 10)
                        calendar.maxLines = lines
                        if (dayEvents.size > lines) drawCalendar(lines)
                        val usedLines = minOf(lines, calendar.lineCount.coerceAtLeast(1))
                        usedLines * calendar.lineHeight
                    } else 0
                    val noteCapacity = (space - fixed - calendarLines).coerceAtLeast(0)
                    if (note != null && noteScroll != null) {
                        val maxHeight = minOf(desiredNoteHeight(note), noteCapacity)
                        if (maxHeight <= 0) {
                            noteScroll.visibility = View.GONE
                        } else if (note.measuredHeight > maxHeight) {
                            noteScroll.layoutParams = (noteScroll.layoutParams as LinearLayout.LayoutParams).apply {
                                height = maxHeight
                            }
                        }
                    }
                }
            }
        } else {
            wrapHomeInScroll(preview, previewScroll)
        }
    }

    private fun fixedOverflow(): Boolean {
        val space = screen.height - screen.paddingTop - screen.paddingBottom
        val children = (0 until screen.childCount).map(screen::getChildAt)
        return children.filter { it !is Space }.sumOf { it.measuredHeight } > space
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun wrapHomeInScroll(preview: TextView?, previewScroll: ScrollView?) {
        if (screen.childCount == 1 && screen.getChildAt(0) is ScrollView) return
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setOnLongClickListener {
                performGesture(preferences.getInt("gesture_hold", GESTURE_SETTINGS))
                true
            }
        }
        while (screen.childCount > 0) {
            val child = screen.getChildAt(0)
            screen.removeViewAt(0)
            if (child !is Space) content.addView(child)
        }
        if (preview != null && previewScroll != null) {
            previewScroll.setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
                    val scrollable = view.canScrollVertically(1) || view.canScrollVertically(-1)
                    view.parent?.requestDisallowInterceptTouchEvent(scrollable)
                }
                false
            }
            previewScroll.post {
                if (page == Page.HOME && previewScroll.isAttachedToWindow) {
                    val maxHeight = desiredNoteHeight(preview)
                    if (preview.measuredHeight > maxHeight) {
                        previewScroll.layoutParams = (previewScroll.layoutParams as LinearLayout.LayoutParams).apply {
                            height = maxHeight
                        }
                    }
                }
            }
        }
        screen.addView(ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        })
    }

    private fun desiredNoteHeight(note: TextView): Int {
        val desiredLines = preferences.getInt("note_lines", 4)
        return note.layout?.let { layout ->
            if (layout.lineCount <= desiredLines) note.measuredHeight
            else layout.getLineBottom(desiredLines - 1) + note.compoundPaddingTop + note.compoundPaddingBottom
        } ?: (desiredLines * note.lineHeight.coerceAtLeast(1))
    }

    private fun isPointInside(view: View, x: Float, y: Float): Boolean {
        val location = IntArray(2)
        view.getLocationInWindow(location)
        return x >= location[0] && x <= location[0] + view.width &&
            y >= location[1] && y <= location[1] + view.height
    }

    private fun styledScrollView(child: View) = ScrollView(this).apply {
        configureScrollbar(this)
        addView(child, FrameLayout.LayoutParams(-1, -2))
    }

    private fun configureScrollbar(view: View) {
        view.isVerticalScrollBarEnabled = true
        view.scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
        view.scrollBarSize = dp(3)
        view.isScrollbarFadingEnabled = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            view.setVerticalScrollbarThumbDrawable(
                material.shape(
                    androidx.core.graphics.ColorUtils.setAlphaComponent(palette.color("secondaryText"), 128),
                    dp(2).toFloat(),
                ),
            )
        }
    }

    private fun noteView(size: Int = moduleSize("font_size_note", 18)): TextView = label("", size).apply {
        val checkboxColor = palette.color("checkbox")
        activeNoteView = this
        fun renderNote(): CharSequence {
            val cached = cachedNoteRender
            if (cached != null && cached.first == noteText && cached.second == checkboxColor) return cached.third
            return markdown(noteText, { offset ->
                changeNote(toggleTask(noteText, offset))
                activeNoteView?.text = renderNote()
            }, { address ->
                open(Intent(Intent.ACTION_VIEW, Uri.parse(address.trim()).normalizeScheme()))
            }, checkboxColor).also { cachedNoteRender = Triple(noteText, checkboxColor, it) }
        }
        text = renderNote()
        movementMethod = LinkMovementMethod.getInstance()
        setLinkTextColor(palette.color("link"))
    }

    private fun noteEditor() {
        if (!noteLoaded) {
            action(getString(R.string.note_unavailable)) { show(Page.HOME) }
            return
        }
        if (notePreview) {
            action(getString(R.string.note_edit), moduleSize("font_size_editor", 18)) {
                notePreview = false
                show(Page.NOTE)
            }
            screen.addView(styledScrollView(noteView(moduleSize("font_size_editor", 18))), LinearLayout.LayoutParams(-1, 0, 1f))
            return
        }
        val editorSize = moduleSize("font_size_editor", 18)
        val field = styledField().apply {
            gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            textSize = editorSize.toFloat()
            setTextColor(themeTextColor)
            setHintTextColor(palette.color("secondaryText"))
            typeface = selectedTypeface
            hint = getString(R.string.note_edit)
            configureScrollbar(this)
            setText(noteText)
            text?.let(::highlightEditor)
            setSelection(noteCursor.coerceIn(0, length()))
            var noteBytes = utf8ByteLength(noteText)
            var replacementBytes = noteBytes
            filters = arrayOf(android.text.InputFilter { source, start, end, dest, from, to ->
                replacementBytes = utf8BytesAfterEdit(noteBytes, dest, from, to, source, start, end)
                if (replacementBytes > NOTE_LIMIT) {
                    replacementBytes = noteBytes
                    toast(R.string.note_limit)
                    dest.subSequence(from, to)
                } else null
            })
            var highlightTask: Runnable? = null
            var dirtyMin = Int.MAX_VALUE
            var dirtyMax = 0
            var fenceChanged = false
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {
                    if (!fenceChanged && text != null) fenceChanged = touchesEditorFence(text, start, start + count)
                }
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
                    if (!fenceChanged && text != null) fenceChanged = touchesEditorFence(text, start, start + count)
                    dirtyMin = minOf(dirtyMin, start)
                    if (start < dirtyMax) dirtyMax += count - before
                    dirtyMax = maxOf(dirtyMax, start + count)
                }
                override fun afterTextChanged(text: Editable?) {
                    val editable = text ?: return
                    noteBytes = replacementBytes
                    pendingNoteEdit = editable
                    scheduleNoteSave()
                    highlightTask?.let(::removeCallbacks)
                    if (editable.length <= 2048) {
                        highlightEditorRange(editable, dirtyMin, dirtyMax, fenceChanged)
                        fenceChanged = false
                        dirtyMin = Int.MAX_VALUE
                        dirtyMax = 0
                    } else {
                        highlightTask = Runnable {
                            if (isAttachedToWindow) {
                                highlightEditorRange(editable, dirtyMin, dirtyMax, fenceChanged)
                                fenceChanged = false
                                dirtyMin = Int.MAX_VALUE
                                dirtyMax = 0
                            }
                        }.also { postDelayed(it, 200) }
                    }
                }
            })
        }
        fun applyEdit(edit: NoteEdit) {
            val editable = field.editableText
            if (editable != null) editable.replace(0, editable.length, edit.text) else field.setText(edit.text)
            field.setSelection(
                edit.selectionStart.coerceIn(0, field.length()),
                edit.selectionEnd.coerceIn(0, field.length()),
            )
            field.requestFocus()
        }
        val toolbarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun formatButton(icon: Int, description: Int, onClick: () -> Unit) {
            toolbarRow.addView(android.widget.ImageButton(this).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(material.onSurface)
                background = material.ripple(android.graphics.Color.TRANSPARENT, dp(20).toFloat())
                contentDescription = getString(description)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setOnClickListener { onClick() }
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        formatButton(R.drawable.note_checkbox, R.string.note_format_checkbox) {
            applyEdit(toggleCheckbox(field.text?.toString().orEmpty(), field.selectionStart, field.selectionEnd))
        }
        formatButton(R.drawable.note_bullet, R.string.note_format_bullet) {
            applyEdit(toggleBullet(field.text?.toString().orEmpty(), field.selectionStart, field.selectionEnd))
        }
        formatButton(R.drawable.note_bold, R.string.note_format_bold) {
            applyEdit(toggleInlineFormat(field.text?.toString().orEmpty(), field.selectionStart, field.selectionEnd, "**"))
        }
        formatButton(R.drawable.note_italic, R.string.note_format_italic) {
            applyEdit(toggleInlineFormat(field.text?.toString().orEmpty(), field.selectionStart, field.selectionEnd, "*"))
        }
        formatButton(R.drawable.note_underline, R.string.note_format_underline) {
            applyEdit(toggleInlineFormat(field.text?.toString().orEmpty(), field.selectionStart, field.selectionEnd, "<u>", "</u>"))
        }
        formatButton(R.drawable.note_strikethrough, R.string.note_format_strikethrough) {
            applyEdit(toggleInlineFormat(field.text?.toString().orEmpty(), field.selectionStart, field.selectionEnd, "~~"))
        }
        formatButton(R.drawable.note_link, R.string.note_format_link) {
            showLinkDialog(field, ::applyEdit)
        }
        formatButton(R.drawable.note_heading, R.string.note_format_heading) {
            applyEdit(cycleHeading(field.text?.toString().orEmpty(), field.selectionStart, field.selectionEnd))
        }
        val toolbar = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            background = material.shape(material.surfaceBar, dimension(R.dimen.field_radius).toFloat())
            clipToOutline = true
            setPadding(dp(4), dp(2), dp(4), dp(2))
            addView(toolbarRow)
        }
        action(getString(R.string.note_preview)) {
            noteCursor = field.selectionStart
            notePreview = true
            persistNote()
            show(Page.NOTE)
        }
        screen.addView(field, LinearLayout.LayoutParams(-1, 0, 1f))
        screen.addView(toolbar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun showLinkDialog(field: TextInputEditText, applyEdit: (NoteEdit) -> Unit) {
        val rawStart = field.selectionStart.coerceAtLeast(0)
        val rawEnd = field.selectionEnd.coerceAtLeast(0)
        val start = minOf(rawStart, rawEnd).coerceIn(0, field.length())
        val end = maxOf(rawStart, rawEnd).coerceIn(0, field.length())
        val selected = field.text?.substring(start, end).orEmpty()
        val selectedIsUrl = selected.startsWith("http://", ignoreCase = true) ||
            selected.startsWith("https://", ignoreCase = true)
        fun dialogInput(hintRes: Int, initial: String, type: Int): Pair<TextInputLayout, TextInputEditText> {
            val edit = themedEditText().apply {
                setSingleLine()
                minHeight = dimension(R.dimen.settings_row_height)
                setTextColor(material.onSurface)
                inputType = type
                setText(initial)
                setSelection(length())
            }
            val layout = TextInputLayout(material.context(this)).apply {
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                typeface = selectedTypeface
                hint = getString(hintRes)
                val states = arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf())
                val colors = ColorStateList(states, intArrayOf(material.primary, material.onSurfaceVariant))
                setBoxStrokeColorStateList(colors)
                defaultHintTextColor = colors
                hintTextColor = colors
                addView(edit, LinearLayout.LayoutParams(-1, -2))
            }
            return layout to edit
        }
        val (labelLayout, labelEdit) = dialogInput(
            R.string.note_link_text,
            if (selectedIsUrl) "" else selected,
            android.text.InputType.TYPE_CLASS_TEXT,
        )
        val (urlLayout, urlEdit) = dialogInput(
            R.string.note_link_url,
            if (selectedIsUrl) selected else "",
            android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI,
        )
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dimension(R.dimen.screen_gutter), dp(4), dimension(R.dimen.screen_gutter), 0)
            addView(labelLayout, LinearLayout.LayoutParams(-1, -2))
            addView(urlLayout, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        val linkDialog = dialogBuilder().setTitle(R.string.note_format_link).setView(panel)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val url = urlEdit.text?.toString().orEmpty().trim()
                if (url.isNotEmpty()) {
                    applyEdit(insertLink(field.text?.toString().orEmpty(), start, end,
                        labelEdit.text?.toString().orEmpty(), url))
                } else {
                    field.requestFocus()
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> field.requestFocus() }
            .create()
        linkDialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        linkDialog.show()
        val target = if (selected.isNotEmpty() && !selectedIsUrl) urlEdit else labelEdit
        target.requestFocus()
        target.post {
            if (target.isAttachedToWindow) {
                getSystemService(InputMethodManager::class.java)?.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun changeNote(value: String) {
        if (noteText == value) return
        noteText = value
        scheduleNoteSave()
    }

    private fun scheduleNoteSave() {
        cachedNoteRender = null
        noteDirty = true
        ui.removeCallbacks(saveNote)
        ui.postDelayed(saveNote, 350)
    }

    private fun persistNote() {
        ui.removeCallbacks(saveNote)
        if (!noteDirty) return
        noteDirty = false
        pendingNoteEdit?.let { noteText = it.toString() }
        pendingNoteEdit = null
        val value = noteText
        noteWorker.execute {
            try {
                persistNoteFile(value)
            } catch (_: Exception) {
                documentUi {
                    if (value == noteText) noteDirty = true
                    toast(R.string.note_error)
                }
            }
        }
    }

    private fun persistNoteFile(value: String) {
        val pending = preferences.getString(PENDING_RESTORE_NOTE, null)
        if (pending != null && pending != value) {
            check(preferences.edit().putString(PENDING_RESTORE_NOTE, value).commit())
        }
        writeNote(value)
        if (pending != null) preferences.edit().remove(PENDING_RESTORE_NOTE).commit()
    }

    private fun writeNote(value: String) {
        val output = noteFile.startWrite()
        try {
            output.write(value.toByteArray())
            noteFile.finishWrite(output)
        } catch (failure: Exception) {
            noteFile.failWrite(output)
            throw failure
        }
    }

    private fun readNote(): String = try {
        noteFile.openRead().use {
            BackupStreams.readBounded(it, NOTE_LIMIT).decodeToString(throwOnInvalidSequence = true)
        }
    } catch (failure: FileNotFoundException) {
        if (noteFile.baseFile.exists()) throw failure
        ""
    }

    private fun drawer() {
        val list = ListView(material.context(this)).apply {
            divider = android.graphics.drawable.ColorDrawable(material.outlineVariant)
            dividerHeight = dp(1)
            selector = material.ripple(android.graphics.Color.TRANSPARENT, 0f)
        }
        val drawerSize = moduleSize("font_size_drawer", 20)
        val empty = label(getString(R.string.no_apps), (drawerSize - 4).coerceAtLeast(12))
        val inset = dimension(R.dimen.screen_spacing)
        val search = themedEditText().apply {
            setSingleLine()
            hint = getString(R.string.search)
            textSize = (drawerSize - 2).coerceAtLeast(12).toFloat()
            setTextColor(material.onSurface)
            setHintTextColor(material.onSurfaceVariant)
            typeface = selectedTypeface
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = null
            setPadding(inset, inset, dp(4), inset)
        }
        val clearSearch = android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.search_clear)
            imageTintList = ColorStateList.valueOf(material.onSurfaceVariant)
            background = material.ripple(android.graphics.Color.TRANSPARENT, dp(24).toFloat())
            contentDescription = getString(R.string.clear_search)
            visibility = View.GONE
            setOnClickListener {
                search.text?.clear()
                search.requestFocus()
            }
        }
        val searchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dimension(R.dimen.settings_row_height)
            background = material.shape(material.surfaceBar, dimension(R.dimen.field_radius).toFloat())
            clipToOutline = true
            addView(search, LinearLayout.LayoutParams(0, -2, 1f))
            addView(clearSearch, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(4) })
        }
        var matches = emptyList<Triple<LauncherActivityInfo, String, CharSequence>>()
        var autoLaunch: Runnable? = null
        var queryChangedAt: Long? = null
        val adapter = object : BaseAdapter() {
            override fun getCount() = matches.size
            override fun getItem(position: Int) = matches[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, recycled: View?, parent: android.view.ViewGroup): View =
                ((recycled as? TextView) ?: label("", drawerSize)).apply {
                    val (app, _, displayText) = getItem(position)
                    text = displayText
                    bindIcon(this, app)
                }
        }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ -> launch(matches[position].first) }
        list.setOnItemLongClickListener { _, _, position, _ -> appMenu(matches[position].first); true }
        val tabs = LinearLayout(this)
        fun updateTabs() {
            tabs.removeAllViews()
            (listOf(null) + groups).forEach { group ->
                val title = group ?: preferences.getString("all_label", null) ?: getString(R.string.all_apps)
                tabs.addView(label(title, (drawerSize - 4).coerceAtLeast(12)).apply {
                    isSelected = group == activeGroup
                    gravity = Gravity.CENTER
                    setTextColor(if (isSelected) material.onSecondaryContainer else material.onSurfaceVariant)
                    background = material.ripple(
                        if (isSelected) material.secondaryContainer else android.graphics.Color.TRANSPARENT,
                        dimension(R.dimen.group_radius).toFloat(),
                    )
                    layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) }
                    minWidth = dimension(R.dimen.touch_target)
                    val basePad = dp(12)
                    val bounds = android.graphics.Rect()
                    paint.getTextBounds(title, 0, title.length, bounds)
                    val shift = ((bounds.left + bounds.right) - paint.measureText(title)).toInt()
                    val padLeft = basePad + if (shift < 0) -shift else 0
                    val padRight = basePad + if (shift > 0) shift else 0
                    setPadding(padLeft, 0, padRight, 0)
                    setOnClickListener {
                        activeGroup = group
                        updateTabs()
                        refreshResults?.invoke()
                    }
                    setOnLongClickListener {
                        if (group != null) {
                            groupMenu(group) {
                                updateTabs()
                                refreshResults?.invoke()
                            }
                        } else {
                            input(R.string.rename, preferences.getString("all_label", "").orEmpty()) { label ->
                                preferences.edit().putString("all_label", label.takeIf { it.isNotBlank() }).apply()
                                updateTabs()
                            }
                        }
                        true
                    }
                })
            }
        }
        updateTabs()
        val topBar = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            background = material.shape(material.surfaceBar, dimension(R.dimen.field_radius).toFloat())
            clipToOutline = true
            setPadding(dp(6), dp(6), dp(6), dp(6))
            addView(tabs)
        }
        screen.addView(topBar, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })
        screen.addView(FrameLayout(this).apply {
            addView(list, FrameLayout.LayoutParams(-1, -1))
            addView(empty, FrameLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        screen.addView(searchBar, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(8)
            bottomMargin = dp(4)
        })
        list.emptyView = empty
        fun filterResults() {
            val query = normalizeSearchText(search.text.toString().trim())
            val group = activeGroup
            val currentGroups = groups.toSet()
            val hideGrouped = enabled("hide_grouped_from_all")
            val showGroupInAll = group == null && enabled("show_group_in_all")
            val sortFrequency = enabled("sort_frequency")
            val ordered = if (sortFrequency) drawerSnapshotByFrequency else drawerSnapshot
            val ranked = Array(4) { ArrayList<Triple<LauncherActivityInfo, String, CharSequence>>() }
            for (entry in ordered) {
                if (group != null) {
                    if (entry.appGroup != group) continue
                } else if (hideGrouped && entry.appGroup in currentGroups) {
                    continue
                }
                val rank = if (query.isEmpty()) 0 else {
                    val nameRank = searchRankTokens(entry.normalizedName, entry.nameTokens, query)
                    val labelRank = if (entry.normalizedLabel.isEmpty()) null
                        else searchRankTokens(entry.normalizedLabel, entry.labelTokens, query)
                    when {
                        nameRank == null -> labelRank
                        labelRank == null -> nameRank
                        else -> minOf(nameRank, labelRank)
                    } ?: continue
                }
                val displayText = if (showGroupInAll) entry.displayWithGroup else entry.appName
                ranked[rank].add(Triple(entry.app, entry.appName, displayText))
            }
            matches = if (query.isEmpty()) ranked[0] else ranked.asList().flatten()
            adapter.notifyDataSetChanged()
        }
        refreshResults = {
            if (drawerSnapshotDirty) {
                val currentHidden = hidden
                val currentGroups = groups.toSet()
                val groupColor = material.onSurfaceVariant
                drawerSnapshot = apps.mapNotNull { app ->
                    val id = key(app)
                    if (id in currentHidden) return@mapNotNull null
                    val appGroup = preferences.getString("group:$id", null)
                    val appName = name(app)
                    val rawLabel = app.label.toString()
                    val normalizedName = normalizeSearchText(appName)
                    val normalizedLabel = if (rawLabel == appName) "" else normalizeSearchText(rawLabel)
                    val displayWithGroup: CharSequence = if (appGroup != null && appGroup in currentGroups) {
                        android.text.SpannableStringBuilder(appName).apply {
                            append("  ")
                            val start = length
                            append(appGroup)
                            setSpan(
                                android.text.style.ForegroundColorSpan(groupColor),
                                start,
                                length,
                                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                        }
                    } else appName
                    DrawerEntry(
                        app = app,
                        appName = appName,
                        normalizedName = normalizedName,
                        nameTokens = tokenizeSearchText(normalizedName),
                        normalizedLabel = normalizedLabel,
                        labelTokens = tokenizeSearchText(normalizedLabel),
                        appGroup = appGroup,
                        launchCount = launches(app),
                        displayWithGroup = displayWithGroup,
                    )
                }.sortedWith(compareBy(collator) { it.appName })
                drawerSnapshotByFrequency = drawerSnapshot.sortedByDescending { it.launchCount }
                drawerSnapshotDirty = false
            }
            filterResults()
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
                queryChangedAt = timingStart()
                filterResults()
            }
            override fun afterTextChanged(text: Editable?) {
                clearSearch.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
                autoLaunch?.let(search::removeCallbacks)
                autoLaunch = null
                val candidate = matches.singleOrNull()?.first ?: return
                val query = text?.toString()?.trim().orEmpty()
                if (query.isEmpty() || !enabled("auto_launch")) return
                val autoLaunchStarted = queryChangedAt
                val launchWhenReady = object : Runnable {
                    override fun run() {
                        val currentText = search.text ?: return
                        if (page != Page.APPS || !search.isAttachedToWindow || !search.hasFocus() ||
                            !search.hasWindowFocus() || currentText.toString().trim() != query ||
                            matches.singleOrNull()?.first != candidate
                        ) return

                        // An IME can commit its composing span without changing the text.
                        if (android.view.inputmethod.BaseInputConnection.getComposingSpanStart(currentText) >= 0) {
                            search.postDelayed(this, 50)
                            return
                        }
                        autoLaunch = null
                        recordTiming("Search result to auto-launch", autoLaunchStarted)
                        launch(candidate)
                    }
                }
                autoLaunch = launchWhenReady
                search.postDelayed(launchWhenReady, 150)
            }
        })
        search.setOnEditorActionListener { _, action, event ->
            val enter = action == EditorInfo.IME_ACTION_SEARCH ||
                event?.let { it.keyCode == android.view.KeyEvent.KEYCODE_ENTER && it.action == android.view.KeyEvent.ACTION_UP } == true
            if (enter) matches.firstOrNull()?.first?.let(::launch)
            enter
        }
        refreshResults?.invoke()
        search.requestFocus()
        search.post {
            if (page == Page.APPS && search.isAttachedToWindow) {
                getSystemService(InputMethodManager::class.java)?.showSoftInput(search, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private enum class Section(val title: Int, val icon: Int) {
        HOME(R.string.home_section, R.drawable.settings_home),
        APPEARANCE(R.string.appearance_section, R.drawable.settings_appearance),
        APPS(R.string.apps, R.drawable.settings_apps),
        GESTURES(R.string.gestures_section, R.drawable.settings_gestures),
        BACKUP(R.string.backup_section, R.drawable.settings_backup),
        ABOUT(R.string.about, R.drawable.settings_about)
    }

    private var section: Section? = null

    private fun openSection(target: Section?) {
        section = target
        show(Page.SETTINGS)
    }

    private var material = MaterialPalette(CustomTheme.builtIn(true))

    private fun MaterialAlertDialogBuilder.paletteItems(
        titles: Array<String>,
        checked: Int = -1,
        click: android.content.DialogInterface.OnClickListener,
    ): MaterialAlertDialogBuilder {
        val adapter = object : android.widget.ArrayAdapter<String>(context, android.R.layout.simple_list_item_1, titles) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(material.onSurface)
                    typeface = selectedTypeface
                    minHeight = dimension(R.dimen.touch_target)
                    text = if (position == checked) {
                        android.text.SpannableStringBuilder(titles[position]).apply {
                            append("  ✓")
                            setSpan(
                                android.text.style.ForegroundColorSpan(material.primary),
                                length - 1,
                                length,
                                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                        }
                    } else titles[position]
                }
        }
        return setAdapter(adapter, click)
    }

    private fun dialogBuilder(): MaterialAlertDialogBuilder {
        val colors = material
        return object : MaterialAlertDialogBuilder(colors.dialogContext(this)) {
            override fun create(): androidx.appcompat.app.AlertDialog {
                val dialog = super.create()
                dialog.window?.setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                        android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED,
                )
                dialog.setOnShowListener {
                    dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.apply {
                        setTextColor(colors.onSurface)
                        typeface = selectedTypeface
                    }
                    dialog.listView?.selector = colors.ripple(android.graphics.Color.TRANSPARENT, 0f)
                    dialog.findViewById<TextView>(android.R.id.message)?.apply {
                        setTextColor(colors.onSurface)
                        typeface = selectedTypeface
                    }
                    for (button in listOf(android.content.DialogInterface.BUTTON_POSITIVE,
                        android.content.DialogInterface.BUTTON_NEGATIVE, android.content.DialogInterface.BUTTON_NEUTRAL)) {
                        dialog.getButton(button)?.apply {
                            setTextColor(colors.primary)
                            typeface = selectedTypeface
                        }
                    }
                }
                return dialog
            }
        }.apply { background?.setTint(colors.surfaceContainer) }
    }

    private fun settings() {
        val selected = section
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val back = android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.settings_back)
            imageTintList = ColorStateList.valueOf(material.onSurface)
            background = material.ripple(android.graphics.Color.TRANSPARENT, dp(28).toFloat())
            contentDescription = getString(R.string.navigate_back)
            setOnClickListener { returnHome() }
        }
        bar.addView(back, LinearLayout.LayoutParams(dp(48), dp(56)))
        screen.addView(bar)
        screen.addView(label(getString(selected?.title ?: R.string.settings), 34).apply {
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_DisplaySmall)
            typeface = selectedTypeface
            setTextColor(material.onSurface)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            isAccessibilityHeading = true
            setPadding(0, dimension(R.dimen.screen_spacing), 0, dimension(R.dimen.screen_gutter))
        })
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        screen.addView(ScrollView(this).apply { addView(content) })
        if (selected == null) {
            settingsOverview(content)
            return
        }
        val inset = dimension(R.dimen.settings_row_inset)
        content.setPadding(inset, dp(4), inset, dp(4))
        content.background = material.shape(material.surfaceContainer, dimension(R.dimen.group_radius).toFloat())
        content.clipToOutline = true
        when (selected) {
            Section.HOME -> homeSettings(content)
            Section.APPEARANCE -> appearanceSettings(content)
            Section.APPS -> appsSettings(content)
            Section.GESTURES -> gesturesSettings(content)
            Section.BACKUP -> backupSettings(content)
            Section.ABOUT -> aboutSettings(content)
        }
    }

    private fun settingsOverview(content: LinearLayout) {
        val groups = listOf(
            listOf(Section.HOME, Section.APPEARANCE, Section.APPS, Section.GESTURES),
            listOf(Section.BACKUP, Section.ABOUT),
        )
        val inset = dimension(R.dimen.settings_row_inset)
        val outer = dimension(R.dimen.group_radius).toFloat()
        val inner = dimension(R.dimen.segment_radius).toFloat()
        for (group in groups) {
            group.forEachIndexed { index, target ->
                val row = LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dimension(R.dimen.settings_category_height)
                    setPaddingRelative(inset, dp(6), inset, dp(6))
                    background = material.settingsSegment(index == 0, index == group.lastIndex, outer, inner)
                    setOnClickListener { openSection(target) }
                }
                row.addView(android.widget.ImageView(this).apply {
                    setImageResource(target.icon)
                    imageTintList = ColorStateList.valueOf(material.primary)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = inset })
                row.addView(label(getString(target.title), moduleSize("font_size_settings", 17) + 1).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setTextColor(material.onSurface)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                content.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = dimension(if (index == group.lastIndex) R.dimen.screen_spacing else R.dimen.segment_gap)
                })
            }
        }
    }

    private fun homeSettings(content: LinearLayout) {
        settingHeader(content, R.string.home_main_section, topDivider = false)
        setting(content, getString(R.string.home_role), ::requestHomeRole)
        numericSetting(content, R.string.max_pins, "max_pins", DEFAULT_MAX_PINS, MAX_PINS_RANGE)
        numericSetting(content, R.string.pin_columns, "pin_columns", 1, 1..4)
        settingHeader(content, R.string.time_section)
        timeSettings(content)
        settingHeader(content, R.string.date_calendar_section)
        dateCalendarSettings(content)
        settingHeader(content, R.string.weather_section)
        weatherSettings(content)
        settingHeader(content, R.string.notes_section)
        notesSettings(content)
    }

    private fun timeSettings(content: LinearLayout) {
        switchSetting(content, R.string.show_clock, "show_clock", true)
        val timeFormats = listOf(R.string.time_format_system, R.string.time_format_24, R.string.time_format_12)
        val currentTimeFormat = preferences.getInt("time_format", 0).coerceIn(timeFormats.indices)
        setting(content, getString(R.string.time_format_selected, getString(timeFormats[currentTimeFormat]))) {
            chooseOne(R.string.time_format, timeFormats.map(::getString), currentTimeFormat) { index ->
                preferences.edit().putInt("time_format", index).apply()
                show(Page.SETTINGS)
            }
        }
    }

    private fun dateCalendarSettings(content: LinearLayout) {
        switchSetting(content, R.string.show_date, "show_date", true)
        switchSetting(content, R.string.combine_date_time, "combine_date_time")
        val dateFormats = listOf(R.string.date_format_system, R.string.date_format_full,
            R.string.date_format_short, R.string.date_format_numeric, R.string.date_format_iso)
        val currentDateFormat = preferences.getInt("date_format", 0).coerceIn(dateFormats.indices)
        setting(content, getString(R.string.date_format_selected, getString(dateFormats[currentDateFormat]))) {
            chooseOne(R.string.date_format, dateFormats.map(::getString), currentDateFormat) { index ->
                preferences.edit().putInt("date_format", index).apply()
                show(Page.SETTINGS)
            }
        }
        switchSetting(content, R.string.show_calendar, "show_calendar", canReadCalendar)
        setting(content, getString(R.string.calendar_settings)) {
            if (canReadCalendar) chooseCalendars()
            else requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR), CALENDAR_PERMISSION)
        }
    }

    private fun notesSettings(content: LinearLayout) {
        switchSetting(content, R.string.show_note, "show_note", true)
        numericSetting(content, R.string.note_lines, "note_lines", 4, 1..12)
        setting(content, getString(R.string.note_edit)) { show(Page.NOTE) }
    }

    private fun weatherSettings(content: LinearLayout) {
        switchSetting(content, R.string.show_weather, "show_weather", true)
        setting(content, city?.let { getString(R.string.weather_city, it.label) }
            ?: getString(R.string.weather_choose)) { chooseCity() }
        setting(content, getString(R.string.weather_provider_selected, weatherProvider.label)) {
            chooseOne(R.string.weather_provider, WeatherProvider.entries.map { it.label }, weatherProvider.ordinal) { index ->
                preferences.edit().putInt("weather_provider", index).apply()
                lastAttempt = null
                show(Page.SETTINGS)
            }
        }
        val weatherFormats = listOf(
            R.string.weather_format_c_desc,
            R.string.weather_format_c_only,
            R.string.weather_format_f_desc,
            R.string.weather_format_f_only,
            R.string.weather_format_c_icon,
            R.string.weather_format_f_icon,
        )
        val currentWeatherFormat = preferences.getInt("weather_format", 0).coerceIn(weatherFormats.indices)
        setting(content, getString(R.string.weather_format_selected, getString(weatherFormats[currentWeatherFormat]))) {
            chooseOne(R.string.weather_format, weatherFormats.map(::getString), currentWeatherFormat) { index ->
                preferences.edit().putInt("weather_format", index).apply()
                show(Page.SETTINGS)
            }
        }
        numericSetting(content, R.string.weather_refresh_minutes, "weather_minutes", DEFAULT_WEATHER_MINUTES, WEATHER_MINUTES_RANGE)
    }

    private fun gesturesSettings(content: LinearLayout) {
        val actions = listOf(
            R.string.gesture_action_none,
            R.string.gesture_action_notifications,
            R.string.gesture_action_settings,
            R.string.gesture_action_apps,
            R.string.gesture_action_note,
        )
        fun gestureRow(title: Int, key: String, defaultAction: Int, vertical: Boolean = false) {
            val optionIds = actions.indices.toMutableList().apply {
                if (vertical) add(GESTURE_NOTIFICATIONS + 1, GESTURE_SPLIT_SHADE)
            }
            val labels = optionIds.map { id ->
                getString(if (id == GESTURE_SPLIT_SHADE) R.string.gesture_action_split_shade else actions[id])
            }
            val current = optionIds.indexOf(preferences.getInt(key, defaultAction))
                .takeIf { it >= 0 } ?: optionIds.indexOf(defaultAction)
            setting(content, getString(R.string.gesture_selected, getString(title), labels[current])) {
                chooseOne(title, labels, current) { selected ->
                    preferences.edit().putInt(key, optionIds[selected]).apply()
                    show(Page.SETTINGS)
                }
            }
        }
        gestureRow(R.string.gesture_hold, "gesture_hold", GESTURE_SETTINGS)
        gestureRow(R.string.gesture_up, "gesture_up", GESTURE_APPS, vertical = true)
        gestureRow(R.string.gesture_down, "gesture_down", GESTURE_NOTIFICATIONS, vertical = true)
        gestureRow(R.string.gesture_left, "gesture_left", GESTURE_NONE)
        gestureRow(R.string.gesture_right, "gesture_right", GESTURE_NOTE)
        setting(content, getString(R.string.notifications_service)) { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
    }

    private fun appsSettings(content: LinearLayout) {
        settingHeader(content, R.string.apps_list_section, topDivider = false)
        setting(content, getString(R.string.hidden_apps)) {
            val entries = apps.filter { key(it) in hidden }
            dialogBuilder().setTitle(R.string.hidden_apps)
                .paletteItems(entries.map(::name).toTypedArray()) { _, position ->
                    preferences.edit().putStringSet("hidden", hidden - key(entries[position])).apply()
                    drawerSnapshotDirty = true
                }.show()
        }
        switchSetting(content, R.string.app_icons, "app_icons")
        switchSetting(content, R.string.sort_frequency, "sort_frequency")
        switchSetting(content, R.string.auto_launch, "auto_launch")
        settingHeader(content, R.string.apps_folders_section)
        switchSetting(content, R.string.hide_grouped_from_all, "hide_grouped_from_all")
        switchSetting(content, R.string.show_group_in_all, "show_group_in_all")
        settingHeader(content, R.string.apps_reset_section)
        setting(content, getString(R.string.reset_aliases)) { resetAppPreferences("alias:") }
        setting(content, getString(R.string.reset_counts)) { resetAppPreferences("count:") }
    }

    private fun settingHeader(content: LinearLayout, title: Int, topDivider: Boolean = true) {
        if (topDivider) divider(content)
        content.addView(label(getString(title), 13).apply {
            minHeight = 0
            setTypeface(selectedTypeface, Typeface.BOLD)
            setTextColor(material.primary)
            setPadding(0, dp(if (topDivider) 8 else 4), 0, dp(4))
        })
    }

    private fun appearanceSettings(content: LinearLayout) {
        settingHeader(content, R.string.appearance_theme, topDivider = false)
        val userThemes = importedThemesList()
        val themeOptions = mutableListOf(
            "auto" to getString(R.string.theme_auto),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            themeOptions += "material-you" to getString(R.string.theme_material_you)
            themeOptions += "material-you:light" to "${getString(R.string.theme_material_you)} · ${getString(R.string.theme_day)}"
            themeOptions += "material-you:dark" to "${getString(R.string.theme_material_you)} · ${getString(R.string.theme_night)}"
        } else {
            themeOptions += "material-you" to "Material 3"
            themeOptions += "material-you:light" to "Material 3 · ${getString(R.string.theme_day)}"
            themeOptions += "material-you:dark" to "Material 3 · ${getString(R.string.theme_night)}"
        }
        themeOptions += "gruvbox-dark:dark" to "Gruvbox Dark"
        themeOptions += "gruvbox-light:light" to "Gruvbox Light"
        userThemes.forEach { themeOptions += it.storageKey to themeDisplayName(it) }
        val activeTheme = activeThemeId()
        val themeIndex = themeOptions.indexOfFirst { it.first == activeTheme }.takeIf { it >= 0 } ?: 0
        setting(content, getString(R.string.theme_choice, themeOptions[themeIndex].second)) {
            chooseOne(R.string.appearance_section, themeOptions.map { it.second }, themeIndex) { index ->
                val chosenId = themeOptions[index].first
                val legacyTheme = when (chosenId) {
                    "auto", "material-you", "material-you:light", "material-you:dark" -> 0
                    "gruvbox-dark:dark" -> 1
                    "gruvbox-light:light" -> 2
                    else -> 3
                }
                val edit = preferences.edit().putString("theme_id", chosenId).putInt("theme", legacyTheme)
                if (legacyTheme == 3) {
                    userThemes.firstOrNull { it.storageKey == chosenId }?.let {
                        edit.putString("custom_theme", it.json.toString())
                    }
                }
                edit.apply()
                show(Page.SETTINGS)
            }
        }
        autoThemeSetting(content, false, userThemes)
        autoThemeSetting(content, true, userThemes)
        setting(content, getString(R.string.theme_import)) { pick(IMPORT_THEME, "*/*") }

        settingHeader(content, R.string.appearance_text)
        val userFonts = importedFontsList()
        val fontOptions = mutableListOf(
            "system" to getString(R.string.font_system),
            "mono" to getString(R.string.font_mono),
        )
        userFonts.forEach { fontOptions += it.id to it.name }
        val activeFont = activeFontId()
        val fontIndex = fontOptions.indexOfFirst { it.first == activeFont }.takeIf { it >= 0 } ?: 0
        setting(content, getString(R.string.font_choice, fontOptions[fontIndex].second)) {
            chooseOne(R.string.appearance_text, fontOptions.map { it.second }, fontIndex) { index ->
                val chosenId = fontOptions[index].first
                val legacyFont = when (chosenId) {
                    "system" -> "system"
                    "mono" -> "mono"
                    else -> "custom"
                }
                val edit = preferences.edit().putString("font_id", chosenId).putString("font", legacyFont)
                edit.remove("custom_font")
                edit.apply()
                loadActiveFontAsync()
                show(Page.SETTINGS)
            }
        }
        setting(content, getString(R.string.font_import)) { pick(IMPORT_FONT, "*/*") }
        setting(content, getString(R.string.font_sizes)) { fontSizesDialog() }
        setting(content, getString(R.string.text_alignment)) {
            chooseOne(R.string.text_alignment,
                listOf(getString(R.string.align_left), getString(R.string.align_center), getString(R.string.align_right)),
                preferences.getInt("alignment", 0),
            ) { selected ->
                preferences.edit().putInt("alignment", selected).apply()
                show(Page.SETTINGS)
            }
        }

        settingHeader(content, R.string.appearance_screen)
        switchSetting(content, R.string.use_wallpaper, "wallpaper")
        numericSetting(content, R.string.wallpaper_overlay, "wallpaper_opacity", 75, 0..100)
        switchSetting(content, R.string.show_status, "show_status", true)
        switchSetting(content, R.string.animations, "animations", true)
    }

    private fun backupSettings(content: LinearLayout) {
        setting(content, getString(R.string.backup_export)) {
            dialogBuilder().setMessage(R.string.backup_warning)
                .setPositiveButton(android.R.string.ok) { _, _ -> pick(EXPORT_BACKUP, "application/zip", "launcher-backup.zip") }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
        setting(content, getString(R.string.backup_import)) { pick(IMPORT_BACKUP, "*/*") }
    }

    private fun aboutSettings(content: LinearLayout) {
        content.addView(label(getString(R.string.about_details), 14))
        setting(content, getString(R.string.source_code)) { open(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/aroum/irbit"))) }
        setting(content, getString(R.string.weather_credits)) {
            val language = if (resources.configuration.locales[0].language == "ru") "ru" else "en"
            open(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/aroum/irbit/blob/main/docs/$language/weather-sources.md")))
        }
        switchSetting(content, R.string.debug_performance, "debug_performance")
        setting(content, getString(R.string.export_performance)) {
            if (performanceTimings.isEmpty()) toast(R.string.performance_empty)
            else pick(EXPORT_PERFORMANCE, "text/plain", "irbit-performance.txt")
        }
        setting(content, getString(R.string.crash_report_title)) { showCrashReport() }
    }

    private fun showCrashReport() {
        val report = CrashReporter.report(this)
        if (report == null) {
            toast(R.string.crash_report_empty)
            return
        }
        val body = TextView(this).apply {
            text = report
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(material.onSurface)
            setTextIsSelectable(true)
            val inset = dimension(R.dimen.screen_gutter)
            setPadding(inset, dp(8), inset, dp(8))
        }
        dialogBuilder().setTitle(R.string.crash_report_title)
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton(R.string.crash_report_copy) { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(
                    android.content.ClipData.newPlainText("launcher-error-log", report),
                )
                toast(R.string.crash_report_copied)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private data class FontEntry(val id: String, val name: String, val file: String = "", val legacyData: String? = null)

    private fun importedThemesList(): List<CustomTheme> {
        val list = mutableListOf<CustomTheme>()
        preferences.getString("imported_themes", null)?.let { raw ->
            runCatching {
                val array = org.json.JSONArray(raw)
                for (i in 0 until array.length()) {
                    runCatching { CustomTheme.parse(array.getString(i)) }.getOrNull()?.let(list::add)
                }
            }
        }
        for (legacyKey in listOf("custom_theme", "auto_dark", "auto_light")) {
            importedTheme(legacyKey)?.let { legacy ->
                if (list.none { it.storageKey == legacy.storageKey }) list.add(legacy)
            }
        }
        return list
    }

    private fun saveImportedThemes(list: List<CustomTheme>) {
        val array = org.json.JSONArray()
        list.forEach { array.put(it.json.toString()) }
        preferences.edit().putString("imported_themes", array.toString()).apply()
    }

    private fun activeThemeId(): String {
        preferences.getString("theme_id", null)?.let { return it }
        return when (preferences.getInt("theme", 0)) {
            1 -> "gruvbox-dark:dark"
            2 -> "gruvbox-light:light"
            3 -> importedTheme("custom_theme")?.storageKey ?: "auto"
            else -> "auto"
        }
    }

    private var cachedPaletteKey: String? = null

    private fun paletteCacheKey(): String {
        val systemDark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val active = activeThemeId()
        val autoId = if (active == "auto") preferences.getString(if (systemDark) "auto_night_id" else "auto_day_id", null) else null
        val importedRaw = preferences.getString("imported_themes", null)
        return "$active|$systemDark|$autoId|${importedRaw?.hashCode() ?: 0}"
    }

    private fun resolvePalette(
        systemDark: Boolean = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES,
    ): CustomTheme {
        val all by lazy { importedThemesList() }
        return when (val active = activeThemeId()) {
            "auto" -> {
                val prefKey = if (systemDark) "auto_night_id" else "auto_day_id"
                val chosenId = preferences.getString(prefKey, null)
                if (chosenId == "material-you") return CustomTheme.materialYou(this, systemDark)
                ThemeSelection.resolveAutomatic<CustomTheme>(
                    if (systemDark) Variant.DARK else Variant.LIGHT,
                    { chosenId?.let { id -> all.firstOrNull { it.storageKey == id } } },
                    { importedTheme(if (systemDark) "auto_dark" else "auto_light") },
                    { if (it.dark) Variant.DARK else Variant.LIGHT },
                    { CustomTheme.builtIn(it == Variant.DARK) },
                )
            }
            "material-you" -> CustomTheme.materialYou(this, systemDark)
            "material-you:light" -> CustomTheme.materialYou(this, false)
            "material-you:dark" -> CustomTheme.materialYou(this, true)
            "gruvbox-dark:dark" -> CustomTheme.builtIn(true)
            "gruvbox-light:light" -> CustomTheme.builtIn(false)
            else -> all.firstOrNull { it.storageKey == active } ?: importedTheme("custom_theme") ?: CustomTheme.builtIn(systemDark)
        }
    }

    private fun themeDisplayName(theme: CustomTheme): String =
        "${theme.name} · ${getString(if (theme.dark) R.string.theme_night else R.string.theme_day)}"

    private fun importedFontsList(): List<FontEntry> {
        val list = mutableListOf<FontEntry>()
        preferences.getString("imported_fonts", null)?.let { raw ->
            runCatching {
                val array = org.json.JSONArray(raw)
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val id = obj.getString("id")
                    val name = obj.getString("name")
                    val file = obj.optString("file")
                    val data = obj.optString("data").takeIf { it.isNotEmpty() }
                    list += FontEntry(id, name, file, data)
                }
            }
        }
        if (list.isEmpty()) {
            preferences.getString("custom_font", null)?.let { encoded ->
                val decodedName = fontDisplayName { SfntFonts.readNames(Base64.decode(encoded, Base64.NO_WRAP), FONT_LIMIT, it) }
                list += FontEntry("custom", decodedName ?: getString(R.string.font_custom), "", encoded)
            }
        }
        return list
    }

    private fun saveImportedFonts(list: List<FontEntry>) {
        val array = org.json.JSONArray()
        list.forEach {
            val obj = JSONObject().put("id", it.id).put("name", it.name)
            if (it.file.isNotEmpty()) obj.put("file", it.file)
            else if (it.legacyData != null) obj.put("data", it.legacyData)
            array.put(obj)
        }
        preferences.edit().putString("imported_fonts", array.toString()).remove("custom_font").apply()
        cleanupUnusedFontFiles(list.mapNotNull { it.file.takeIf(String::isNotEmpty) }.toSet())
    }

    private fun cleanupUnusedFontFiles(keepFiles: Set<String>) {
        if (!fontsDir.isDirectory) return
        fontsDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name !in keepFiles && file.name !in installingFontNames) {
                file.delete()
            }
        }
    }

    private fun deleteImportedFont(id: String) {
        val list = importedFontsList().toMutableList()
        val removed = list.firstOrNull { it.id == id } ?: return
        list.removeAll { it.id == id }
        if (removed.file.isNotEmpty()) File(fontsDir, removed.file).delete()
        saveImportedFonts(list)
    }

    private var cachedFontPrefKey: Pair<String?, String?>? = null
    private var cachedFontId: String = "system"

    private fun activeFontId(): String {
        val fontId = preferences.getString("font_id", null)
        val legacyFont = if (fontId == null) preferences.getString("font", "system") else null
        val cacheKey = fontId to legacyFont
        if (cacheKey == cachedFontPrefKey) return cachedFontId
        val resolved = fontId ?: when (legacyFont) {
            "mono" -> "mono"
            "custom" -> importedFontsList().firstOrNull()?.id ?: "system"
            else -> "system"
        }
        cachedFontPrefKey = cacheKey
        cachedFontId = resolved
        return resolved
    }

    private fun loadActiveFontAsync() {
        val id = activeFontId()
        if (id == "system" || id == "mono") {
            customTypeface = null
            return
        }
        worker.submit(PRIORITY_LOW) {
            val entries = importedFontsList()
            val entry = entries.firstOrNull { it.id == id } ?: return@submit
            val font = runCatching {
                if (entry.file.isNotEmpty()) {
                    val file = File(fontsDir, entry.file)
                    if (file.isFile) loadFontFile(file) else null
                } else entry.legacyData?.let { encoded ->
                    val bytes = Base64.decode(encoded, Base64.NO_WRAP)
                    if (!fontsDir.exists()) fontsDir.mkdirs()
                    val fileName = "${entry.id}.${fontExtension(bytes)}"
                    val dest = File(fontsDir, fileName)
                    dest.writeBytes(bytes)
                    val loaded = loadFontFile(dest)
                    documentUi {
                        val updated = importedFontsList().map {
                            if (it.id == entry.id) it.copy(file = fileName, legacyData = null) else it
                        }
                        saveImportedFonts(updated)
                    }
                    loaded
                }
            }.getOrNull() ?: return@submit
            runOnUiThread {
                if (!isDestroyed && activeFontId() == id) {
                    customTypeface = font
                    if (page == Page.HOME || page == Page.SETTINGS) show(page)
                }
            }
        }
    }

    private fun enabled(key: String, default: Boolean = false) = preferences.getBoolean(key, default)

    private fun importedTheme(key: String): CustomTheme? = preferences.getString(key, null)?.let {
        runCatching { CustomTheme.parse(it) }.getOrNull()
    }

    private fun switchSetting(content: LinearLayout, title: Int, key: String, default: Boolean = false) {
        content.addView(MaterialSwitch(material.context(this)).apply {
            text = getString(title)
            textSize = moduleSize("font_size_settings", 17).toFloat()
            typeface = selectedTypeface
            setTextColor(themeTextColor)
            minHeight = dimension(R.dimen.settings_row_height)
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            trackTintList = ColorStateList(states, intArrayOf(material.primary, material.outlineVariant))
            isChecked = enabled(key, default)
            thumbIconTintList = ColorStateList(states, intArrayOf(material.primary, material.surfaceContainer))
            thumbTintList = ColorStateList(states, intArrayOf(material.onPrimary, material.onSurfaceVariant))
            trackDecorationTintList = ColorStateList.valueOf(material.outlineVariant)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean(key, checked).apply()
                if (key == "show_calendar" && checked && !canReadCalendar) {
                    requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR), CALENDAR_PERMISSION)
                }
            }
        })
    }

    private fun chooseOne(title: Int, options: List<String>, selected: Int, select: (Int) -> Unit) {
        val rows = android.widget.RadioGroup(this).apply {
            orientation = LinearLayout.VERTICAL
            val inset = dimension(R.dimen.screen_gutter)
            setPadding(inset, 0, inset, 0)
        }
        val dialog = dialogBuilder().setTitle(title)
            .setView(ScrollView(this).apply { addView(rows) })
            .setNegativeButton(android.R.string.cancel, null).create()
        options.forEachIndexed { index, option ->
            rows.addView(com.google.android.material.radiobutton.MaterialRadioButton(material.context(this)).apply {
                id = View.generateViewId()
                text = option
                textSize = moduleSize("font_size_settings", 17).toFloat()
                typeface = selectedTypeface
                setTextColor(material.onSurface)
                buttonTintList = material.selectionTint()
                minHeight = dimension(R.dimen.touch_target)
                isChecked = index == selected
                setOnClickListener {
                    dialog.dismiss()
                    select(index)
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        dialog.show()
    }

    private fun moduleSize(key: String, default: Int) = preferences.getInt(key, default)

    private fun fontSizesDialog() {
        val entries = listOf(
            Triple(R.string.font_size_clock, "font_size_clock", 32 to 16..64),
            Triple(R.string.font_size_weather, "font_size_weather", 32 to 12..64),
            Triple(R.string.font_size_date, "font_size_date", 18 to 10..36),
            Triple(R.string.font_size_calendar, "font_size_calendar", 18 to 10..36),
            Triple(R.string.font_size_note, "font_size_note", 18 to 10..36),
            Triple(R.string.font_size_editor, "font_size_editor", 18 to 10..36),
            Triple(R.string.font_size_pins, "font_size_pins", 18 to 10..36),
            Triple(R.string.font_size_drawer, "font_size_drawer", 20 to 12..36),
            Triple(R.string.font_size_settings, "font_size_settings", 17 to 12..28),
        )
        val labels = entries.map { (title, key, spec) ->
            "${getString(title)} · ${moduleSize(key, spec.first)}"
        }.toTypedArray()
        dialogBuilder().setTitle(R.string.font_sizes)
            .paletteItems(labels) { _, index ->
                val (title, key, spec) = entries[index]
                pickNumber(title, key, spec.first, spec.second) {
                    show(Page.SETTINGS)
                    fontSizesDialog()
                }
            }.show()
    }

    private fun numericSetting(content: LinearLayout, title: Int, key: String, default: Int, range: IntRange) {
        val value = preferences.getInt(key, default)
        setting(content, "${getString(title)} · $value") {
            pickNumber(title, key, default, range) { show(Page.SETTINGS) }
        }
    }

    private fun pickNumber(title: Int, key: String, default: Int, range: IntRange, onSaved: () -> Unit) {
        val value = preferences.getInt(key, default)
        val slider = Slider(material.context(this)).apply {
            valueFrom = range.first.toFloat()
            valueTo = range.last.toFloat()
            stepSize = 1f
            this.value = value.coerceIn(range).toFloat()
            trackActiveTintList = ColorStateList.valueOf(material.primary)
            trackInactiveTintList = ColorStateList.valueOf(material.onSurfaceVariant)
            thumbTintList = ColorStateList.valueOf(material.primary)
            haloTintList = ColorStateList.valueOf(material.primary)
            tickActiveTintList = ColorStateList.valueOf(material.onPrimary)
            tickInactiveTintList = ColorStateList.valueOf(material.surfaceContainer)
            labelBehavior = com.google.android.material.slider.LabelFormatter.LABEL_GONE
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dimension(R.dimen.screen_gutter), 0, dimension(R.dimen.screen_gutter), 0)
            val current = label(value.toString(), 18)
            addView(current)
            addView(slider)
            slider.addOnChangeListener { _, amount, _ -> current.text = amount.toInt().toString() }
        }
        dialogBuilder().setTitle(title).setView(panel)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                preferences.edit().putInt(key, slider.value.toInt()).apply()
                onSaved()
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun autoThemeSetting(content: LinearLayout, dark: Boolean, userThemes: List<CustomTheme>) {
        val title = if (dark) R.string.auto_night_theme else R.string.auto_day_theme
        val idKey = if (dark) "auto_night_id" else "auto_day_id"
        val legacyKey = if (dark) "auto_dark" else "auto_light"
        val matching = userThemes.filter { it.dark == dark }
        val currentId = preferences.getString(idKey, null)
            ?: importedTheme(legacyKey)?.storageKey
        val materialLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getString(R.string.theme_material_you)
        } else {
            "Material 3"
        }
        val options = mutableListOf<Pair<String?, String>>(
            null to getString(R.string.default_theme),
            "material-you" to materialLabel
        )
        matching.forEach { options += it.storageKey to themeDisplayName(it) }
        val selectedIdx = options.indexOfFirst { it.first == currentId }.takeIf { it >= 0 } ?: 0
        val currentLabel = options[selectedIdx].second
        setting(content, "${getString(title)} · $currentLabel") {
            chooseOne(title, options.map { it.second }, selectedIdx) { position ->
                val chosenId = options[position].first
                when (chosenId) {
                    null -> preferences.edit().remove(idKey).remove(legacyKey).apply()
                    "material-you" -> preferences.edit().putString(idKey, "material-you").remove(legacyKey).apply()
                    else -> {
                        val chosen = matching.first { it.storageKey == chosenId }
                        preferences.edit()
                            .putString(idKey, chosen.storageKey)
                            .putString(legacyKey, chosen.json.toString())
                            .apply()
                    }
                }
                show(Page.SETTINGS)
            }
        }
    }

    private fun resetAppPreferences(prefix: String) {
        dialogBuilder().setMessage(R.string.confirm_reset)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val edit = preferences.edit()
                preferences.all.keys.filter { it.startsWith(prefix) }.forEach(edit::remove)
                edit.apply()
                drawerSnapshotDirty = true
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private val icons = android.util.LruCache<String, android.graphics.drawable.Drawable.ConstantState>(128)
    private val pendingIconViews = HashMap<String, MutableList<java.lang.ref.WeakReference<TextView>>>()
    private val deferredIconViews = java.util.WeakHashMap<TextView, LauncherActivityInfo>()
    private var iconRetryQueued = false

    private fun applyIcon(row: TextView, state: android.graphics.drawable.Drawable.ConstantState) {
        val icon = state.newDrawable(resources).apply { setBounds(0, 0, dp(24), dp(24)) }
        row.compoundDrawablePadding = dp(12)
        row.setCompoundDrawablesRelative(icon, null, null, null)
    }

    private fun bindIcon(row: TextView, app: LauncherActivityInfo) {
        if (iconRetryQueued) deferredIconViews.remove(row)
        row.setCompoundDrawablesRelative(null, null, null, null)
        if (!enabled("app_icons")) return
        val id = key(app)
        row.tag = id
        icons.get(id)?.let { applyIcon(row, it); return }
        val waiters = pendingIconViews[id]
        if (waiters != null) {
            waiters += java.lang.ref.WeakReference(row)
            return
        }
        val targets = mutableListOf(java.lang.ref.WeakReference(row))
        val accepted = worker.submit(PRIORITY_MEDIUM) {
            val icon = runCatching { app.getIcon(resources.displayMetrics.densityDpi).constantState }.getOrNull()
            documentUi {
                if (pendingIconViews[id] !== targets) return@documentUi
                pendingIconViews.remove(id)
                if (icon != null) {
                    icons.put(id, icon)
                    if (enabled("app_icons")) {
                        for (ref in targets) {
                            val target = ref.get() ?: continue
                            if (target.tag == id && target.isAttachedToWindow) applyIcon(target, icon)
                        }
                    }
                }
            }
        }
        if (accepted) {
            pendingIconViews[id] = targets
        } else if (!worker.isShutdown) {
            deferredIconViews[row] = app
            if (!iconRetryQueued) {
                // One retry marker waits behind the queued icons without polling.
                iconRetryQueued = worker.submit(PRIORITY_MEDIUM, allowWhenFull = true) {
                    documentUi {
                        iconRetryQueued = false
                        val deferred = deferredIconViews.toMap()
                        deferredIconViews.clear()
                        for ((view, deferredApp) in deferred) {
                            if (view.isAttachedToWindow) bindIcon(view, deferredApp)
                        }
                    }
                }
            }
        }
    }

    private fun launches(app: LauncherActivityInfo) = preferences.getInt("count:${key(app)}", 0)

    private fun setting(content: LinearLayout, title: String, click: () -> Unit) {
        val size = moduleSize("font_size_settings", 17)
        content.addView(label(title, size).apply {
            minHeight = dimension(R.dimen.settings_row_height)
            if (size > 20) setPadding(0, dp(6), 0, dp(6))
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            background = material.ripple(android.graphics.Color.TRANSPARENT, dimension(R.dimen.field_radius).toFloat())
            setOnClickListener { click() }
        })
    }

    @Suppress("DEPRECATION")
    private fun pick(request: Int, mime: String, filename: String? = null) {
        val intent = Intent(if (filename == null) Intent.ACTION_OPEN_DOCUMENT else Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType(mime)
        filename?.let { intent.putExtra(Intent.EXTRA_TITLE, it) }
        try {
            startActivityForResult(intent, request)
        } catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, R.string.unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Document picker result for the platform Activity")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(request, result, data)
        if (result != RESULT_OK) return
        val uri = data?.data ?: return
        val exportedTheme = if (request == EXPORT_THEME) {
            when (activeThemeId()) {
                "auto", "material-you" -> CustomTheme.exportPair(resolvePalette(true), resolvePalette(false))
                else -> palette.json
            }.toString()
        } else ""
        val exportedNote = noteText
        val exportedPerformance = if (request == EXPORT_PERFORMANCE) {
            performanceTimings.joinToString(separator = "\n", postfix = "\n")
        } else null
        val snapshot = preferences.all
        val accepted = worker.submit(PRIORITY_LOW) {
            try {
                val source = FileImports.InputSource { contentResolver.openInputStream(uri) }
                val limitMessage = "File exceeds size limit"
                when (request) {
                    IMPORT_THEME -> {
                        val imported = CustomTheme.parseAll(
                            FileImports.read(source, THEME_LIMIT, limitMessage).decodeToString(throwOnInvalidSequence = true),
                            readDisplayName(uri)?.substringBeforeLast('.').orEmpty(),
                        )
                        documentUi { previewThemes(imported) }
                    }
                    EXPORT_PERFORMANCE -> {
                        checkNotNull(contentResolver.openOutputStream(uri)).use {
                            it.write(checkNotNull(exportedPerformance).toByteArray())
                        }
                        documentUi { toast(R.string.file_saved) }
                    }
                    EXPORT_THEME -> {
                        checkNotNull(contentResolver.openOutputStream(uri)).use { it.write(exportedTheme.toByteArray()) }
                        documentUi { toast(R.string.file_saved) }
                    }
                    IMPORT_FONT -> {
                        check(fontsDir.isDirectory || fontsDir.mkdirs())
                        val (fileName, typeface, parsedName) = FileImports.withStagedFile(
                            source, cacheDir, "import-", ".tmp", FONT_LIMIT.toLong(), limitMessage,
                        ) { staged ->
                            val format = SfntFonts.validate(staged, FONT_LIMIT.toLong(), SfntFonts.STANDARD_FORMATS)
                            val id = "font_${FileDigests.sha256(staged).take(48)}"
                            val name = "$id.${format.extension()}"
                            val font = loadFontFile(staged)
                            val displayName = fontDisplayName { SfntFonts.readNames(staged, FONT_LIMIT, it) }
                            val dest = File(fontsDir, name)
                            if (!dest.isFile) java.nio.file.Files.move(staged.toPath(), dest.toPath())
                            Triple(name, font, displayName)
                        }
                        val id = fileName.substringBeforeLast('.')
                        val displayName = parsedName ?: readDisplayName(uri)?.substringBeforeLast('.')?.trim()
                            ?.takeIf { it.isNotEmpty() }
                        documentUi {
                            val list = importedFontsList().filterNot { it.id == id }.toMutableList()
                            while (list.size >= MAX_BACKUP_FONTS) {
                                val removed = list.removeAt(0)
                                if (removed.file.isNotEmpty()) File(fontsDir, removed.file).delete()
                            }
                            val name = displayName ?: "Font ${list.size + 1}"
                            list += FontEntry(id, name, fileName)
                            saveImportedFonts(list)
                            customTypeface = typeface
                            preferences.edit()
                                .putString("font_id", id)
                                .putString("font", "custom")
                                .remove("custom_font")
                                .apply()
                            show(Page.SETTINGS)
                        }
                    }
                    EXPORT_BACKUP -> {
                        val prepared = File.createTempFile("backup-", ".zip", cacheDir)
                        try {
                            prepared.outputStream().use { Backup.write(it, snapshot, exportedNote, fontsDir) }
                            // SAF providers may return an empty placeholder from ACTION_CREATE_DOCUMENT.
                            checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { output ->
                                prepared.inputStream().use { it.copyTo(output) }
                            }
                            documentUi { toast(R.string.file_saved) }
                        } finally {
                            prepared.delete()
                        }
                    }
                    IMPORT_BACKUP -> prepareRestore(uri)
                }
            } catch (_: Exception) {
                documentUi { toast(R.string.file_invalid) }
            }
        }
        if (!accepted) toast(R.string.background_busy)
    }

    private fun readDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    private fun previewThemes(themes: List<CustomTheme>) {
        val primary = themes.first()
        val preview = label(themes.joinToString("\n") { themeDisplayName(it) }, 20).apply {
            setTextColor(primary.color("text"))
            setBackgroundColor(primary.color("background"))
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        dialogBuilder().setTitle(primary.name).setView(preview)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val list = importedThemesList().toMutableList()
                for (theme in themes) {
                    list.removeAll { it.storageKey == theme.storageKey }
                    list += theme
                }
                while (list.size > MAX_BACKUP_THEMES) {
                    list.removeAt(0)
                }
                saveImportedThemes(list)
                val edit = preferences.edit()
                if (themes.size > 1 && themes.any { !it.dark } && themes.any { it.dark }) {
                    val day = themes.first { !it.dark }
                    val night = themes.first { it.dark }
                    edit.putString("auto_day_id", day.storageKey)
                        .putString("auto_light", day.json.toString())
                        .putString("auto_night_id", night.storageKey)
                        .putString("auto_dark", night.json.toString())
                        .putString("theme_id", "auto")
                        .putInt("theme", 0)
                } else {
                    edit.putString("custom_theme", primary.json.toString())
                        .putString("theme_id", primary.storageKey)
                        .putInt("theme", 3)
                }
                edit.apply()
                show(Page.SETTINGS)
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private var restoreDialog: androidx.appcompat.app.AlertDialog? = null

    private fun prepareRestore(uri: Uri) {
        val staged = java.nio.file.Files.createTempDirectory(cacheDir.toPath(), "restore-").toFile()
        try {
            val values = checkNotNull(contentResolver.openInputStream(uri)).use { Backup.read(it, staged) }
            val targetFontId = values["font_id"] as? String
            val fontFileName = (values["imported_fonts"] as? String)?.let { raw ->
                val entries = org.json.JSONArray(raw)
                val index = (0 until entries.length()).firstOrNull {
                    entries.getJSONObject(it).getString("id") == targetFontId
                } ?: 0
                entries.getJSONObject(index).getString("file")
            }
            val typeface = fontFileName?.let { loadFontFile(File(staged, it)) }
            val stagedFonts = checkNotNull(staged.listFiles())
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    staged.deleteRecursively()
                    return@runOnUiThread
                }
                restoreDialog?.dismiss()
                var confirmed = false
                val dialog = dialogBuilder().setMessage(R.string.restore_warning)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        confirmed = true
                        restore(values, typeface, staged, stagedFonts)
                    }
                    .setNegativeButton(android.R.string.cancel, null).create()
                restoreDialog = dialog
                dialog.setOnDismissListener {
                    if (!confirmed) staged.deleteRecursively()
                    if (restoreDialog === dialog) restoreDialog = null
                }
                dialog.show()
            }
        } catch (failure: Exception) {
            staged.deleteRecursively()
            throw failure
        }
    }

    private fun restore(values: Map<String, Any>, typeface: Typeface?, staged: File, stagedFonts: Array<File>) {
        val restoredNote = values["note.md"] as? String
        val fontNames = stagedFonts.map { it.name }
        installingFontNames.addAll(fontNames)
        persistNote()
        restoring = true
        noteWorker.execute {
            val installed = mutableListOf<File>()
            var committed = false
            try {
                if (stagedFonts.isNotEmpty()) {
                    java.nio.file.Files.createDirectories(fontsDir.toPath())
                    for (font in stagedFonts) {
                        val dest = File(fontsDir, font.name)
                        java.nio.file.Files.move(font.toPath(), dest.toPath())
                        installed += dest
                    }
                }
                // Publish settings and the note journal together. Startup replays an interrupted note write.
                val previous = preferences.all
                val change = preferences.edit().clear()
                    .putBoolean("home_offer_seen", preferences.getBoolean("home_offer_seen", false))
                putRestorePreferences(change, values - "note.md")
                val pendingNote = restoredNote ?: previous[PENDING_RESTORE_NOTE] as? String
                if (pendingNote != null) change.putString(PENDING_RESTORE_NOTE, pendingNote)
                if (!change.commit()) {
                    putRestorePreferences(preferences.edit().clear(), previous).commit()
                    error("Could not commit restored settings")
                }
                committed = true
                val noteSaved = restoredNote == null || runCatching { persistNoteFile(restoredNote) }.isSuccess
                documentUi {
                    restoring = false
                    if (restoredNote != null) {
                        noteText = restoredNote
                        noteLoaded = true
                        noteDirty = false
                        ui.removeCallbacks(saveNote)
                        cachedNoteRender = null
                    }
                    cleanupUnusedFontFiles(importedFontsList().mapNotNull { it.file.takeIf(String::isNotEmpty) }.toSet())
                    customTypeface = typeface
                    activeGroup = null
                    drawerSnapshotDirty = true
                    show(Page.SETTINGS)
                    if (!noteSaved) toast(R.string.note_error)
                }
            } catch (_: Exception) {
                if (!committed) installed.forEach { it.delete() }
                documentUi {
                    restoring = false
                    toast(R.string.file_invalid)
                }
            } finally {
                installingFontNames.removeAll(fontNames.toSet())
                staged.deleteRecursively()
            }
        }
    }

    private fun putRestorePreferences(
        edit: android.content.SharedPreferences.Editor,
        values: Map<String, *>,
    ): android.content.SharedPreferences.Editor {
        for ((key, value) in values) when (value) {
            is String -> edit.putString(key, value)
            is Int -> edit.putInt(key, value)
            is Boolean -> edit.putBoolean(key, value)
            is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
        }
        return edit
    }

    private fun documentUi(action: () -> Unit) = runOnUiThread {
        if (!isFinishing && !isDestroyed) action()
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private var indexingInProgress = false
    private var indexRerunRequested = false
    private val indexRunnable = Runnable { runIndexApps() }

    private fun indexApps() {
        if (worker.isShutdown) return
        ui.removeCallbacks(indexRunnable)
        ui.post(indexRunnable)
    }

    private fun runIndexApps() {
        if (worker.isShutdown) return
        if (indexingInProgress) {
            indexRerunRequested = true
            return
        }
        if (!started) return
        indexingInProgress = true
        appIndexDirty = false
        val visualsChanged = appVisualsChanged
        appVisualsChanged = false
        val generation = appIconGeneration
        val pinIds = pins.toSet()
        val loadPins = enabled("app_icons") && pinIds.isNotEmpty()
        worker.submit(PRIORITY_HIGH) {
            val indexed = runCatching {
                launcher.getActivityList(null, Process.myUserHandle())
                    .filter { it.componentName.packageName != packageName }
                    .map { it to it.label.toString() }
                    .sortedWith(compareBy(java.text.Collator.getInstance()) { it.second })
                    .map { it.first }
            }.getOrNull()
            val pinIcons = if (indexed != null && loadPins) {
                val dpi = resources.displayMetrics.densityDpi
                indexed.mapNotNull { app ->
                    val id = key(app)
                    if (id in pinIds && icons.get(id) == null) {
                        runCatching { app.getIcon(dpi).constantState }.getOrNull()?.let { id to it }
                    } else null
                }
            } else emptyList()
            runOnUiThread {
                indexingInProgress = false
                if (isDestroyed) return@runOnUiThread
                if (generation != appIconGeneration) {
                    indexRerunRequested = false
                    if (started) indexApps()
                    return@runOnUiThread
                }
                for ((id, icon) in pinIcons) icons.put(id, icon)
                if (indexed == null) {
                    appIndexDirty = true
                    appVisualsChanged = appVisualsChanged || visualsChanged
                } else {
                    val unchanged = apps.size == indexed.size && apps.indices.all { i ->
                        apps[i].componentName == indexed[i].componentName &&
                            apps[i].user == indexed[i].user &&
                            apps[i].label == indexed[i].label
                    }
                    apps = indexed
                    if (!unchanged || visualsChanged) {
                        drawerSnapshotDirty = true
                        if (page == Page.HOME) show(Page.HOME) else refreshResults?.invoke()
                    }
                }
                if (indexRerunRequested) {
                    indexRerunRequested = false
                    runIndexApps()
                }
            }
        }
    }

    private fun appMenu(app: LauncherActivityInfo) {
        val id = key(app)
        val pinned = id in pins
        val packageUri = Uri.fromParts("package", app.componentName.packageName, null)
        val items = mutableListOf<Pair<Int, () -> Unit>>(
            (if (pinned) R.string.unpin else R.string.pin) to {
                if (!pinned && pins.size >= maxPins) {
                    Toast.makeText(this, R.string.pin_limit, Toast.LENGTH_SHORT).show()
                } else {
                    val updated = if (pinned) pins - id else pins + id
                    preferences.edit().putString("pins", updated.joinToString("|")).apply()
                    refreshAppViews()
                }
            },
        )
        if (page == Page.HOME && pinned && pins.size > 1) {
            items += R.string.move to {
                pinMoving = true
                show(Page.HOME)
            }
        }
        items += listOf(
            R.string.rename to {
                input(R.string.rename, preferences.getString("alias:$id", "").orEmpty()) { alias ->
                    preferences.edit().putString("alias:$id", alias.takeIf { it.isNotBlank() }).apply()
                    refreshAppViews()
                }
            },
            R.string.hide to {
                preferences.edit().putStringSet("hidden", hidden + id)
                    .putString("pins", (pins - id).joinToString("|")).apply()
                refreshAppViews()
            },
            R.string.group to { chooseGroup(id) },
        )
        if (page == Page.APPS && activeGroup != null) {
            items += R.string.remove_from_group to {
                preferences.edit().remove("group:$id").apply()
                refreshAppViews()
            }
        }
        items += listOf(
            R.string.app_info to { open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)) },
            R.string.uninstall to { open(Intent(Intent.ACTION_DELETE, packageUri)) },
        )
        dialogBuilder().setTitle(name(app))
            .paletteItems(items.map { getString(it.first) }.toTypedArray()) { _, position ->
                items[position].second()
            }.show()
    }

    private fun groupMenu(group: String, refresh: () -> Unit) {
        val ordered = groups
        val index = ordered.indexOf(group)
        val items = mutableListOf<Pair<Int, () -> Unit>>(
            R.string.rename_group to {
                input(R.string.rename_group, group) { updated ->
                    if (updated.isNotBlank() && updated != group) {
                        val edit = preferences.edit()
                        val newGroups = (ordered.toSet() - group) + updated
                        val newOrder = ordered.map { if (it == group) updated else it }.distinct()
                        edit.putStringSet("groups", newGroups)
                            .putString("group_order", org.json.JSONArray(newOrder).toString())
                        for ((k, v) in preferences.all) {
                            if (k.startsWith("group:") && v == group) edit.putString(k, updated)
                        }
                        if (activeGroup == group) activeGroup = updated
                        edit.apply()
                        drawerSnapshotDirty = true
                        refresh()
                    }
                }
            },
            R.string.delete_group to {
                val edit = preferences.edit()
                val newGroups = ordered.toSet() - group
                val newOrder = ordered.filterNot { it == group }
                edit.putStringSet("groups", newGroups)
                    .putString("group_order", org.json.JSONArray(newOrder).toString())
                for ((k, v) in preferences.all) {
                    if (k.startsWith("group:") && v == group) edit.remove(k)
                }
                if (activeGroup == group) activeGroup = null
                edit.apply()
                drawerSnapshotDirty = true
                refresh()
            },
        )
        if (index > 0) {
            items += R.string.move_left to {
                val updated = ordered.toMutableList()
                updated[index] = updated[index - 1].also { updated[index - 1] = updated[index] }
                preferences.edit().putString("group_order", org.json.JSONArray(updated).toString()).apply()
                refresh()
            }
        }
        if (index in 0 until ordered.lastIndex) {
            items += R.string.move_right to {
                val updated = ordered.toMutableList()
                updated[index] = updated[index + 1].also { updated[index + 1] = updated[index] }
                preferences.edit().putString("group_order", org.json.JSONArray(updated).toString()).apply()
                refresh()
            }
        }
        dialogBuilder().setTitle(group)
            .paletteItems(items.map { getString(it.first) }.toTypedArray()) { _, position ->
                items[position].second()
            }.show()
    }

    private fun refreshAppViews() {
        drawerSnapshotDirty = true
        if (page == Page.HOME) show(Page.HOME) else refreshResults?.invoke()
    }

    private fun chooseGroup(id: String) {
        val existing = groups
        val currentGroup = preferences.getString("group:$id", null)
        val checkedIndex = if (currentGroup != null && currentGroup in existing) existing.indexOf(currentGroup) + 2 else 1
        val titles = listOf(getString(R.string.new_group), getString(R.string.no_group)) + existing
        dialogBuilder().setTitle(R.string.group)
            .paletteItems(titles.toTypedArray(), checkedIndex) { _, position ->
                when (position) {
                    0 -> input(R.string.new_group, "") { group ->
                        if (group.isNotBlank()) {
                            val newOrder = if (group in existing) existing else existing + group
                            preferences.edit().putStringSet("groups", (existing + group).toSet())
                                .putString("group_order", org.json.JSONArray(newOrder).toString())
                                .putString("group:$id", group).apply()
                            refreshAppViews()
                        }
                    }
                    1 -> {
                        preferences.edit().remove("group:$id").apply()
                        refreshAppViews()
                    }
                    else -> {
                        preferences.edit().putString("group:$id", existing[position - 2]).apply()
                        refreshAppViews()
                    }
                }
            }.show()
    }

    private fun input(title: Int, initial: String, submit: (String) -> Unit) {
        val field = themedEditText().apply {
            setSingleLine()
            minHeight = dimension(R.dimen.settings_row_height)
            setTextColor(material.onSurface)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
            filters = arrayOf(android.text.InputFilter.LengthFilter(80))
            setText(initial)
            setSelection(length())
        }
        val container = TextInputLayout(material.context(this)).apply {
            setPadding(dimension(R.dimen.screen_gutter), 0, dimension(R.dimen.screen_gutter), 0)
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            typeface = selectedTypeface
            hint = getString(when (title) {
                R.string.weather_choose -> R.string.weather_city_hint
                R.string.rename -> R.string.rename_hint
                else -> title
            })
            val states = arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf())
            val colors = ColorStateList(states, intArrayOf(material.primary, material.onSurfaceVariant))
            setBoxStrokeColorStateList(colors)
            defaultHintTextColor = colors
            hintTextColor = colors
            addView(field, LinearLayout.LayoutParams(-1, -2))
        }
        val dialog = dialogBuilder().setTitle(if (title == R.string.rename) R.string.rename_title else title).setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ -> submit(field.text.toString()) }
            .setNegativeButton(android.R.string.cancel, null).create()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        field.requestFocus()
        field.post {
            if (field.isAttachedToWindow) {
                getSystemService(InputMethodManager::class.java)?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun launch(app: LauncherActivityInfo) {
        try {
            appLaunchStarted = timingStart()
            launcher.startMainActivity(app.componentName, app.user, null, null)
            recordTiming("Android launch call", appLaunchStarted)
            preferences.edit().putInt("count:${key(app)}", (launches(app) + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).apply()
            drawerSnapshotDirty = true
            if (page != Page.HOME) show(Page.HOME)
        } catch (_: RuntimeException) {
            appLaunchStarted = null
            Toast.makeText(this, R.string.unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openClock() {
        val packages = listOf("com.google.android.deskclock", "com.android.deskclock",
            "com.sec.android.app.clockpackage", "com.coloros.alarmclock", "com.huawei.deskclock")
        openFirst("clock_target", listOf(Intent(AlarmClock.ACTION_SHOW_ALARMS)) + packages.mapNotNull(packageManager::getLaunchIntentForPackage))
    }

    private fun openCalendar() {
        val today = CalendarContract.CONTENT_URI.buildUpon().appendPath("time")
            .appendPath(System.currentTimeMillis().toString()).build()
        openFirst("calendar_target", listOf(Intent(Intent.ACTION_VIEW, today),
            Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALENDAR)) +
            listOf("com.google.android.calendar", "com.android.calendar", "com.samsung.android.calendar")
                .mapNotNull(packageManager::getLaunchIntentForPackage))
    }

    private fun openFirst(preferenceKey: String, intents: List<Intent>) {
        val saved = preferences.getString(preferenceKey, null)?.let { android.content.ComponentName.unflattenFromString(it) }
        val preferred = saved?.let { Intent.makeMainActivity(it) }
        for (intent in listOfNotNull(preferred) + intents) {
            try {
                startActivity(intent)
                return
            } catch (_: android.content.ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        val choices = apps.filter { key(it) !in hidden }
        if (choices.isEmpty()) {
            toast(R.string.unavailable)
            return
        }
        dialogBuilder().setTitle(R.string.pick_handler)
            .paletteItems(choices.map(::name).toTypedArray()) { _, index ->
                val app = choices[index]
                preferences.edit().putString(preferenceKey, key(app)).apply()
                launch(app)
            }.show()
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            toast(R.string.unavailable)
        } catch (_: SecurityException) {
            toast(R.string.unavailable)
        }
    }

    private fun openNotifications(quickSettings: Boolean = false) {
        if (!NotificationsService.openPanel(quickSettings)) {
            dialogBuilder().setMessage(R.string.notifications_description)
                .setPositiveButton(android.R.string.ok) { _, _ -> open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
    }

    @Deprecated("Legacy permission callback")
    override fun onRequestPermissionsResult(request: Int, permissions: Array<String>, results: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(request, permissions, results)
        if (request == CALENDAR_PERMISSION && canReadCalendar) {
            if (selectedCalendars == null) preferences.edit().putBoolean("show_calendar", true).apply()
            if (page == Page.HOME && enabled("show_calendar", canReadCalendar)) observeCalendar()
            chooseCalendars()
        }
    }

    private var cachedCalendarSelection: Set<String>? = null
    private var cachedCalendarIds: Set<String>? = null
    private var calendarIdsVersion = 0

    private fun invalidateCalendarIds() {
        cachedCalendarSelection = null
        cachedCalendarIds = null
        calendarIdsVersion++
    }

    private fun observeCalendar() {
        if (!started || page != Page.HOME || !canReadCalendar || !enabled("show_calendar", canReadCalendar)) return
        if (!observingCalendar) {
            invalidateCalendarIds()
            contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, calendarObserver)
            observingCalendar = true
        }
        refreshCalendar()
    }

    private fun unobserveCalendar() {
        if (observingCalendar) {
            contentResolver.unregisterContentObserver(calendarObserver)
            observingCalendar = false
        }
    }

    private fun chooseCalendars() {
        val accepted = worker.submit(PRIORITY_MEDIUM) {
            val available = runCatching { availableCalendars(contentResolver) }.getOrDefault(emptyList())
            documentUi {
                if (page != Page.SETTINGS) return@documentUi
                if (available.isEmpty()) {
                    toast(R.string.calendar_unavailable)
                    return@documentUi
                }
                val choices = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    val inset = dimension(R.dimen.screen_gutter)
                    setPadding(inset, 0, inset, 0)
                }
                val allKeys = available.map { it.key }.toSet()
                val tint = material.selectionTint()
                val selected = (selectedCalendars ?: allKeys).toMutableSet()
                for (calendar in available) {
                    choices.addView(com.google.android.material.checkbox.MaterialCheckBox(material.context(this)).apply {
                        text = calendar.label
                        textSize = moduleSize("font_size_settings", 17).toFloat()
                        typeface = selectedTypeface
                        setTextColor(material.onSurface)
                        minHeight = dimension(R.dimen.touch_target)
                        isChecked = calendar.key in selected
                        buttonTintList = tint
                        buttonIconTintList = ColorStateList.valueOf(material.onPrimary)
                        setOnCheckedChangeListener { _, checked ->
                            if (checked) selected.add(calendar.key) else selected.remove(calendar.key)
                        }
                    }, LinearLayout.LayoutParams(-1, -2))
                }
                dialogBuilder().setTitle(R.string.calendar_settings)
                    .setView(ScrollView(this).apply { addView(choices) })
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val selection = selected.intersect(allKeys)
                        invalidateCalendarIds()
                        preferences.edit().putStringSet("calendars", selection.takeUnless { it == allKeys }).putBoolean("show_calendar", selection.isNotEmpty()).apply()
                        refreshCalendar()
                    }.setNegativeButton(android.R.string.cancel, null).show()
            }
        }
        if (!accepted) toast(R.string.background_busy)
    }

    private fun refreshCalendar() {
        if (!started || page != Page.HOME || !canReadCalendar || calendarView == null) return
        if (calendarRead) {
            calendarRefreshPending = true
            return
        }
        val selection = selectedCalendars
        val idsVersion = calendarIdsVersion
        val cachedIds = if (selection != null && selection == cachedCalendarSelection) cachedCalendarIds else null
        calendarRead = worker.submit(PRIORITY_HIGH) {
            var resolvedIds: Set<String>? = null
            val result = runCatching {
                resolvedIds = if (selection == null) null else cachedIds ?: availableCalendars(contentResolver)
                    .filter { it.key in selection }.map { it.id }.toSet()
                calendarEntries(contentResolver, selection, Instant.now(), resolvedIds)
            }
            documentUi {
                if (idsVersion == calendarIdsVersion && selection != null && resolvedIds != null && selection == selectedCalendars) {
                    cachedCalendarSelection = selection
                    cachedCalendarIds = resolvedIds
                }
                calendarRead = false
                if (calendarRefreshPending || idsVersion != calendarIdsVersion || selection != selectedCalendars) {
                    calendarRefreshPending = false
                    refreshCalendar()
                    return@documentUi
                }
                val entries = result.getOrDefault(emptyList())
                calendarLoadFailed = result.isFailure
                dayEvents = entries
                drawCalendar()
                ui.removeCallbacks(refreshAtEventEnd)
                if (started && page == Page.HOME) {
                    val now = System.currentTimeMillis()
                    val next = entries.asSequence().filterNot { it.allDay }.map { it.end }.filter { it >= now }.minOrNull()
                    if (next != null) ui.postDelayed(refreshAtEventEnd, next - now + 1)
                }
            }
        }
    }

    private fun drawCalendar(maxVisible: Int = 10) {
        val view = calendarView ?: return
        val entries = dayEvents
        if (entries.isEmpty()) {
            view.text = getString(when {
                !canReadCalendar -> R.string.calendar_permission_needed
                calendarLoadFailed -> R.string.calendar_unavailable
                else -> R.string.calendar_today_empty
            })
            view.visibility = View.VISIBLE
            return
        }
        val limit = maxVisible.coerceIn(1, 10)
        val now = System.currentTimeMillis()
        val visible = if (entries.size > limit) entries.take((limit - 1).coerceAtLeast(1)) else entries
        val text = android.text.SpannableStringBuilder()
        visible.forEachIndexed { index, entry ->
            if (index > 0) text.append('\n')
            val start = text.length
            val time = if (entry.allDay) getString(R.string.calendar_all_day) else formatTime(Date(entry.start))
            text.append("$time  ${entry.title}")
            if (!entry.allDay && entry.end < now) {
                text.setSpan(
                    android.text.style.ForegroundColorSpan(material.onSurfaceVariant),
                    start,
                    text.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        if (entries.size > visible.size) {
            text.append("\n+${entries.size - visible.size}")
        }
        view.text = text
        view.visibility = View.VISIBLE
    }

    private fun saveWeatherCity(selected: City) {
        citySearchId++
        queuedCitySearch?.let(weatherWorker::remove)
        queuedCitySearch = null
        preferences.edit().putString("weather_city", selected.json().toString()).apply()
        lastAttempt = null
        show(Page.HOME)
    }

    private fun chooseCity() {
        input(R.string.weather_choose, "") { rawQuery ->
            val query = rawQuery.trim()
            if (query.length < 2) {
                toast(R.string.weather_short_query)
                return@input
            }
            val coordinates = try {
                City.fromCoordinateQuery(query)
            } catch (_: IllegalArgumentException) {
                toast(R.string.weather_coordinates_invalid)
                return@input
            }
            if (coordinates != null) {
                saveWeatherCity(coordinates)
                return@input
            }
            val searchId = ++citySearchId
            val language = resources.configuration.locales[0].language
            queuedCitySearch?.let(weatherWorker::remove)
            val task = Runnable {
                if (searchId != citySearchId) return@Runnable
                val matches = runCatching { WeatherApi.search(query, language) }.getOrNull()
                documentUi {
                    if (searchId != citySearchId) return@documentUi
                    queuedCitySearch = null
                    if (page != Page.SETTINGS || !started) return@documentUi
                    when {
                        matches == null -> toast(R.string.weather_unavailable)
                        matches.isEmpty() -> toast(R.string.weather_no_matches)
                        else -> dialogBuilder().setTitle(R.string.weather_choose)
                            .paletteItems(matches.map { it.label }.toTypedArray()) { _, position ->
                                saveWeatherCity(matches[position])
                            }.show()
                    }
                }
            }
            queuedCitySearch = task
            weatherWorker.execute(task)
        }
    }

    private fun updateWeather() {
        val visible = page == Page.HOME || (page == Page.SETTINGS && section == Section.HOME)
        if (!started || !visible || homeWeather == null || weatherLoading) return
        val selected = city ?: return
        if (!weatherCacheLoaded) {
            weatherLoading = true
            weatherWorker.execute {
                val saved = weatherCache.getString("current_v3", null)?.let {
                    runCatching { CurrentWeather.read(JSONObject(it)) }.getOrNull()
                }
                documentUi {
                    weatherLoading = false
                    weatherCacheLoaded = true
                    cachedWeather = saved
                    updateWeather()
                }
            }
            return
        }
        val nextWeather = weatherText()
        homeWeather?.let {
            if (it.text.toString() != nextWeather) it.text = nextWeather
            val description = weatherText(useIcon = false)
            if (it.contentDescription != description) it.contentDescription = description
        }
        val now = System.currentTimeMillis()
        val provider = weatherProvider
        val request = selected to provider
        val last = lastAttempt?.takeIf { it.first == request }
        val cooldown = if (last?.third == true) weatherInterval else WEATHER_RETRY_MS
        if (last != null && android.os.SystemClock.elapsedRealtime() - last.second < cooldown) return
        if (cachedWeather?.let { it.city == selected && it.provider == provider && now - it.fetched in 0L until weatherInterval } == true) return
        lastAttempt = Triple(request, android.os.SystemClock.elapsedRealtime(), false)
        weatherLoading = true
        weatherWorker.execute {
            val latest = runCatching { WeatherApi.current(selected, provider) }.getOrNull()
            documentUi {
                weatherLoading = false
                if (latest != null) {
                    lastAttempt = Triple(request, android.os.SystemClock.elapsedRealtime(), true)
                }
                if (city == selected && weatherProvider == provider && latest != null) {
                    cachedWeather = latest
                    weatherCache.edit().putString("current_v3", latest.json().toString()).apply()
                }
                updateWeather()
            }
        }
    }

    private fun performGesture(action: Int) {
        when (action) {
            GESTURE_NOTIFICATIONS -> openNotifications()
            GESTURE_QUICK_SETTINGS -> openNotifications(quickSettings = true)
            GESTURE_SETTINGS -> show(Page.SETTINGS)
            GESTURE_APPS -> show(Page.APPS)
            GESTURE_NOTE -> show(Page.NOTE)
        }
    }

    private fun weatherText(useIcon: Boolean = true): String {
        val report = cachedWeather?.takeIf { it.city == city && it.provider == weatherProvider } ?: return getString(R.string.weather_unavailable)
        val (condition, glyph) = when (report.code) {
            0, 1 -> R.string.weather_clear to "\uE30D"
            2 -> R.string.weather_partly_cloudy to "\uE302"
            3 -> R.string.weather_clouds to "\uE312"
            45, 48 -> R.string.weather_fog to "\uE313"
            51, 53, 55 -> R.string.weather_drizzle to "\uE31B"
            56, 57 -> R.string.weather_freezing_drizzle to "\uE316"
            61, 63, 65 -> R.string.weather_rain to "\uE318"
            66, 67 -> R.string.weather_freezing_rain to "\uE316"
            71, 73, 75, 77, 85, 86 -> R.string.weather_snow to "\uE31A"
            80, 81, 82 -> R.string.weather_showers to "\uE319"
            95, 97 -> R.string.weather_thunder to "\uE31D"
            96, 99 -> R.string.weather_thunder_hail to "\uE31C"
            WEATHER_SLEET -> R.string.weather_sleet to "\uE3AD"
            WEATHER_SLEET_THUNDER -> R.string.weather_sleet_thunder to "\uE31D"
            WEATHER_SNOW_THUNDER -> R.string.weather_snow_thunder to "\uE31D"
            WEATHER_ICE_PELLETS -> R.string.weather_ice_pellets to "\uE314"
            WEATHER_HAZE -> R.string.weather_haze to "\uE3AE"
            WEATHER_DUST -> R.string.weather_dust to "\uE35D"
            WEATHER_SANDSTORM -> R.string.weather_sandstorm to "\uE37A"
            WEATHER_SMOKE -> R.string.weather_smoke to "\uE35C"
            WEATHER_SMOG -> R.string.weather_smog to "\uE36D"
            WEATHER_BLOWING_SNOW -> R.string.weather_blowing_snow to "\uE35E"
            else -> R.string.weather_unknown to null
        }
        val celsius = kotlin.math.round(report.celsius).toInt()
        val fahrenheit = kotlin.math.round(report.celsius * 9.0 / 5.0 + 32.0).toInt()
        val format = preferences.getInt("weather_format", 0)
        val icon = if (useIcon && format in WEATHER_FORMAT_C_ICON..WEATHER_FORMAT_F_ICON) {
            val paint = android.graphics.Paint().apply { typeface = selectedTypeface }
            weatherPhaseGlyphs(report.code, report.isDay).firstOrNull(paint::hasGlyph)
                ?: glyph?.takeIf(paint::hasGlyph)
        } else null
        val description = getString(condition)
        val text = when {
            icon != null -> {
                val temperature = if (format == WEATHER_FORMAT_F_ICON) {
                    getString(R.string.weather_current_short_f, fahrenheit)
                } else {
                    getString(R.string.weather_current_short_c, celsius)
                }
                "$temperature $icon"
            }
            format == 1 -> getString(R.string.weather_current_short_c, celsius)
            format == 2 || format == WEATHER_FORMAT_F_ICON -> getString(R.string.weather_current_f, fahrenheit, description)
            format == 3 -> getString(R.string.weather_current_short_f, fahrenheit)
            else -> getString(R.string.weather_current, celsius, description)
        }
        return if (System.currentTimeMillis() - report.fetched >= weatherInterval) {
            getString(R.string.weather_stale, text)
        } else text
    }

    private var cachedTimeFormatKey: String? = null
    private var cachedTimeFormat: java.text.DateFormat? = null
    private var cachedDateFormatKey: String? = null
    private var cachedDateFormat: java.text.DateFormat? = null

    private fun invalidateClockFormats() {
        cachedTimeFormat = null
        cachedDateFormat = null
    }

    private fun formatTime(value: Date): String {
        val mode = preferences.getInt("time_format", 0)
        val locale = java.util.Locale.getDefault()
        val key = "$mode:${locale.toLanguageTag()}:${DateFormat.is24HourFormat(this)}"
        val resolved = (if (key == cachedTimeFormatKey) cachedTimeFormat else null) ?: when (mode) {
            1 -> java.text.SimpleDateFormat("HH:mm", locale)
            2 -> java.text.SimpleDateFormat("h:mm a", locale)
            else -> DateFormat.getTimeFormat(this)
        }.also {
            cachedTimeFormatKey = key
            cachedTimeFormat = it
        }
        return resolved.format(value)
    }

    private fun formatDate(value: Date): String {
        val mode = preferences.getInt("date_format", 0)
        val locale = java.util.Locale.getDefault()
        val key = "$mode:${locale.toLanguageTag()}"
        val resolved = (if (key == cachedDateFormatKey) cachedDateFormat else null) ?: when (mode) {
            1 -> java.text.SimpleDateFormat("EEEE, d MMMM", locale)
            2 -> java.text.SimpleDateFormat("EEE, d MMM", locale)
            3 -> java.text.SimpleDateFormat("dd.MM.yyyy", locale)
            4 -> java.text.SimpleDateFormat("yyyy-MM-dd", locale)
            else -> DateFormat.getLongDateFormat(this)
        }.also {
            cachedDateFormatKey = key
            cachedDateFormat = it
        }
        return resolved.format(value)
    }

    private fun updateClock() {
        val clockView = clock
        val dateView = date
        if (clockView == null && dateView == null) return
        val now = Date()
        clockView?.let {
            val timeStr = formatTime(now)
            if (it.text.toString() != timeStr) it.text = timeStr
        }
        dateView?.let {
            val dateStr = formatDate(now)
            if (it.text.toString() != dateStr) it.text = dateStr
        }
    }

    private fun action(text: String, size: Int = 18, click: () -> Unit): TextView = label(text, size).also {
        it.setOnClickListener { click() }
        screen.addView(it)
    }

    private fun dimension(id: Int) = resources.getDimensionPixelSize(id)

    private fun themedEditText() = TextInputEditText(material.context(this)).apply {
        typeface = selectedTypeface
        highlightColor = material.secondaryContainer
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            textCursorDrawable?.mutate()?.let { it.setTint(material.primary); textCursorDrawable = it }
            textSelectHandle?.mutate()?.let { it.setTint(material.primary); setTextSelectHandle(it) }
            textSelectHandleLeft?.mutate()?.let { it.setTint(material.primary); setTextSelectHandleLeft(it) }
            textSelectHandleRight?.mutate()?.let { it.setTint(material.primary); setTextSelectHandleRight(it) }
        }
    }

    private fun styledField() = themedEditText().apply {
        val inset = dimension(R.dimen.screen_spacing)
        minHeight = dimension(R.dimen.settings_row_height)
        setPadding(inset, inset, inset, inset)
        background = material.shape(material.surfaceContainer, dimension(R.dimen.field_radius).toFloat())
        setTextColor(material.onSurface)
        setHintTextColor(material.onSurfaceVariant)
    }

    private fun label(value: String, size: Int) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        gravity = Gravity.CENTER_VERTICAL or when (preferences.getInt("alignment", 0)) {
            1 -> Gravity.CENTER_HORIZONTAL
            2 -> Gravity.RIGHT
            else -> Gravity.LEFT
        }
        minHeight = dimension(R.dimen.touch_target)
        setTextColor(themeTextColor)
        typeface = selectedTypeface
    }

    private fun key(app: LauncherActivityInfo) = app.componentName.flattenToString()
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private val noteWorker = Executors.newSingleThreadExecutor()
        private val installingFontNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private const val PENDING_RESTORE_NOTE = "pending_restore_note"
        private const val GESTURE_NONE = 0
        private const val GESTURE_NOTIFICATIONS = 1
        private const val GESTURE_SETTINGS = 2
        private const val GESTURE_APPS = 3
        private const val GESTURE_NOTE = 4
        private const val GESTURE_SPLIT_SHADE = 5
        private const val GESTURE_QUICK_SETTINGS = 6
        private const val DEFAULT_MAX_PINS = 5
        private const val CALENDAR_PERMISSION = 20
        private const val WEATHER_RETRY_MS = 60_000L
        private const val IMPORT_THEME = 1
        private const val EXPORT_THEME = 2
        private const val IMPORT_FONT = 3
        private const val IMPORT_BACKUP = 4
        private const val EXPORT_BACKUP = 5
        private const val EXPORT_PERFORMANCE = 6
        private val performanceTimings = ArrayDeque<String>()
        private const val WindowInsetsControllerFlags =
            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
    }
}
