package com.quicklauncher.app.recents

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.widget.FrameLayout
import android.view.View
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.quicklauncher.app.MainActivity
import com.quicklauncher.app.R
import com.quicklauncher.app.launcherApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Persistent foreground service that owns the fullscreen TYPE_APPLICATION_OVERLAY window used
 * for the HyperOS-style recents animation, and keeps a localhost link to the root helper.
 *
 * Keeping the service (and its overlay window) alive means showing the overview only flips a
 * few WindowManager flags, so the first frame can be drawn within a couple of milliseconds of
 * the helper reporting gesture progress.
 */
class RecentsOverlayService : Service() {
    companion object {
        const val ACTION_START = "com.quicklauncher.app.recents.action.START"
        const val ACTION_DISABLE = "com.quicklauncher.app.recents.action.DISABLE"
        private const val CHANNEL_ID = "vega_recents_gesture"
        private const val NOTIFICATION_ID = 4765
    }

    @Volatile
    private var connectedClient: RecentsHelperClient? = null
    private val controller = RecentsOverlayController { line -> connectedClient?.send(line) }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var connectScope: CoroutineScope? = null

    private var windowManager: WindowManager? = null
    private var overlayRoot: OverlayRootView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayOwner: OverlayLifecycleOwner? = null
    private var overlayAdded = false
    private var lastVisible = false
    private var lastTouchable = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundCompat()

        if (!launcherApp.settings.recentsGestureEnabled.value || !Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        if (!attachOverlay()) {
            stopSelf()
            return
        }
        observeController()
        startConnectLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISABLE) {
            launcherApp.settings.setRecentsGestureEnabled(false)
            RecentsManager.sync(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!launcherApp.settings.recentsGestureEnabled.value) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serviceScope.cancel()
        connectScope?.cancel()
        connectScope = null
        val client = connectedClient
        connectedClient = null
        client?.close()
        cleanupOverlay()
        RecentsManager.onHelperConnected(false)
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------
    // Foreground notification
    // ---------------------------------------------------------------------------------------

    private fun startForegroundCompat() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Throwable) {
            // If the OS refuses the foreground start, stop instead of crashing.
            stopSelf()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Recents gesture",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Keeps the swipe-up recent apps overlay ready"
                    setShowBadge(false)
                    enableVibration(false)
                    enableLights(false)
                    lockscreenVisibility = Notification.VISIBILITY_SECRET
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val disableIntent = Intent(this, RecentsOverlayService::class.java).setAction(ACTION_DISABLE)
        val disablePending = PendingIntent.getService(
            this,
            1,
            disableIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_recents)
            .setContentTitle("Recents gesture is on")
            .setContentText("Swipe up from the bottom edge to see recent apps")
            .setContentIntent(openPending)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Turn off", disablePending)
            .build()
    }

    // ---------------------------------------------------------------------------------------
    // Overlay window
    // ---------------------------------------------------------------------------------------

    private fun attachOverlay(): Boolean {
        if (overlayAdded) return true
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager = wm
            val owner = OverlayLifecycleOwner().also { it.resume() }
            overlayOwner = owner
            val root = OverlayRootView(this).apply {
                isFocusable = true
                isFocusableInTouchMode = true
                setViewTreeLifecycleOwner(owner)
                setViewTreeViewModelStoreOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                onBackPressed = { event ->
                    val state = controller.state.value
                    val active = state.visible && state.mode != RecentsMode.HIDDEN
                    if (active && event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                        controller.onBackPressed()
                    }
                    active
                }
            }
            val compose = ComposeView(this).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                setContent { RecentsOverlay(controller) }
            }
            root.addView(
                compose,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            val params = buildLayoutParams()
            wm.addView(root, params)
            overlayRoot = root
            overlayParams = params
            overlayAdded = true
            true
        } catch (_: Throwable) {
            cleanupOverlay()
            false
        }
    }

    private fun cleanupOverlay() {
        val view = overlayRoot
        if (view != null && overlayAdded) {
            runCatching { windowManager?.removeViewImmediate(view) }
        }
        overlayAdded = false
        overlayRoot = null
        overlayParams = null
        overlayOwner?.destroy()
        overlayOwner = null
    }

    private fun buildLayoutParams(): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = 0
        params.y = 0
        params.alpha = 0f
        params.title = "VegaRecentsOverlay"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            params.setFitInsetsTypes(0)
        }
        return params
    }

    private fun observeController() {
        serviceScope.launch {
            controller.state.collect { state ->
                val visible = state.visible && state.mode != RecentsMode.HIDDEN
                val touchable = visible && state.mode == RecentsMode.OVERVIEW
                val visibilityChanged = visible != lastVisible
                if (visibilityChanged || touchable != lastTouchable) {
                    lastVisible = visible
                    lastTouchable = touchable
                    updateOverlayWindow(visible, touchable)
                    if (visibilityChanged) {
                        connectedClient?.send(if (visible) "STATE 1" else "STATE 0")
                    }
                }
            }
        }
    }

    private fun updateOverlayWindow(visible: Boolean, touchable: Boolean) {
        val view = overlayRoot ?: return
        val wm = windowManager ?: return
        val params = overlayParams ?: return
        var flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (visible) flags = flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (!touchable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        }
        params.flags = flags
        params.alpha = if (visible) 1f else 0f
        runCatching { wm.updateViewLayout(view, params) }
        if (touchable) {
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            view.requestFocus()
            applyLightSystemBars(view)
        } else {
            view.clearFocus()
        }
    }

    private fun applyLightSystemBars(view: View) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                view.windowInsetsController?.setSystemBarsAppearance(
                    0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                )
            } else {
                @Suppress("DEPRECATION")
                var flags = view.systemUiVisibility
                @Suppress("DEPRECATION")
                flags = flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
                @Suppress("DEPRECATION")
                flags = flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                @Suppress("DEPRECATION")
                view.systemUiVisibility = flags
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Helper connection
    // ---------------------------------------------------------------------------------------

    private fun startConnectLoop() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        connectScope = scope
        scope.launch {
            while (isActive) {
                val client = RecentsHelperClient()
                if (!client.connect()) {
                    RecentsManager.launchHelperIfNeeded(applicationContext)
                    delay(350)
                    continue
                }
                connectedClient = client
                try {
                    withContext(Dispatchers.Main.immediate) {
                        controller.onHelperDisconnected()
                        lastVisible = false
                        lastTouchable = false
                        updateOverlayWindow(false, false)
                        client.send("STATE 0")
                        RecentsManager.onHelperConnected(true)
                    }
                    client.readLoop { line ->
                        if (!line.startsWith("HELLO")) {
                            controller.onHelperLine(line)
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    if (connectedClient === client) connectedClient = null
                    client.close()
                    runCatching {
                        withContext(Dispatchers.Main.immediate) {
                            RecentsManager.onHelperConnected(false)
                            controller.onHelperDisconnected()
                        }
                    }
                }
                delay(250)
            }
        }
    }
}

private class OverlayRootView(context: Context) : FrameLayout(context) {
    var onBackPressed: ((KeyEvent) -> Boolean)? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (onBackPressed?.invoke(event) == true) return true
        }
        return super.dispatchKeyEvent(event)
    }
}

/**
 * Minimal lifecycle / saved-state / view-model owner so Compose can run inside a Service
 * without an Activity.
 */
private class OverlayLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    fun resume() {
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun destroy() {
        runCatching {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
        store.clear()
    }
}
