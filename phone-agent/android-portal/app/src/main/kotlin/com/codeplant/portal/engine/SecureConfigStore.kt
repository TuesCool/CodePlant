package com.codeplant.portal.engine

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.time.LocalDate

data class FocusStats(
    val totalMinutes: Int,
    val totalSessions: Int,
    val todayMinutes: Int,
    val activeDatesIso: List<String>,
)

data class ModelEndpoint(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val supportsImages: Boolean,
    val providerId: String = inferProviderId(baseUrl),
    val verifiedOk: Boolean = false,
) {
    fun toMaskedJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("providerId", providerId)
        put("baseUrl", baseUrl)
        put("apiKeyMasked", maskKey(apiKey))
        put("configured", apiKey.isNotBlank())
        put("verifiedOk", verifiedOk && apiKey.isNotBlank())
        put("model", model)
        put("supportsImages", supportsImages)
    }

    // ==================== Focus Sprint Persistence (v1.9.0) ====================

    fun recordFocusSprint(
        minutes: Int,
        todayIso: String = LocalDate.now().toString(),
    ): FocusStats {
        val safeMin = minutes.coerceIn(1, 240)
        val totalMin = prefs.getInt("focus_total_minutes", 0) + safeMin
        val totalSes = prefs.getInt("focus_total_sessions", 0) + 1
        val prevTodayDate = prefs.getString("focus_today_date", "") ?: ""
        val todayMin = if (prevTodayDate == todayIso) {
            prefs.getInt("focus_today_minutes", 0) + safeMin
        } else {
            safeMin
        }
        val dates = readFocusActiveDates().toMutableSet()
        if (todayIso.isNotBlank()) dates.add(todayIso)
        val trimmed = dates.sorted().takeLast(60)
        val arr = JSONArray()
        trimmed.forEach { arr.put(it) }
        prefs.edit()
            .putInt("focus_total_minutes", totalMin)
            .putInt("focus_total_sessions", totalSes)
            .putString("focus_today_date", todayIso)
            .putInt("focus_today_minutes", todayMin)
            .putString("focus_active_dates_json", arr.toString())
            .apply()
        return FocusStats(totalMin, totalSes, todayMin, trimmed)
    }

    fun getFocusStats(todayIso: String = LocalDate.now().toString()): FocusStats {
        val prevTodayDate = prefs.getString("focus_today_date", "") ?: ""
        val todayMin = if (prevTodayDate == todayIso) prefs.getInt("focus_today_minutes", 0) else 0
        return FocusStats(
            totalMinutes = prefs.getInt("focus_total_minutes", 0),
            totalSessions = prefs.getInt("focus_total_sessions", 0),
            todayMinutes = todayMin,
            activeDatesIso = readFocusActiveDates(),
        )
    }

    private fun readFocusActiveDates(): List<String> {
        val raw = prefs.getString("focus_active_dates_json", null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val d = arr.optString(i).trim()
            if (d.isNotEmpty()) out.add(d)
        }
        return out
    }

    companion object {
        fun maskKey(k: String): String {
            if (k.isBlank()) return ""
            if (k.length <= 8) return "***"
            return "${k.take(4)}...${k.takeLast(4)}"
        }

        fun inferProviderId(baseUrl: String): String {
            val u = baseUrl.trim().lowercase()
            return when {
                u.contains("bigmodel.cn") -> "bigmodel-free"
                u.contains("deepseek.com") -> "deepseek-official"
                u.contains("modelscope.cn") -> "modelscope-free"
                u.contains("dashscope.aliyuncs") -> "dashscope"
                u.contains("googleapis.com") -> "google-gemini"
                u.contains("anthropic.com") -> "anthropic"
                u.contains("openai.com") -> "openai"
                else -> "custom"
            }
        }
    }
}

