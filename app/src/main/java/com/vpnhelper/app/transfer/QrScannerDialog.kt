package com.vpnhelper.app.transfer

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.hardware.Camera
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.vpnhelper.app.UiTheme
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Suppress("DEPRECATION")
object QrScannerDialog {

    fun show(context: Context, t: UiTheme, onResult: (String) -> Unit) {
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val main = Handler(Looper.getMainLooper())
        val decodeExec = Executors.newSingleThreadExecutor()
        val busy = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        var camera: Camera? = null

        val reader = MultiFormatReader().apply {
            setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
        }

        fun releaseCamera() {
            val cam = camera
            camera = null
            if (cam != null) {
                try { cam.setPreviewCallback(null) } catch (_: Exception) {}
                try { cam.stopPreview() } catch (_: Exception) {}
                try { cam.release() } catch (_: Exception) {}
            }
            try { decodeExec.shutdownNow() } catch (_: Exception) {}
        }

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
        }

        val surfaceView = SurfaceView(context)
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))

        // Viewfinder overlay
        val overlay = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(t.dp(24), t.dp(56), t.dp(24), t.dp(40))
        }
        overlay.addView(TextView(context).apply {
            text = "扫码连接设备"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        overlay.addView(TextView(context).apply {
            text = "对准另一台手机的快传二维码自动识别连接"
            textSize = 12.5f
            setTextColor(Color.parseColor("#CCFFFFFF"))
            setPadding(0, t.dp(6), 0, t.dp(36))
        })

        // Centered emerald viewfinder box
        val frameBox = FrameLayout(context).apply {
            background = t.box(Color.parseColor("#140D9488"), 18, t.green, 2)
        }
        overlay.addView(frameBox, LinearLayout.LayoutParams(t.dp(240), t.dp(240)))

        overlay.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))

        val cancelBtn = TextView(context).apply {
            text = "取消"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = t.rippleBox(Color.parseColor("#44FFFFFF"), 99)
            setPadding(t.dp(36), t.dp(11), t.dp(36), t.dp(11))
            setOnClickListener { dialog.dismiss() }
        }
        overlay.addView(cancelBtn, LinearLayout.LayoutParams(-2, -2))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                try {
                    // Find back camera and compute exact display orientation from CameraInfo
                    val camCount = Camera.getNumberOfCameras()
                    var camId = 0
                    val info = Camera.CameraInfo()
                    for (i in 0 until camCount) {
                        Camera.getCameraInfo(i, info)
                        if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                            camId = i
                            break
                        }
                    }
                    Camera.getCameraInfo(camId, info)
                    val cam = Camera.open(camId)
                    camera = cam

                    val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    val rotDegrees = when (wm.defaultDisplay.rotation) {
                        android.view.Surface.ROTATION_90 -> 90
                        android.view.Surface.ROTATION_180 -> 180
                        android.view.Surface.ROTATION_270 -> 270
                        else -> 0
                    }
                    val displayOrient = if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                        (360 - ((info.orientation + rotDegrees) % 360)) % 360
                    } else {
                        (info.orientation - rotDegrees + 360) % 360
                    }
                    cam.setDisplayOrientation(displayOrient)

                    val dm = context.resources.displayMetrics
                    val sw = root.width.takeIf { it > 0 } ?: dm.widthPixels
                    val sh = root.height.takeIf { it > 0 } ?: dm.heightPixels
                    val screenRatio = maxOf(sw, sh).toDouble() / minOf(sw, sh).coerceAtLeast(1).toDouble()

                    val params = cam.parameters
                    val focusModes = params.supportedFocusModes
                    if (focusModes != null) {
                        when {
                            Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE in focusModes ->
                                params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                            Camera.Parameters.FOCUS_MODE_AUTO in focusModes ->
                                params.focusMode = Camera.Parameters.FOCUS_MODE_AUTO
                        }
                    }
                    // Pick preview size (720p..1080p) whose aspect ratio best matches the screen to prevent stretching
                    val sizes = params.supportedPreviewSizes ?: emptyList()
                    val bestSize = sizes
                        .filter { it.width in 720..1920 && it.height >= 480 }
                        .minByOrNull { s ->
                            val r = maxOf(s.width, s.height).toDouble() / minOf(s.width, s.height).toDouble()
                            kotlin.math.abs(r - screenRatio) * 10.0 + kotlin.math.abs(s.width - 1280) / 1000.0
                        } ?: sizes.firstOrNull()
                    if (bestSize != null) {
                        params.setPreviewSize(bestSize.width, bestSize.height)
                    }
                    cam.parameters = params
                    val previewSize = cam.parameters.previewSize
                    val w = previewSize.width
                    val h = previewSize.height

                    // Center-crop SurfaceView to preserve exact 1:1 camera aspect ratio (no stretching)
                    val isRotated = displayOrient == 90 || displayOrient == 270
                    val rotW = if (isRotated) h else w
                    val rotH = if (isRotated) w else h
                    val scale = maxOf(sw.toFloat() / rotW.toFloat(), sh.toFloat() / rotH.toFloat())
                    val viewW = (rotW * scale).toInt().coerceAtLeast(sw)
                    val viewH = (rotH * scale).toInt().coerceAtLeast(sh)
                    main.post {
                        surfaceView.layoutParams = FrameLayout.LayoutParams(viewW, viewH, Gravity.CENTER)
                    }

                    cam.setPreviewDisplay(holder)
                    cam.setPreviewCallback { data, _ ->
                        if (data == null || finished.get() || !busy.compareAndSet(false, true)) return@setPreviewCallback
                        val copy = data.copyOf()
                        try {
                            decodeExec.execute {
                                try {
                                    val src = PlanarYUVLuminanceSource(copy, w, h, 0, 0, w, h, false)
                                    val bitmap = BinaryBitmap(HybridBinarizer(src))
                                    val res = try {
                                        reader.decodeWithState(bitmap)
                                    } catch (_: Exception) {
                                        null
                                    } finally {
                                        reader.reset()
                                    }
                                    val text = res?.text?.trim()
                                    if (!text.isNullOrEmpty() && finished.compareAndSet(false, true)) {
                                        main.post {
                                            dialog.dismiss()
                                            onResult(text)
                                        }
                                    }
                                } catch (_: Exception) {
                                } finally {
                                    busy.set(false)
                                }
                            }
                        } catch (_: Exception) {
                            busy.set(false)
                        }
                    }
                    cam.startPreview()
                } catch (e: Exception) {
                    main.post {
                        dialog.dismiss()
                    }
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                releaseCamera()
            }
        })

        dialog.setOnDismissListener {
            finished.set(true)
            releaseCamera()
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.BLACK))
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        }
        dialog.show()
    }
}
