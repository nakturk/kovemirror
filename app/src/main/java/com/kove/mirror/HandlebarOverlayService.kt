package com.kove.mirror

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Floating system overlay service that renders the handlebar action mode selector.
 * Uses WindowManager with TYPE_APPLICATION_OVERLAY to draw over other apps.
 *
 * Requires: Settings.ACTION_MANAGE_OVERLAY_PERMISSION
 */
class HandlebarOverlayService : Service() {

    companion object {
        @Volatile var instance: HandlebarOverlayService? = null
            private set

        private const val AUTO_HIDE_DELAY_MS = 5000L

        fun startService(context: Context) {
            val intent = Intent(context, HandlebarOverlayService::class.java)
            context.startService(intent)
        }

        fun stopService(context: Context) {
            context.stopService(Intent(context, HandlebarOverlayService::class.java))
        }
    }

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var menuContainer: LinearLayout? = null
    private var activeModeIndicator: TextView? = null
    private var indicatorView: View? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable { hideMenu() }
    private val allModes = HandlebarActionMode.entries.toList()
    private val menuItemViews = mutableListOf<TextView>()
    private var lastAccessibilityWarnMs = 0L

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        // Register handlebar callbacks
        HandlebarKeyManager.onOverlayToggle = { show ->
            if (show) showMenu() else hideMenu()
        }
        HandlebarKeyManager.onHighlightChanged = { idx ->
            updateHighlight(idx)
            resetAutoHide()
        }
        HandlebarKeyManager.onModeActivated = { mode ->
            showActiveModeIndicator(mode)
        }
        HandlebarKeyManager.onActionDispatch = { mode, key ->
            executeAction(mode, key)
        }

        // Show persistent small active-mode indicator
        createIndicatorView()

        DebugLogger.info("🎮 HandlebarOverlayService started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (indicatorView == null) {
            createIndicatorView()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        HandlebarKeyManager.onOverlayToggle = null
        HandlebarKeyManager.onHighlightChanged = null
        HandlebarKeyManager.onModeActivated = null
        HandlebarKeyManager.onActionDispatch = null
        removeOverlayView()
        removeIndicatorView()
        instance = null
        DebugLogger.info("🎮 HandlebarOverlayService stopped")
        super.onDestroy()
    }

    // ─── Overlay Menu ─────────────────────────────────────────

    private fun showMenu() {
        mainHandler.post {
            if (indicatorView == null) {
                createIndicatorView()
            }
            if (overlayView != null) {
                // Already showing, just update
                updateHighlight(HandlebarKeyManager.highlightedIndex)
                overlayView?.visibility = View.VISIBLE
                resetAutoHide()
                return@post
            }
            createOverlayView()
            resetAutoHide()
        }
    }

    private fun hideMenu() {
        mainHandler.post {
            mainHandler.removeCallbacks(autoHideRunnable)
            overlayView?.visibility = View.GONE
            if (HandlebarKeyManager.isOverlayMenuOpen) {
                HandlebarKeyManager.forceCloseOverlayMenu()
            }
        }
    }

    private fun resetAutoHide() {
        mainHandler.removeCallbacks(autoHideRunnable)
        mainHandler.postDelayed(autoHideRunnable, AUTO_HIDE_DELAY_MS)
    }

    private fun createOverlayView() {
        val dp = { value: Int ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
        }

        // Root container
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#DD1A1A2E"))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        // Title
        val titleTv = TextView(this).apply {
            text = getString(R.string.handlebar_mode_title)
            setTextColor(Color.parseColor("#AAAACC"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(8))
        }
        rootLayout.addView(titleTv)

        // Menu items
        menuItemViews.clear()
        for ((idx, mode) in allModes.withIndex()) {
            val itemTv = TextView(this).apply {
                text = "  ${mode.getDisplayName(this@HandlebarOverlayService)}"
                setTextColor(Color.WHITE)
                textSize = 14f
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setBackgroundColor(Color.TRANSPARENT)
            }
            menuItemViews.add(itemTv)
            rootLayout.addView(itemTv)
        }

        // Active UP/DOWN mode indicator at bottom
        val activeModeTv = TextView(this).apply {
            text = "✅ ▲▼: ${HandlebarKeyManager.activeUpDownMode.getDisplayName(this@HandlebarOverlayService)}"
            setTextColor(Color.parseColor("#4CAF50"))
            textSize = 11f
            setPadding(0, dp(8), 0, 0)
        }
        rootLayout.addView(activeModeTv)

        menuContainer = rootLayout

        // WindowManager params
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(70)
        }

        try {
            windowManager?.addView(rootLayout, params)
            overlayView = rootLayout
            updateHighlight(HandlebarKeyManager.highlightedIndex)
        } catch (e: Exception) {
            DebugLogger.error("❌ Failed to show menu: ${e.message}")
        }
    }

