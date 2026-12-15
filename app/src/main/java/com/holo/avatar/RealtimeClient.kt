package com.holo.avatar

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 阿里云百炼 Qwen-Omni-Realtime 的 WebSocket 客户端。
 *
 * 上行：input_audio_buffer.append（PCM 16k，Base64）
 * 下行：response.audio.delta（PCM 24k，Base64）
 *
 * 选择原生 WebSocket 而不是浏览器，是因为鉴权要求 Authorization 头，
 * 浏览器无法设置，且这样可以省掉一个中转服务器。
 */
class RealtimeClient(
    private val cfg: AppConfig,
    private val listener: Listener
) {

    interface Listener {
        fun onOpen()
        fun onReady()
        fun onSpeechStarted()
        fun onSpeechStopped()
        fun onAudio(pcm24k: ByteArray)
        fun onAssistantText(delta: String)
        fun onAssistantDone()
        fun onUserText(text: String)
        fun onError(message: String)
        fun onClosed()
    }

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var ws: WebSocket? = null

    @Volatile
    private var ready = false

    @Volatile
    private var closedByUser = false

    fun connect() {
        closedByUser = false
        ready = false

        val req = Request.Builder()
            .url(cfg.wsUrl())
            .header("Authorization", "Bearer ${cfg.apiKey}")
            .header("User-Agent", "HoloAvatar/1.0 (Android)")
            .build()

        ws = http.newWebSocket(req, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "ws open")
                listener.onOpen()
                // session.created 时服务端会先发事件，这里统一在收到后下发配置
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    if (!closedByUser) handleEvent(JSONObject(text))
                } catch (e: Exception) {
                    Log.w(TAG, "bad event: $text", e)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "ws failure: ${t.message}", t)
                ready = false
                if (!closedByUser) listener.onError(t.message ?: "连接失败")
                if (!closedByUser) listener.onClosed()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "ws closed: $code $reason")
                ready = false
                if (!closedByUser) listener.onClosed()
            }
        })
    }

    /** 建立连接后按服务端事件推进，session.created 到达即下发会话配置 */
    private var inputId = ""
    private var responseId = ""
    private var mutedTurn = false
    private var waitingText = false
    private var speakingUser = false
    private val pending = ArrayList<JSONObject>()
    private var pendingBytes = 0

    // Hold early output until the transcript distinguishes a command from a question.
    @Synchronized private fun handleEvent(o: JSONObject) {
        when (val type = o.optString("type")) {

            "session.created" -> sendSessionUpdate()

            "session.updated" -> {
                // A weather refresh is also acknowledged with session.updated.
                if (!ready) {
                    ready = true
                    if (sentWeather != weather) sendWeather()
                    listener.onReady()
                }
            }

            "input_audio_buffer.speech_started" -> {
                inputId = o.optString("item_id")
                responseId = ""
                mutedTurn = false
                speakingUser = true
                waitingText = true
                pending.clear()
                pendingBytes = 0
                listener.onSpeechStarted()
            }
            "input_audio_buffer.speech_stopped" -> {
                if (!currentInput(o)) return
                speakingUser = false
                if (!mutedTurn) listener.onSpeechStopped()
            }
            "response.created" -> {
                if (speakingUser) return
                responseId = o.optJSONObject("response")?.optString("id").orEmpty()
                if (mutedTurn) cancelResponse()
            }
            "response.audio.delta", "response.audio_transcript.delta", "response.done" -> {
                val id = if (type == "response.done") o.optJSONObject("response")?.optString("id")
                    else o.optString("response_id")
                if (mutedTurn || speakingUser || responseId.isEmpty() || responseId != id) return
                if (type == "response.done") responseId = ""
                if (waitingText) {
                    pendingBytes += o.optString("delta").length
                    if (pendingBytes > 1500000) {
                        silence()
                        listener.onUserText("")
                    } else pending.add(o)
                } else output(o)
            }
            "conversation.item.input_audio_transcription.completed",
            "conversation.item.input_audio_transcription.failed" -> {
                if (!currentInput(o) || mutedTurn || !waitingText) return
                waitingText = false
                val text = o.optString("transcript").trim()
                if (command(text) != null || text.isBlank()) silence()
                listener.onUserText(text)
                if (!mutedTurn) pending.forEach { output(it) }
                pending.clear()
            }

            "error" -> {
                val msg = o.optJSONObject("error")?.optString("message") ?: "未知错误"
                Log.e(TAG, "server error: $msg")
                listener.onError(msg)
            }

            else -> Log.v(TAG, "event: $type")
        }
    }

    private fun currentInput(o: JSONObject): Boolean =
        inputId.isEmpty() || o.optString("item_id", inputId) == inputId

    private fun output(o: JSONObject) {
        when (o.optString("type")) {
            "response.audio.delta" -> {
                val data = o.optString("delta")
                if (data.isNotEmpty()) listener.onAudio(Base64.decode(data, Base64.DEFAULT))
            }
            "response.audio_transcript.delta" -> listener.onAssistantText(o.optString("delta"))
            "response.done" -> listener.onAssistantDone()
        }
    }

    @Synchronized fun silence() {
        mutedTurn = true
        waitingText = false
        pending.clear()
        if (responseId.isNotEmpty()) cancelResponse()
        responseId = ""
    }

    private var weather = ""
    private var sentWeather = ""

    @Synchronized fun updateWeather(value: String) {
        if (cfg.avatarAsset == "cat.png" || closedByUser) return
        weather = value
        if (ready && sentWeather != weather) sendWeather()
    }

    private fun sendWeather() {
        val changes = JSONObject().put("instructions", cfg.sessionPrompt(weather))
        val event = JSONObject().put("type", "session.update").put("session", changes)
        if (ws?.send(event.toString()) == true) sentWeather = weather
    }

    private fun sendSessionUpdate() {
        sentWeather = weather
        val session = JSONObject().apply {
            put("modalities", org.json.JSONArray().put("text").put("audio"))
            put("instructions", cfg.sessionPrompt(weather))
            put("audio", JSONObject().put(
                "output",
                JSONObject().put("voice", cfg.voice)
            ))
            put("turn_detection", JSONObject().apply {
                put("type", "server_vad")
                put("threshold", 0.5)
                put("silence_duration_ms", 500)
                put("interrupt_response", true)
                put("create_response", true)
            })
            put("input_audio_transcription", JSONObject().put("model", "qwen3-asr-flash-realtime"))
        }
        val payload = JSONObject().apply {
            put("type", "session.update")
            put("session", session)
        }
        ws?.send(payload.toString())
    }

    /** 上行一段 16k PCM，Base64 编码 */
    fun sendAudio(pcm16k: ByteArray) {
        if (!ready) return
        val b64 = Base64.encodeToString(pcm16k, Base64.NO_WRAP)
        val payload = JSONObject().apply {
            put("type", "input_audio_buffer.append")
            put("audio", b64)
        }
        ws?.send(payload.toString())
    }

    /** 主动打断当前回答（VAD 已自动打断，这里是兜底） */
    fun cancelResponse() {
        ws?.send(JSONObject().put("type", "response.cancel").toString())
    }

    /**
     * 唤醒问候：让模型主动说一句欢迎语。
     * 试听使用同一合成链路。
     */
    fun greetWelcome() {
        if (!ready) return
        val item = JSONObject().apply {
            put("type", "conversation.item.create")
            put("item", JSONObject().apply {
                put("type", "message")
                put("role", "user")
                put("content", org.json.JSONArray().put(JSONObject().apply {
                    put("type", "input_text")
                    put("text", if (cfg.avatarAsset == "cat.png") "请只说：您好，我是毛球，欢迎来聊聊。" else "请只用普通话温和地说：您好，我是小医，陪您聊聊中医和日常养生。您想先听点什么？")
                }))
            })
        }
        ws?.send(item.toString())
        ws?.send(JSONObject().put("type", "response.create").toString())
    }

    fun close() {
        closedByUser = true
        ready = false
        ws?.close(1000, "bye")
        ws = null
    }

    companion object {
        fun command(text: String): String? {
            val words = text.filter { it.isLetterOrDigit() }
                .removePrefix("小医").removePrefix("小一").removePrefix("小依").removePrefix("小易").removePrefix("小艺")
                .removePrefix("请").removeSuffix("谢谢")
            return when (words) {
                "休息吧", "休息一下", "去休息吧", "结束对话", "结束本次对话", "进入休眠", "休眠" -> "sleep"
                "停", "停下", "停一下", "先停一下", "停止", "暂停", "暂停一下", "停止回答",
                "停止说话", "别说了", "不用说了", "可以了", "打住" -> "stop"
                else -> null
            }
        }

        private const val TAG = "HoloRealtime"
    }
}
