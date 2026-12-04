package com.az.dualcam.record

import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * H.264 + AAC recorder. The video input surface is fed by the GL compositor;
 * audio is pumped from AudioRecord into an AAC encoder. Both encoders write
 * into one MP4 through a MediaMuxer, saved to the gallery with MediaStore.
 */
class AvRecorder(private val context: Context) {

    interface StartCallback {
        fun onInputSurfaceReady(surface: Surface)
        fun onError(message: String)
    }

    private val stopExecutor = Executors.newSingleThreadExecutor()
    private val muxerLock = Any()

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var fileDescriptor: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null

    private var videoTrackIndex: Int = -1
    private var audioTrackIndex: Int = -1
    private var muxerStarted: Boolean = false

    private var audioRecord: AudioRecord? = null
    @Volatile private var audioRunning: Boolean = false
    private var audioThread: Thread? = null
    private var videoDrainThread: Thread? = null
    private var audioDrainThread: Thread? = null
    private var drainLatch: CountDownLatch? = null

    @Volatile private var videoSamplesWritten: Int = 0
    @Volatile private var videoFormatAtMs: Long = 0L

    private var startTimestampUs: Long = 0L
    private var lastVideoPtsUs: Long = -1L
    private var lastAudioPtsUs: Long = -1L

    @Volatile var isRecording: Boolean = false
        private set

