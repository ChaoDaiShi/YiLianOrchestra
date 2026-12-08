package com.yilian.orchestra

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Display
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Button
import android.widget.TextView
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val OVERLAY_CHANNEL = "assistant-overlay"
private const val OVERLAY_NOTIFICATION = 8301
private const val START_OVERLAY = "com.yilian.orchestra.START_ASSISTANT_OVERLAY"
private const val STOP_OVERLAY = "com.yilian.orchestra.STOP_ASSISTANT_OVERLAY"

private fun notificationsAvailable(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java)
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(OVERLAY_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
}

class AssistantOverlayService : Service() {
    private var button: ImageButton? = null
    private var windows: WindowManager? = null
    private var menu: View? = null
    private var buttonPosition: WindowManager.LayoutParams? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val appOps by lazy { getSystemService(AppOpsManager::class.java) }
    private val permissionChange = AppOpsManager.OnOpChangedListener { _, app ->
        if (app == packageName && !Settings.canDrawOverlays(this)) stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != START_OVERLAY || !Settings.canDrawOverlays(this) || !notificationsAvailable(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (button != null) return START_NOT_STICKY

        val notification = overlayNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(OVERLAY_NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(OVERLAY_NOTIFICATION, notification)
        }

        val visualContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            if (display == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else this
        val manager = visualContext.getSystemService(WindowManager::class.java)
        val metrics = visualContext.resources.displayMetrics
        val density = metrics.density
        val view = ImageButton(visualContext).apply {
            contentDescription = "展开助手快捷面板"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(37, 93, 76))
            }
            setImageResource(R.drawable.ic_tile_assistant)
            setOnClickListener { if (menu == null) showMenu() else closeMenu() }
            setOnLongClickListener { stopSelf(); true }
        }
        val size = (52 * density).roundToInt()
        val position = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = (metrics.widthPixels - size - (12 * density).roundToInt()).coerceAtLeast(0)
            y = ((metrics.heightPixels - size) / 2).coerceAtLeast(0)
        }
        attachGestures(view, manager, position)
        try {
            manager.addView(view, position)
        } catch (_: WindowManager.BadTokenException) {
            stopSelf()
            return START_NOT_STICKY
        }
        windows = manager
        button = view
        buttonPosition = position
        appOps.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, permissionChange)
        activeState.value = true
        scope.launch {
            CurrentScreen.state.collect { scan ->
                if (scan.fromOverlay && scan.running) {
                    closeMenu()
                    button?.visibility = View.GONE
                } else {
                    button?.visibility = View.VISIBLE
                    if (scan.fromOverlay && scan.stage in setOf(ScreenScanStage.Ready, ScreenScanStage.Failed)) {
                        closeMenu()
                        showMenu()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun closeMenu() {
        menu?.let { windows?.removeViewImmediate(it) }
        menu = null
    }

    private fun showMenu() {
        val anchor = button ?: return
        val position = buttonPosition ?: return
        val manager = windows ?: return
        val context = anchor.context
        val density = anchor.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        val width = dp(252).coerceAtMost(anchor.resources.displayMetrics.widthPixels - dp(16))
        val scan = CurrentScreen.state.value.takeIf { it.fromOverlay }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.rgb(255, 254, 249))
                setStroke(dp(1), Color.rgb(178, 199, 187))
            }
            elevation = dp(6).toFloat()
        }
        fun item(title: String, primary: Boolean = false, action: () -> Unit) {
            panel.addView(Button(context).apply {
                text = title
                setAllCaps(false)
                setTextColor(if (primary) Color.WHITE else Color.rgb(37, 93, 76))
                background = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(if (primary) Color.rgb(37, 93, 76) else Color.rgb(231, 240, 233))
                }
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(4) })
        }
        panel.addView(TextView(context).apply {
            text = when (scan?.stage) {
                ScreenScanStage.Ready -> "屏幕识别与整理"
                ScreenScanStage.Failed -> scan.content
                else -> "万象序快捷面板"
            }
            setTextColor(Color.rgb(37, 93, 76))
            textSize = 15f
        })
        if (scan?.stage == ScreenScanStage.Ready) {
            panel.addView(TextView(context).apply {
                val review = scan.recognition
                val summary = buildList {
                    if (review?.scheduleTable != null) add("日程表片段")
                    review?.clues?.map { it.kind.label }?.distinct()?.let(::addAll)
                }
                text = if (summary.isEmpty()) scan.content.take(220) else summary.joinToString(" · ")
                maxLines = 4
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(Color.rgb(32, 43, 36))
            })
            item("复制识别文字") {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("屏幕识别文字", scan.content))
                closeMenu()
            }
            item("查看线索和原文") {
                closeMenu()
                startActivity(assistantIntent(OPEN_SCREEN_ASSIST))
            }
        }
        item(if (scan?.stage == ScreenScanStage.Ready) "重新识别当前屏幕" else "识别当前屏幕", primary = true) {
            CurrentScreen.start(this, fromOverlay = true)
        }
        item("打开万象序助手") { closeMenu(); startActivity(assistantIntent()) }
        item("收起快捷面板") { closeMenu() }
        val metrics = anchor.resources.displayMetrics
        val params = WindowManager.LayoutParams(width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = (position.x - width - dp(6)).takeIf { it >= dp(8) }
                ?: (position.x + position.width + dp(6)).coerceIn(dp(8), (metrics.widthPixels - width - dp(8)).coerceAtLeast(dp(8)))
            y = position.y.coerceIn(0, (metrics.heightPixels - dp(300)).coerceAtLeast(0))
        }
        try {
            manager.addView(panel, params)
            menu = panel
        } catch (_: WindowManager.BadTokenException) {
            stopSelf()
        }
    }

    private fun attachGestures(view: ImageButton, manager: WindowManager, position: WindowManager.LayoutParams) {
        val gestures = GestureDetector(view.context, object : GestureDetector.SimpleOnGestureListener() {
            private var fromX = 0
            private var fromY = 0

            override fun onDown(event: MotionEvent): Boolean {
                fromX = position.x
                fromY = position.y
                return true
            }

            override fun onScroll(first: MotionEvent?, current: MotionEvent, dx: Float, dy: Float): Boolean {
                if (first == null || !view.isAttachedToWindow) return false
                closeMenu()
                val display = view.resources.displayMetrics
                position.x = (fromX + (current.rawX - first.rawX).roundToInt())
                    .coerceIn(0, (display.widthPixels - position.width).coerceAtLeast(0))
                position.y = (fromY + (current.rawY - first.rawY).roundToInt())
                    .coerceIn(0, (display.heightPixels - position.height).coerceAtLeast(0))
                manager.updateViewLayout(view, position)
                return true
            }

            override fun onSingleTapUp(event: MotionEvent): Boolean = view.performClick()
            override fun onLongPress(event: MotionEvent) { view.performLongClick() }
        })
        view.setOnTouchListener { _, event -> gestures.onTouchEvent(event); true }
    }

    override fun onDestroy() {
        scope.cancel()
        closeMenu()
        if (CurrentScreen.state.value.fromOverlay) CurrentScreen.clear()
        button?.let { view ->
            appOps.stopWatchingMode(permissionChange)
            windows?.removeViewImmediate(view)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        activeState.value = false
        super.onDestroy()
    }

    private fun assistantIntent(action: String = OPEN_ASSISTANT) = Intent(this, MainActivity::class.java)
        .setAction(action)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun overlayNotification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(OVERLAY_CHANNEL, "助手悬浮入口", NotificationManager.IMPORTANCE_LOW),
        )
        val show = PendingIntent.getActivity(this, 1, assistantIntent(), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, AssistantOverlayService::class.java)
            .setAction(STOP_OVERLAY), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, OVERLAY_CHANNEL)
            .setSmallIcon(R.drawable.ic_tile_assistant)
            .setContentTitle("助手悬浮入口已开启")
            .setContentText("点悬浮按钮打开快捷面板，长按停止")
            .setContentIntent(show)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "停止悬浮入口", stop).build())
            .build()
    }

    companion object {
        private val activeState = MutableStateFlow(false)
        internal val active = activeState.asStateFlow()
    }
}

