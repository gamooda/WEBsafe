package com.websafe.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    private val network = NetworkClient()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3)
    private val uploadQueue = java.util.concurrent.LinkedBlockingQueue<File>()
    private val previewExecutor = Executors.newSingleThreadExecutor()
    private val previewInFlight = AtomicBoolean(false)
    private var lastFreeSpaceLogAt = 0L
    private var lastLoggedFreeBytes = -1L
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        if (hasCameraPermissions()) prepareCamera()
        if (scannerPermissionPending) {
            scannerPermissionPending = false
            if (hasCameraPermission()) {
                startScanner()
            } else {
                statusText.text = "Разрешите доступ к камере для сканирования QR"
            }
        }
        updateUi()
    }
    private lateinit var root: LinearLayout
    private lateinit var mainScroll: ScrollView
    private lateinit var statusText: TextView
    private lateinit var warningText: TextView
    private lateinit var preview: PreviewView
    private lateinit var camera: CameraController
    private lateinit var qualityText: TextView
    private lateinit var segmentInfoText: TextView
    private lateinit var logsScroll: ScrollView
    private lateinit var logsContainer: LinearLayout
    private lateinit var recordButton: Button
    private lateinit var blackButton: Button
    private lateinit var pairIp: EditText
    private lateinit var pairPort: EditText
    private lateinit var pairToken: EditText
    private lateinit var scanButton: Button
    private lateinit var pairButton: Button
    private val qualityButtons = mutableListOf<Button>()
    private var blackOverlay: View? = null
    private var serverReady = false
    private var wifiReady = false
    private var recording = false
    private var blackMode = false
    private var quality = "480p"
    private var segmentMinutes = 5
    private var battery = 0
    private var temperature = 0f
    private var freeBytes = 0L
    private var scannerActive = false
    private var scannerPermissionPending = false
    private var scanProvider: ProcessCameraProvider? = null
    private val scanResultPending = AtomicBoolean(false)
    private val scannerExecutor = Executors.newSingleThreadExecutor()
    private val scannerOptions = BarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
        .build()
    private val scanner = BarcodeScanning.getClient(scannerOptions)
    private var heartbeatExecutor: ScheduledExecutorService? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(11, 15, 22)
        window.navigationBarColor = Color.rgb(11, 15, 22)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        network.baseUrl = preferences().getString("baseUrl", "").orEmpty()
        network.token = preferences().getString("token", "").orEmpty()
        quality = preferences().getString("quality", "480p") ?: "480p"
        segmentMinutes = preferences().getInt("segmentMinutes", 5)
        buildUi()
        requestPermissions()
        startHeartbeat()
        startUploader()
        val pendingSegments = File(getExternalFilesDir(null), "segments").listFiles()?.filter { it.extension == "mp4" }.orEmpty()
        pendingSegments.forEach { uploadQueue.offer(it) }
        updateUi()
        addLog("WEBsafe 0.1.3 запущен")
        if (pendingSegments.isNotEmpty()) addLog("В очереди отправки: ${pendingSegments.size} файлов")
    }

    private fun buildUi() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(18))
            setBackgroundColor(Color.rgb(11, 15, 22))
        }
        mainScroll = ScrollView(this).apply { isFillViewport = true }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(TextView(this).apply {
            text = "WEBsafe"
            textSize = 25f
            setTextColor(Color.rgb(237, 242, 248))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }, params(WRAP, dp(38)))
        content.addView(text("ДОМАШНЯЯ КАМЕРА · 0.1.3", 10, 130, 150, 170), params(WRAP, dp(22)))
        warningText = text("Нет подключения к сети / Wi-Fi", 12, 255, 100, 110).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.rgb(91, 31, 39))
        }
        content.addView(warningText, params(MATCH, WRAP))
        statusText = text("Ожидание подключения к ПК", 13, 230, 238, 245).apply {
            setPadding(0, dp(14), 0, dp(12))
        }
        content.addView(statusText)
        pairIp = field("IP-адрес ПК")
        pairPort = field("Порт")
        pairToken = field("Токен доступа")
        content.addView(pairIp, params(MATCH, dp(48)))
        content.addView(pairPort, params(MATCH, dp(48)))
        content.addView(pairToken, params(MATCH, dp(48)))
        val pairButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pairButton = button("Подключить")
        pairButton.setOnClickListener { connectManually() }
        scanButton = button("Сканировать QR")
        scanButton.setOnClickListener { toggleScanner() }
        pairButtons.addView(pairButton, LinearLayout.LayoutParams(0, dp(46), 1f))
        pairButtons.addView(scanButton, LinearLayout.LayoutParams(0, dp(46), 1f).apply { leftMargin = dp(8) })
        content.addView(pairButtons, params(MATCH, dp(50)))
        preview = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            setBackgroundColor(Color.rgb(16, 24, 36))
        }
        content.addView(preview, params(MATCH, dp(210)))
        qualityText = text("Качество: 480p · 30 кадров/с", 12, 159, 220, 190)
        content.addView(qualityText, params(WRAP, dp(36)))
        val qualityRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("480p", "720p", "1080p").forEach { value ->
            val item = button(value)
            item.setOnClickListener {
                if (!serverReady || !wifiReady) return@setOnClickListener
                qualityButtons.forEach { it.isEnabled = false }
                io.execute {
                    val saved = network.setQuality(value)
                    runOnUiThread {
                        if (saved) {
                            quality = value
                            preferences().edit().putString("quality", value).apply()
                            if (::camera.isInitialized) camera.updateSettings(quality, segmentMinutes)
                        } else {
                            statusText.text = "Не удалось изменить качество на ПК"
                        }
                        updateUi()
                    }
                }
            }
            qualityButtons.add(item)
            qualityRow.addView(item, LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(6) })
        }
        content.addView(qualityRow, params(MATCH, dp(46)))
        recordButton = button("Начать запись")
        recordButton.setOnClickListener { toggleRecording() }
        content.addView(recordButton, params(MATCH, dp(50)))
        blackButton = button("Чёрный экран")
        blackButton.setOnClickListener { toggleBlackMode() }
        content.addView(blackButton, params(MATCH, dp(48)))
        segmentInfoText = text("СЕГМЕНТ: $segmentMinutes МИН · AAC · БУФЕР ДО ОТПРАВКИ", 10, 125, 143, 160)
        segmentInfoText.setPadding(0, dp(12), 0, dp(10))
        content.addView(segmentInfoText)
        content.addView(text("ЖИВЫЕ ЛОГИ", 10, 130, 150, 170), params(WRAP, dp(24)))
        logsScroll = ScrollView(this).apply {
            isFillViewport = false
            setBackgroundColor(Color.rgb(15, 23, 34))
        }
        logsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        logsScroll.addView(logsContainer)
        content.addView(logsScroll, params(MATCH, dp(142)))
        mainScroll.addView(content)
        root.addView(mainScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        setContentView(root)
    }

    private fun field(hint: String) = EditText(this).apply {
        this.hint = hint
        textSize = 13f
        setSingleLine(true)
        setTextColor(Color.WHITE)
        setHintTextColor(Color.rgb(112, 130, 151))
        setPadding(dp(12), 0, dp(12), 0)
        backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(50, 66, 86))
    }

    private fun text(value: String, size: Int, red: Int, green: Int, blue: Int) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(Color.rgb(red, green, blue))
    }

    private fun button(value: String) = Button(this).apply {
        text = value
        textSize = 12f
        isAllCaps = false
        setTextColor(Color.rgb(7, 25, 17))
        backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(99, 217, 176))
    }

    private fun params(width: Int, height: Int) = LinearLayout.LayoutParams(width, height).apply {
        bottomMargin = dp(7)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
    private val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    private fun preferences() = getSharedPreferences("websafe", Context.MODE_PRIVATE)

    private fun requestPermissions() {
        val required = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) required.add(Manifest.permission.POST_NOTIFICATIONS)
        if (required.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
            permissions.launch(required.toTypedArray())
        } else {
            prepareCamera()
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasCameraPermissions(): Boolean =
        hasCameraPermission() &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun prepareCamera() {
        if (!::camera.isInitialized) {
            val directory = File(getExternalFilesDir(null), "segments")
            camera = CameraController(this, preview, directory, { file ->
                uploadQueue.offer(file)
                addLog("Сегмент добавлен в очередь: ${file.name}")
            }, { message ->
                mainHandler.post {
                    if (!blackMode) statusText.text = message
                    if (message.startsWith("Начат сегмент") || message.startsWith("Завершён сегмент") || message.startsWith("Ошибка сегмента")) {
                        addLog(message)
                    }
                }
            }, { jpeg ->
                if (serverReady && wifiReady && previewInFlight.compareAndSet(false, true)) {
                    previewExecutor.execute {
                        network.sendPreview(jpeg)
                        previewInFlight.set(false)
                    }
                }
            })
        }
        camera.prepare()
    }

    private fun connectManually() {
        val ip = pairIp.text.toString().trim()
        val port = pairPort.text.toString().toIntOrNull()
        val accessToken = pairToken.text.toString().trim()
        if (ip.isBlank() || port == null || port !in 1..65535 || accessToken.isBlank()) {
            statusText.text = "Проверьте IP, порт и токен"
            return
        }
        connect(ip, port, accessToken)
    }

    private fun connect(ip: String, port: Int, accessToken: String) {
        if (!networkAvailable()) {
            statusText.text = "Подключитесь к Wi-Fi сети"
            updateUi()
            return
        }
        statusText.text = "Проверка авторизации…"
        io.execute {
            val ok = network.pair(ip, port, accessToken, "${Build.MANUFACTURER} ${Build.MODEL}")
            runOnUiThread {
                if (ok) {
                    preferences().edit().putString("baseUrl", network.baseUrl).putString("token", network.token).apply()
                    pairIp.setText(ip)
                    pairPort.setText(port.toString())
                    pairToken.setText(accessToken)
                    statusText.text = "Телефон привязан. Ожидание готовности ПК…"
                    startHeartbeat()
                } else {
                    statusText.text = "Не удалось подключиться. Проверьте сеть и токен."
                }
                updateUi()
            }
        }
    }

    private fun toggleScanner() {
        if (scannerActive) {
            stopScanner()
            return
        }
        if (!hasCameraPermission()) {
            scannerPermissionPending = true
            permissions.launch(arrayOf(Manifest.permission.CAMERA))
            return
        }
        startScanner()
    }

    private fun startScanner() {
        if (scannerActive) return
        scannerActive = true
        scanResultPending.set(false)
        scanButton.text = "Запуск сканера…"
        statusText.text = "Наведите камеру на QR-код WEBsafe"
        addLog("Запущено сканирование QR-кода")
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (scannerActive) {
                runCatching {
                    val provider = future.get()
                    scanProvider = provider
                    val previewUseCase = Preview.Builder().build().also {
                        it.setSurfaceProvider(preview.surfaceProvider)
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(scannerExecutor) { imageProxy ->
                        val mediaImage = imageProxy.image
                        if (mediaImage == null || !scannerActive) {
                            imageProxy.close()
                        } else {
                            try {
                                scanner.process(InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees))
                                    .addOnSuccessListener { codes ->
                                        val raw = codes.firstOrNull { it.format == Barcode.FORMAT_QR_CODE }?.rawValue
                                        if (raw != null && scannerActive && scanResultPending.compareAndSet(false, true)) {
                                            runOnUiThread { handleQr(raw) }
                                        }
                                    }
                                    .addOnFailureListener { error ->
                                        if (scannerActive) {
                                            runOnUiThread {
                                                statusText.text = "Ошибка чтения QR: ${error.message ?: "неизвестная ошибка"}"
                                            }
                                        }
                                    }
                                    .addOnCompleteListener { imageProxy.close() }
                            } catch (error: Exception) {
                                imageProxy.close()
                                if (scannerActive) {
                                    runOnUiThread {
                                        statusText.text = "Ошибка камеры: ${error.message ?: "неизвестная ошибка"}"
                                    }
                                }
                            }
                        }
                    }
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        this,
                        androidx.camera.core.CameraSelector.DEFAULT_BACK_CAMERA,
                        previewUseCase,
                        analysis
                    )
                    scanButton.text = "Остановить сканер"
                    statusText.text = "Наведите камеру на QR-код WEBsafe"
                }.onFailure { error ->
                    statusText.text = error.message ?: "Не удалось запустить сканер"
                    stopScanner()
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun handleQr(raw: String) {
        val uri = runCatching { android.net.Uri.parse(raw) }.getOrNull()
        if (uri == null || !uri.scheme.equals("websafe", true) || !uri.host.equals("pair", true)) {
            scanResultPending.set(false)
            statusText.text = "Найден QR-код, но это не код подключения WEBsafe"
            return
        }
        val ip = uri.getQueryParameter("ip")?.trim().orEmpty()
        val port = uri.getQueryParameter("port")?.toIntOrNull() ?: 0
        val accessToken = uri.getQueryParameter("token")?.trim().orEmpty()
        if (ip.isBlank() || port !in 1..65535 || accessToken.isBlank()) {
            scanResultPending.set(false)
            statusText.text = "QR-код WEBsafe повреждён или содержит неполные данные"
            return
        }
        stopScanner()
        addLog("QR-код WEBsafe распознан: $ip:$port")
        pairIp.setText(ip)
        pairPort.setText(port.toString())
        pairToken.setText(accessToken)
        connect(ip, port, accessToken)
    }

    private fun stopScanner() {
        scannerActive = false
        scanResultPending.set(false)
        scanProvider?.unbindAll()
        scanProvider = null
        if (::scanButton.isInitialized) scanButton.text = "Сканировать QR"
        if (::camera.isInitialized) camera.prepare()
    }

    private fun startHeartbeat() {
        if (heartbeatExecutor != null) return
        heartbeatExecutor = Executors.newSingleThreadScheduledExecutor()
        heartbeatExecutor?.scheduleWithFixedDelay({
            wifiReady = networkAvailable()
            readDeviceStats()
            val now = SystemClock.elapsedRealtime()
            if (lastFreeSpaceLogAt == 0L || now - lastFreeSpaceLogAt >= 60_000L ||
                lastLoggedFreeBytes < 0L || kotlin.math.abs(freeBytes - lastLoggedFreeBytes) >= 256L * 1024L * 1024L) {
                lastFreeSpaceLogAt = now
                lastLoggedFreeBytes = freeBytes
                addLog("Свободно на телефоне: ${formatBytes(freeBytes)}")
            }
            val command = if (wifiReady && network.baseUrl.isNotBlank() && network.token.isNotBlank()) {
                network.heartbeat(battery, temperature, freeBytes, quality, recording)
            } else null
            serverReady = command?.ready == true
            if (::camera.isInitialized) camera.setPreviewStreaming(serverReady && wifiReady)
            if (command != null && command.ready) {
                quality = command.quality
                val nextSegmentMinutes = command.segmentMinutes.coerceIn(1, 10)
                if (segmentMinutes != nextSegmentMinutes) {
                    segmentMinutes = nextSegmentMinutes
                    addLog("ПК изменил длину сегмента: $segmentMinutes мин")
                }
                preferences().edit().putString("quality", quality).putInt("segmentMinutes", segmentMinutes).apply()
                if (::camera.isInitialized) camera.updateSettings(quality, segmentMinutes)
                if (command.desiredRecording && !recording) runOnUiThread { startRecordingInternal() }
                if (!command.desiredRecording && recording) runOnUiThread { stopRecordingInternal() }
            }
            runOnUiThread { updateUi() }
        }, 0, 3, TimeUnit.SECONDS)
    }

    private fun networkAvailable(): Boolean {
        val manager = getSystemService(ConnectivityManager::class.java)
        val active = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(active) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun readDeviceStats() {
        val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        battery = if (scale > 0) level * 100 / scale else 0
        val rawTemperature = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        temperature = rawTemperature / 10f
        val stats = StatFs(getExternalFilesDir(null)?.absolutePath ?: filesDir.absolutePath)
        freeBytes = stats.availableBytes
    }

    private fun startUploader() {
        io.execute {
            while (!Thread.currentThread().isInterrupted) {
                val file = runCatching { uploadQueue.poll(2, TimeUnit.SECONDS) }.getOrNull() ?: continue
                if (file.exists() && networkAvailable() && serverReady) {
                    addLog("Отправка файла на ПК: ${file.name}")
                    if (network.upload(file)) {
                        addLog("ПК подтвердил приём: ${file.name}")
                        if (file.delete()) addLog("Отправленный файл удалён с телефона: ${file.name}")
                    } else {
                        addLog("Передача не удалась, файл оставлен в очереди: ${file.name}")
                        uploadQueue.offer(file)
                        Thread.sleep(3000)
                    }
                } else {
                    uploadQueue.offer(file)
                    Thread.sleep(3000)
                }
                pruneBuffer()
            }
        }
    }

    private fun pruneBuffer() {
        val base = File(getExternalFilesDir(null), "segments")
        if (!base.exists()) return
        if (runCatching { StatFs(base.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE) >= 500L * 1024L * 1024L) return
        base.listFiles()?.filter { it.isFile && it.extension == "mp4" }?.sortedBy { it.lastModified() }?.forEach { file ->
            if (StatFs(base.absolutePath).availableBytes >= 500L * 1024L * 1024L) return
            if (file != cameraActiveFile()) {
                uploadQueue.remove(file)
                if (file.delete()) addLog("Удалён старейший локальный сегмент из-за нехватки места: ${file.name}")
            }
        }
    }

    private fun cameraActiveFile(): File? = if (::camera.isInitialized) camera.activeSegment else null

    private fun toggleRecording() {
        if (!serverReady || !wifiReady) return
        io.execute {
            val next = !recording
            val sent = network.setRecording(next)
            runOnUiThread {
                if (sent) {
                    if (next) startRecordingInternal() else stopRecordingInternal()
                    updateUi()
                } else {
                    statusText.text = "Не удалось передать команду на ПК"
                }
            }
        }
    }

    private fun startRecordingInternal() {
        if (!serverReady || !wifiReady || recording || !hasCameraPermissions()) return
        recording = true
        if (::camera.isInitialized) camera.start()
        addLog("Запись запущена")
        ContextCompat.startForegroundService(this, Intent(this, CameraStatusService::class.java))
        updateUi()
    }

    private fun stopRecordingInternal() {
        recording = false
        if (::camera.isInitialized) camera.stop()
        addLog("Остановка записи запрошена")
        stopService(Intent(this, CameraStatusService::class.java))
        updateUi()
    }

    private fun toggleBlackMode() {
        if (!recording) return
        blackMode = !blackMode
        if (blackMode) {
            root.removeView(mainScroll)
            blackOverlay = View(this).apply {
                setBackgroundColor(Color.BLACK)
                setOnClickListener { toggleBlackMode() }
            }
            root.addView(blackOverlay, LinearLayout.LayoutParams(MATCH, MATCH))
            window.attributes = window.attributes.apply { screenBrightness = 0.01f }
        } else {
            blackOverlay?.let { root.removeView(it) }
            blackOverlay = null
            root.addView(mainScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
            window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
            updateUi()
        }
    }

    private fun formatBytes(value: Long): String {
        val gb = value.toDouble() / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) String.format(Locale.getDefault(), "%.1f ГБ", gb) else "${value / (1024 * 1024)} МБ"
    }

    private fun addLog(message: String) {
        mainHandler.post {
            if (!::logsContainer.isInitialized || isFinishing) return@post
            val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            val line = TextView(this).apply {
                text = "[$time] $message"
                textSize = 10f
                setTextColor(Color.rgb(173, 190, 207))
                setPadding(0, dp(3), 0, dp(3))
            }
            logsContainer.addView(line)
            while (logsContainer.childCount > 45) logsContainer.removeViewAt(0)
            logsScroll.post { logsScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun updateUi() {
        if (!::statusText.isInitialized || blackMode) return
        warningText.visibility = if (wifiReady) View.GONE else View.VISIBLE
        pairButton.isEnabled = wifiReady
        scanButton.isEnabled = wifiReady
        qualityButtons.forEach { it.isEnabled = serverReady && wifiReady }
        recordButton.isEnabled = serverReady && wifiReady
        recordButton.text = if (recording) "Остановить запись" else "Начать запись"
        qualityText.text = "Качество: $quality · 30 кадров/с"
        segmentInfoText.text = "СЕГМЕНТ: $segmentMinutes МИН · AAC · БУФЕР ДО ОТПРАВКИ"
        statusText.text = when {
            !wifiReady -> "Нет подключения к сети / Wi-Fi"
            network.baseUrl.isBlank() -> "Подключите телефон к ПК через QR-код"
            !serverReady -> "Нет связи с ПК. Файлы сохраняются локально."
            recording -> "ПК готов · Идёт запись"
            else -> "Телефон подключён · Ожидание команды"
        }
        blackButton.isEnabled = recording
        qualityText.alpha = if (serverReady && wifiReady) 1f else 0.45f
    }

    override fun onDestroy() {
        heartbeatExecutor?.shutdownNow()
        io.shutdownNow()
        previewExecutor.shutdownNow()
        if (::camera.isInitialized) camera.release()
        scanner.close()
        scannerExecutor.shutdownNow()
        super.onDestroy()
    }
}