    fun start(videoWidth: Int, videoHeight: Int, callback: StartCallback) {
        if (isRecording) {
            callback.onError("已经在录像了")
            return
        }
        try {
            val resolver = context.contentResolver
            val name = "VID_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/子h哥的眼睛")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("无法在相册中创建视频文件")
            outputUri = uri
            val pfd = resolver.openFileDescriptor(uri, "w")
                ?: throw IllegalStateException("无法打开视频文件")
            fileDescriptor = pfd
            muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                val pixels = videoWidth * videoHeight
                setInteger(MediaFormat.KEY_BIT_RATE, if (pixels >= 1920 * 1080) 16_000_000 else 10_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            videoEncoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = videoEncoder.createInputSurface()
            videoEncoder.start()
            videoCodec = videoEncoder

            val audioFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            audioEncoder.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            audioEncoder.start()
            audioCodec = audioEncoder

            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) throw IllegalStateException("麦克风初始化失败")
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer * 2, 8192)
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                throw IllegalStateException("麦克风初始化失败")
            }
            audioRecord = recorder

            startTimestampUs = SystemClock.elapsedRealtimeNanos() / 1000L
            lastVideoPtsUs = -1L
            lastAudioPtsUs = -1L
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false
            videoSamplesWritten = 0
            videoFormatAtMs = 0L
            drainLatch = CountDownLatch(2)

            videoDrainThread = Thread({ drainEncoder(videoEncoder, isVideo = true) }, "VideoDrain").apply { start() }
            audioDrainThread = Thread({ drainEncoder(audioEncoder, isVideo = false) }, "AudioDrain").apply { start() }

            audioRunning = true
            recorder.startRecording()
            audioThread = Thread({ pumpAudio(audioEncoder) }, "AudioPump").apply { start() }

            isRecording = true
            callback.onInputSurfaceReady(inputSurface)
        } catch (e: Exception) {
            cleanupAfterFailedStart()
            callback.onError("录像启动失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun stopAsync(onSaved: (Uri) -> Unit, onError: (String) -> Unit) {
        if (!isRecording) return
        isRecording = false
        stopExecutor.execute {
            var failure: String? = null
            try {
                audioRunning = false
                try { audioRecord?.stop() } catch (_: Exception) {}
                try { videoCodec?.signalEndOfInputStream() } catch (_: Exception) {}
                try { audioThread?.join(1200) } catch (_: Exception) {}
                val finished = drainLatch?.await(5, TimeUnit.SECONDS) ?: true
                if (!finished) {
                    failure = "录像结束超时，文件可能不完整"
                } else if (!muxerStarted || videoSamplesWritten == 0) {
                    failure = "录像失败：没有录到画面"
                }
            } catch (e: Exception) {
                failure = "录像保存失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                releaseCodecsAndMuxer()
            }
            val uri = outputUri
            if (failure == null && uri != null) {
                try {
                    val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    context.contentResolver.update(uri, done, null, null)
                    onSaved(uri)
                } catch (e: Exception) {
                    onError("录像保存失败：${e.message ?: e.javaClass.simpleName}")
                }
            } else {
                if (uri != null) {
                    try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                }
                onError(failure ?: "录像保存失败")
            }
            outputUri = null
        }
    }

    private fun pumpAudio(encoder: MediaCodec) {
        val buffer = ByteArray(4096)
        val record = audioRecord ?: return
        while (audioRunning) {
            val read = try {
                record.read(buffer, 0, buffer.size)
            } catch (_: Exception) {
                -1
            }
            if (read > 0) {
                try {
                    val inputIndex = encoder.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = encoder.getInputBuffer(inputIndex)
                        if (input != null) {
                            input.clear()
                            input.put(buffer, 0, read)
                            encoder.queueInputBuffer(
                                inputIndex,
                                0,
                                read,
                                SystemClock.elapsedRealtimeNanos() / 1000L,
                                0
                            )
                        }
                    }
                } catch (_: Exception) {
                    break
                }
            } else if (read < 0) {
                break
            }
        }
        try {
            val inputIndex = encoder.dequeueInputBuffer(10_000)
            if (inputIndex >= 0) {
                encoder.queueInputBuffer(
                    inputIndex,
                    0,
                    0,
                    SystemClock.elapsedRealtimeNanos() / 1000L,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun drainEncoder(codec: MediaCodec, isVideo: Boolean) {
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            while (true) {
                val outputIndex = try {
                    codec.dequeueOutputBuffer(bufferInfo, 10_000)
                } catch (_: Exception) {
                    break
                }
                when {
                    outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // Keep waiting; EOS arrives after stop() signals it.
                    }
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            val track = muxer?.addTrack(codec.outputFormat) ?: -1
                            if (isVideo) {
                                videoTrackIndex = track
                                videoFormatAtMs = SystemClock.elapsedRealtime()
                            } else {
                                audioTrackIndex = track
                            }
                            maybeStartMuxerLocked()
                        }
                    }
                    outputIndex >= 0 -> {
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val outputBuffer = try { codec.getOutputBuffer(outputIndex) } catch (_: Exception) { null }
                        if (outputBuffer != null && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            var pts = bufferInfo.presentationTimeUs - startTimestampUs
                            if (pts < 0) pts = 0
                            synchronized(muxerLock) {
                                if (isVideo) {
                                    if (pts <= lastVideoPtsUs) pts = lastVideoPtsUs + 1
                                    lastVideoPtsUs = pts
                                } else {
                                    if (pts <= lastAudioPtsUs) pts = lastAudioPtsUs + 1
                                    lastAudioPtsUs = pts
                                }
                                bufferInfo.presentationTimeUs = pts
                                val track = if (isVideo) videoTrackIndex else audioTrackIndex
                                if (isVideo && !muxerStarted && audioTrackIndex < 0 &&
                                    videoFormatAtMs > 0L &&
                                    SystemClock.elapsedRealtime() - videoFormatAtMs > 1000L
                                ) {
                                    // Audio format never arrived; start with the
                                    // video track alone so the file stays playable
                                    // instead of leaving a broken MP4 behind.
                                    try {
                                        muxer?.start()
                                        muxerStarted = true
                                    } catch (_: Exception) {
                                    }
                                }
                                val activeMuxer = muxer
                                if (muxerStarted && activeMuxer != null && track >= 0) {
                                    try {
                                        activeMuxer.writeSampleData(track, outputBuffer, bufferInfo)
                                        if (isVideo) videoSamplesWritten++
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                        }
                        try { codec.releaseOutputBuffer(outputIndex, false) } catch (_: Exception) {}
                        if (isEos) break
                    }
                }
            }
        } finally {
            drainLatch?.countDown()
        }
    }

    private fun maybeStartMuxerLocked() {
        val activeMuxer = muxer ?: return
        if (!muxerStarted && videoTrackIndex >= 0 && audioTrackIndex >= 0) {
            activeMuxer.start()
            muxerStarted = true
        }
    }

    private fun cleanupAfterFailedStart() {
        audioRunning = false
        try { audioRecord?.stop() } catch (_: Exception) {}
        releaseCodecsAndMuxer()
        outputUri?.let { uri ->
            try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
        }
        outputUri = null
        isRecording = false
    }

    private fun releaseCodecsAndMuxer() {
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { audioCodec?.stop() } catch (_: Exception) {}
        try { audioCodec?.release() } catch (_: Exception) {}
        audioCodec = null
        try { videoCodec?.stop() } catch (_: Exception) {}
        try { videoCodec?.release() } catch (_: Exception) {}
        videoCodec = null
        synchronized(muxerLock) {
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            muxer = null
            muxerStarted = false
        }
        try { fileDescriptor?.close() } catch (_: Exception) {}
        fileDescriptor = null
    }

    companion object {
        private const val SAMPLE_RATE = 44_100
    }
}
