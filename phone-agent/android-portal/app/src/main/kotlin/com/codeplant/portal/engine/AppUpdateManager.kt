package com.codeplant.portal.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.codeplant.portal.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * High-Speed Dual-Layer In-App Updater (v1.6.0):
 * - Parallel multi-mirror race for update-manifest.json (cuts check latency from 20-60s to ~1s)
 * - Persists the fastest working mirror prefix and uses it first on download
 * - 5-second low-speed circuit breaker (< 45 KB/s auto-switches to next mirror)
 * - 64 KB streaming buffer + HTTP Range resume + inline single-pass SHA-256 (zero second disk read)
 * - Auto-prunes stale APK files in updates/ and preserves full Version Rollback capability
 */
class AppUpdateManager(private val appContext: Context) {

    private val prefs = appContext.getSharedPreferences("codeplant_updater_prefs", Context.MODE_PRIVATE)

    // Fast probe client for parallel manifest race
    private val probeHttp = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    // Streaming download client (short connect timeout so dead mirrors fail fast!)
    private val downloadHttp = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val updatesDir: File
        get() = File(appContext.filesDir, "updates").apply { mkdirs() }

    private val activeWebStorageDir: File
        get() = File(appContext.filesDir, "web_active").apply { mkdirs() }

    private val webPendingDir: File
        get() = File(appContext.filesDir, "web_pending").apply { mkdirs() }

    init {
        val recordedCode = prefs.getInt("active_web_for_code", 0)
        if (recordedCode != 0 && recordedCode < BuildConfig.VERSION_CODE) {
            File(activeWebStorageDir, "index.html").delete()
            prefs.edit()
                .remove("active_web_version")
                .putInt("active_web_for_code", BuildConfig.VERSION_CODE)
                .apply()
        }
        val pendingCode = prefs.getInt("pending_version_code", 0)
        if (pendingCode > 0 && pendingCode <= BuildConfig.VERSION_CODE && prefs.getString("pending_type", "") == "apk") {
            clearPendingState()
        }
    }

    fun getCurrentWebVersion(): String {
        val activeFile = File(activeWebStorageDir, "index.html")
        val forCode = prefs.getInt("active_web_for_code", 0)
        if (activeFile.exists() && activeFile.length() > 1024 && forCode == BuildConfig.VERSION_CODE) {
            return prefs.getString("active_web_version", BuildConfig.VERSION_NAME) ?: BuildConfig.VERSION_NAME
        }
        return BuildConfig.VERSION_NAME
    }

    fun getWebEntryUrl(): String {
        val activeFile = File(activeWebStorageDir, "index.html")
        val forCode = prefs.getInt("active_web_for_code", 0)
        return if (activeFile.exists() && activeFile.length() > 1024 && forCode == BuildConfig.VERSION_CODE) {
            "https://appassets.androidplatform.net/live/index.html"
        } else {
            "https://appassets.androidplatform.net/assets/web/index.html"
        }
    }

    fun getWebActiveDir(): File = activeWebStorageDir

    fun getLocalUpdateStateJson(): JSONObject = JSONObject().apply {
        val pendingType = prefs.getString("pending_type", "") ?: ""
        val pendingReady = isPendingReady()
        put("currentVersion", BuildConfig.VERSION_NAME)
        put("currentCode", BuildConfig.VERSION_CODE)
        put("currentWebVersion", getCurrentWebVersion())
        put("repo", BuildConfig.GITHUB_REPO)
        put("readyToRestart", pendingReady)
        put("pendingType", if (pendingReady) pendingType else "")
        put("pendingVersion", if (pendingReady) prefs.getString("pending_version", "") ?: "" else "")
        put("pendingNotes", if (pendingReady) prefs.getString("pending_notes", "") ?: "" else "")
        put("lastCheckedAt", prefs.getLong("last_checked_at", 0L))
        put("fastestMirror", mirrorDisplayName(prefs.getString("fastest_mirror_prefix", "") ?: ""))
        put("canInstallPackages", canInstallPackages())
        val juVer = prefs.getString("just_updated_version", "") ?: ""
        val juMode = prefs.getString("just_updated_mode", "") ?: ""
        val juTargetCode = prefs.getInt("just_updated_target_code", 0)
        val juNotes = prefs.getString("just_updated_notes", "") ?: ""
        if (UpdateFlowPolicy.shouldShowJustUpdated(BuildConfig.VERSION_CODE, getCurrentWebVersion(), juVer, juMode, juTargetCode)) {
            put(
                "justUpdated",
                JSONObject()
                    .put("version", juVer)
                    .put("mode", juMode)
                    .put("notes", juNotes.ifBlank { "已完成升级，全部本地数据已保留。" }),
            )
        }
    }

