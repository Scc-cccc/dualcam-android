package com.az.dualcam.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import java.io.ByteArrayInputStream
import java.util.concurrent.Executor
import kotlin.math.abs

/**
 * Camera2 controller. It opens the front and back cameras as two independent
 * devices/sessions, which is the arrangement required by Android's concurrent
 * camera streaming API. CameraX is intentionally not used.
 */
class DualCameraController(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onError(message: String)
        fun onCameraReady()
    }

    data class SourceInfo(
        val slot: Int,
        val facing: Int,
        val previewSize: Size,
        val sensorOrientation: Int,
        val mirror: Boolean
    )

    private data class CameraState(
        val facing: Int,
        val cameraId: String,
        val previewSize: Size,
        val jpegSize: Size,
        val sensorOrientation: Int,
        var device: CameraDevice? = null,
        var session: CameraCaptureSession? = null,
        var imageReader: ImageReader? = null,
        var previewSurface: Surface? = null
    )

    private data class ActivePhotoCapture(
        val expected: Set<Int>,
        val results: MutableMap<Int, Bitmap> = mutableMapOf(),
        val callback: (Map<Int, Bitmap>) -> Unit,
        val error: (String) -> Unit
    )

    private val cameraManager: CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private val states = mutableMapOf<Int, CameraState>()
    private var activePhotoCapture: ActivePhotoCapture? = null
    private var displayRotationDegrees: Int = 0

    fun backCameraId(): String? = findCameraId(CameraCharacteristics.LENS_FACING_BACK)
    fun frontCameraId(): String? = findCameraId(CameraCharacteristics.LENS_FACING_FRONT)

    fun isConcurrentSupported(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val backId = backCameraId() ?: return false
        val frontId = frontCameraId() ?: return false
        val hasFeature = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_CONCURRENT)
        val concurrentSets = try {
            cameraManager.getConcurrentCameraIds()
        } catch (_: Exception) {
            emptySet<Set<String>>()
        }
        val hasPair = concurrentSets.any { ids ->
            ids.contains(backId) && ids.contains(frontId)
        }
        // getConcurrentCameraIds() is the authoritative runtime check. The
        // system feature is checked as well, but some vendors expose the API
        // pair without consistently advertising the feature flag.
        return hasPair && (hasFeature || hasPair)
    }

    fun start(
        dualEnabled: Boolean,
        singleFacing: Int,
        displayRotationDegrees: Int,
        backTexture: SurfaceTexture,
        frontTexture: SurfaceTexture,
        onSourceReady: (SourceInfo) -> Unit
    ) {
        stop()
        this.displayRotationDegrees = displayRotationDegrees
        startBackgroundThread()
        val facings = if (dualEnabled) {
            listOf(CameraCharacteristics.LENS_FACING_BACK, CameraCharacteristics.LENS_FACING_FRONT)
        } else {
            listOf(singleFacing)
        }
        for (facing in facings) {
            val cameraId = findCameraId(facing)
            if (cameraId == null) {
                postError(if (facing == CameraCharacteristics.LENS_FACING_FRONT) "找不到前置摄像头" else "找不到后置摄像头")
                continue
            }
            try {
                val characteristics = cameraManager.getCameraCharacteristics(cameraId)
                val previewSize = choosePreviewSize(characteristics, dualEnabled)
                val jpegSize = chooseJpegSize(characteristics, dualEnabled)
                val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                val state = CameraState(
                    facing = facing,
                    cameraId = cameraId,
                    previewSize = previewSize,
                    jpegSize = jpegSize,
                    sensorOrientation = sensorOrientation
                )
                states[facing] = state
                val slot = if (facing == CameraCharacteristics.LENS_FACING_FRONT) SLOT_FRONT else SLOT_BACK
                onSourceReady(
                    SourceInfo(
                        slot = slot,
                        facing = facing,
                        previewSize = previewSize,
                        sensorOrientation = computePreviewRotation(sensorOrientation, facing, displayRotationDegrees),
                        mirror = facing == CameraCharacteristics.LENS_FACING_FRONT
                    )
                )
                val texture = if (facing == CameraCharacteristics.LENS_FACING_FRONT) frontTexture else backTexture
                openCamera(state, texture)
            } catch (e: Exception) {
                postError("相机初始化失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun openCamera(state: CameraState, texture: SurfaceTexture) {
        val handler = backgroundHandler ?: return
        try {
            cameraManager.openCamera(state.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    state.device = camera
                    createSession(state, texture)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    state.device = null
                    postError("相机连接中断")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    state.device = null
                    postError("相机打开失败（错误 $error）")
                }
            }, handler)
        } catch (e: Exception) {
            postError("相机打开失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun createSession(state: CameraState, texture: SurfaceTexture) {
        val device = state.device ?: return
        val handler = backgroundHandler ?: return
        try {
            texture.setDefaultBufferSize(state.previewSize.width, state.previewSize.height)
            val previewSurface = Surface(texture)
            state.previewSurface = previewSurface

            val reader = ImageReader.newInstance(
                state.jpegSize.width,
                state.jpegSize.height,
                ImageFormat.JPEG,
                2
            )
            reader.setOnImageAvailableListener({ imageReader ->
                handleJpegAvailable(state.facing, imageReader)
            }, handler)
            state.imageReader = reader

            val outputs = listOf(
                OutputConfiguration(previewSurface),
                OutputConfiguration(reader.surface)
            )
            val executor = Executor { command -> handler.post(command) }
            val sessionConfiguration = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        state.session = session
                        startPreview(state, previewSurface)
                        mainHandler.post { listener.onCameraReady() }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        postError("相机预览创建失败")
                    }
                }
            )
            device.createCaptureSession(sessionConfiguration)
        } catch (e: Exception) {
            postError("相机预览创建失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun startPreview(state: CameraState, previewSurface: Surface) {
        val device = state.device ?: return
        val session = state.session ?: return
        val handler = backgroundHandler ?: return
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(previewSurface)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            session.setRepeatingRequest(builder.build(), null, handler)
        } catch (e: Exception) {
            postError("相机预览启动失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun captureStill(
        facings: Set<Int>,
        callback: (Map<Int, Bitmap>) -> Unit,
        error: (String) -> Unit
    ) {
        val handler = backgroundHandler
        if (handler == null) {
            error("相机还没准备好")
            return
        }
        if (activePhotoCapture != null) {
            error("上一张还在处理中")
            return
        }
        val readyFacings = facings.filter { states[it]?.session != null && states[it]?.device != null }.toSet()
        if (readyFacings.isEmpty()) {
            error("相机还没准备好")
            return
        }
        activePhotoCapture = ActivePhotoCapture(readyFacings, callback = callback, error = error)
        for (facing in readyFacings) {
            val state = states[facing] ?: continue
            val device = state.device ?: continue
            val session = state.session ?: continue
            val reader = state.imageReader ?: continue
            try {
                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                // Reader surface only: also targeting the preview
                // SurfaceTexture makes the still request fail on some HALs.
                builder.addTarget(reader.surface)
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                builder.set(CaptureRequest.JPEG_ORIENTATION, computeJpegOrientation(state.sensorOrientation, facing, displayRotationDegrees))
                builder.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                session.capture(builder.build(), null, handler)
            } catch (e: Exception) {
                failPhotoCapture("拍照失败：${e.message ?: e.javaClass.simpleName}")
                return
            }
        }
    }

    private fun handleJpegAvailable(facing: Int, reader: ImageReader) {
        val image = try {
            reader.acquireNextImage()
        } catch (_: Exception) {
            null
        } ?: return
        try {
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            val capture = activePhotoCapture ?: return
            if (!capture.expected.contains(facing)) return
            val bitmap = decodeOrientedBitmap(bytes, facing)
            if (bitmap == null) {
                failPhotoCapture("照片解码失败")
                return
            }
            capture.results[facing] = bitmap
            if (capture.results.size >= capture.expected.size) {
                val result = capture.results.toMap()
                activePhotoCapture = null
                mainHandler.post { capture.callback(result) }
            }
        } catch (e: Exception) {
            failPhotoCapture("照片处理失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            image.close()
        }
    }

    private fun failPhotoCapture(message: String) {
        val capture = activePhotoCapture ?: return
        activePhotoCapture = null
        mainHandler.post { capture.error(message) }
    }

    fun stop() {
        activePhotoCapture = null
        for (state in states.values) {
            try { state.session?.close() } catch (_: Exception) {}
            try { state.device?.close() } catch (_: Exception) {}
            try { state.imageReader?.close() } catch (_: Exception) {}
            try { state.previewSurface?.release() } catch (_: Exception) {}
        }
        states.clear()
        stopBackgroundThread()
    }

    private fun findCameraId(facing: Int): String? {
        return try {
            cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == facing
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun choosePreviewSize(characteristics: CameraCharacteristics, dual: Boolean): Size {
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1280, 720)
        val maxWidth = if (dual) 1920 else 2560
        val maxHeight = if (dual) 1080 else 1440
        val capped = sizes.filter { it.width <= maxWidth && it.height <= maxHeight }
        val pool = if (capped.isNotEmpty()) capped else sizes
        return pool.sortedWith(compareBy<Size> { area(it) }.thenBy { aspectPenalty(it) }).lastOrNull {
            abs(it.width.toFloat() / it.height.toFloat() - 16f / 9f) < 0.03f
        } ?: pool.maxByOrNull { area(it) } ?: Size(1280, 720)
    }

    private fun chooseJpegSize(characteristics: CameraCharacteristics, dual: Boolean): Size {
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1920, 1080)
        val maxWidth = if (dual) 2560 else 4096
        val maxHeight = if (dual) 1440 else 3072
        val capped = sizes.filter { it.width <= maxWidth && it.height <= maxHeight }
        val pool = if (capped.isNotEmpty()) capped else sizes
        return pool.maxByOrNull { area(it) } ?: Size(1920, 1080)
    }

    private fun computePreviewRotation(sensorOrientation: Int, facing: Int, displayRotation: Int): Int {
        return if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation + displayRotation) % 360
        } else {
            (sensorOrientation - displayRotation + 360) % 360
        }
    }

    private fun computeJpegOrientation(sensorOrientation: Int, facing: Int, displayRotation: Int): Int {
        return computePreviewRotation(sensorOrientation, facing, displayRotation)
    }

    private fun decodeOrientedBitmap(bytes: ByteArray, facing: Int): Bitmap? {
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        var matrix = Matrix()
        try {
            val exif = ExifInterface(ByteArrayInputStream(bytes))
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }
            }
        } catch (_: Exception) {
            matrix = Matrix()
        }
        if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            // Match the mirrored front-camera preview used by the GL compositor.
            matrix.postScale(-1f, 1f)
        }
        if (matrix.isIdentity) return decoded
        return try {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        } catch (_: Exception) {
            decoded
        }
    }

    private fun startBackgroundThread() {
        if (backgroundThread != null) return
        backgroundThread = HandlerThread("DualCameraBackground").also { thread ->
            thread.start()
            backgroundHandler = Handler(thread.looper)
        }
    }

    private fun stopBackgroundThread() {
        try {
            backgroundThread?.quitSafely()
            backgroundThread?.join(300)
        } catch (_: Exception) {
        } finally {
            backgroundThread = null
            backgroundHandler = null
        }
    }

    private fun postError(message: String) {
        mainHandler.post { listener.onError(message) }
    }

    private fun area(size: Size): Long = size.width.toLong() * size.height.toLong()
    private fun aspectPenalty(size: Size): Float =
        abs(size.width.toFloat() / size.height.toFloat() - 16f / 9f)

    companion object {
        const val SLOT_BACK = 0
        const val SLOT_FRONT = 1
    }
}
