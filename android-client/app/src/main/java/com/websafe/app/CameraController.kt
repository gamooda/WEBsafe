package com.websafe.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.AudioSpec
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.MediaSpec
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.File

class CameraController(
    private val owner: LifecycleOwner,
    private val previewView: PreviewView,
    private val directory: File,
    private val onSegment: (File) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var provider: ProcessCameraProvider? = null
    private var capture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var activeFile: File? = null
    private var running = false
    private var qualityName = "480p"
    private var segmentMinutes = 5
    private var generation = 0
    private var segmentStopTask: Runnable? = null

    val isRecording: Boolean
        get() = running

    val activeSegment: File?
        get() = activeFile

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
            activeRecording?.stop()
        } else if (running) {
            bindCamera()
            startSegment()
        }
    }

    fun release() {
        running = false
        generation += 1
        activeRecording?.stop()
        handler.removeCallbacksAndMessages(null)
        provider?.unbindAll()
        capture = null
    }

    private fun bindCamera() {
        val cameraProvider = provider ?: return
        val previewUseCase = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }
        val audioSpec = AudioSpec.builder()
            .setBitrate(128000)
            .setSampleRate(44100)
            .setChannelCount(1)
            .build()
        val mediaSpec = MediaSpec.builder().setAudioSpec(audioSpec).build()
        val selectedQuality = when (qualityName) {
            "1080p" -> Quality.FHD
            "720p" -> Quality.HD
            else -> Quality.SD
        }
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(selectedQuality, FallbackStrategy.lowerQualityOrHigherThan(selectedQuality)))
            .setMediaSpec(mediaSpec)
            .build()
        val videoUseCase = VideoCapture.withOutput(recorder)
        capture = videoUseCase
        cameraProvider.unbindAll()
        cameraProvider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, previewUseCase, videoUseCase)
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
        val file = File(directory, "WEBsafe_${System.currentTimeMillis()}.mp4")
        activeFile = file
        val currentGeneration = generation
        val options = FileOutputOptions.Builder(file).build()
        val pending = currentCapture.output.prepareRecording(previewView.context, options).withAudioEnabled()
        activeRecording = pending.start(ContextCompat.getMainExecutor(previewView.context)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    onStatus("Запись выполняется")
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
                        onStatus("Ошибка записи: ${event.error}")
                    } else if (file.exists() && file.length() > 0L) {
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