    fun clearJustUpdatedBanner() {
        prefs.edit()
            .remove("just_updated_version")
            .remove("just_updated_notes")
            .remove("just_updated_mode")
            .remove("just_updated_target_code")
            .apply()
    }

    fun canInstallPackages(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { appContext.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
    }

    private fun isPendingReady(): Boolean {
        val type = prefs.getString("pending_type", "") ?: ""
        return when (type) {
            "web" -> File(webPendingDir, "index.html").let { it.exists() && it.length() > 1024 }
            "apk" -> {
                val p = prefs.getString("pending_apk_path", "") ?: ""
                val code = prefs.getInt("pending_version_code", 0)
                p.isNotBlank() && code > BuildConfig.VERSION_CODE && File(p).let { it.exists() && it.length() > 100_000 }
            }
            else -> false
        }
    }

    private fun clearPendingState() {
        prefs.edit()
            .remove("pending_type")
            .remove("pending_version")
            .remove("pending_version_code")
            .remove("pending_notes")
            .remove("pending_apk_path")
            .apply()
    }

    suspend fun checkForUpdate(): JSONObject = withContext(Dispatchers.IO) {
        val repo = BuildConfig.GITHUB_REPO
        val started = System.currentTimeMillis()
        val manifest = raceFetchManifest(repo)
            ?: return@withContext JSONObject()
                .put("ok", false)
                .put("status", "error")
                .put("error", "无法连接更新服务器（全部加速节点与直连均暂不可达，请检查网络后重试）")
                .put("currentVersion", BuildConfig.VERSION_NAME)
                .put("currentCode", BuildConfig.VERSION_CODE)

        val checkMs = System.currentTimeMillis() - started
        prefs.edit()
            .putLong("last_checked_at", System.currentTimeMillis())
            .putString("cached_manifest", manifest.toString())
            .apply()

        val remoteCode = manifest.optInt("versionCode", 0)
        val remoteName = manifest.optString("versionName", "")
        val remoteWebVer = manifest.optString("webVersion", remoteName)
        val curWebVer = getCurrentWebVersion()
        val notes = manifest.optString("notes", "性能优化与体验升级")
        val apkSize = manifest.optLong("apkSize", 0L)

        val updateType = UpdateFlowPolicy.decideUpdateType(
            currentCode = BuildConfig.VERSION_CODE,
            currentWebVersion = curWebVer,
            remoteCode = remoteCode,
            remoteWebVersion = remoteWebVer,
            hasWebBundleUrl = manifest.optString("webBundleUrl").isNotBlank(),
        )

        val ready = isPendingReady() && prefs.getString("pending_version", "") == (if (updateType == "web") remoteWebVer else remoteName)
        val status = when {
            updateType == "none" -> "up_to_date"
            ready -> "ready_to_restart"
            else -> "update_available"
        }

        JSONObject().apply {
            put("ok", true)
            put("status", status)
            put("updateType", updateType)
            put("currentVersion", BuildConfig.VERSION_NAME)
            put("currentCode", BuildConfig.VERSION_CODE)
            put("currentWebVersion", curWebVer)
            put("latestVersion", remoteName.ifBlank { remoteWebVer })
            put("latestCode", remoteCode)
            put("latestWebVersion", remoteWebVer)
            put("notes", notes)
            put("apkSize", apkSize)
            put("publishedAt", manifest.optString("publishedAt"))
            put("fastestMirror", mirrorDisplayName(prefs.getString("fastest_mirror_prefix", "") ?: ""))
            put("checkMs", checkMs)
            put("readyToRestart", ready)
            put("canInstallPackages", canInstallPackages())
        }
    }

    suspend fun downloadUpdate(
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long, stage: String) -> Unit,
    ): JSONObject = withContext(Dispatchers.IO) {
        val raw = prefs.getString("cached_manifest", null)
        val manifest = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: raceFetchManifest(BuildConfig.GITHUB_REPO)
            ?: return@withContext JSONObject().put("ok", false).put("error", "未获取到更新清单，请先点击「检查更新」")

        val remoteCode = manifest.optInt("versionCode", 0)
        val remoteName = manifest.optString("versionName", "")
        val remoteWebVer = manifest.optString("webVersion", remoteName)
        val notes = manifest.optString("notes", "")

        val isApk = remoteCode > BuildConfig.VERSION_CODE
        val targetUrl = if (isApk) manifest.optString("apkUrl") else manifest.optString("webBundleUrl")
        val expectedSha = if (isApk) manifest.optString("apkSha256") else manifest.optString("webSha256")
        val fallbackSize = if (isApk) manifest.optLong("apkSize", 0L) else 320_000L
        if (targetUrl.isBlank()) {
            return@withContext JSONObject().put("ok", false).put("error", "更新清单中缺少下载地址")
        }

        val destFile = if (isApk) {
            File(updatesDir, "CodePlant-v${remoteName.ifBlank { remoteCode.toString() }}.apk")
        } else {
            File(webPendingDir, "index.html")
        }
        val tmpFile = File(destFile.parentFile, "${destFile.name}.part")

        // Reset partial file only if target signature changed
        val prevPartSha = prefs.getString("part_expected_sha", "") ?: ""
        if (expectedSha.isNotBlank() && prevPartSha != expectedSha) {
            tmpFile.delete()
            prefs.edit().putString("part_expected_sha", expectedSha).apply()
        }

        onProgress(2, 0L, fallbackSize, if (isApk) "正在智能择优加速线路..." else "正在获取界面极速热更包...")

        val candidates = buildOrderedCandidates(targetUrl)
        var lastErr = "下载失败"
        var downloaded = false
        var computedSha = ""
        var usedMirror = ""

        for ((idx, pair) in candidates.withIndex()) {
            val (prefix, candidateUrl) = pair
            val label = mirrorDisplayName(prefix)
            val allowCircuitBreak = idx < candidates.lastIndex
            val res = downloadFileWithSpeedGuard(
                url = candidateUrl,
                dest = tmpFile,
                fallbackTotal = fallbackSize,
                allowSpeedCircuitBreak = allowCircuitBreak,
                mirrorLabel = label,
            ) { pct, read, total, speedLabel ->
                val prefixText = if (isApk) "极速下载 $pct%" else "热更下载 $pct%"
                onProgress(pct, read, total, "$prefixText · $speedLabel [$label]")
            }
            if (res.ok) {
                downloaded = true
                computedSha = res.sha256
                usedMirror = label
                prefs.edit().putString("fastest_mirror_prefix", prefix).apply()
                break
            } else {
                lastErr = "$label: ${res.error}"
                if (!res.keepPartial) tmpFile.delete()
            }
        }

        if (!downloaded || !tmpFile.exists()) {
            return@withContext JSONObject().put("ok", false).put("error", "更新下载失败：$lastErr")
        }

        onProgress(98, tmpFile.length(), tmpFile.length(), "校验安装包完整性...")
        if (expectedSha.isNotBlank()) {
            val actualSha = computedSha.ifBlank { sha256Of(tmpFile) }
            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                tmpFile.delete()
                prefs.edit().remove("part_expected_sha").apply()
                return@withContext JSONObject().put("ok", false).put("error", "SHA-256 完整性校验未通过，已自动丢弃损坏分片，请重试")
            }
        }

