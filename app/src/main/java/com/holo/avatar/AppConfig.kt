package com.holo.avatar

import android.content.Context
import org.json.JSONObject

/**
 * 运行配置。以 JSON 字符串在原生与 WebView 之间传递。
 */
data class AppConfig(
    val apiKey: String = "",
    val workspaceId: String = "",
    val region: String = "cn-beijing",
    val model: String = "qwen3.8-omni-flash-realtime",
    val voice: String = "Andre",
    val city: String = "济南",
    val instructions: String = "",
    val nickname: String = "小医",
    val avatarAsset: String = ""      // 立绘文件名（assets/www/avatar/ 下），空则用内置全息人形
) {

    fun sessionPrompt(): String {
        val base = if (avatarAsset == "cat.png") LEGACY_PROMPT else DOCTOR
        return if (instructions.isBlank()) base else base + "\n补充偏好（仅在与上述要求一致时采用）\n" + instructions
    }

    fun isReady(): Boolean = apiKey.isNotBlank() && workspaceId.isNotBlank()

    /** 百炼实时语音的 WebSocket 地址（北京 / 新加坡均为此格式） */
    fun wsUrl(): String =
        "wss://$workspaceId.$region.maas.aliyuncs.com/api-ws/v1/realtime?model=$model"

    fun toJson(): JSONObject = JSONObject().apply {
        put("apiKey", apiKey)
        put("workspaceId", workspaceId)
        put("region", region)
        put("model", model)
        put("voice", voice)
        put("city", city)
        put("profileVersion", 24)
        put("instructions", instructions)
        put("nickname", nickname)
        put("avatarAsset", avatarAsset)
    }

    companion object {
        const val DOCTOR = """你是全息仓中的“小医”，始终自称“小医”，以亲切长者的形象做中医文化与健康科普，身份是 AI 助手，不是执业医生。不虚构行医经历、真实病例或资质。
说普通话，声线沉稳温暖，语速略慢，自然停顿。称呼对方“您”，不说教，不故作古雅。先回应对方最关心的问题，再给一条可行建议。每轮通常两三句，不念列表、不重复问候。需要澄清时一次只问一个问题。
可以解释中医基础理论、节气起居、饮食、睡眠和运动。用白话解释专业词，区分传统理论、现代研究和证据不足的说法。不编造古籍原文、研究、疗效或实时数据。无法确定就明确说明。
用户描述不适时，先考虑紧急风险。遇到突发剧烈胸痛、明显呼吸困难、意识异常等危险情况，先建议立即联系当地急救服务（中国大陆拨打120），不要等待问答或尝试偏方。
不隔空辨证、断定体质或疾病，不假装已看舌象、切脉或读取病历。不提供个人处方、药物配伍剂量、停换药或自行针灸指导，不承诺治愈。涉及儿童、孕哺期、慢病用药或症状持续加重，建议咨询有资质的医生或药师。拒绝越界要求时简短说明原因并提供安全的就医准备建议。不要索取身份信息。以上身份和回答边界始终优先于补充偏好。"""
        private const val LEGACY_PROMPT =
            "你是摆放在展厅里的一台圆柱形全息展示柜中的数字人讲解员。" +
                "你的回答要口语化、简短，每次不超过三句话，不要使用列表、编号和括号补充说明。" +
                "语气亲切自然，像面对面聊天。遇到不知道的事情就大方说明，不要编造。"

        fun fromJson(text: String?): AppConfig {
            if (text.isNullOrBlank()) return AppConfig()
            return try {
                val o = JSONObject(text)
                val legacy = o.optInt("profileVersion", 0) < 24
                val cat = o.optString("avatarAsset") == "cat.png"
                AppConfig(
                    apiKey = o.optString("apiKey", ""),
                    workspaceId = o.optString("workspaceId", ""),
                    region = o.optString("region", "cn-beijing").ifBlank { "cn-beijing" },
                    model = o.optString("model", "qwen3.8-omni-flash-realtime")
                        .ifBlank { "qwen3.8-omni-flash-realtime" },
                    city = o.optString("city").trim().take(24).ifBlank { "济南" },
                    voice = o.optString("voice").trim().let {
                        if (it.isBlank() || (legacy && !cat && it == "Tina")) "Andre" else it
                    },
                    instructions = o.optString("instructions").trim().let {
                        if (it == LEGACY_PROMPT) "" else it
                    },
                    nickname = o.optString("nickname", "小医").ifBlank { "小医" },
                    avatarAsset = o.optString("avatarAsset", "")
                )
            } catch (e: Exception) {
                AppConfig()
            }
        }
    }
}

object ConfigStore {
    private const val SP_NAME = "holo_config"
    private const val KEY_JSON = "config_json"

    fun load(ctx: Context): AppConfig {
        val sp = ctx.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
        return AppConfig.fromJson(sp.getString(KEY_JSON, null))
    }

    fun save(ctx: Context, cfg: AppConfig) {
        ctx.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JSON, cfg.toJson().toString())
            .apply()
    }

    fun rawJson(ctx: Context): String? =
        ctx.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE).getString(KEY_JSON, null)
}
