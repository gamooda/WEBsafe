package com.websafe.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class CameraController(
    private val owner: LifecycleOwner,
    private val previewView: PreviewView,
    private val directory: File,
    private val onSegment: (File) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onPreviewFrame: (ByteArray) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var capture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var activeFile: File? = null
    private var running = false
    @Volatile private var previewStreaming = false
    private var lastPreviewAt = 0L
    private var lastSegmentTimestampMillis = 0L
    private var qualityName = "480p"
    private var segmentMinutes = 5
    private var generation = 0
    private var segmentStopTask: Runnable? = null

    val isRecording: Boolean
        get() = running

    val activeSegment: File?
        get() = activeFile

    fun setPreviewStreaming(enabled: Boolean) {
        previewStreaming = enabled
    }

    fun prepare() {
        val future = ProcessCameraProvider.getInstance(previewView.context)
        future.addListener({
            runCatching {
                provider = future.get()
                bindCamera()
            }.onFailure { onStatus(it.message ?: "Камера недоступна") }
        }, ContextCompat.getMainExecutor(previewView.context))
    }

    fun start() {
        if (running) return
        running = true
        if (capture == null) {
            prepare()
            handler.postDelayed({ if (running && capture != null) startSegment() }, 700)
        } else {
            startSegment()
        }
    }

    fun stop() {
        running = false
        segmentStopTask?.let { handler.removeCallbacks(it) }
        activeRecording?.stop()
        onStatus("Остановка записи")
    }

    fun updateSettings(quality: String, minutes: Int) {
        val nextQuality = if (quality in listOf("480p", "720p", "1080p")) quality else "480p"
        val nextMinutes = minutes.coerceIn(1, 10)
        if (qualityName == nextQuality && segmentMinutes == nextMinutes) return
        qualityName = nextQuality
        segmentMinutes = nextMinutes
        if (activeRecording != null) {
            generation += 1
            segmentStopTask?.let { handler.removeCallbacks(it) }
            activeRecording?.stop()
        } else if (running) {
            bindCamera()
            startSegment()
        }
    }

    fun release() {
        running = false
        generation += 1
        previewStreaming = false
        segmentStopTask?.let { handler.removeCallbacks(it) }
        activeRecording?.stop()
        handler.removeCallbacksAndMessages(null)
        provider?.unbindAll()
        capture = null
        analysisExecutor.shutdown()
    }

    private fun bindCamera() {
        val cameraProvider = provider ?: return
        val previewUseCase = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }
        val selectedQuality = when (qualityName) {
            "1080p" -> Quality.FHD
            "720p" -> Quality.HD
            else -> Quality.SD
        }
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(selectedQuality, FallbackStrategy.lowerQualityOrHigherThan(selectedQuality)))
            .setTargetAudioEncodingBitRate(128000)
            .setTargetAudioChannelCount(1)
            .build()
        val videoUseCase = VideoCapture.withOutput(recorder)
        capture = videoUseCase
        val analysis = ImageAnalysis.Builder()
            .setTargetResolution(Size(320, 240))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(analysisExecutor) { image ->
            try {
                val now = SystemClock.elapsedRealtime()
                if (previewStreaming && now - lastPreviewAt >= 1000L) {
                    lastPreviewAt = now
                    encodePreview(image)?.let(onPreviewFrame)
                }
            } catch (_: Exception) {
            } finally {
                image.close()
            }
        }
        cameraProvider.unbindAll()
        cameraProvider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, previewUseCase, videoUseCase, analysis)
    }

    private fun encodePreview(image: ImageProxy): ByteArray? {
        if (image.format != ImageFormat.YUV_420_888) return null
        val width = image.width
        val height = image.height
        val ySize = width * height
        val nv21 = ByteArray(ySize + width * height / 2)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        var outputIndex = 0
        for (row in 0 until height) {
            val rowStart = row * yPlane.rowStride
            for (column in 0 until width) {
                nv21[outputIndex++] = yBuffer.get(rowStart + column * yPlane.pixelStride)
            }
        }
        for (row in 0 until height / 2) {
            val uRow = row * uPlane.rowStride
            val vRow = row * vPlane.rowStride
            for (column in 0 until width / 2) {
                nv21[outputIndex++] = vBuffer.get(vRow + column * vPlane.pixelStride)
                nv21[outputIndex++] = uBuffer.get(uRow + column * uPlane.pixelStride)
            }
        }
        val output = ByteArrayOutputStream()
        val success = YuvImage(nv21, ImageFormat.NV21, width, height, null)
            .compressToJpeg(Rect(0, 0, width, height), 48, output)
        return if (success) output.toByteArray() else null
    }

    private fun startSegment() {
        if (!running || activeRecording != null) return
        val currentCapture = capture ?: run {
            prepare()
            return
        }
        if (ContextCompat.checkSelfPermission(previewView.context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onStatus("Разрешите доступ к микрофону")
            running = false
            return
        }
        directory.mkdirs()
        val timestamp = maxOf(System.currentTimeMillis(), lastSegmentTimestampMillis + 1000L)
        lastSegmentTimestampMillis = timestamp
        val stamp = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(timestamp), java.time.ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
        val file = File(directory, "WEBsafe_$stamp.mp4")
        activeFile = file
        val currentGeneration = generation
        val options = FileOutputOptions.Builder(file).build()
        val pending = currentCapture.output.prepareRecording(previewView.context, options).withAudioEnabled()
        activeRecording = pending.start(ContextCompat.getMainExecutor(previewView.context)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    onStatus("Начат сегмент: ${file.name}")
                    val stopTask = Runnable {
                        if (running && activeRecording != null && currentGeneration == generation) activeRecording?.stop()
                    }
                    segmentStopTask = stopTask
                    handler.postDelayed(stopTask, segmentMinutes * 60_000L)
                }
                is VideoRecordEvent.Finalize -> {
                    segmentStopTask?.let { handler.removeCallbacks(it) }
                    segmentStopTask = null
                    activeRecording = null
                    activeFile = null
                    if (event.hasError()) {
                        file.delete()
                        onStatus("Ошибка сегмента ${file.name}: ${event.error}")
                    } else if (file.exists() && file.length() > 0L) {
                        onStatus("Завершён сегмент: ${file.name}")
                        onSegment(file)
                    }
                    if (running) {
                        if (currentGeneration != generation) bindCamera()
                        handler.post { startSegment() }
                    } else {
                        onStatus("Запись остановлена")
                    }
                }
                else -> Unit
            }
        }
    }
}
