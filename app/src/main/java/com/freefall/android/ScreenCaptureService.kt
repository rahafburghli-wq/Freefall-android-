package com.freefall.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var worker: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var sequence = 0
    private var lastSentFrameMs = 0L
    private var maskUnavailableReported = false
    private val processing = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            FreefallRuntime.connection?.reportStatus("Screen sharing stopped from the Android notification.")
            stopCapture()
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground()
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = intent?.getParcelableExtraCompat(EXTRA_RESULT_DATA) ?: run {
            stopSelf(); return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)
            val metrics = currentMetrics()
            FreefallRuntime.screenWidth = metrics.widthPixels
            FreefallRuntime.screenHeight = metrics.heightPixels
            FreefallRuntime.frameWidth = minOf(metrics.widthPixels, MAX_FRAME_WIDTH)
            FreefallRuntime.frameHeight = (metrics.heightPixels * (FreefallRuntime.frameWidth.toDouble() / metrics.widthPixels)).toInt().coerceAtLeast(1)

            worker = HandlerThread("FreefallScreenCapture").also { it.start() }
            workerHandler = Handler(worker!!.looper)
            imageReader = ImageReader.newInstance(metrics.widthPixels, metrics.heightPixels, PixelFormat.RGBA_8888, 2)
            imageReader?.setOnImageAvailableListener({ reader -> processLatestFrame(reader.acquireLatestImage()) }, workerHandler)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    FreefallRuntime.connection?.reportStatus("Android stopped screen sharing.")
                    stopCapture(); stopSelf()
                }
            }, workerHandler)
            virtualDisplay = projection?.createVirtualDisplay(
                "Freefall Android Screen",
                metrics.widthPixels,
                metrics.heightPixels,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                workerHandler
            )
            FreefallRuntime.captureActive = virtualDisplay != null
            if (virtualDisplay == null) throw IllegalStateException("Android did not create a screen capture display")
        } catch (e: Exception) {
            FreefallRuntime.connection?.reportStatus("Screen capture could not start: ${e.message}")
            stopCapture()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun processLatestFrame(image: Image?) {
        if (image == null) return
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastSentFrameMs < FRAME_INTERVAL_MS) { image.close(); return }
        if (!processing.compareAndSet(false, true)) { image.close(); return }
        var padded: Bitmap? = null
        var source: Bitmap? = null
        var scaled: Bitmap? = null
        var output: ByteArrayOutputStream? = null
        try {
            val plane = image.planes.firstOrNull() ?: return
            val pixelStride = plane.pixelStride
            if (pixelStride <= 0) return
            val rowPadding = plane.rowStride - pixelStride * image.width
            val paddedWidth = image.width + rowPadding / pixelStride
            val paddedBitmap = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            padded = paddedBitmap
            val buffer = plane.buffer
            buffer.rewind()
            paddedBitmap.copyPixelsFromBuffer(buffer)
            // createBitmap may return the source itself for a full-size crop; transfer ownership safely.
            val sourceBitmap = if (paddedWidth == image.width) {
                paddedBitmap
            } else {
                Bitmap.createBitmap(paddedBitmap, 0, 0, image.width, image.height)
            }
            source = sourceBitmap
            if (sourceBitmap !== paddedBitmap) paddedBitmap.recycle()
            padded = null

            val frameBitmap = if (sourceBitmap.width > MAX_FRAME_WIDTH) {
                val h = (sourceBitmap.height * (MAX_FRAME_WIDTH.toFloat() / sourceBitmap.width)).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(sourceBitmap, MAX_FRAME_WIDTH, h, true).also {
                    if (it !== sourceBitmap) { sourceBitmap.recycle(); source = null }
                }
            } else sourceBitmap.also { source = null }
            scaled = frameBitmap

            // Mask every currently detectable password field before the image leaves the phone.
            val service = FreefallAccessibilityService.instance
            val secretRects = when {
                FreefallRuntime.allowUnverifiedCapture -> emptyList()
                service == null -> null
                else -> service.secretRectsForCapture()
            }
            if (secretRects == null) {
                val reason = "Screen frames paused: enable Freefall Accessibility to mask detected password fields, or stop sharing and explicitly allow unmasked capture."
                FreefallRuntime.connection?.reportFramesHeld(reason)
                if (!maskUnavailableReported) FreefallRuntime.connection?.reportStatus(reason)
                maskUnavailableReported = true
                return
            }
            maskUnavailableReported = false
            FreefallRuntime.connection?.reportFramesHeld(null)
            if (secretRects.isNotEmpty()) {
                val canvas = Canvas(frameBitmap)
                val paint = Paint().apply { color = android.graphics.Color.BLACK; style = Paint.Style.FILL }
                val scaleX = frameBitmap.width.toFloat() / FreefallRuntime.screenWidth.coerceAtLeast(1)
                val scaleY = frameBitmap.height.toFloat() / FreefallRuntime.screenHeight.coerceAtLeast(1)
                secretRects.forEach { r ->
                    canvas.drawRect(r.left * scaleX, r.top * scaleY, r.right * scaleX, r.bottom * scaleY, paint)
                }
            }

            FreefallRuntime.frameWidth = frameBitmap.width
            FreefallRuntime.frameHeight = frameBitmap.height
            output = ByteArrayOutputStream()
            frameBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
            val captured = FreefallRuntime.connection?.currentSessionSeconds()
            if (captured != null) {
                sequence = (sequence + 1) and 0x7fffffff
                if (FreefallRuntime.connection?.sendFrame(output.toByteArray(), frameBitmap.width, frameBitmap.height, sequence, captured) == true) {
                    FreefallRuntime.frameSequence = sequence
                    lastSentFrameMs = nowMs
                }
            }
        } catch (e: Exception) {
            FreefallRuntime.connection?.reportStatus("Screen frame error: ${e.message}")
        } finally {
            try { output?.close() } catch (_: Exception) { }
            padded?.recycle()
            source?.recycle()
            scaled?.recycle()
            image.close()
            processing.set(false)
        }
    }

    private fun currentMetrics(): DisplayMetrics {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        return metrics
    }

    private fun startInForeground() {
        val channelId = "freefall_screen_capture"
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(channelId) == null) {
            manager.createNotificationChannel(NotificationChannel(channelId, "Freefall screen sharing", NotificationManager.IMPORTANCE_LOW))
        }
        val stopIntent = Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification: Notification = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, channelId)
                .setSmallIcon(R.drawable.ic_freefall)
                .setContentTitle("Freefall is sharing your screen")
                .setContentText("Tap Stop to end screen sharing")
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Stop", stopPending).build())
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setSmallIcon(R.drawable.ic_freefall)
                .setContentTitle("Freefall is sharing your screen")
                .setContentText("Tap Stop to end screen sharing")
                .setOngoing(true)
                .build()
        }
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NOTIFICATION_ID, notification)
    }

    private fun stopCapture() {
        FreefallRuntime.captureActive = false
        virtualDisplay?.release(); virtualDisplay = null
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close(); imageReader = null
        val activeProjection = projection
        projection = null
        activeProjection?.stop()
        worker?.quitSafely(); worker = null; workerHandler = null
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun Intent.getParcelableExtraCompat(name: String): Intent? =
        if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(name, Intent::class.java) else getParcelableExtra(name)

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val ACTION_STOP = "com.freefall.android.STOP_CAPTURE"
        private const val NOTIFICATION_ID = 7001
        private const val MAX_FRAME_WIDTH = 1600
        private const val JPEG_QUALITY = 72
        private const val FRAME_INTERVAL_MS = 250L
    }
}