    private fun updateHighlight(selectedIndex: Int) {
        val count = menuItemViews.size
        for (i in 0 until count) {
            val tv = menuItemViews.getOrNull(i) ?: continue
            val mode = allModes.getOrNull(i) ?: continue
            val modeName = mode.getDisplayName(this)
            if (i == selectedIndex) {
                tv.text = "▶ $modeName"
                tv.setBackgroundColor(Color.parseColor("#2979FF"))
                tv.setTypeface(null, Typeface.BOLD)
            } else {
                tv.text = "  $modeName"
                tv.setBackgroundColor(Color.TRANSPARENT)
                tv.setTypeface(null, Typeface.NORMAL)
            }
        }
    }

    private fun removeOverlayView() {
        try {
            overlayView?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {}
        overlayView = null
        menuContainer = null
        menuItemViews.clear()
    }

    // ─── Small Active Mode Indicator (always visible) ─────────

    private fun createIndicatorView() {
        if (indicatorView != null || !android.provider.Settings.canDrawOverlays(this)) return

        val dp = { value: Int ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
        }

        val tv = TextView(this).apply {
            text = "🎮 ▲▼: ${HandlebarKeyManager.activeUpDownMode.getDisplayName(this@HandlebarOverlayService)}"
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setBackgroundColor(Color.parseColor("#CC000000"))
        }
        activeModeIndicator = tv

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(8)
            y = dp(4)
        }

        try {
            windowManager?.addView(tv, params)
            indicatorView = tv
        } catch (e: Exception) {
            activeModeIndicator = null
            DebugLogger.error("❌ Failed to add indicator: ${e.message}")
        }
    }