/**
 * Sandboxed app-private configuration store with Persistent Multi-Provider Key Vault.
 * - Remembers the user's last actively chosen primary/backup model permanently across restarts & upgrades.
 * - Never wipes previously saved API Keys when switching providers or upgrading the APK.
 * - Tracks per-role verifiedOk status so NativeLlmClient strictly follows:
 *   Active Primary -> Other Verified Primary Models -> Verified Auxiliary (Backup) Models.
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

    var planModeEnabled: Boolean
        get() = prefs.getBoolean("agent_plan_mode_enabled", true)
        set(v) = prefs.edit().putBoolean("agent_plan_mode_enabled", v).apply()

    var cacheTier: String
        get() = prefs.getString("cache_tier", "medium") ?: "medium"
        set(v) = prefs.edit().putString("cache_tier", v).apply()

    var cacheMinPrefixTokens: Int
        get() = prefs.getInt("cache_min_prefix", 2048)
        set(v) = prefs.edit().putInt("cache_min_prefix", v.coerceIn(256, 32768)).apply()

    var preferencesMd: String
        get() = prefs.getString(
            "preferences_md",
            "1. 回复简洁直给，优先 15 分钟内可执行的第一步。\n2. 23:00-08:00 夜间静默，不发提醒。\n3. QQ 自动回复仅针对白名单好友/群或 @我，并启用 30 秒冷却防死循环。",
        ) ?: ""
        set(v) = prefs.edit().putString("preferences_md", v).apply()

    // ==================== QQ Bot, File Capture & Forwarding Config (v1.6.0) ====================
    var qqBotEnabled: Boolean
        get() = prefs.getBoolean("qq_bot_enabled", false)
        set(v) = prefs.edit().putBoolean("qq_bot_enabled", v).apply()

    // "semi" (default safe confirmation) | "auto" (direct RemoteInput auto-reply)
    var qqBotMode: String
        get() = prefs.getString("qq_bot_mode", "semi") ?: "semi"
        set(v) = prefs.edit().putString("qq_bot_mode", if (v == "auto") "auto" else "semi").apply()

    var qqLlmReplyEnabled: Boolean
        get() = prefs.getBoolean("qq_llm_reply_enabled", true)
        set(v) = prefs.edit().putBoolean("qq_llm_reply_enabled", v).apply()

    var qqReplyWhitelist: String
        get() = prefs.getString("qq_reply_whitelist", "") ?: ""
        set(v) = prefs.edit().putString("qq_reply_whitelist", v.trim()).apply()

    var qqOnlyMentionInGroup: Boolean
        get() = prefs.getBoolean("qq_only_mention_group", true)
        set(v) = prefs.edit().putBoolean("qq_only_mention_group", v).apply()

    var qqCooldownSec: Int
        get() = prefs.getInt("qq_cooldown_sec", 30)
        set(v) = prefs.edit().putInt("qq_cooldown_sec", v.coerceIn(5, 600)).apply()

    var qqA11yFallbackEnabled: Boolean
        get() = prefs.getBoolean("qq_a11y_fallback", false)
        set(v) = prefs.edit().putBoolean("qq_a11y_fallback", v).apply()

    var qqSelfAliases: String
        get() = prefs.getString("qq_self_aliases", "") ?: ""
        set(v) = prefs.edit().putString("qq_self_aliases", v.trim()).apply()

    // PC LAN Direct Upload Receiver (e.g. http://192.168.1.100:18899)
    var qqPcUploadUrl: String
        get() = prefs.getString("qq_pc_upload_url", "") ?: ""
        set(v) = prefs.edit().putString("qq_pc_upload_url", v.trim().trimEnd('/')).apply()

    var qqPcUploadToken: String
        get() = prefs.getString("qq_pc_upload_token", "") ?: ""
        set(v) {
            if (!v.contains("...") && !v.contains("***")) prefs.edit().putString("qq_pc_upload_token", v.trim()).apply()
        }

    // Comma-separated user's self-created QQ groups for batch forwarding
    var qqSelfGroups: String
        get() = prefs.getString("qq_self_groups", "") ?: ""
        set(v) = prefs.edit().putString("qq_self_groups", v.trim()).apply()

    var qqAutoForwardPc: Boolean
        get() = prefs.getBoolean("qq_auto_forward_pc", false)
        set(v) = prefs.edit().putBoolean("qq_auto_forward_pc", v).apply()

    var qqSafTreeUri: String
        get() = prefs.getString("qq_saf_tree_uri", "") ?: ""
        set(v) = prefs.edit().putString("qq_saf_tree_uri", v.trim()).apply()

    var desktopTidyPlan: String
        get() = prefs.getString("desktop_tidy_plan", "按高频效率 / 沟通社交 / 影音娱乐 / 工具财务四象限分类，首屏仅留 8 个高频入口 + 文件夹") ?: ""
        set(v) = prefs.edit().putString("desktop_tidy_plan", v).apply()

    // Voice synthesis / voice-changer & Owner Speaking Style (for polite WeChat @ reminders)
    var voicePreset: String
        get() = prefs.getString("voice_preset", "natural") ?: "natural"
        set(v) = prefs.edit().putString("voice_preset", v).apply()

    var voiceCloneUrl: String
        get() = prefs.getString("voice_clone_url", "") ?: ""
        set(v) = prefs.edit().putString("voice_clone_url", v.trim()).apply()

    var voiceCloneKey: String
        get() = prefs.getString("voice_clone_key", "") ?: ""
        set(v) {
            if (!v.contains("...") && !v.contains("***")) prefs.edit().putString("voice_clone_key", v.trim()).apply()
        }

    var voiceCloneVoiceId: String
        get() = prefs.getString("voice_clone_voice_id", "") ?: ""
        set(v) = prefs.edit().putString("voice_clone_voice_id", v.trim()).apply()

    var ownerSpeakingStyle: String
        get() = prefs.getString(
            "owner_speaking_style",
            "语气温和礼貌、接地气、先肯定对方辛苦再顺带同步进展节点，常用「辛苦啦」「方便的话麻烦看下」「有需要配合的地方随时喊我哈」，守职场规矩不生硬催促。",
        ) ?: ""
        set(v) = prefs.edit().putString("owner_speaking_style", v.trim()).apply()

    // Offline Layout Customization & AI Weighted Schedule Preferences (v1.5.0)
    var layoutConfigJson: String
        get() = prefs.getString("layout_config_json", "{}") ?: "{}"
        set(v) = prefs.edit().putString("layout_config_json", v).apply()

    var layoutPresetName: String
        get() = prefs.getString("layout_preset_name", "默认均衡流") ?: "默认均衡流"
        set(v) = prefs.edit().putString("layout_preset_name", v).apply()

    var schedulePrefsJson: String
        get() = prefs.getString("schedule_prefs_json", "{}") ?: "{}"
        set(v) = prefs.edit().putString("schedule_prefs_json", v).apply()

    // ==================== Persistent Multi-Provider Key Vault ====================

    private fun readProviderVault(): JSONObject {
        val raw = prefs.getString("provider_key_vault_v2", null)
        return if (!raw.isNullOrBlank()) runCatching { JSONObject(raw) }.getOrElse { JSONObject() } else JSONObject()
    }

    private fun writeProviderVault(obj: JSONObject) {
        prefs.edit().putString("provider_key_vault_v2", obj.toString()).apply()
    }

    private fun readRolePool(): JSONArray {
        val raw = prefs.getString("verified_model_pool_v2", null)
        return if (!raw.isNullOrBlank()) runCatching { JSONArray(raw) }.getOrElse { JSONArray() } else JSONArray()
    }

    private fun writeRolePool(arr: JSONArray) {
        prefs.edit().putString("verified_model_pool_v2", arr.toString()).apply()
    }

    fun getSavedKeyForProvider(providerId: String): String {
        val vault = readProviderVault()
        return vault.optString(providerId, "")
    }

    fun getProviderAuthMapJson(): JSONObject {
        val vault = readProviderVault()
        val out = JSONObject()
        val keys = vault.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = vault.optString(k)
            if (v.isNotBlank()) out.put(k, true)
        }
        // Also ensure currently saved primary/backup providers reflect as authed
        listOf("primary", "backup").forEach { role ->
            val ep = getEndpoint(role)
            if (ep.apiKey.isNotBlank()) out.put(ep.providerId, true)
        }
        return out
    }

    fun getEndpoint(role: String): ModelEndpoint {
        val defaultBase = when (role) {
            "backup" -> "https://api-inference.modelscope.cn/v1"
            "vision" -> "https://open.bigmodel.cn/api/paas/v4"
            else -> "https://open.bigmodel.cn/api/paas/v4"
        }
        val defaultModel = when (role) {
            "backup" -> "Qwen/Qwen3-30B-A3B-Instruct"
            "vision" -> "glm-4.6v-flash"
            else -> "glm-4.5"
        }
        val defaultName = when (role) {
            "backup" -> "辅模型"
            "vision" -> "原理明"
            else -> "主模型"
        }
        val baseUrl = prefs.getString("ep_${role}_url", defaultBase) ?: defaultBase
        val providerId = prefs.getString("ep_${role}_provider", null) ?: ModelEndpoint.inferProviderId(baseUrl)
        val model = prefs.getString("ep_${role}_model", defaultModel) ?: defaultModel
        val directKey = prefs.getString("ep_${role}_key", "") ?: ""
        val vaultKey = getSavedKeyForProvider(providerId)
        val apiKey = directKey.ifBlank { vaultKey }
        val name = prefs.getString("ep_${role}_name", defaultName) ?: defaultName
        val images = prefs.getBoolean("ep_${role}_images", inferImages(model))
        val verified = isModelVerified(role, providerId, model) && apiKey.isNotBlank()
        return ModelEndpoint(role, name, baseUrl, apiKey, model, images, providerId, verified)
    }

    /**
     * Immediately persists user's active model selection when picked from dropdown so it NEVER snaps back!
     * Auto-restores any previously saved API key for that provider from the persistent vault.
     */
    fun switchRoleModel(role: String, providerId: String, baseUrl: String, model: String, supportsImages: Boolean? = null): ModelEndpoint {
        val cleanUrl = baseUrl.trim().trimEnd('/')
        val cleanProvider = providerId.ifBlank { ModelEndpoint.inferProviderId(cleanUrl) }
        val restoredKey = getSavedKeyForProvider(cleanProvider)
        val e = prefs.edit()
        e.putString("ep_${role}_provider", cleanProvider)
        e.putString("ep_${role}_url", cleanUrl)
        e.putString("ep_${role}_model", model.trim())
        e.putString("ep_${role}_key", restoredKey)
        e.putBoolean("ep_${role}_images", supportsImages ?: inferImages(model))
        e.apply()
        if (role == "primary") clearActiveRuntimeEndpoint()
        return getEndpoint(role)
    }

    fun saveEndpoint(role: String, name: String?, baseUrl: String?, apiKey: String?, model: String?, supportsImages: Boolean?) {
        val cur = getEndpoint(role)
        val cleanUrl = baseUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: cur.baseUrl
        val providerId = ModelEndpoint.inferProviderId(cleanUrl)
        val cleanModel = model?.trim()?.takeIf { it.isNotBlank() } ?: cur.model
        val effectiveKey = when {
            apiKey == null -> cur.apiKey
            apiKey.contains("...") || apiKey.contains("***") -> cur.apiKey.ifBlank { getSavedKeyForProvider(providerId) }
            else -> apiKey.trim()
        }

        val e = prefs.edit()
        if (!name.isNullOrBlank()) e.putString("ep_${role}_name", name.trim())
        e.putString("ep_${role}_provider", providerId)
        e.putString("ep_${role}_url", cleanUrl)
        e.putString("ep_${role}_model", cleanModel)
        e.putString("ep_${role}_key", effectiveKey)
        e.putBoolean("ep_${role}_images", supportsImages ?: inferImages(cleanModel))
        e.apply()

        if (effectiveKey.isNotBlank()) {
            val vault = readProviderVault()
            vault.put(providerId, effectiveKey)
            writeProviderVault(vault)
            upsertPoolEntry(role, providerId, cleanUrl, cleanModel, effectiveKey, verifiedOk = isModelVerified(role, providerId, cleanModel))
        }
        if (role == "primary") clearActiveRuntimeEndpoint()
    }

    fun setActiveRuntimeEndpoint(ep: ModelEndpoint) {
        if (ep.model.isBlank() || ep.providerId.isBlank() || ep.baseUrl.isBlank()) return
        prefs.edit()
            .putString("active_run_role", ep.id)
            .putString("active_run_provider", ep.providerId)
            .putString("active_run_model", ep.model)
            .putString("active_run_url", ep.baseUrl)
            .apply()
    }

    fun clearActiveRuntimeEndpoint() {
        prefs.edit()
            .remove("active_run_role")
            .remove("active_run_provider")
            .remove("active_run_model")
            .remove("active_run_url")
            .apply()
    }

    /**
     * Returns the exact model currently active (including after automatic failover),
     * falling back to the selected primary endpoint if none has run yet.
     */
    fun getCurrentlyActiveEndpoint(): ModelEndpoint {
        val role = prefs.getString("active_run_role", "primary").orEmpty().ifBlank { "primary" }
        val provider = prefs.getString("active_run_provider", "").orEmpty()
        val model = prefs.getString("active_run_model", "").orEmpty()
        val url = prefs.getString("active_run_url", "").orEmpty()
        if (model.isNotBlank() && provider.isNotBlank() && url.isNotBlank()) {
            val key = getSavedKeyForProvider(provider)
                .ifBlank { getEndpoint(role).takeIf { it.providerId == provider }?.apiKey.orEmpty() }
            if (key.isNotBlank()) {
                return ModelEndpoint(
                    id = role,
                    name = if (role == "backup") "辅模型" else "主模型",
                    baseUrl = url,
                    apiKey = key,
                    model = model,
                    supportsImages = inferImages(model),
                    providerId = provider,
                    verifiedOk = isModelVerified(role, provider, model),
                )
            }
        }
        return getEndpoint("primary")
    }

    fun markModelVerified(role: String, ep: ModelEndpoint, verifiedOk: Boolean) {
        if (ep.apiKey.isBlank()) return
        upsertPoolEntry(role, ep.providerId, ep.baseUrl, ep.model, ep.apiKey, verifiedOk = verifiedOk)
    }

    private fun isModelVerified(role: String, providerId: String, model: String): Boolean {
        val arr = readRolePool()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("role") == role && o.optString("providerId") == providerId && o.optString("model") == model) {
                return o.optBoolean("verifiedOk", false)
            }
        }
        return false
    }

    private fun upsertPoolEntry(
        role: String,
        providerId: String,
        baseUrl: String,
        model: String,
        apiKey: String,
        verifiedOk: Boolean,
    ) {
        val arr = readRolePool()
        val next = JSONArray()
        var replaced = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("role") == role && o.optString("providerId") == providerId && o.optString("model") == model) {
                o.put("baseUrl", baseUrl)
                o.put("verifiedOk", verifiedOk)
                o.put("updatedAt", System.currentTimeMillis())
                next.put(o)
                replaced = true
            } else {
                next.put(o)
            }
        }
        if (!replaced) {
            next.put(
                JSONObject()
                    .put("role", role)
                    .put("providerId", providerId)
                    .put("baseUrl", baseUrl)
                    .put("model", model)
                    .put("verifiedOk", verifiedOk)
                    .put("updatedAt", System.currentTimeMillis()),
            )
        }
        writeRolePool(next)
        if (apiKey.isNotBlank()) {
            val vault = readProviderVault()
            vault.put(providerId, apiKey)
            writeProviderVault(vault)
        }
    }

    /**
     * Returns verified failover candidates for a role ("primary" or "backup"), excluding any already-tried model key.
     */
    fun listVerifiedPoolEndpoints(role: String): List<ModelEndpoint> {
        val vault = readProviderVault()
        val arr = readRolePool()
        val out = mutableListOf<ModelEndpoint>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("role") != role) continue
            if (!o.optBoolean("verifiedOk", false)) continue
            val pid = o.optString("providerId")
            val key = vault.optString(pid, "")
            val url = o.optString("baseUrl")
            val mod = o.optString("model")
            if (key.isBlank() || url.isBlank() || mod.isBlank()) continue
            out.add(
                ModelEndpoint(
                    id = role,
                    name = if (role == "primary") "主模型" else "辅模型",
                    baseUrl = url,
                    apiKey = key,
                    model = mod,
                    supportsImages = inferImages(mod),
                    providerId = pid,
                    verifiedOk = true,
                ),
            )
        }
        return out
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

    // Prompt Cache & Per-Model Quota / Context Telemetry (v1.7.0)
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

    private fun modelMetricKey(providerId: String, model: String): String =
        "${providerId.trim().lowercase()}_${model.trim().lowercase()}".replace(Regex("[^a-z0-9_.-]"), "_")

    fun recordModelUsage(
        providerId: String,
        model: String,
        promptTokens: Int,
        completionTokens: Int,
        cacheReadTokens: Int,
        headerLimitTokens: Long? = null,
        headerRemainingTokens: Long? = null,
    ) {
        recordTokenUsage(promptTokens, cacheReadTokens, completionTokens)
        val mk = modelMetricKey(providerId, model)
        val turnTotal = (promptTokens + completionTokens).toLong().coerceAtLeast(0L)
        val prevUsed = prefs.getLong("mq_used_$mk", 0L)
        val e = prefs.edit()
            .putLong("mq_used_$mk", prevUsed + turnTotal)
            .putLong("mctx_used_$mk", turnTotal)
            .putLong("mq_updated_$mk", System.currentTimeMillis())
        if (headerLimitTokens != null && headerLimitTokens > 0L && headerRemainingTokens != null && headerRemainingTokens >= 0L) {
            e.putLong("mq_hdr_total_$mk", headerLimitTokens)
            e.putLong("mq_hdr_rem_$mk", headerRemainingTokens.coerceAtMost(headerLimitTokens))
            e.putString("mq_source_$mk", "header")
        }
        e.apply()
    }

    fun setCustomModelQuota(providerId: String, model: String, quotaTotalTokens: Long?, contextTotalTokens: Long?) {
        val mk = modelMetricKey(providerId, model)
        val e = prefs.edit()
        if (quotaTotalTokens != null && quotaTotalTokens > 0L) {
            e.putLong("mq_custom_total_$mk", quotaTotalTokens)
            e.remove("mq_live_total_label_$mk")
            e.remove("mq_live_rem_label_$mk")
        }
        if (contextTotalTokens != null && contextTotalTokens > 0L) {
            e.putLong("mctx_custom_total_$mk", contextTotalTokens)
        }
        e.apply()
    }

    fun resetModelUsage(providerId: String, model: String, resetContextOnly: Boolean) {
        val mk = modelMetricKey(providerId, model)
        val e = prefs.edit().putLong("mctx_used_$mk", 0L)
        if (!resetContextOnly) {
            e.putLong("mq_used_$mk", 0L)
            e.remove("mq_hdr_total_$mk")
            e.remove("mq_hdr_rem_$mk")
            e.remove("mq_live_total_label_$mk")
            e.remove("mq_live_rem_label_$mk")
            e.remove("mq_live_rem_pct_$mk")
            e.putString("mq_source_$mk", "tracked")
        }
        e.apply()
    }

    fun saveLiveQuotaSnapshot(
        providerId: String,
        model: String,
        totalLabel: String,
        remainingLabel: String,
        remainingPct: Int,
        source: String,
        totalTokensOverride: Long? = null,
        remainingTokensOverride: Long? = null,
    ) {
        val mk = modelMetricKey(providerId, model)
        val e = prefs.edit()
            .putString("mq_live_total_label_$mk", totalLabel)
            .putString("mq_live_rem_label_$mk", remainingLabel)
            .putInt("mq_live_rem_pct_$mk", remainingPct.coerceIn(0, 100))
            .putString("mq_source_$mk", source)
            .putLong("mq_updated_$mk", System.currentTimeMillis())
        if (totalTokensOverride != null && totalTokensOverride > 0L && remainingTokensOverride != null) {
            e.putLong("mq_hdr_total_$mk", totalTokensOverride)
            e.putLong("mq_hdr_rem_$mk", remainingTokensOverride.coerceIn(0L, totalTokensOverride))
        }
        e.apply()
    }

    fun getActiveQuotaTelemetryJson(ep: ModelEndpoint): JSONObject {
        val mk = modelMetricKey(ep.providerId, ep.model)
        val customQuotaTotal = prefs.getLong("mq_custom_total_$mk", 0L)
        val hdrTotal = prefs.getLong("mq_hdr_total_$mk", 0L)
        val hdrRem = prefs.getLong("mq_hdr_rem_$mk", -1L)
        val trackedQuotaUsed = prefs.getLong("mq_used_$mk", 0L)
        val liveTotalLabel = prefs.getString("mq_live_total_label_$mk", "").orEmpty()
        val liveRemLabel = prefs.getString("mq_live_rem_label_$mk", "").orEmpty()
        val liveRemPct = prefs.getInt("mq_live_rem_pct_$mk", -1)
        val source = prefs.getString("mq_source_$mk", "").orEmpty()

        val totalTok = when {
            customQuotaTotal > 0L -> customQuotaTotal
            hdrTotal > 0L -> hdrTotal
            else -> ModelQuotaEngine.defaultQuotaTokens(ep.providerId)
        }
        val usedTok = if (customQuotaTotal <= 0L && hdrTotal > 0L && hdrRem >= 0L) {
            (hdrTotal - hdrRem).coerceAtLeast(0L)
        } else {
            trackedQuotaUsed
        }
        val m = ModelQuotaEngine.computeUsageMetrics(totalTok, usedTok)
        val quotaJson = JSONObject().apply {
            put("total", m.total)
            put("used", m.used)
            put("remaining", m.remaining)
            put("totalText", ModelQuotaEngine.formatCompactCount(m.total))
            put("usedText", ModelQuotaEngine.formatCompactCount(m.used))
            put("remainingText", ModelQuotaEngine.formatCompactCount(m.remaining))
            put("usedPct", m.usedPct)
            put("remainingPct", m.remainingPct)
            put("level", m.level)
            put("source", if (customQuotaTotal > 0L) "custom" else if (hdrTotal > 0L) "header" else "tracked")
            put("unit", "tokens")
        }

        return JSONObject().apply {
            put("role", ep.id)
            put("model", ep.model)
            put("providerId", ep.providerId)
            put("freshSessionPerRun", true)
            put("quota", quotaJson)
            if (liveTotalLabel.isNotBlank() && liveRemLabel.isNotBlank() && liveRemPct >= 0) {
                put(
                    "liveBalance",
                    JSONObject()
                        .put("totalLabel", liveTotalLabel)
                        .put("remainingLabel", liveRemLabel)
                        .put("remainingPct", liveRemPct)
                        .put("source", source.ifBlank { "api" }),
                )
            }
        }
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

    // ==================== Focus Sprint Persistence (v1.9.0) ====================

    fun recordFocusSprint(
        minutes: Int,
        todayIso: String = LocalDate.now().toString(),
    ): FocusStats {
        val safeMin = minutes.coerceIn(1, 240)
        val totalMin = prefs.getInt("focus_total_minutes", 0) + safeMin
        val totalSes = prefs.getInt("focus_total_sessions", 0) + 1
        val prevTodayDate = prefs.getString("focus_today_date", "") ?: ""
        val todayMin = if (prevTodayDate == todayIso) {
            prefs.getInt("focus_today_minutes", 0) + safeMin
        } else {
            safeMin
        }
        val dates = readFocusActiveDates().toMutableSet()
        if (todayIso.isNotBlank()) dates.add(todayIso)
        val trimmed = dates.sorted().takeLast(60)
        val arr = JSONArray()
        trimmed.forEach { arr.put(it) }
        prefs.edit()
            .putInt("focus_total_minutes", totalMin)
            .putInt("focus_total_sessions", totalSes)
            .putString("focus_today_date", todayIso)
            .putInt("focus_today_minutes", todayMin)
            .putString("focus_active_dates_json", arr.toString())
            .apply()
        return FocusStats(totalMin, totalSes, todayMin, trimmed)
    }

    fun getFocusStats(todayIso: String = LocalDate.now().toString()): FocusStats {
        val prevTodayDate = prefs.getString("focus_today_date", "") ?: ""
        val todayMin = if (prevTodayDate == todayIso) prefs.getInt("focus_today_minutes", 0) else 0
        return FocusStats(
            totalMinutes = prefs.getInt("focus_total_minutes", 0),
            totalSessions = prefs.getInt("focus_total_sessions", 0),
            todayMinutes = todayMin,
            activeDatesIso = readFocusActiveDates(),
        )
    }

    private fun readFocusActiveDates(): List<String> {
        val raw = prefs.getString("focus_active_dates_json", null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val d = arr.optString(i).trim()
            if (d.isNotEmpty()) out.add(d)
        }
        return out
    }

    companion object {
        fun inferImages(modelId: String): Boolean {
            val l = modelId.lowercase()
            return l.contains("vl") || l.contains("4.6v") || l.contains("4v") ||
                l.contains("vision") || l.contains("gpt-4o") || l.contains("gpt-5") ||
                l.contains("gpt-6") || l.contains("claude") || l.contains("gemini") ||
                l.contains("gemma-4")
        }
    }
}
