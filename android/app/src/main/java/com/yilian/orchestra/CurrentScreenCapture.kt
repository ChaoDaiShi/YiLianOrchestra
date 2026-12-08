package com.yilian.orchestra

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class ScreenScanStage { Idle, Authorizing, Capturing, Reading, Ready, Failed }

internal data class ScreenScan(
    val stage: ScreenScanStage = ScreenScanStage.Idle,
    val fromOverlay: Boolean = false,
    val content: String = "",
    val recognition: ScreenRecognition? = null,
) {
    val running get() = stage in setOf(ScreenScanStage.Authorizing, ScreenScanStage.Capturing, ScreenScanStage.Reading)
}

internal object CurrentScreen {
    private val mutable = MutableStateFlow(ScreenScan())
    val state = mutable.asStateFlow()

    fun update(stage: ScreenScanStage, fromOverlay: Boolean, content: String = "") {
        mutable.value = ScreenScan(stage, fromOverlay, content)
    }

    fun ready(fromOverlay: Boolean, result: ScreenRecognition) {
        mutable.value = ScreenScan(ScreenScanStage.Ready, fromOverlay, result.text, result)
    }

    fun clear() {
        if (!mutable.value.running) mutable.value = ScreenScan()
    }

    fun start(context: Context, fromOverlay: Boolean = false) {
        if (mutable.value.running) return
        update(ScreenScanStage.Authorizing, fromOverlay)
        context.startActivity(Intent(context, ScreenCaptureConsentActivity::class.java)
            .putExtra(EXTRA_OVERLAY, fromOverlay).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

private const val EXTRA_OVERLAY = "capture.from_overlay"
private const val EXTRA_RESULT = "capture.result_data"
private const val CAPTURE_CHANNEL = "screen_capture"

class ScreenCaptureConsentActivity : ComponentActivity() {
    private val fromOverlay get() = intent.getBooleanExtra(EXTRA_OVERLAY, false)
    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            try {
                startForegroundService(Intent(this, CurrentScreenService::class.java)
                    .putExtra(EXTRA_RESULT, data).putExtra(EXTRA_OVERLAY, fromOverlay))
            } catch (_: IllegalStateException) {
                CurrentScreen.update(ScreenScanStage.Failed, fromOverlay, "系统暂时无法启动屏幕识别，请重试。")
            }
        } else CurrentScreen.update(ScreenScanStage.Failed, fromOverlay, "已取消本次截屏授权。")
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        val projection = getSystemService(MediaProjectionManager::class.java)
        val request = if (Build.VERSION.SDK_INT >= 34) {
            projection.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else projection.createScreenCaptureIntent()
        consent.launch(request)
    }
}

class CurrentScreenService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var fromOverlay = false
    private var captured = false

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!captured) fail("系统已停止本次屏幕采集。")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (projection != null || captured) return START_NOT_STICKY
        fromOverlay = intent?.getBooleanExtra(EXTRA_OVERLAY, false) == true
        val data = intent?.captureResult()
        if (data == null) {
            fail("未收到本次截屏授权，请重新发起。")
            return START_NOT_STICKY
        }
        try {
            val notification = captureNotification()
            if (Build.VERSION.SDK_INT >= 29) startForeground(8302, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            else startForeground(8302, notification)
            val token = getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, data)
                ?: throw IllegalStateException("Media projection unavailable")
            projection = token
            token.registerCallback(callback, handler)
            CurrentScreen.update(ScreenScanStage.Capturing, fromOverlay)
            // Wait for the consent dialog to leave the display before requesting a frame.
            handler.postDelayed({ if (projection === token) capture(token) }, 500)
            handler.postDelayed({ if (!captured && projection != null) fail("没有取得可读画面，请切换到要识别的页面后重试。") }, 6500)
        } catch (_: IllegalStateException) {
            fail("系统暂时无法开始屏幕识别，请重试。")
        } catch (_: SecurityException) {
            fail("本次截屏授权已失效，请重新确认。")
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun Intent.captureResult(): Intent? = if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(EXTRA_RESULT, Intent::class.java)
        else getParcelableExtra(EXTRA_RESULT)

    @Suppress("DEPRECATION")
    private fun capture(token: MediaProjection) {
        try {
            val windows = getSystemService(WindowManager::class.java)
            val size = if (Build.VERSION.SDK_INT >= 30) windows.maximumWindowMetrics.bounds.let { Point(it.width(), it.height()) }
                else Point().also(windows.defaultDisplay::getRealSize)
            val (width, height) = screenDecodeSize(size.x, size.y)
            val source = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            reader = source
            source.setOnImageAvailableListener({ images ->
                if (captured) return@setOnImageAvailableListener
                val frame = try {
                    images.acquireLatestImage()?.use { image ->
                        val plane = image.planes.single()
                        val native = plane.buffer
                        val rowBytes = width * plane.pixelStride
                        val pixels = ByteBuffer.allocate(rowBytes * height)
                        val row = ByteArray(rowBytes)
                        repeat(height) { y ->
                            native.position(y * plane.rowStride)
                            native.get(row)
                            pixels.put(row)
                        }
                        pixels.rewind()
                        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(pixels) }
                    }
                } catch (_: RuntimeException) {
                    fail("当前画面无法读取，请重试。")
                    null
                }
                if (frame != null) {
                    captured = true
                    closeProjection()
                    CurrentScreen.update(ScreenScanStage.Reading, fromOverlay)
                    scope.launch {
                        try {
                            val result = recognizeScreenReview(frame)
                            if (result.text.isBlank()) fail("未识别到可读文字。系统限制截图的页面无法读取。")
                            else {
                                CurrentScreen.ready(fromOverlay, result)
                                stopSelf()
                            }
                        } catch (_: java.io.IOException) {
                            fail("本机文字识别失败，请重试。")
                        } catch (_: RuntimeException) {
                            fail("本机文字识别失败，请重试。")
                        }
                    }
                }
            }, handler)
            display = token.createVirtualDisplay("Orchestra current screen", width, height, resources.configuration.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, source.surface, null, handler)
        } catch (_: RuntimeException) {
            fail("系统无法读取当前屏幕，请重新授权后重试。")
        }
    }

    private fun captureNotification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CAPTURE_CHANNEL, "本机屏幕识别", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, CAPTURE_CHANNEL).setSmallIcon(R.drawable.ic_tile_assistant)
            .setContentTitle("正在本机识别当前屏幕").setOnlyAlertOnce(true).build()
    }

    private fun fail(message: String) {
        CurrentScreen.update(ScreenScanStage.Failed, fromOverlay, message)
        stopSelf()
    }

    private fun closeProjection() {
        display?.release()
        display = null
        reader?.close()
        reader = null
        projection?.run { unregisterCallback(callback); stop() }
        projection = null
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        closeProjection()
        scope.cancel()
        if (CurrentScreen.state.value.running) CurrentScreen.update(ScreenScanStage.Failed, fromOverlay, "本次屏幕识别已停止。")
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