    private fun showActiveModeIndicator(mode: HandlebarActionMode) {
        mainHandler.post {
            if (indicatorView == null) {
                createIndicatorView()
            }
            val modeName = mode.getDisplayName(this)
            activeModeIndicator?.text = "🎮 ▲▼: $modeName"
            Toast.makeText(this, getString(R.string.toast_handlebar_mode_assigned, modeName), Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeIndicatorView() {
        try {
            indicatorView?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {}
        indicatorView = null
        activeModeIndicator = null
    }

    // ─── Action Executor ────────────────────────────────────────

    private fun dispatchMediaKey(keyCode: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun adjustSystemVolume(direction: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustVolume(direction, AudioManager.FLAG_SHOW_UI)
    }

    private fun dispatchDirectMapAction(
        actionName: String,
        action: (MapStateHolder.DirectMapController) -> Boolean
    ): Boolean {
        var handled = false
        MapStateHolder.carMapController?.let { controller ->
            if (action(controller)) {
                DebugLogger.info("🚗 [Android Auto] Handlebar $actionName")
                handled = true
            }
        }
        MapStateHolder.tftMapController?.let { controller ->
            if (action(controller)) {
                DebugLogger.info("🏍️ [TFT Presentation] Handlebar $actionName")
                handled = true
            }
        }
        MapStateHolder.phoneMapController?.let { controller ->
            if (action(controller)) {
                DebugLogger.info("🗺️ [MapActivity] Handlebar $actionName")
                handled = true
            }
        }
        return handled
    }

    private fun requireAccessibilityService(): KoveAccessibilityService? {
        val svc = KoveAccessibilityService.instance
        if (svc != null) return svc
        val enabledInSettings = KoveAccessibilityService.isEnabledInSettings(this)
        if (enabledInSettings) {
            DebugLogger.warning("⚠️ Accessibility Service enabled in settings but NOT bound/running - toggle OFF/ON in Accessibility settings")
        } else {
            DebugLogger.warning("⚠️ Accessibility Service not running - cannot dispatch gesture action")
        }
        val now = System.currentTimeMillis()
        if (now - lastAccessibilityWarnMs >= 4000L) {
            lastAccessibilityWarnMs = now
            val msgRes = if (enabledInSettings) {
                R.string.toast_restart_accessibility
            } else {
                R.string.toast_enable_accessibility
            }
            mainHandler.post {
                Toast.makeText(this, getString(msgRes), Toast.LENGTH_LONG).show()
            }
        }
        return null
    }

    private fun executeAction(mode: HandlebarActionMode, key: HandlebarKey) {
        when (mode) {
            HandlebarActionMode.MY_LOCATION -> {
                DebugLogger.info("🎮 Action: Get back to my location")
                Toast.makeText(this, getString(R.string.toast_my_location), Toast.LENGTH_SHORT).show()
                if (!dispatchDirectMapAction("Recenter") { it.recenter() }) {
                    val intent = Intent("com.kove.mirror.ACTION_MY_LOCATION").setPackage(packageName)
                    sendBroadcast(intent)
                }
            }
            HandlebarActionMode.TOGGLE_3D -> {
                DebugLogger.info("🎮 Action: Toggle 3D / 2D Map")
                Toast.makeText(this, getString(R.string.handlebar_mode_toggle_3d), Toast.LENGTH_SHORT).show()
                if (!dispatchDirectMapAction("Toggle 3D/Layer") { it.toggle3dOrLayer() }) {
                    val intent = Intent("com.kove.mirror.ACTION_TOGGLE_3D").setPackage(packageName)
                    sendBroadcast(intent)
                }
            }
            HandlebarActionMode.ZOOM -> {
                when (key) {
                    HandlebarKey.UP -> {
                        DebugLogger.info("🎮 Action: Zoom In")
                        if (!dispatchDirectMapAction("Zoom In") { it.zoomIn() }) {
                            requireAccessibilityService()?.performZoom(zoomIn = true)
                        }
                    }
                    HandlebarKey.DOWN -> {
                        DebugLogger.info("🎮 Action: Zoom Out")
                        if (!dispatchDirectMapAction("Zoom Out") { it.zoomOut() }) {
                            requireAccessibilityService()?.performZoom(zoomIn = false)
                        }
                    }
                    HandlebarKey.ENTER -> {
                        if (!dispatchDirectMapAction("Recenter") { it.recenter() }) {
                            val intent = Intent("com.kove.mirror.ACTION_MY_LOCATION").setPackage(packageName)
                            sendBroadcast(intent)
                        }
                    }
                    else -> {}
                }
            }
            HandlebarActionMode.PAN_VERTICAL -> {
                when (key) {
                    HandlebarKey.UP -> {
                        DebugLogger.info("🎮 Action: Pan Up")
                        if (!dispatchDirectMapAction("Pan Up") { it.pan("up") }) {
                            requireAccessibilityService()?.performPan("up")
                        }
                    }
                    HandlebarKey.DOWN -> {
                        DebugLogger.info("🎮 Action: Pan Down")
                        if (!dispatchDirectMapAction("Pan Down") { it.pan("down") }) {
                            requireAccessibilityService()?.performPan("down")
                        }
                    }
                    HandlebarKey.ENTER -> {
                        if (!dispatchDirectMapAction("Recenter") { it.recenter() }) {
                            val intent = Intent("com.kove.mirror.ACTION_MY_LOCATION").setPackage(packageName)
                            sendBroadcast(intent)
                        }
                    }
                    else -> {}
                }
            }
            HandlebarActionMode.PAN_HORIZONTAL -> {
                when (key) {
                    HandlebarKey.UP -> {
                        DebugLogger.info("🎮 Action: Pan Left")
                        if (!dispatchDirectMapAction("Pan Left") { it.pan("left") }) {
                            requireAccessibilityService()?.performPan("left")
                        }
                    }
                    HandlebarKey.DOWN -> {
                        DebugLogger.info("🎮 Action: Pan Right")
                        if (!dispatchDirectMapAction("Pan Right") { it.pan("right") }) {
                            requireAccessibilityService()?.performPan("right")
                        }
                    }
                    HandlebarKey.ENTER -> {
                        if (!dispatchDirectMapAction("Recenter") { it.recenter() }) {
                            val intent = Intent("com.kove.mirror.ACTION_MY_LOCATION").setPackage(packageName)
                            sendBroadcast(intent)
                        }
                    }
                    else -> {}
                }
            }
            HandlebarActionMode.MEDIA_TRACK -> {
                when (key) {
                    HandlebarKey.UP -> {
                        DebugLogger.info("🎮 Action: Next Track")
                        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                    }
                    HandlebarKey.DOWN -> {
                        DebugLogger.info("🎮 Action: Previous Track")
                        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                    }
                    HandlebarKey.ENTER -> {
                        DebugLogger.info("🎮 Action: Play/Pause Toggle")
                        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    }
                    else -> {}
                }
            }
            HandlebarActionMode.VOLUME -> {
                when (key) {
                    HandlebarKey.UP -> {
                        DebugLogger.info("🎮 Action: Volume Up")
                        adjustSystemVolume(AudioManager.ADJUST_RAISE)
                    }
                    HandlebarKey.DOWN -> {
                        DebugLogger.info("🎮 Action: Volume Down")
                        adjustSystemVolume(AudioManager.ADJUST_LOWER)
                    }
                    HandlebarKey.ENTER -> {
                        DebugLogger.info("🎮 Action: Play/Pause Toggle")
                        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    }
                    else -> {}
                }
            }
            HandlebarActionMode.PLAY -> {
                if (key == HandlebarKey.ENTER) {
                    DebugLogger.info("🎮 Action: Media Play")
                    dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
                }
            }
            HandlebarActionMode.PAUSE -> {
                if (key == HandlebarKey.ENTER) {
                    DebugLogger.info("🎮 Action: Media Pause")
                    dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
                }
            }
            HandlebarActionMode.APP_SWITCH -> {
                when (key) {
                    HandlebarKey.UP -> {
                        DebugLogger.info("🎮 Action: Next App")
                        requireAccessibilityService()?.performAppSwitch(next = true)
                    }
                    HandlebarKey.DOWN -> {
                        DebugLogger.info("🎮 Action: Previous App")
                        requireAccessibilityService()?.performAppSwitch(next = false)
                    }
                    HandlebarKey.ENTER -> {
                        DebugLogger.info("🎮 Action: App Switcher")
                        requireAccessibilityService()?.performAppSwitch(next = true)
                    }
                    else -> {}
                }
            }
            HandlebarActionMode.RELAUNCH_STREAM -> {
                DebugLogger.info("🎮 Action: One-Touch Relaunch Stream")
                Toast.makeText(this, getString(R.string.toast_relaunching_stream), Toast.LENGTH_SHORT).show()
                MirrorService.runningInstance?.relaunchStream()
            }
        }
    }
}