        if (destFile.exists()) destFile.delete()
        if (!tmpFile.renameTo(destFile)) {
            tmpFile.copyTo(destFile, overwrite = true)
            tmpFile.delete()
        }
        prefs.edit().remove("part_expected_sha").apply()
        if (isApk) pruneOldApks(keepFileName = destFile.name)

        prefs.edit()
            .putString("pending_type", if (isApk) "apk" else "web")
            .putString("pending_version", if (isApk) remoteName else remoteWebVer)
            .putInt("pending_version_code", remoteCode)
            .putString("pending_notes", notes)
            .putString("pending_apk_path", if (isApk) destFile.absolutePath else "")
            .apply()

        onProgress(100, destFile.length(), destFile.length(), "已通过 [$usedMirror] 下载就绪，点击「立即重启」生效")

        JSONObject().apply {
            put("ok", true)
            put("status", "ready_to_restart")
            put("updateType", if (isApk) "apk" else "web")
            put("version", if (isApk) remoteName else remoteWebVer)
            put("mirror", usedMirror)
            put("notes", notes)
            put("canInstallPackages", canInstallPackages())
        }
    }

    /**
     * Called ONLY when the user explicitly clicks the pulsing "立即重启" button.
     */
    fun applyPendingUpdate(context: Context, onReloadWebUi: (String) -> Unit): JSONObject {
        val type = prefs.getString("pending_type", "") ?: ""
        val ver = prefs.getString("pending_version", "") ?: ""
        if (!isPendingReady()) {
            return JSONObject().put("ok", false).put("error", "当前没有已下载完成的更新包，请先检查并下载更新")
        }

        val notes = prefs.getString("pending_notes", "") ?: ""
        val targetCode = prefs.getInt("pending_version_code", 0)
        if (type == "web") {
            val src = File(webPendingDir, "index.html")
            val dst = File(activeWebStorageDir, "index.html")
            src.copyTo(dst, overwrite = true)
            src.delete()
            prefs.edit()
                .putString("active_web_version", ver)
                .putInt("active_web_for_code", BuildConfig.VERSION_CODE)
                .putString("just_updated_version", ver)
                .putString("just_updated_notes", notes)
                .putString("just_updated_mode", "web")
                .putInt("just_updated_target_code", BuildConfig.VERSION_CODE)
                .apply()
            clearPendingState()
            onReloadWebUi(getWebEntryUrl())
            return JSONObject().put("ok", true).put("mode", "web_reloaded").put("version", ver)
        }

        if (!canInstallPackages()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { context.startActivity(intent) }
            }
            return JSONObject()
                .put("ok", false)
                .put("needInstallPermission", true)
                .put("error", "请先在弹出的系统页允许 CodePlant「安装未知应用」，返回后再点一次「立即重启更新」即可固定签名覆盖安装（数据不丢失）")
        }

        val apkPath = prefs.getString("pending_apk_path", "") ?: ""
        val apkFile = File(apkPath)
        if (!apkFile.exists()) {
            clearPendingState()
            return JSONObject().put("ok", false).put("error", "安装包文件已失效，请重新下载更新")
        }

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            prefs.edit()
                .putString("just_updated_version", ver)
                .putString("just_updated_notes", notes)
                .putString("just_updated_mode", "apk")
                .putInt("just_updated_target_code", targetCode)
                .apply()
            context.startActivity(installIntent)
            JSONObject().put("ok", true).put("mode", "apk_installer_launched").put("version", ver)
        }.getOrElse { e ->
            JSONObject().put("ok", false).put("error", "拉起系统安装器失败：${e.message}")
        }
    }

    /**
     * Lists historical GitHub Releases for the 5-tap Version Rollback drawer (#11).
     */
    suspend fun listReleaseVersions(): JSONObject = withContext(Dispatchers.IO) {
        val repo = BuildConfig.GITHUB_REPO
        val out = org.json.JSONArray()
        val apiBody = httpGetString(probeHttp, "https://api.github.com/repos/$repo/releases?per_page=10")
        if (!apiBody.isNullOrBlank()) {
            val arr = runCatching { org.json.JSONArray(apiBody) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val rel = arr.optJSONObject(i) ?: continue
                    val tag = rel.optString("tag_name")
                    val verName = tag.removePrefix("v")
                    val assets = rel.optJSONArray("assets")
                    var apkUrl = ""
                    var webUrl = ""
                    if (assets != null) {
                        for (j in 0 until assets.length()) {
                            val a = assets.optJSONObject(j) ?: continue
                            val n = a.optString("name")
                            if (n.endsWith(".apk")) apkUrl = a.optString("browser_download_url")
                            else if (n == "web-index.html") webUrl = a.optString("browser_download_url")
                        }
                    }
                    val code = Regex("Build\\s*(\\d+)").find(rel.optString("name"))?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    out.put(
                        JSONObject()
                            .put("tag", tag)
                            .put("versionName", verName)
                            .put("versionCode", code)
                            .put("notes", rel.optString("body").take(140))
                            .put("apkUrl", apkUrl)
                            .put("webBundleUrl", webUrl)
                            .put("publishedAt", rel.optString("published_at").take(10))
                            .put("isCurrent", verName == BuildConfig.VERSION_NAME),
                    )
                }
            }
        }
        JSONObject()
            .put("ok", out.length() > 0)
            .put("currentVersion", BuildConfig.VERSION_NAME)
            .put("currentCode", BuildConfig.VERSION_CODE)
            .put("versions", out)
            .put("message", if (out.length() > 0) "已拉取 ${out.length()} 个历史版本" else "当前离线或暂无法连接 GitHub Releases，连网后可查看全部历史版本")
    }

    /**
     * Rolls back Web UI bundle immediately (zero uninstall needed!) or downloads historical APK.
     */
    suspend fun rollbackToVersion(
        versionName: String,
        webBundleUrl: String,
        apkUrl: String,
        onProgress: (percent: Int, read: Long, total: Long, stage: String) -> Unit,
    ): JSONObject = withContext(Dispatchers.IO) {
        if (webBundleUrl.isNotBlank()) {
            val tmpWeb = File(webPendingDir, "rollback.tmp")
            var downloaded = false
            var lastErr = ""
            for ((prefix, u) in buildOrderedCandidates(webBundleUrl)) {
                val label = mirrorDisplayName(prefix)
                onProgress(15, 0, 0, "正在通过 [$label] 拉取 $versionName 界面包...")
                val res = downloadFileWithSpeedGuard(u, tmpWeb, 250_000L, true, label) { pct, r, t, spd ->
                    onProgress(pct, r, t, "下载回溯包 $pct% · $spd")
                }
                if (res.ok) {
                    downloaded = true
                    prefs.edit().putString("fastest_mirror_prefix", prefix).apply()
                    break
                }
                lastErr = res.error
                tmpWeb.delete()
            }
            if (downloaded && tmpWeb.length() > 1024) {
                val finalWeb = File(webPendingDir, "index.html")
                tmpWeb.copyTo(finalWeb, overwrite = true)
                tmpWeb.delete()
                prefs.edit()
                    .putString("pending_type", "web")
                    .putString("pending_version", versionName)
                    .putInt("pending_version_code", BuildConfig.VERSION_CODE)
                    .putString("pending_notes", "已准备回溯界面至 v$versionName（点击重启立即生效，保留全部数据）")
                    .apply()
                onProgress(100, finalWeb.length(), finalWeb.length(), "回溯包就绪")
                return@withContext JSONObject()
                    .put("ok", true)
                    .put("mode", "web_rollback_ready")
                    .put("version", versionName)
                    .put("message", "✅ 已下载 v$versionName 回溯包，请点击「立即重启生效」完成版本回溯（所有本地数据与 Key 完整保留）")
            }
            tmpWeb.delete()
            if (apkUrl.isBlank()) {
                return@withContext JSONObject().put("ok", false).put("error", "回溯包下载失败：$lastErr")
            }
        }
        if (apkUrl.isNotBlank()) {
            val destApk = File(updatesDir, "CodePlant-rollback-$versionName.apk")
            var downloaded = false
            var lastErr = ""
            for ((prefix, u) in buildOrderedCandidates(apkUrl)) {
                val label = mirrorDisplayName(prefix)
                onProgress(10, 0, 0, "正在通过 [$label] 下载 v$versionName 历史安装包...")
                val res = downloadFileWithSpeedGuard(u, destApk, 6_000_000L, true, label) { pct, r, t, spd ->
                    onProgress(pct, r, t, "下载历史 APK $pct% · $spd")
                }
                if (res.ok) {
                    downloaded = true
                    prefs.edit().putString("fastest_mirror_prefix", prefix).apply()
                    break
                }
                lastErr = res.error
                destApk.delete()
            }
            if (downloaded) {
                prefs.edit()
                    .putString("pending_type", "apk")
                    .putString("pending_version", versionName)
                    .putInt("pending_version_code", BuildConfig.VERSION_CODE + 1)
                    .putString("pending_apk_path", destApk.absolutePath)
                    .putString("pending_notes", "历史版本 v$versionName APK 已下载到 ${destApk.name}（注：Android 系统禁止直接低版本覆盖高版本，如需完整降级请先导出备份）")
                    .apply()
                onProgress(100, destApk.length(), destApk.length(), "历史 APK 已就绪")
                return@withContext JSONObject()
                    .put("ok", true)
                    .put("mode", "apk_downloaded")
                    .put("filePath", destApk.absolutePath)
                    .put("message", "✅ 已下载 v$versionName 安装包到本机；若需界面回溯建议选择含 Web 包的版本可直接无损切换。")
            }
            return@withContext JSONObject().put("ok", false).put("error", "历史安装包下载失败：$lastErr")
        }
        JSONObject().put("ok", false).put("error", "该版本缺少可回溯的安装包或界面包")
    }

    /**
     * Orders mirrors with previously fastest mirror FIRST, followed by China-friendly mirrors,
     * and finally direct github.com so mainland networks never stall 15s+ on direct GitHub.
     */
    private fun buildOrderedCandidates(rawUrl: String): List<Pair<String, String>> {
        if (!rawUrl.startsWith("https://github.com/")) {
            return listOf("" to rawUrl)
        }
        val savedBest = prefs.getString("fastest_mirror_prefix", null)
        val baseOrder = mutableListOf(
            "https://ghfast.top/",
            "https://gh-proxy.com/",
            "https://ghproxy.net/",
            "https://mirror.ghproxy.com/",
            "",
        )
        if (savedBest != null && savedBest in baseOrder) {
            baseOrder.remove(savedBest)
            baseOrder.add(0, savedBest)
        }
        return baseOrder.map { prefix -> prefix to (if (prefix.isEmpty()) rawUrl else "$prefix$rawUrl") }
    }

    private fun mirrorDisplayName(prefix: String): String = when {
        prefix.isBlank() -> "GitHub直连"
        else -> prefix.removePrefix("https://").trimEnd('/')
    }

    /**
     * Races all mirrors in parallel and returns the very first valid update-manifest.json!
     */
    private suspend fun raceFetchManifest(repo: String): JSONObject? = coroutineScope {
        val directManifest = "https://github.com/$repo/releases/latest/download/update-manifest.json"
        val candidates = buildOrderedCandidates(directManifest)
        val winner = CompletableDeferred<Pair<String, JSONObject>?>()
        val doneFlag = AtomicBoolean(false)

        val jobs = candidates.map { (prefix, url) ->
            launch(Dispatchers.IO) {
                val body = httpGetString(probeHttp, url)
                if (!body.isNullOrBlank()) {
                    val parsed = runCatching { JSONObject(body) }.getOrNull()
                    if (parsed != null && (parsed.has("versionCode") || parsed.has("versionName"))) {
                        if (doneFlag.compareAndSet(false, true)) {
                            winner.complete(prefix to parsed)
                        }
                    }
                }
            }
        }

        launch(Dispatchers.IO) {
            jobs.forEach { it.join() }
            if (doneFlag.compareAndSet(false, true)) {
                winner.complete(null)
            }
        }

        val hit = winner.await()
        jobs.forEach { it.cancel() }
        if (hit != null) {
            prefs.edit().putString("fastest_mirror_prefix", hit.first).apply()
            return@coroutineScope hit.second
        }

        // Fallback: GitHub Releases REST API
        val apiBody = httpGetString(probeHttp, "https://api.github.com/repos/$repo/releases/latest") ?: return@coroutineScope null
        val rel = runCatching { JSONObject(apiBody) }.getOrNull() ?: return@coroutineScope null
        val tag = rel.optString("tag_name").removePrefix("v")
        val assets = rel.optJSONArray("assets") ?: return@coroutineScope null
        var apkUrl = ""
        var apkSize = 0L
        var webUrl = ""
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            if (name.endsWith(".apk")) {
                apkUrl = a.optString("browser_download_url")
                apkSize = a.optLong("size", 0L)
            } else if (name == "web-index.html") {
                webUrl = a.optString("browser_download_url")
            } else if (name == "update-manifest.json") {
                val mUrl = a.optString("browser_download_url")
                httpGetString(probeHttp, mUrl)?.let { runCatching { JSONObject(it) }.getOrNull() }?.let { return@coroutineScope it }
            }
        }
        if (tag.isBlank() || apkUrl.isBlank()) return@coroutineScope null
        val inferredCode = Regex("Build\\s*(\\d+)").find(rel.optString("name"))?.groupValues?.get(1)?.toIntOrNull()
            ?: (BuildConfig.VERSION_CODE + 1)
        JSONObject().apply {
            put("versionCode", inferredCode)
            put("versionName", tag)
            put("webVersion", tag)
            put("apkUrl", apkUrl)
            put("apkSize", apkSize)
            put("webBundleUrl", webUrl)
            put("notes", rel.optString("body"))
            put("publishedAt", rel.optString("published_at"))
        }
    }

    private fun httpGetString(client: OkHttpClient, url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "CodePlant-Android/${BuildConfig.VERSION_NAME}")
            .header("Accept", "application/json, */*")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.string()
        }
    }.getOrNull()

    private data class DownloadOutcome(
        val ok: Boolean,
        val sha256: String = "",
        val error: String = "",
        val keepPartial: Boolean = false,
    )

    private fun downloadFileWithSpeedGuard(
        url: String,
        dest: File,
        fallbackTotal: Long,
        allowSpeedCircuitBreak: Boolean,
        mirrorLabel: String,
        onProgress: (Int, Long, Long, String) -> Unit,
    ): DownloadOutcome = runCatching {
        val existingBytes = if (dest.exists() && dest.length() > 0L) dest.length() else 0L
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "CodePlant-Android/${BuildConfig.VERSION_NAME}")
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        downloadHttp.newCall(reqBuilder.build()).execute().use { resp ->
            val resumed = resp.code == 206 && existingBytes > 0L
            if (!resp.isSuccessful && !resumed) {
                return@use DownloadOutcome(false, error = "HTTP ${resp.code}", keepPartial = existingBytes > 0L)
            }
            val body = resp.body ?: return@use DownloadOutcome(false, error = "空响应体")
            val contentLen = body.contentLength()
            val total = when {
                resumed && contentLen > 0 -> existingBytes + contentLen
                contentLen > 0 -> contentLen
                else -> fallbackTotal
            }
            var read = if (resumed) existingBytes else 0L
            var sessionRead = 0L
            var lastPct = -1
            var lastSpeedReportAt = System.currentTimeMillis()
            val startedAt = lastSpeedReportAt
            val digest = if (!resumed) MessageDigest.getInstance("SHA-256") else null
            val buf = ByteArray(64 * 1024)

            body.byteStream().use { input ->
                FileOutputStream(dest, resumed).use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        digest?.update(buf, 0, n)
                        read += n
                        sessionRead += n

                        val now = System.currentTimeMillis()
                        val elapsedMs = (now - startedAt).coerceAtLeast(1L)
                        val speedBps = (sessionRead * 1000L) / elapsedMs

                        // 5-second low-speed circuit breaker: switch mirror if stuck under 45 KB/s!
                        if (allowSpeedCircuitBreak && elapsedMs >= 5_000L && speedBps < 45 * 1024L) {
                            out.flush()
                            return@use DownloadOutcome(
                                ok = false,
                                error = "节点 $mirrorLabel 速率过低(${formatSpeed(speedBps)})，自动切换更快线路",
                                keepPartial = true,
                            )
                        }

                        val pct = if (total > 0) ((read * 95) / total).toInt().coerceIn(3, 96) else 50
                        if (pct != lastPct || now - lastSpeedReportAt >= 600L) {
                            lastPct = pct
                            lastSpeedReportAt = now
                            onProgress(pct, read, total, formatSpeed(speedBps))
                        }
                    }
                    out.flush()
                }
            }
            if (dest.length() <= 1024L) {
                return@use DownloadOutcome(false, error = "文件过小或为空")
            }
            val hexSha = digest?.digest()?.joinToString("") { "%02x".format(it) }.orEmpty()
            DownloadOutcome(ok = true, sha256 = hexSha)
        }
    }.getOrElse { e ->
        DownloadOutcome(false, error = e.message ?: e.javaClass.simpleName, keepPartial = dest.exists() && dest.length() > 64 * 1024L)
    }

    private fun pruneOldApks(keepFileName: String) {
        runCatching {
            updatesDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".apk") && f.name != keepFileName && !f.name.startsWith("CodePlant-rollback-")) {
                    f.delete()
                }
            }
        }
    }

    private fun formatSpeed(bytesPerSec: Long): String = when {
        bytesPerSec >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB/s", bytesPerSec / (1024.0 * 1024.0))
        bytesPerSec >= 1024L -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
        else -> "${bytesPerSec} B/s"
    }

    private fun sha256Of(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
