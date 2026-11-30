package com.codeplant.portal.engine

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

data class ModelEndpoint(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val supportsImages: Boolean,
) {
    fun toMaskedJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("baseUrl", baseUrl)
        put("apiKeyMasked", maskKey(apiKey))
        put("configured", apiKey.isNotBlank())
        put("model", model)
        put("supportsImages", supportsImages)
    }

    companion object {
        fun maskKey(k: String): String {
            if (k.isBlank()) return ""
            if (k.length <= 8) return "***"
            return "${k.take(4)}...${k.takeLast(4)}"
        }
    }
}

/**
 * Sandboxed app-private configuration store.
 * - Eliminates hardcoded `codeplant-dev-token` from public repo!
 * - Legacy debug HTTP port (18788) is OFF by default per APK_PLAN.md security recommendations.
 */
class SecureConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("codeplant_secure_cfg", Context.MODE_PRIVATE)

    fun getOrGeneratePortalToken(): String {
        val existing = prefs.getString("portal_random_token", null)
        if (!existing.isNullOrBlank()) return existing
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        prefs.edit().putString("portal_random_token", token).apply()
        return token
    }

    var debugPortEnabled: Boolean
        get() = prefs.getBoolean("debug_port_enabled", false)
        set(v) = prefs.edit().putBoolean("debug_port_enabled", v).apply()

    var confirmMode: String
        get() = prefs.getString("confirm_mode", "sensitive") ?: "sensitive"
        set(v) = prefs.edit().putString("confirm_mode", v).apply()

    var cacheTier: String
        get() = prefs.getString("cache_tier", "medium") ?: "medium"
        set(v) = prefs.edit().putString("cache_tier", v).apply()

    var cacheMinPrefixTokens: Int
        get() = prefs.getInt("cache_min_prefix", 2048)
        set(v) = prefs.edit().putInt("cache_min_prefix", v.coerceIn(256, 32768)).apply()

    var preferencesMd: String
        get() = prefs.getString(
            "preferences_md",
            "1. 回复简洁直给，优先 15 分钟内可执行的第一步。\n2. 23:00-08:00 夜间静默，不发提醒。\n3. 微信只对白名单联系人自动回复，陌生人仅起草。",
        ) ?: ""
        set(v) = prefs.edit().putString("preferences_md", v).apply()

    var wechatWhitelist: String
        get() = prefs.getString("wx_whitelist", "文件传输助手") ?: "文件传输助手"
        set(v) = prefs.edit().putString("wx_whitelist", v).apply()

    // Primary / Backup / Vision endpoints
    fun getEndpoint(role: String): ModelEndpoint {
        val defaultBase = when (role) {
            "vision" -> "https://open.bigmodel.cn/api/paas/v4"
            "backup" -> "https://api-inference.modelscope.cn/v1"
            else -> "https://api.deepseek.com/v1"
        }
        val defaultModel = when (role) {
            "vision" -> "glm-4.6v-flash"
            "backup" -> "Qwen/Qwen3-30B-A3B-Instruct"
            else -> "deepseek-chat"
        }
        val defaultName = when (role) {
            "vision" -> "智谱免费视觉 (GLM-4.6V-Flash)"
            "backup" -> "魔搭备用模型 (Qwen3)"
            else -> "DeepSeek 主脑"
        }
        val baseUrl = prefs.getString("ep_${role}_url", defaultBase) ?: defaultBase
        val apiKey = prefs.getString("ep_${role}_key", "") ?: ""
        val model = prefs.getString("ep_${role}_model", defaultModel) ?: defaultModel
        val name = prefs.getString("ep_${role}_name", defaultName) ?: defaultName
        val images = prefs.getBoolean("ep_${role}_images", inferImages(model))
        return ModelEndpoint(role, name, baseUrl, apiKey, model, images)
    }

    fun saveEndpoint(role: String, name: String?, baseUrl: String?, apiKey: String?, model: String?, supportsImages: Boolean?) {
        val e = prefs.edit()
        if (!name.isNullOrBlank()) e.putString("ep_${role}_name", name.trim())
        if (!baseUrl.isNullOrBlank()) e.putString("ep_${role}_url", baseUrl.trim().trimEnd('/'))
        if (apiKey != null && !apiKey.contains("...") && !apiKey.contains("***")) {
            e.putString("ep_${role}_key", apiKey.trim())
        }
        if (!model.isNullOrBlank()) {
            e.putString("ep_${role}_model", model.trim())
            e.putBoolean("ep_${role}_images", supportsImages ?: inferImages(model))
        } else if (supportsImages != null) {
            e.putBoolean("ep_${role}_images", supportsImages)
        }
        e.apply()
    }

    // Connectors & Metaso
    fun getConnector(name: String): JSONObject {
        val raw = prefs.getString("conn_$name", null)
        return if (raw != null) runCatching { JSONObject(raw) }.getOrElse { JSONObject() } else JSONObject()
    }

    fun saveConnector(name: String, patch: JSONObject) {
        val cur = getConnector(name)
        val keys = patch.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = patch.opt(k)
            if (v is String && (v.contains("***") || v.contains("..."))) continue
            cur.put(k, v)
        }
        prefs.edit().putString("conn_$name", cur.toString()).apply()
    }

    // Prompt Cache Telemetry
    fun recordTokenUsage(input: Int, cacheRead: Int, output: Int) {
        val reqs = prefs.getInt("stat_reqs", 0) + 1
        val totIn = prefs.getLong("stat_in", 0L) + input
        val totHit = prefs.getLong("stat_hit", 0L) + cacheRead
        val totOut = prefs.getLong("stat_out", 0L) + output
        prefs.edit()
            .putInt("stat_reqs", reqs)
            .putLong("stat_in", totIn)
            .putLong("stat_hit", totHit)
            .putLong("stat_out", totOut)
            .apply()
    }

    fun getTelemetryJson(): JSONObject {
        val totIn = prefs.getLong("stat_in", 0L)
        val totHit = prefs.getLong("stat_hit", 0L)
        val denom = totIn + totHit
        val hitRate = if (denom > 0) ((totHit * 100) / denom).toInt() else 0
        return JSONObject().apply {
            put("requests", prefs.getInt("stat_reqs", 0))
            put("totalInputTokens", totIn)
            put("totalCacheReadTokens", totHit)
            put("totalOutputTokens", prefs.getLong("stat_out", 0L))
            put("hitRatePercent", hitRate)
            put("tier", cacheTier)
            put("minPrefixTokens", cacheMinPrefixTokens)
        }
    }

    fun getPresetsJson(): JSONArray = JSONArray().apply {
        put(
            JSONObject()
                .put("id", "deepseek")
                .put("name", "DeepSeek 官方（强缓存）")
                .put("baseUrl", "https://api.deepseek.com/v1")
                .put("model", "deepseek-chat")
                .put("visionModel", "deepseek-flash")
                .put("tag", "极低价+缓存"),
        )
        put(
            JSONObject()
                .put("id", "bigmodel-free")
                .put("name", "智谱 GLM 免费（含看图）")
                .put("baseUrl", "https://open.bigmodel.cn/api/paas/v4")
                .put("model", "glm-4.7-flash")
                .put("visionModel", "glm-4.6v-flash")
                .put("tag", "长期免费"),
        )
        put(
            JSONObject()
                .put("id", "modelscope-free")
                .put("name", "魔搭 ModelScope（Qwen3/VL）")
                .put("baseUrl", "https://api-inference.modelscope.cn/v1")
                .put("model", "Qwen/Qwen3-30B-A3B-Instruct")
                .put("visionModel", "Qwen/Qwen2.5-VL-72B-Instruct")
                .put("tag", "每日免费"),
        )
        put(
            JSONObject()
                .put("id", "dashscope")
                .put("name", "阿里云百炼 Qwen")
                .put("baseUrl", "https://dashscope.aliyuncs.com/compatible-mode/v1")
                .put("model", "qwen-plus")
                .put("visionModel", "qwen-vl-max")
                .put("tag", "稳定高速"),
        )
    }

    companion object {
        fun inferImages(modelId: String): Boolean {
            val l = modelId.lowercase()
            return l.contains("vl") || l.contains("4.6v") || l.contains("4v") ||
                l.contains("vision") || l.contains("gpt-4o") || l.contains("gpt-4.1") ||
                l.contains("claude") || l.contains("gemini") || l.contains("deepseek-flash")
        }
    }
}
