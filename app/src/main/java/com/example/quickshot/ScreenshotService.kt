package com.example.quickshot

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat

class ScreenshotService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "RESULT_CODE"
        const val EXTRA_RESULT_DATA = "DATA"
        private const val CHANNEL_ID = "quickshot_channel"
        private const val NOTIFICATION_ID = 1
    }

    private val handler = Handler(Looper.getMainLooper())
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var projectionCallbackRegistered = false
    private var finished = false
    private var captureStarted = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            cleanup()
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        val notification = buildNotification("Menyiapkan tangkapan layar...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || data == null) {
            showToast("Izin tangkap layar tidak diterima.")
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                as MediaProjectionManager
            mediaProjection = manager.getMediaProjection(resultCode, data)
            mediaProjection?.registerCallback(projectionCallback, handler)
            projectionCallbackRegistered = true

            // Aplikasi diminimalkan oleh MainActivity agar pengguna dapat membuka layar tujuan.
            // Service tetap aktif dan mengambil layar setelah hitung mundur selesai.
            startCountdown(3)
        } catch (e: Exception) {
            showToast("Gagal memulai layanan tangkap layar: ${e.message ?: "kesalahan sistem"}")
            cleanup()
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun startCountdown(seconds: Int) {
        if (finished) return
        if (seconds > 0) {
            updateNotification("Screenshot diambil dalam $seconds detik. Buka layar yang ingin ditangkap.")
            handler.postDelayed({ startCountdown(seconds - 1) }, 1000)
        } else {
            updateNotification("Mengambil screenshot...")
            startCapture()
        }
    }

    private fun startCapture() {
        if (finished || captureStarted || mediaProjection == null) return
        captureStarted = true

        val metrics = DisplayMetrics()
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)

        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        try {
            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
            imageReader?.setOnImageAvailableListener({ reader ->
                if (finished) return@setOnImageAvailableListener
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener

                try {
                    val plane = image.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * width
                    val bitmapWidth = width + rowPadding / pixelStride

                    val fullBitmap = Bitmap.createBitmap(
                        bitmapWidth, height, Bitmap.Config.ARGB_8888
                    )
                    fullBitmap.copyPixelsFromBuffer(plane.buffer)
                    val croppedBitmap = Bitmap.createBitmap(fullBitmap, 0, 0, width, height)
                    fullBitmap.recycle()

                    val saved = saveBitmapToGallery(croppedBitmap)
                    croppedBitmap.recycle()
                    if (saved) showToast("Screenshot berhasil disimpan di Pictures/QuickShot.")
                } catch (e: Exception) {
                    showToast("Gagal memproses screenshot: ${e.message ?: "kesalahan"}")
                } finally {
                    image.close()
                    cleanup()
                    stopSelf()
                }
            }, handler)

            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "QuickShotDisplay",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                handler
            ) ?: throw IllegalStateException("Virtual display tidak berhasil dibuat")

            // Hindari service menggantung jika perangkat tidak mengirim frame ke ImageReader.
            handler.postDelayed({
                if (!finished) {
                    showToast("Waktu tunggu screenshot habis. Silakan coba lagi.")
                    cleanup()
                    stopSelf()
                }
            }, 7000)
        } catch (e: Exception) {
            showToast("Gagal menangkap layar: ${e.message ?: "kesalahan sistem"}")
            cleanup()
            stopSelf()
        }
    }

    private fun saveBitmapToGallery(bitmap: Bitmap): Boolean {
        val filename = "QuickShot_${System.currentTimeMillis()}.png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_PICTURES}/QuickShot"
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false

        return try {
            contentResolver.openOutputStream(uri)?.use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw IllegalStateException("Gagal menulis file gambar")
                }
            } ?: throw IllegalStateException("Tidak dapat membuka file gambar")

            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            false
        }
    }

    private fun buildNotification(message: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("QuickShot")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(message: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun showToast(message: String) {
        handler.post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "QuickShot Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun cleanup() {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)

        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null

        if (projectionCallbackRegistered) {
            try {
                mediaProjection?.unregisterCallback(projectionCallback)
            } catch (_: Exception) { }
            projectionCallbackRegistered = false
        }

        try {
            mediaProjection?.stop()
        } catch (_: Exception) { }
        mediaProjection = null
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