@Composable
internal fun AssistantOverlaySettings() {
    val context = LocalContext.current
    val running by AssistantOverlayService.active.collectAsStateWithLifecycle()
    var overlayAllowed by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var notificationAllowed by remember { mutableStateOf(notificationsAvailable(context)) }
    var error by remember { mutableStateOf("") }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        overlayAllowed = Settings.canDrawOverlays(context)
        notificationAllowed = notificationsAvailable(context)
        error = ""
    }

    fun openSettings(intent: Intent) {
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            error = "设备未提供这个系统设置页面。"
        }
    }

    Panel {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { SectionTitle("助手悬浮入口") }
            Switch(checked = running, enabled = running || overlayAllowed && notificationAllowed, onCheckedChange = { enable ->
                val intent = Intent(context, AssistantOverlayService::class.java)
                if (enable) context.startForegroundService(intent.setAction(START_OVERLAY))
                else context.stopService(intent)
            })
        }
        Hint("点按展开快捷面板，可直接识别当前屏幕。拖动改变位置，长按或从通知停止。")
        if (!overlayAllowed) TextButton(onClick = {
            openSettings(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
        }) { Text("授权显示在其他应用上层") }
        else if (!notificationAllowed && !running) TextButton(onClick = {
            val manager = context.getSystemService(NotificationManager::class.java)
            val intent = if (manager.areNotificationsEnabled()) {
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, OVERLAY_CHANNEL)
            } else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            openSettings(intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }) { Text("允许显示停止通知") }
        if (error.isNotBlank()) Hint(error)
    }
}
