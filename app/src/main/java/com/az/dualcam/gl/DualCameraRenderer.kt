package com.az.dualcam.gl

import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.opengles.GL10
import kotlin.math.min

/**
 * OpenGL ES 2.0 compositor for two Camera2 SurfaceTextures.
 *
 * Slot 0 is always the physical back camera and slot 1 is always the physical
 * front camera. The current UI state decides which slot is main and which one
 * is drawn in the picture-in-picture window.
 */
class DualCameraRenderer : GLSurfaceView.Renderer {

    interface Listener {
        fun onTexturesReady(backTexture: SurfaceTexture, frontTexture: SurfaceTexture)
        fun onRendererError(message: String)
    }

    @Volatile var listener: Listener? = null
    @Volatile var dualEnabled: Boolean = true
    @Volatile var swapped: Boolean = false
    @Volatile var singleFacing: Int = CameraCharacteristics.LENS_FACING_BACK

    private var program: Int = 0
    private var positionLocation: Int = -1
    private var localUvLocation: Int = -1
    private var textureUniform: Int = -1
    private var texMatrixUniform: Int = -1
    private var cropUniform: Int = -1
    private var rotationUniform: Int = -1
    private var mirrorUniform: Int = -1
    private var modeUniform: Int = -1
    private var rectSizeUniform: Int = -1
    private var cornerRadiusUniform: Int = -1
    private var borderWidthUniform: Int = -1

    private val textures = IntArray(2)
    private val surfaceTextures = arrayOfNulls<SurfaceTexture>(2)
    private val frameAvailable = BooleanArray(2)
    private val texMatrices = Array(2) { FloatArray(16) }
    private val sourceSizes = arrayOf(Size(1920, 1080), Size(1280, 720))
    private val rotations = IntArray(2)
    private val cropRotated = BooleanArray(2)
    private val mirrors = BooleanArray(2)
    private var encoderErrorReported: Boolean = false

    private var surfaceWidth: Int = 1
    private var surfaceHeight: Int = 1

