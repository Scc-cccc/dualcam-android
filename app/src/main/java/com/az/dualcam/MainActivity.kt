package com.az.dualcam

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.az.dualcam.camera.DualCameraController
import com.az.dualcam.gl.DualCameraRenderer
import com.az.dualcam.photo.PhotoComposer
import com.az.dualcam.record.AvRecorder
import java.util.concurrent.Executors

class MainActivity : Activity(), DualCameraRenderer.Listener, DualCameraController.Listener {

    private lateinit var glView: GLSurfaceView
    private lateinit var dualToggleButton: Button
    private lateinit var flipButton: Button
    private lateinit var modeButton: Button
    private lateinit var shutterButton: Button
    private lateinit var statusText: TextView
    private lateinit var timerText: TextView

    private val renderer = DualCameraRenderer()
    private lateinit var cameraController: DualCameraController
    private val recorder by lazy { AvRecorder(applicationContext) }
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var backTexture: SurfaceTexture? = null
    @Volatile private var frontTexture: SurfaceTexture? = null

    private var cameraGranted: Boolean = false
    private var audioGranted: Boolean = false
    private var camerasStarted: Boolean = false

    private var dualSupported: Boolean = false
    private var dualEnabled: Boolean = true
    private var singleFacing: Int = CameraCharacteristics.LENS_FACING_BACK
    private var isPhotoMode: Boolean = false
    private var isRecording: Boolean = false
    private var recordStartMs: Long = 0L

    private var pipDragging: Boolean = false
    private var pipDragMoved: Boolean = false
    private var pipDownInside: Boolean = false
    private var pipOffsetX: Float = 0f
    private var pipOffsetY: Float = 0f
    private var pipDownTime: Long = 0L

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val elapsedSec = (SystemClock.elapsedRealtime() - recordStartMs) / 1000L
            timerText.text = String.format("%02d:%02d", elapsedSec / 60, elapsedSec % 60)
            mainHandler.postDelayed(this, 250L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        glView = findViewById(R.id.glView)
        dualToggleButton = findViewById(R.id.dualToggleButton)
        flipButton = findViewById(R.id.flipButton)
        modeButton = findViewById(R.id.modeButton)
        shutterButton = findViewById(R.id.shutterButton)
        statusText = findViewById(R.id.statusText)
        timerText = findViewById(R.id.timerText)

        cameraController = DualCameraController(applicationContext, this)

        glView.setEGLContextClientVersion(2)
        glView.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        renderer.listener = this
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        glView.setOnTouchListener { view, event -> handlePreviewTouch(view, event) }

        dualToggleButton.setOnClickListener { onDualToggle() }
        flipButton.setOnClickListener { onFlip() }
        modeButton.setOnClickListener { onModeSwitch() }
        shutterButton.setOnClickListener {
            if (isPhotoMode) capturePhoto() else toggleRecording()
        }

        updateDualButton()
        updateModeUi()
        requestPermissionsIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
        maybeStartCameras()
    }

    override fun onPause() {
        if (isRecording) stopRecording()
        cameraController.stop()
        camerasStarted = false
        glView.onPause()
        super.onPause()
    }

    // region Permissions

    private fun requestPermissionsIfNeeded() {
        cameraGranted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        audioGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val missing = mutableListOf<String>()
        if (!cameraGranted) missing.add(Manifest.permission.CAMERA)
        if (!audioGranted) missing.add(Manifest.permission.RECORD_AUDIO)
        if (missing.isEmpty()) {
            maybeStartCameras()
        } else {
            requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS) return
        permissions.forEachIndexed { index, permission ->
            val granted = grantResults.getOrNull(index) == PackageManager.PERMISSION_GRANTED
            when (permission) {
                Manifest.permission.CAMERA -> cameraGranted = granted
                Manifest.permission.RECORD_AUDIO -> audioGranted = granted
            }
        }
        if (!cameraGranted) {
            showMessage("没有相机权限，无法拍摄", toast = true)
        } else {
            maybeStartCameras()
        }
    }

    // endregion

    // region Camera lifecycle

    private fun maybeStartCameras() {
        if (!cameraGranted || camerasStarted) return
        val back = backTexture ?: return
        val front = frontTexture ?: return
        startCameras(back, front)
    }

