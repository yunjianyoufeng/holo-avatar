package com.holo.avatar

import android.Manifest
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.provider.Settings
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

/**
 * 全息数字人主界面。
 *
 * 交互模型（人脸唤醒）：
 *   SLEEP  —— 不连服务器、不开麦。摄像头以 5fps 检测，人走近 → 唤醒
 *   ACTIVE —— 连接 + 开麦 + 对话；连续 40s 没检测到脸 → 断开、休眠
 *
 */
class MainActivity : android.app.Activity(), LifecycleOwner {

    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())

    private var config: AppConfig = AppConfig()
    private var client: RealtimeClient? = null
    private var mic: AudioCapture? = null
    private var turn = 0L
    private var receivingAudio = false
    private var preview: RealtimeClient? = null
    private var previewAudio: AudioPlayer? = null
    private var comparing = false
    private var resumeAfterCompare = false
    private var speaker: AudioPlayer? = null

    // ---------------- 会话状态 ----------------
    private var shouldRun = false
    private var retry = 0
    private var lastLevel = -1f

    @Volatile
    private var sleeping = true

    @Volatile
    private var micMuted = false          // 仅在准备欢迎语时静音，播出后允许插话

    private var greetingPending = false
    private var phase = "sleep"
    private var waitForExit = false
    private var awaySince = 0L
    private var seenInSession = false
    private var ignoreOutput = false
    private var answerRequested = false
    private var ignoreNextTranscript = false

    /** 只有小医启用“普通说话不打断”的新轮次控制；毛球保持旧行为。 */
    private val guardedTurns: Boolean
        get() = config.avatarAsset != "cat.png"
    private val idleSleep = Runnable {
        if (phase == "listening" && !sleeping) rest()
    }
    private val transcriptTimeout = Runnable {
        if (phase == "thinking" && !sleeping) interruptAnswer()
    }

    private fun clearPlayback() {
        turn++
        receivingAudio = false
        greetingPending = false
        micMuted = false
        answerRequested = false
        speaker?.flush()
        emitLevel(0f)
        emit("""{"type":"interrupted"}""")
    }

    private fun interruptAnswer() {
        if (sleeping || comparing) return
        ignoreOutput = true
        client?.silence()
        clearPlayback()
        lastSeenAt = System.currentTimeMillis()
        emitState("listening")
    }

    private fun rest() {
        waitForExit = true
        awaySince = 0L
        presenceStart = 0L
        sleep()
    }

    // ---------------- 人脸检测 ----------------
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var detector: FaceDetector? = null
    private var cameraStarted = false

    @Volatile
    private var lastSeenAt = 0L

    // 视线跟随
    @Volatile
    private var lastGazeAt = 0L

    @Volatile
    private var lastGazeX = 0.5f

    @Volatile
    private var lastAnalyzed = 0L

    private var presenceStart = 0L          // 本轮"人一直在"的起始时间

    @Volatile
    private var wakeBlockedUntil = 0L

    private val weather = WeatherClient()
    private var speechCity = ""
    private var speechWeather = ""

    private fun screenWeather(city: String) = if (city == speechCity) speechWeather else ""

    private fun syncWeather(data: JSONObject) {
        val city = data.optString("city")
        if (city != config.city || isDestroyed) return
        speechCity = city
        val degrees = data.optInt("degrees", -999)
        val stamp = data.optString("stamp")
        val desc = data.optString("desc")
        val valid = data.optBoolean("valid") && degrees in -90..65 &&
            city.matches(Regex("[一-龥·]{1,24}")) && desc.matches(Regex("[一-龥]{1,10}")) &&
            stamp.matches(Regex("[0-9]{1,2}月[0-9]{1,2}日[0-9]{1,2}点[0-9]{2}分"))
        speechWeather = if (valid) {
            val period = if (data.optBoolean("cached")) "缓存记录" else "当前天气"
            val temp = if (degrees < 0) "零下${-degrees}" else degrees.toString()
            val sky = if (desc == "实况" || desc == "天气未知") "天气现象未知" else desc
            "$period，观测时间为北京时间$stamp，$city，$sky，气温${temp}摄氏度。"
        } else ""
        client?.updateWeather(speechWeather)
    }

    // ---------------- 生命周期 ----------------
    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        installCrashHandler()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        goImmersive()
        setupWebView()

        config = ConfigStore.load(this)

        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)


        requestPermissionsIfNeeded()
        startPresenceWatchdog()
    }

    // ---------------------------------------------------------------- 崩溃记录

    private fun installCrashHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val body = "${e.javaClass.simpleName}: ${e.message}\n" +
                    e.stackTrace.take(8).joinToString("\n") { "  at $it" }
                java.io.File(filesDir, CRASH_FILE).writeText(body.take(1200))
            } catch (_: Exception) {
            }
            prev?.uncaughtException(thread, e)
        }
    }

    private fun checkLastCrash() {
        try {
            val f = java.io.File(filesDir, CRASH_FILE)
            if (!f.exists()) return
            val text = f.readText().take(500)
            f.delete()
            if (text.isNotBlank()) {
                emit("""{"type":"error","message":${JSONObject.quote("上次崩溃：\n$text")}}""")
            }
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------- WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        web = findViewById<WebView>(R.id.web)

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }

        web.setBackgroundColor(0xFF000000.toInt())
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        web.overScrollMode = View.OVER_SCROLL_NEVER

        WebView.setWebContentsDebuggingEnabled(true)

        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                Log.i(TAG, "page finished: $url")
                checkLastCrash()
                // 启动后先处于休眠，等人靠近
                if (config.isReady()) emitState("sleep") else emitState("need_config")
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            // WebView 默认会吞掉 JS 的 alert，这里补一个原生弹窗，避免"点了没反应"
            override fun onJsAlert(
                view: WebView?, url: String?, message: String?, result: android.webkit.JsResult?
            ): Boolean {
                try {
                    android.app.AlertDialog.Builder(this@MainActivity)
                        .setMessage(message ?: "")
                        .setPositiveButton("知道了") { _, _ -> result?.confirm() }
                        .setCancelable(false)
                        .show()
                } catch (e: Exception) {
                    result?.confirm()
                }
                return true
            }
        }

        web.addJavascriptInterface(Bridge(), "HoloBridge")
        web.loadUrl("file:///android_asset/www/index.html")
    }

    private fun goImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        window.decorView.keepScreenOn = true
    }

    // ---------------------------------------------------------------- 权限

    private fun requestPermissionsIfNeeded() {
        val missing = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) missing.add(Manifest.permission.RECORD_AUDIO)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) missing.add(Manifest.permission.CAMERA)

        if (missing.isEmpty()) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return

        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val camOk = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

        if (camOk) startCamera() else Log.w(TAG, "camera permission denied")
        if (!micOk) {
            emit("""{"type":"error","message":"没有麦克风权限，无法对话"}""")
            emitState("error")
        }
    }

    // ---------------------------------------------------------------- 摄像头与人脸检测

    private fun startCamera() {
        if (cameraStarted) return
        cameraStarted = true

        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.08f)
            .build()
        detector = FaceDetection.getClient(options)

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider

                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(cameraExecutor) { proxy -> analyzeFrame(proxy) }

                provider.unbindAll()
                provider.bindToLifecycle(this, pickCamera(provider), analysis)
                Log.i(TAG, "camera bound")
            } catch (e: Exception) {
                Log.e(TAG, "camera bind failed", e)
                emit("""{"type":"error","message":${JSONObject.quote("摄像头不可用：" + e.message)}}""")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** 优先后置（USB 摄像头常报成后置），其次前置，最后随便一个 */
    private fun pickCamera(provider: ProcessCameraProvider): CameraSelector {
        if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
            return CameraSelector.DEFAULT_BACK_CAMERA
        }
        if (provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
            return CameraSelector.DEFAULT_FRONT_CAMERA
        }
        return CameraSelector.Builder()
            .addCameraFilter { list -> list.take(1) }
            .build()
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun analyzeFrame(proxy: ImageProxy) {
        val now = System.currentTimeMillis()
        val media = proxy.image
        if (media == null || now - lastAnalyzed < FRAME_INTERVAL_MS) {
            proxy.close()
            return
        }
        lastAnalyzed = now

        val rotation = proxy.imageInfo.rotationDegrees
        val rotatedWidth = if (rotation == 90 || rotation == 270) proxy.height else proxy.width

        val input = InputImage.fromMediaImage(media, rotation)
        val d = detector
        if (d == null) {
            proxy.close()
            return
        }

        d.process(input)
            .addOnSuccessListener { faces -> evaluateFaces(faces, rotatedWidth) }
            .addOnFailureListener { e -> Log.w(TAG, "detect failed", e) }
            .addOnCompleteListener { proxy.close() }
    }

    private fun evaluateFaces(faces: List<Face>, imageWidth: Int) {
        if (imageWidth <= 0) return
        val now = System.currentTimeMillis()

        val best = faces.maxByOrNull { it.boundingBox.width() }
        if (waitForExit) {
            val away = best == null || best.boundingBox.width().toFloat() / imageWidth < FACE_RATIO * .7f
            if (!away) awaySince = 0L
            else if (awaySince == 0L) awaySince = now
            else if (now - awaySince >= 2000L) {
                waitForExit = false
                wakeBlockedUntil = 0L
            }
            presenceStart = 0L
            return
        }
        if (best == null) {
            presenceStart = 0L
            // 一段时间没人，视线回正
            if (now - lastGazeAt > 1500 && lastGazeX != 0.5f) {
                lastGazeX = 0.5f
                emitGaze(0.5f)
            }
            return
        }

        val ratio = best.boundingBox.width().toFloat() / imageWidth.toFloat()
        val yaw = best.headEulerAngleY
        val facing = abs(yaw) <= MAX_YAW

        // 视线跟随：把人脸中心的横向位置（0~1）传给页面
        // 太远的人脸（占比过小）不参与，避免远处路人把视线带偏
        val faceX = best.boundingBox.centerX().toFloat() / imageWidth.toFloat()
        if (ratio >= 0.05f && now - lastGazeAt > 120 && abs(faceX - lastGazeX) > 0.012f) {
            lastGazeAt = now
            lastGazeX = faceX
            emitGaze(faceX)
        }

        if (ratio >= FACE_RATIO && facing) {
            if (presenceStart == 0L) presenceStart = now
            lastSeenAt = now
            if (!sleeping) seenInSession = true

            // 人必须持续在画面前 WAKE_CONFIRM_MS 才算"来了"，避免路过误唤醒
            val held = now - presenceStart >= WAKE_CONFIRM_MS
            if (sleeping && held && now >= wakeBlockedUntil) {
                wakeBlockedUntil = now + WAKE_COOLDOWN_MS
                presenceStart = 0L
                main.post { if (!waitForExit) wake() }
            }
        } else {
            presenceStart = 0L
        }
    }

    private fun startPresenceWatchdog() {
        val runnable = object : Runnable {
            override fun run() {
                if (isDestroyed || isFinishing) return
                if (!sleeping && seenInSession && System.currentTimeMillis() - lastSeenAt > ABSENT_TIMEOUT_MS) {
                    sleep()
                }
                main.postDelayed(this, 1000)
            }
        }
        main.postDelayed(runnable, 1000)
    }

    // ---------------------------------------------------------------- 休眠 / 唤醒

    private fun sleep() {
        if (sleeping) return
        sleeping = true
        shouldRun = false
        micMuted = false
        greetingPending = false
        answerRequested = false
        ignoreNextTranscript = false
        teardown()
        emitState("sleep")
        Log.i(TAG, "sleep")
    }

    private fun wake() {
        if (networkPanel || comparing || !sleeping) return
        if (!config.isReady()) {
            emitState("need_config")
            sleeping = true
            return
        }
        waitForExit = false
        seenInSession = false
        sleeping = false
        presenceStart = 0L
        lastSeenAt = System.currentTimeMillis()
        greetingPending = true
        micMuted = true
        emitState("connecting")
        startConversation()
        Log.i(TAG, "wake")
    }

    // ---------------------------------------------------------------- 会话

    private fun startConversation() {
        if (shouldRun) return
        shouldRun = true
        retry = 0
        openClient()
    }

    private fun openClient() {
        if (!shouldRun) return
        teardown(keepRunFlag = true)
        ignoreOutput = false
        answerRequested = false
        ignoreNextTranscript = false

        lateinit var c: RealtimeClient
        c = RealtimeClient(config, object : RealtimeClient.Listener {
            private fun dispatch(action: () -> Unit) {
                main.post { if (client === c) action() }
            }

            override fun onOpen() = Unit

            override fun onReady() {
                retry = 0
                dispatch {
                    startAudio()
                    if (greetingPending) {
                        greetingPending = false
                        main.postDelayed({ if (client === c) greet() }, 150)
                    } else {
                        micMuted = false
                        answerRequested = false
                        emitState("listening")
                    }
                }
            }

            override fun onSpeechStarted() {
                dispatch {
                    if (!guardedTurns) {
                        ignoreNextTranscript = false
                        ignoreOutput = false
                        clearPlayback()
                        main.removeCallbacks(idleSleep)
                        lastSeenAt = System.currentTimeMillis()
                        emitState("listening")
                        return@dispatch
                    }
                    ignoreNextTranscript = answerRequested || phase == "speaking"
                    ignoreOutput = false
                    lastSeenAt = System.currentTimeMillis()
                    main.removeCallbacks(idleSleep)
                    // 回答进行中（思考/说话）普通说话不打断、不切状态。
                    // 只有在聆听阶段开口，才清理上一条字幕并准备新一轮。
                    if (phase == "listening" || phase == "idle") {
                        clearPlayback()
                        emitState("listening")
                    }
                }
            }

            override fun onSpeechStopped() {
                dispatch {
                    if (!guardedTurns) {
                        if (!ignoreOutput) {
                            emitState("thinking")
                            main.postDelayed(transcriptTimeout, 15000L)
                        }
                        return@dispatch
                    }
                    if (!sleeping && !ignoreOutput && phase == "listening") {
                        emitState("thinking")
                        main.postDelayed(transcriptTimeout, 15000L)
                    }
                }
            }

            override fun onAudio(pcm24k: ByteArray) {
                dispatch {
                    if (ignoreOutput) return@dispatch
                    main.removeCallbacks(transcriptTimeout)
                    speaker?.enqueue(pcm24k)
                    if (!receivingAudio) {
                        receivingAudio = true
                        turn++
                        if (!micMuted) emitState("speaking")
                    }
                }
            }

            override fun onAssistantText(delta: String) {
                if (delta.isEmpty()) return
                dispatch { if (!ignoreOutput) emitCaption("assistant", delta) }
            }

            override fun onAssistantDone() {
                dispatch {
                    if (ignoreOutput) return@dispatch
                    receivingAudio = false
                    val token = turn
                    val finish = {
                        dispatch {
                            if (turn == token) {
                                micMuted = false
                                answerRequested = false
                                emitState("listening")
                            }
                        }
                    }
                    speaker?.afterPlayback(finish) ?: finish()
                }
            }

            override fun onUserText(text: String) {
                dispatch {
                    if (!guardedTurns) {
                        if (ignoreOutput) return@dispatch
                        when (RealtimeClient.command(text, false)) {
                            "sleep" -> rest()
                            "stop" -> interruptAnswer()
                            else -> if (text.isBlank()) interruptAnswer() else emitCaption("user", text)
                        }
                        return@dispatch
                    }
                    val duringAnswer = ignoreNextTranscript
                    ignoreNextTranscript = false
                    when (RealtimeClient.command(text, true)) {
                        "sleep" -> rest()
                        "stop" -> {
                            if (phase == "thinking" || phase == "speaking") interruptAnswer()
                        }
                        else -> {
                            // 回答期间说过的话即使转写晚到，也不自动当成下一轮问题。
                            if (duringAnswer) return@dispatch
                            if (text.isBlank() || sleeping || ignoreOutput) return@dispatch
                            // 回答已经提出或正在播放：普通说话不打断，也不自动回答。
                            if (answerRequested || phase == "speaking") return@dispatch
                            if (phase != "listening" && phase != "thinking") return@dispatch
                            ignoreOutput = false
                            emitCaption("user", text)
                            answerRequested = true
                            emitState("thinking")
                            main.postDelayed(transcriptTimeout, 15000L)
                            client?.requestResponse()
                        }
                    }
                }
            }

            override fun onError(message: String) {
                dispatch { if (!ignoreOutput) emit("""{"type":"error","message":${JSONObject.quote(message)}}""") }
            }

            override fun onClosed() {
                dispatch { scheduleReconnect() }
            }
        })

        client = c
        c.updateWeather(screenWeather(config.city))
        c.connect()
    }

    private fun scheduleReconnect() {
        if (!shouldRun || sleeping) return
        teardown(keepRunFlag = true)
        emitState("reconnecting")
        retry++
        val delay = min(15000L, 3000L * retry)
        main.postDelayed({
            if (shouldRun && !sleeping && client == null) openClient()
        }, delay)
    }

    private fun startAudio() {
        if (speaker == null) {
            speaker = AudioPlayer { level -> emitLevel(level) }.also { it.start() }
        }
        if (mic == null) {
            val m = AudioCapture { chunk ->
                // 准备好问候后开启拾音，使用系统回声消除
                if (!networkPanel && !micMuted && !sleeping) client?.sendAudio(chunk)
            }
            if (m.start()) mic = m
        }
    }

    private fun teardown(keepRunFlag: Boolean = false) {
        receivingAudio = false
        answerRequested = false
        ignoreNextTranscript = false
        if (!keepRunFlag) shouldRun = false

        mic?.stop(); mic = null
        speaker?.stop(); speaker = null
        client?.close(); client = null
    }

    // ---------------------------------------------------------------- 问候语

    private fun greet() {
        if (sleeping || !shouldRun || !micMuted) return
        val current = client ?: return
        emitState("speaking")
        emit("""{"type":"welcome"}""")
        answerRequested = true
        current.greetWelcome()
        micMuted = false
        val token = turn
        main.postDelayed({
            if (current === client && token == turn && phase == "speaking" && !sleeping) interruptAnswer()
        }, 15000L)
    }

    @Volatile private var networkPanel = false
    private val connectivity by lazy {
        getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
    }
    private var observingNetwork = false
    private var lastNetwork: Network? = null
    private var validated = false
    private var networkInitialized = false
    private var refreshOnReturn = false

    private val networkListener = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { update() }
        override fun onLost(network: Network) { update() }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { update() }
        private fun update() {
            main.post { if (observingNetwork && !isDestroyed) reportNetwork() }
        }
    }

    private fun refreshWeather() {
        val city = config.city
        weather.refresh(city) { result ->
            main.post {
                if (!isDestroyed && config.city == city) emit(result.toString())
            }
        }
    }

    private fun reportNetwork() {
        val network: Network?
        val caps: NetworkCapabilities?
        try {
            network = connectivity.activeNetwork
            caps = network?.let { connectivity.getNetworkCapabilities(it) }
        } catch (_: SecurityException) {
            emit("""{"type":"network","label":"无法读取网络状态"}""")
            return
        }
        val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val transport = when {
            caps == null -> "未连接网络"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线网络"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
            else -> "网络"
        }
        val label = when {
            caps == null -> transport
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> "$transport · 需网页登录"
            online -> "$transport · 已联网"
            else -> "$transport · 互联网未验证"
        }
        val restored = networkInitialized && online && (!validated || network != lastNetwork)
        lastNetwork = network
        validated = online
        networkInitialized = true
        emit(JSONObject().put("type","network").put("label",label).put("online",online).toString())
        if (restored || refreshOnReturn) {
            refreshOnReturn = false
            if (network != null) refreshWeather()
            if (online && shouldRun && !sleeping && !comparing && client == null) openClient()
        }
    }

    private fun showWifi(full: Boolean) {
        if (networkPanel || isDestroyed || isFinishing) return
        val actions = mutableListOf<String>()
        if (!full && Build.VERSION.SDK_INT >= 29) {
            actions.add(Settings.Panel.ACTION_WIFI)
            actions.add(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        }
        actions.add(Settings.ACTION_WIFI_SETTINGS)
        actions.add(Settings.ACTION_WIRELESS_SETTINGS)
        for (action in actions) {
            try {
                startActivity(Intent(action))
            } catch (_: android.content.ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
            networkPanel = true
            if (phase == "speaking" || phase == "thinking") interruptAnswer()
            return
        }
        emit("""{"type":"network","label":"系统不允许打开网络设置"}""")
    }

    override fun onResume() {
        super.onResume()
        goImmersive()
        refreshOnReturn = networkPanel
        networkPanel = false
        if (!observingNetwork) {
            try {
                connectivity.registerDefaultNetworkCallback(networkListener)
                observingNetwork = true
            } catch (e: RuntimeException) {
                Log.w(TAG, "Network monitoring unavailable", e)
            }
        }
        reportNetwork()
        if (!sleeping && client == null) startConversation()
    }

    private fun stopSample() {
        val old = preview
        preview = null
        old?.close()
        previewAudio?.stop()
        previewAudio = null
    }

    private fun endCompare(resume: Boolean) {
        stopSample()
        comparing = false
        if (resume && resumeAfterCompare && sleeping) wake()
        resumeAfterCompare = false
    }

    private fun playSample(cfg: AppConfig, id: Int) {
        if (!comparing) {
            resumeAfterCompare = !sleeping
            comparing = true
            sleep()
        }
        stopSample()
        fun status(message: String, done: Boolean) {
            emit(JSONObject().put("type","sample").put("id",id)
                .put("message",message).put("done",done).toString())
            if (done) stopSample()
        }
        val player = AudioPlayer { }
        previewAudio = player
        player.start()
        var heard = false
        lateinit var sample: RealtimeClient
        sample = RealtimeClient(cfg, object : RealtimeClient.Listener {
            private fun dispatch(action: () -> Unit) {
                main.post { if (preview === sample) action() }
            }
            override fun onOpen() = Unit
            override fun onReady() = dispatch { sample.greetWelcome() }
            override fun onSpeechStarted() = Unit
            override fun onSpeechStopped() = Unit
            override fun onAssistantText(delta: String) = Unit
            override fun onUserText(text: String) = Unit
            override fun onAudio(pcm24k: ByteArray) = dispatch {
                if (!heard) status("正在试听 · " + cfg.voice, false)
                heard = true
                player.enqueue(pcm24k)
            }
            override fun onAssistantDone() = dispatch {
                player.afterPlayback {
                    dispatch { status(if (heard) "试听结束" else "未收到语音，请换一个音色", true) }
                }
            }
            override fun onError(message: String) = dispatch { status("试听失败，请检查网络、音色或账号配置",true) }
            override fun onClosed() = dispatch { status("试听连接已断开",true) }
        })
        preview = sample
        try {
            sample.connect()
            main.postDelayed({
                if (preview === sample) status("试听超时，请重试",true)
            }, 25000)
        } catch (_: Exception) {
            status("无法连接，请检查工作空间配置",true)
        }
    }

    override fun onPause() {
        if (comparing) endCompare(false)
        super.onPause()
    }

    override fun onDestroy() {
        if (observingNetwork) {
            observingNetwork = false
            runCatching { connectivity.unregisterNetworkCallback(networkListener) }
        }
        endCompare(false)
        shouldRun = false
        teardown()
        try { cameraProvider?.unbindAll() } catch (_: Exception) { }
        try { detector?.close() } catch (_: Exception) { }
        try { cameraExecutor.shutdown() } catch (_: Exception) { }
        weather.close()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @Deprecated("展柜设备需要屏蔽返回键")
    override fun onBackPressed() {
        // 拦截返回，避免退出展柜
    }

    // ---------------------------------------------------------------- 与 JS 通信

    private fun emit(json: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { emit(json) }
            return
        }
        if (isFinishing) return
        val js = "window.Holo&&window.Holo.onEvent(${JSONObject.quote(json)})"
        web.evaluateJavascript(js, null)
    }

    private fun emitState(state: String) {
        phase = state
        main.removeCallbacks(idleSleep)
        main.removeCallbacks(transcriptTimeout)
        if (state == "listening") main.postDelayed(idleSleep, 30000L)
        emit("""{"type":"state","state":${JSONObject.quote(state)}}""")
    }

    private fun emitCaption(role: String, text: String) {
        emit(
            """{"type":"caption","role":${JSONObject.quote(role)},"text":${JSONObject.quote(text)}}"""
        )
    }

    private fun emitLevel(v: Float) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { emitLevel(v) }
            return
        }
        if (isFinishing) return

        val value = v.coerceIn(0f, 1f)
        if (lastLevel == 0f && value == 0f) return
        lastLevel = value
        val js = "window.Holo&&window.Holo.onLevel(${String.format(Locale.US, "%.3f", value)})"
        web.evaluateJavascript(js, null)
    }

    /** 把人脸横向位置（0~1，0.5 为正中）传给页面，驱动视线跟随 */
    private fun emitGaze(x: Float) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { emitGaze(x) }
            return
        }
        if (isFinishing) return
        val js = "window.Holo&&window.Holo.onFace(${String.format(Locale.US, "%.3f", x)})"
        web.evaluateJavascript(js, null)
    }

    /** 暴露给页面脚本的原生接口 */
    inner class Bridge {

        @JavascriptInterface
        fun loadConfig(): String = config.toJson().toString()

        @JavascriptInterface
        fun previewVoice(json: String, id: Int) {
            val cfg = AppConfig.fromJson(json)
            if (cfg.isReady()) main.post { if (!isDestroyed) playSample(cfg, id) }
        }

        @JavascriptInterface
        fun stopVoicePreview(exit: Boolean) {
            main.post { if (exit) endCompare(true) else stopSample() }
        }

        @JavascriptInterface
        fun openWifi(full: Boolean) {
            main.post { showWifi(full) }
        }

        @JavascriptInterface
        fun networkStatus() {
            main.post { if (!isDestroyed) reportNetwork() }
        }

        @JavascriptInterface
        fun weatherForSpeech(raw: String) {
            if (raw.length > 512) return
            val data = runCatching { JSONObject(raw) }.getOrNull() ?: return
            main.post { syncWeather(data) }
        }

        @JavascriptInterface
        fun requestWeather() = refreshWeather()

        @JavascriptInterface
        fun saveConfig(json: String): Boolean {
            return try {
                config = AppConfig.fromJson(json)
                ConfigStore.save(this@MainActivity, config)
                true
            } catch (e: Exception) {
                false
            }
        }

        /** 配置保存后调用：直接唤醒（此时用户就站在柜子前） */
        @JavascriptInterface
        fun start(): Boolean {
            main.post {
                endCompare(false)
                if (sleeping) {
                    lastSeenAt = System.currentTimeMillis()
                    wake()
                } else if (shouldRun) {
                    micMuted = false
                    greetingPending = false
                    openClient()
                }
            }
            return true
        }

        @JavascriptInterface
        fun tapAvatar() {
            main.post {
                if (!comparing && !isDestroyed) {
                    if (sleeping) wake()
                    else if (phase == "thinking" || phase == "speaking") interruptAnswer()
                }
            }
        }

        @JavascriptInterface
        fun stop() {
            main.post {
                shouldRun = false
                teardown()
                emitState("idle")
            }
        }

        @JavascriptInterface
        fun isReady(): Boolean = config.isReady()

        @JavascriptInterface
        fun version(): String = "2.8"
    }

    companion object {
        private const val TAG = "HoloMain"
        private const val REQ_PERMS = 1001
        private const val CRASH_FILE = "last_crash.txt"

        // ------- 唤醒参数（现场可调） -------
        private const val FRAME_INTERVAL_MS = 200L       // 5 fps
        private const val FACE_RATIO = 0.12f             // 脸宽占画面 12%，约 1.5 米
        private const val MAX_YAW = 45f                  // 偏航角超过 45° 视为没正对
        private const val WAKE_CONFIRM_MS = 3_000L       // 人持续停留 3 秒才唤醒
        private const val ABSENT_TIMEOUT_MS = 10_000L    // 10 秒没脸就断开
        private const val WAKE_COOLDOWN_MS = 8_000L      // 唤醒尝试的最小间隔

    }
}
