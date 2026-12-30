package com.qiaoyujoe.vpnhelper

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

class QrScanActivity : AppCompatActivity() {
    private lateinit var textureView: TextureView
    private lateinit var torchBtn: TextView
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private val reader = MultiFormatReader()
    private val found = AtomicBoolean(false)
    private val previewSize = Size(1280, 720)
    private var hasFlash = false
    private var torchOn = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val theme = UiTheme(this, true)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        WindowInsetsControllerCompat(window, root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        textureView = TextureView(this)
        root.addView(textureView, FrameLayout.LayoutParams(-1, -1))
        root.addView(ViewfinderOverlayView(this), FrameLayout.LayoutParams(-1, -1))

        // Top controls bar: Back + Torch
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(theme.dp(16), theme.dp(12), theme.dp(16), theme.dp(12))
        }
        val backBtn = FrameLayout(this).apply {
            contentDescription = "关闭扫码"
            background = theme.rippleOval(0x990D1117.toInt())
            setOnClickListener { finish() }
            addView(ImageView(this@QrScanActivity).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(Color.WHITE)
            }, FrameLayout.LayoutParams(theme.dp(20), theme.dp(20), Gravity.CENTER))
        }
        torchBtn = TextView(this).apply {
            text = "手电筒"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = theme.rippleBox(0x990D1117.toInt(), 20)
            setPadding(theme.dp(14), theme.dp(10), theme.dp(14), theme.dp(10))
            visibility = View.GONE
            setOnClickListener { toggleTorch(theme) }
        }
        topBar.addView(backBtn, LinearLayout.LayoutParams(theme.dp(44), theme.dp(44)))
        topBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        topBar.addView(torchBtn)
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val hint = TextView(this).apply {
            text = "对准 http://ip:port 或 socks5://ip:port 二维码"
            textSize = 13f
            setTextColor(Color.WHITE)
            background = theme.box(0xB30D1117.toInt(), 18)
            setPadding(theme.dp(16), theme.dp(10), theme.dp(16), theme.dp(10))
        }
        val hintLp = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = theme.dp(48)
        }
        root.addView(hint, hintLp)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            topBar.setPadding(theme.dp(16) + bars.left, theme.dp(12) + bars.top, theme.dp(16) + bars.right, theme.dp(12))
            hintLp.bottomMargin = theme.dp(48) + bars.bottom
            hint.layoutParams = hintLp
            insets
        }

        setContentView(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 101)
        } else {
            startCameraWhenReady()
        }
    }

    private fun toggleTorch(theme: UiTheme) {
        if (!hasFlash) return
        val s = session ?: return
        val b = previewBuilder ?: return
        torchOn = !torchOn
        b.set(
            CaptureRequest.FLASH_MODE,
            if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
        )
        try {
            s.setRepeatingRequest(b.build(), null, bgHandler)
            torchBtn.text = if (torchOn) "关闭手电" else "手电筒"
            torchBtn.setTextColor(if (torchOn) Color.parseColor("#062016") else Color.WHITE)
            torchBtn.background = theme.rippleBox(if (torchOn) theme.green else 0x990D1117.toInt(), 20)
        } catch (_: Exception) {
            torchOn = !torchOn
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startCameraWhenReady()
        } else {
            Toast.makeText(this, "需要相机权限以扫描代理二维码", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun startCameraWhenReady() {
        bgThread = HandlerThread("qr-cam").also { it.start() }
        bgHandler = Handler(bgThread!!.looper)
        if (textureView.isAvailable) {
            configureTransform(textureView.width, textureView.height)
            openCamera()
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    configureTransform(w, h)
                    openCamera()
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    configureTransform(w, h)
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
    }

    private fun configureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        // Back camera buffer is landscape (1280x720); portrait TextureView needs center-crop scaling.
        val bufferW = previewSize.height.toFloat() // 720 in portrait
        val bufferH = previewSize.width.toFloat()  // 1280 in portrait
        val viewW = viewWidth.toFloat()
        val viewH = viewHeight.toFloat()

        val scale = max(viewW / bufferW, viewH / bufferH)
        val scaleX = (bufferW * scale) / viewW
        val scaleY = (bufferH * scale) / viewH

        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
        textureView.setTransform(matrix)
    }

    private fun openCamera() {
        val manager = getSystemService(CameraManager::class.java)
        val camId = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.firstOrNull() ?: return

        hasFlash = manager.getCameraCharacteristics(camId).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        runOnUiThread { torchBtn.visibility = if (hasFlash) View.VISIBLE else View.GONE }

        imageReader = ImageReader.newInstance(previewSize.width, previewSize.height, ImageFormat.YUV_420_888, 2).apply {
            setOnImageAvailableListener({ ir ->
                val img = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (found.get()) return@setOnImageAvailableListener
                    val plane = img.planes[0]
                    val buf = plane.buffer
                    val data = ByteArray(buf.remaining())
                    buf.get(data)
                    val src = PlanarYUVLuminanceSource(
                        data, plane.rowStride, img.height, 0, 0, img.width, img.height, false
                    )
                    val bmp = BinaryBitmap(HybridBinarizer(src))
                    val res = reader.decode(bmp)
                    if (res != null && found.compareAndSet(false, true)) {
                        runOnUiThread {
                            setResult(RESULT_OK, Intent().putExtra("qr", res.text))
                            finish()
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    img.close()
                }
            }, bgHandler)
        }

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        manager.openCamera(camId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                cameraDevice = camera
                val st = textureView.surfaceTexture ?: return
                st.setDefaultBufferSize(previewSize.width, previewSize.height)
                val previewSurface = Surface(st)
                val readerSurface = imageReader!!.surface
                val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(previewSurface)
                    addTarget(readerSurface)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                previewBuilder = req
                camera.createCaptureSession(listOf(previewSurface, readerSurface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        try { s.setRepeatingRequest(req.build(), null, bgHandler) } catch (_: Exception) {}
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {}
                }, bgHandler)
            }

            override fun onDisconnected(camera: CameraDevice) { camera.close() }
            override fun onError(camera: CameraDevice, error: Int) { camera.close() }
        }, bgHandler)
    }

    override fun onDestroy() {
        try { session?.close() } catch (_: Exception) {}
        try { cameraDevice?.close() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        bgThread?.quitSafely()
        super.onDestroy()
    }

    private class ViewfinderOverlayView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private fun dp(v: Float) = v * density

        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x88000000.toInt()
        }
        private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#22C58B")
            style = Paint.Style.STROKE
            strokeWidth = dp(3f)
            strokeCap = Paint.Cap.ROUND
        }
        private val boxRect = RectF()

        init {
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val size = minOf(dp(240f), w * 0.68f)
            val cx = w / 2f
            val cy = h * 0.45f
            boxRect.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)

            canvas.drawRect(0f, 0f, w, h, scrimPaint)
            canvas.drawRoundRect(boxRect, dp(16f), dp(16f), clearPaint)

            val len = dp(24f)
            val l = boxRect.left
            val t = boxRect.top
            val r = boxRect.right
            val b = boxRect.bottom
            // Top-left
            canvas.drawLine(l, t + len, l, t, bracketPaint)
            canvas.drawLine(l, t, l + len, t, bracketPaint)
            // Top-right
            canvas.drawLine(r - len, t, r, t, bracketPaint)
            canvas.drawLine(r, t, r, t + len, bracketPaint)
            // Bottom-left
            canvas.drawLine(l, b - len, l, b, bracketPaint)
            canvas.drawLine(l, b, l + len, b, bracketPaint)
            // Bottom-right
            canvas.drawLine(r - len, b, r, b, bracketPaint)
            canvas.drawLine(r, b, r, b - len, bracketPaint)
        }
    }
}