    private var encoderSurface: Surface? = null
    private var encoderEglSurface: android.opengl.EGLSurface? = null
    private var encoderEglDisplay: android.opengl.EGLDisplay? = null
    private var encoderWidth: Int = 0
    private var encoderHeight: Int = 0

    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 2)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
    private val uvBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 2)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    fun setSourceTransform(slot: Int, size: Size, rotationDegrees: Int, mirror: Boolean) {
        if (slot !in 0..1) return
        sourceSizes[slot] = size
        val normalized = ((rotationDegrees % 360) + 360) % 360
        // The SurfaceTexture transform matrix already carries part of the
        // orientation; the extra shader rotation must be shifted by -90
        // degrees or the preview comes out sideways (verified on device).
        cropRotated[slot] = normalized == 90 || normalized == 270
        // On the user's iQOO the front camera is correct with the -90 shift,
        // but the back camera comes out upside down (verified on device
        // 2026-12-05): the back slot needs another 180 degrees.
        val extra = if (slot == SLOT_BACK) 180 else 0
        rotations[slot] = (normalized + 270 + extra) % 360
        mirrors[slot] = mirror
        surfaceTextures[slot]?.setDefaultBufferSize(size.width, size.height)
    }

    fun getSurfaceTexture(slot: Int): SurfaceTexture? = surfaceTextures.getOrNull(slot)

    override fun onSurfaceCreated(gl: GL10?, config: javax.microedition.khronos.egl.EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program == 0) {
            listener?.onRendererError("OpenGL 程序创建失败")
            return
        }
        positionLocation = GLES20.glGetAttribLocation(program, "aPosition")
        localUvLocation = GLES20.glGetAttribLocation(program, "aLocalUv")
        textureUniform = GLES20.glGetUniformLocation(program, "uTexture")
        texMatrixUniform = GLES20.glGetUniformLocation(program, "uTexMatrix")
        cropUniform = GLES20.glGetUniformLocation(program, "uCrop")
        rotationUniform = GLES20.glGetUniformLocation(program, "uRotation")
        mirrorUniform = GLES20.glGetUniformLocation(program, "uMirror")
        modeUniform = GLES20.glGetUniformLocation(program, "uMode")
        rectSizeUniform = GLES20.glGetUniformLocation(program, "uRectSizePx")
        cornerRadiusUniform = GLES20.glGetUniformLocation(program, "uCornerRadiusPx")
        borderWidthUniform = GLES20.glGetUniformLocation(program, "uBorderWidthPx")

        GLES20.glGenTextures(2, textures, 0)
        for (slot in 0..1) {
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[slot])
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val texture = SurfaceTexture(textures[slot])
            texture.setDefaultBufferSize(sourceSizes[slot].width, sourceSizes[slot].height)
            texture.setOnFrameAvailableListener {
                synchronized(frameAvailable) { frameAvailable[slot] = true }
            }
            surfaceTextures[slot] = texture
        }
        val back = surfaceTextures[SLOT_BACK]
        val front = surfaceTextures[SLOT_FRONT]
        if (back != null && front != null) {
            listener?.onTexturesReady(back, front)
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceWidth = width.coerceAtLeast(1)
        surfaceHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        updateTextures()
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        drawScene(surfaceWidth, surfaceHeight)
        drawToEncoderIfNeeded()
    }

    private fun updateTextures() {
        for (slot in 0..1) {
            val shouldUpdate = synchronized(frameAvailable) {
                val value = frameAvailable[slot]
                if (value) frameAvailable[slot] = false
                value
            }
            if (shouldUpdate) {
                try {
                    surfaceTextures[slot]?.updateTexImage()
                    surfaceTextures[slot]?.getTransformMatrix(texMatrices[slot])
                } catch (_: Exception) {
                    // A frame can disappear during pause/resume; keep the last image.
                }
            }
        }
    }

    private fun drawScene(dstWidth: Int, dstHeight: Int) {
        if (program == 0) return
        GLES20.glUseProgram(program)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val mainSlot = mainSlot()
        drawTexture(mainSlot, RectF(0f, 0f, 1f, 1f), dstWidth, dstHeight, isPip = false)
        if (dualEnabled) {
            val subSlot = if (mainSlot == SLOT_BACK) SLOT_FRONT else SLOT_BACK
            drawTexture(subSlot, PIP_RECT, dstWidth, dstHeight, isPip = true)
        }
    }

    private fun mainSlot(): Int {
        return if (dualEnabled) {
            if (swapped) SLOT_FRONT else SLOT_BACK
        } else {
            if (singleFacing == CameraCharacteristics.LENS_FACING_FRONT) SLOT_FRONT else SLOT_BACK
        }
    }

    private fun drawTexture(slot: Int, rect: RectF, dstWidth: Int, dstHeight: Int, isPip: Boolean) {
        val rectWidthPx = rect.width() * dstWidth
        val rectHeightPx = rect.height() * dstHeight
        if (rectWidthPx <= 0 || rectHeightPx <= 0) return

        val left = rect.left * 2f - 1f
        val right = rect.right * 2f - 1f
        val top = 1f - rect.top * 2f
        val bottom = 1f - rect.bottom * 2f
        val positions = floatArrayOf(
            left, top,
            right, top,
            left, bottom,
            right, bottom
        )
        val uvs = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )
        vertexBuffer.clear(); vertexBuffer.put(positions); vertexBuffer.position(0)
        uvBuffer.clear(); uvBuffer.put(uvs); uvBuffer.position(0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[slot])
        GLES20.glUniform1i(textureUniform, 0)
        GLES20.glUniformMatrix4fv(texMatrixUniform, 1, false, texMatrices[slot], 0)

        val crop = computeCrop(slot, rectWidthPx / rectHeightPx)
        GLES20.glUniform4f(cropUniform, crop[0], crop[1], crop[2], crop[3])
        GLES20.glUniform1i(rotationUniform, rotations[slot])
        GLES20.glUniform1i(mirrorUniform, if (mirrors[slot]) 1 else 0)
        GLES20.glUniform1i(modeUniform, if (isPip) 1 else 0)
        GLES20.glUniform2f(rectSizeUniform, rectWidthPx, rectHeightPx)
        GLES20.glUniform1f(cornerRadiusUniform, if (isPip) min(rectWidthPx, rectHeightPx) * 0.10f else 0f)
        GLES20.glUniform1f(borderWidthUniform, if (isPip) 3f else 0f)

        GLES20.glEnableVertexAttribArray(positionLocation)
        GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(localUvLocation)
        GLES20.glVertexAttribPointer(localUvLocation, 2, GLES20.GL_FLOAT, false, 0, uvBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(positionLocation)
        GLES20.glDisableVertexAttribArray(localUvLocation)
    }

    private fun computeCrop(slot: Int, rectAspect: Float): FloatArray {
        val size = sourceSizes[slot]
        val rotated = cropRotated[slot]
        val effectiveWidth = if (rotated) size.height else size.width
        val effectiveHeight = if (rotated) size.width else size.height
        val textureAspect = effectiveWidth.toFloat() / effectiveHeight.coerceAtLeast(1).toFloat()
        return if (textureAspect > rectAspect) {
            val visible = rectAspect / textureAspect
            floatArrayOf((1f - visible) / 2f, 0f, visible, 1f)
        } else {
            val visible = textureAspect / rectAspect
            floatArrayOf(0f, (1f - visible) / 2f, 1f, visible)
        }
    }

    /** Must be called on the GL thread (use GLSurfaceView.queueEvent). */
    fun attachEncoderSurface(surface: Surface, width: Int, height: Int) {
        detachEncoderSurfaceInternal()
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == null || display == EGL14.EGL_NO_DISPLAY) {
            listener?.onRendererError("录像失败：EGL 显示不可用")
            return
        }
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        var eglSurface: android.opengl.EGLSurface? = null
        // First choice: the config of the currently bound (preview) context.
        // A surface created from a different, "recordable" config can be
        // rejected by eglMakeCurrent on some drivers (EGL_BAD_MATCH), which
        // silently starved the encoder on the user's iQOO.
        val currentContext = EGL14.eglGetCurrentContext()
        if (currentContext != null) {
            val configId = IntArray(1)
            if (EGL14.eglQueryContext(display, currentContext, EGL14.EGL_CONFIG_ID, configId, 0)) {
                val byId = arrayOfNulls<EGLConfig>(1)
                val byIdNum = IntArray(1)
                val byIdAttribs = intArrayOf(EGL14.EGL_CONFIG_ID, configId[0], EGL14.EGL_NONE)
                if (EGL14.eglChooseConfig(display, byIdAttribs, 0, byId, 0, 1, byIdNum, 0) &&
                    byIdNum[0] > 0 && byId[0] != null
                ) {
                    eglSurface = EGL14.eglCreateWindowSurface(display, byId[0], surface, surfaceAttribs, 0)
                }
            }
        }
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            val attribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGLExt.EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val ok = EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0)
            if (!ok || numConfigs[0] <= 0 || configs[0] == null) {
                listener?.onRendererError("录像失败：找不到可录制的 EGL 配置")
                return
            }
            eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], surface, surfaceAttribs, 0)
        }
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            listener?.onRendererError("录像失败：编码器 Surface 无法用于 OpenGL")
            return
        }
        val context = EGL14.eglGetCurrentContext()
        val originalDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val originalRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        val activated = context != null &&
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
        if (originalDraw != null && originalRead != null && context != null) {
            EGL14.eglMakeCurrent(display, originalDraw, originalRead, context)
        }
        if (!activated) {
            EGL14.eglDestroySurface(display, eglSurface)
            listener?.onRendererError("录像失败：编码器画面无法激活")
            return
        }
        encoderErrorReported = false
        encoderSurface = surface
        encoderEglSurface = eglSurface
        encoderEglDisplay = display
        encoderWidth = width
        encoderHeight = height
    }

    /** Must be called on the GL thread (use GLSurfaceView.queueEvent). */
    fun detachEncoderSurface() {
        detachEncoderSurfaceInternal()
    }

    private fun detachEncoderSurfaceInternal() {
        val display = encoderEglDisplay
        val surface = encoderEglSurface
        if (display != null && surface != null && surface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(display, surface)
        }
        encoderEglSurface = null
        encoderEglDisplay = null
        encoderSurface = null
        encoderWidth = 0
        encoderHeight = 0
    }

    private fun drawToEncoderIfNeeded() {
        val display = encoderEglDisplay ?: return
        val target = encoderEglSurface ?: return
        if (encoderWidth <= 0 || encoderHeight <= 0) return
        val context = EGL14.eglGetCurrentContext() ?: return
        val originalDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val originalRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        if (!EGL14.eglMakeCurrent(display, target, target, context)) {
            if (!encoderErrorReported) {
                encoderErrorReported = true
                listener?.onRendererError("录像失败：编码器画面无法写入")
            }
            return
        }
        run {
            GLES20.glViewport(0, 0, encoderWidth, encoderHeight)
            drawScene(encoderWidth, encoderHeight)
            EGLExt.eglPresentationTimeANDROID(display, target, SystemClock.elapsedRealtimeNanos())
            EGL14.eglSwapBuffers(display, target)
            if (originalDraw != null && originalRead != null) {
                EGL14.eglMakeCurrent(display, originalDraw, originalRead, context)
            }
            GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        }
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        if (vertexShader == 0 || fragmentShader == 0) return 0
        val result = GLES20.glCreateProgram()
        if (result == 0) return 0
        GLES20.glAttachShader(result, vertexShader)
        GLES20.glAttachShader(result, fragmentShader)
        GLES20.glLinkProgram(result)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(result, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            listener?.onRendererError("OpenGL 程序链接失败：${GLES20.glGetProgramInfoLog(result)}")
            GLES20.glDeleteProgram(result)
            return 0
        }
        return result
    }

    private fun loadShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) return 0
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            listener?.onRendererError("OpenGL 着色器编译失败：${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    companion object {
        const val SLOT_BACK = 0
        const val SLOT_FRONT = 1
        val PIP_RECT = RectF(0.66f, 0.035f, 0.96f, 0.295f)

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aLocalUv;
            uniform mat4 uTexMatrix;
            uniform vec4 uCrop;
            uniform int uRotation;
            uniform int uMirror;
            varying vec2 vLocalUv;
            varying vec2 vTexCoord;

            vec2 rotateUv(vec2 uv, int rotation) {
                if (rotation == 90) {
                    return vec2(1.0 - uv.y, uv.x);
                } else if (rotation == 180) {
                    return vec2(1.0 - uv.x, 1.0 - uv.y);
                } else if (rotation == 270) {
                    return vec2(uv.y, 1.0 - uv.x);
                }
                return uv;
            }

            void main() {
                vLocalUv = aLocalUv;
                vec2 uv = uCrop.xy + aLocalUv * uCrop.zw;
                uv = rotateUv(uv, uRotation);
                if (uMirror == 1) {
                    uv.x = 1.0 - uv.x;
                }
                vec4 transformed = uTexMatrix * vec4(uv, 0.0, 1.0);
                vTexCoord = transformed.xy;
                gl_Position = aPosition;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vLocalUv;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            uniform int uMode;
            uniform vec2 uRectSizePx;
            uniform float uCornerRadiusPx;
            uniform float uBorderWidthPx;

            void main() {
                vec4 color = texture2D(uTexture, vTexCoord);
                if (uMode == 1) {
                    vec2 p = vLocalUv * uRectSizePx;
                    vec2 halfSize = uRectSizePx * 0.5;
                    vec2 q = abs(p - halfSize) - (halfSize - vec2(uCornerRadiusPx));
                    float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - uCornerRadiusPx;
                    if (dist > 0.0) {
                        discard;
                    }
                    if (dist > -uBorderWidthPx) {
                        color = vec4(0.0, 0.0, 0.0, 1.0);
                    }
                }
                gl_FragColor = color;
            }
        """
    }
}