    private fun startCameras(back: SurfaceTexture, front: SurfaceTexture) {
        dualSupported = cameraController.isConcurrentSupported()
        if (!dualSupported && dualEnabled) {
            dualEnabled = false
            updateDualButton()
            showMessage("这台手机没有向应用开放双摄并发，已切到单摄模式", toast = false)
        }
        renderer.dualEnabled = dualEnabled
        renderer.singleFacing = singleFacing
        try {
            cameraController.start(
                dualEnabled = dualEnabled,
                singleFacing = singleFacing,
                displayRotationDegrees = displayRotationDegrees(),
                backTexture = back,
                frontTexture = front
            ) { info ->
                renderer.setSourceTransform(info.slot, info.previewSize, info.sensorOrientation, info.mirror)
            }
            camerasStarted = true
        } catch (e: SecurityException) {
            showMessage("相机权限被拒绝", toast = true)
        } catch (e: Exception) {
            showMessage("相机启动失败：${e.message ?: e.javaClass.simpleName}", toast = false)
        }
    }

    private fun restartCameras() {
        val back = backTexture ?: return
        val front = frontTexture ?: return
        cameraController.stop()
        camerasStarted = false
        startCameras(back, front)
    }

    private fun displayRotationDegrees(): Int {
        @Suppress("DEPRECATION")
        val rotation = windowManager.defaultDisplay.rotation
        return when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    // endregion

    // region Controls

    private fun onDualToggle() {
        if (isRecording) {
            showMessage("录制中不能开关双摄，先停录", toast = true)
            return
        }
        if (!dualEnabled && !dualSupported) {
            showMessage("这台手机没有向应用开放双摄并发", toast = true)
            return
        }
        dualEnabled = !dualEnabled
        updateDualButton()
        showMessage(if (dualEnabled) "双摄模式开" else "双摄关，单摄拍摄", toast = false)
        restartCameras()
    }

    private fun onFlip() {
        if (isRecording) {
            showMessage("录制中不能切换摄像头，先停录", toast = true)
            return
        }
        if (dualEnabled) {
            renderer.swapped = !renderer.swapped
            showMessage(if (renderer.swapped) "前置为主画面" else "后置为主画面", toast = false)
        } else {
            singleFacing = if (singleFacing == CameraCharacteristics.LENS_FACING_BACK) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
            renderer.singleFacing = singleFacing
            showMessage(
                if (singleFacing == CameraCharacteristics.LENS_FACING_BACK) "已切换到后置摄像头" else "已切换到前置摄像头",
                toast = false
            )
            restartCameras()
        }
    }

    private fun onModeSwitch() {
        if (isRecording) {
            showMessage("录制中不能切换模式，先停录", toast = true)
            return
        }
        isPhotoMode = !isPhotoMode
        updateModeUi()
    }

    private fun updateDualButton() {
        dualToggleButton.text = if (dualEnabled) "双摄：开" else "双摄：关"
        dualToggleButton.alpha = if (dualEnabled) 1.0f else 0.55f
    }

    private fun updateModeUi() {
        modeButton.text = if (isPhotoMode) "拍照" else "录像"
        shutterButton.text = "●"
        shutterButton.setTextColor(
            getColor(if (isPhotoMode) R.color.white else R.color.accent_red)
        )
    }

    // endregion

    // region Photo

    private fun capturePhoto() {
        if (!camerasStarted) {
            showMessage("相机还没准备好", toast = true)
            return
        }
        val facings = if (dualEnabled) {
            setOf(CameraCharacteristics.LENS_FACING_BACK, CameraCharacteristics.LENS_FACING_FRONT)
        } else {
            setOf(singleFacing)
        }
        shutterButton.isEnabled = false
        cameraController.captureStill(
            facings = facings,
            callback = { bitmaps -> onPhotoCaptured(bitmaps) },
            error = { message ->
                runOnUiThread {
                    shutterButton.isEnabled = true
                    showMessage(message, toast = true)
                }
            }
        )
    }

    private fun onPhotoCaptured(bitmaps: Map<Int, android.graphics.Bitmap>) {
        ioExecutor.execute {
            try {
                val back = bitmaps[CameraCharacteristics.LENS_FACING_BACK]
                val front = bitmaps[CameraCharacteristics.LENS_FACING_FRONT]
                val main: android.graphics.Bitmap?
                val sub: android.graphics.Bitmap?
                if (dualEnabled) {
                    if (renderer.swapped) {
                        main = front ?: back
                        sub = if (front != null) back else null
                    } else {
                        main = back ?: front
                        sub = if (back != null) front else null
                    }
                } else {
                    main = bitmaps[singleFacing]
                    sub = null
                }
                if (main == null) {
                    runOnUiThread {
                        shutterButton.isEnabled = true
                        showMessage("拍照失败，没有拿到照片", toast = true)
                    }
                    return@execute
                }
                val composed = if (sub != null) PhotoComposer.compose(main, sub) else main
                val name = "IMG_" + System.currentTimeMillis() + ".jpg"
                PhotoComposer.saveToGallery(contentResolver, composed, name)
                runOnUiThread {
                    shutterButton.isEnabled = true
                    showMessage(if (sub != null) "已保存一张双摄合成图" else "照片已保存", toast = true)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    shutterButton.isEnabled = true
                    showMessage("照片保存失败：${e.message ?: e.javaClass.simpleName}", toast = true)
                }
            }
        }
    }

    // endregion

    // region Recording

    private fun toggleRecording() {
        if (isRecording) stopRecording() else startRecording()
    }

    private fun startRecording() {
        if (!camerasStarted) {
            showMessage("相机还没准备好", toast = true)
            return
        }
        if (!audioGranted) {
            showMessage("需要麦克风权限才能录像", toast = true)
            return
        }
        recorder.start(VIDEO_WIDTH, VIDEO_HEIGHT, object : AvRecorder.StartCallback {
            override fun onInputSurfaceReady(surface: Surface) {
                glView.queueEvent {
                    renderer.attachEncoderSurface(surface, VIDEO_WIDTH, VIDEO_HEIGHT)
                }
                isRecording = true
                recordStartMs = SystemClock.elapsedRealtime()
                timerText.visibility = View.VISIBLE
                timerText.text = "00:00"
                mainHandler.post(timerRunnable)
                shutterButton.text = "■"
                showMessage("开始录像", toast = false)
            }

            override fun onError(message: String) {
                showMessage(message, toast = true)
            }
        })
    }

    private fun stopRecording() {
        if (!isRecording) return
        isRecording = false
        mainHandler.removeCallbacks(timerRunnable)
        timerText.visibility = View.GONE
        shutterButton.text = "●"
        glView.queueEvent { renderer.detachEncoderSurface() }
        recorder.stopAsync(
            onSaved = {
                runOnUiThread { showMessage("视频已保存到相册", toast = true) }
            },
            onError = { message ->
                runOnUiThread { showMessage(message, toast = true) }
            }
        )
    }

    // endregion

    // region PiP touch

    private fun handlePreviewTouch(view: View, event: MotionEvent): Boolean {
        if (!dualEnabled) return false
        val nx = event.x / view.width.coerceAtLeast(1)
        val ny = event.y / view.height.coerceAtLeast(1)
        val pip: RectF = DualCameraRenderer.PIP_RECT
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pipDownInside = pip.contains(nx, ny)
                pipDownTime = SystemClock.elapsedRealtime()
                pipDragMoved = false
                if (pipDownInside) {
                    pipDragging = true
                    pipOffsetX = nx - pip.left
                    pipOffsetY = ny - pip.top
                }
                return pipDownInside
            }
            MotionEvent.ACTION_MOVE -> {
                if (pipDragging) {
                    val newLeft = (nx - pipOffsetX).coerceIn(0f, 1f - pip.width())
                    val newTop = (ny - pipOffsetY).coerceIn(0f, 1f - pip.height())
                    if (kotlin.math.abs(newLeft - pip.left) > 0.002f ||
                        kotlin.math.abs(newTop - pip.top) > 0.002f
                    ) {
                        pipDragMoved = true
                    }
                    pip.offsetTo(newLeft, newTop)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasDragging = pipDragging
                pipDragging = false
                if (wasDragging && !pipDragMoved &&
                    SystemClock.elapsedRealtime() - pipDownTime < 350L
                ) {
                    view.performClick()
                    onFlip()
                }
                return wasDragging
            }
        }
        return false
    }

    // endregion

    // region Renderer / controller callbacks

    override fun onTexturesReady(backTexture: SurfaceTexture, frontTexture: SurfaceTexture) {
        this.backTexture = backTexture
        this.frontTexture = frontTexture
        runOnUiThread { maybeStartCameras() }
    }

    override fun onRendererError(message: String) {
        runOnUiThread {
            if (isRecording) stopRecording()
            showMessage(message, toast = false)
        }
    }

    override fun onError(message: String) {
        showMessage(message, toast = false)
    }

    override fun onCameraReady() {
        // Preview is running; keep the last status message visible.
    }

    // endregion

    private fun showMessage(message: String, toast: Boolean) {
        statusText.text = message
        if (toast) {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val REQUEST_PERMISSIONS = 1001
        private const val VIDEO_WIDTH = 1080
        private const val VIDEO_HEIGHT = 1920
    }
}
