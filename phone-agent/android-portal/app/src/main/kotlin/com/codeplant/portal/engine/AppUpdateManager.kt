package com.codeplant.portal.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.codeplant.portal.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Dual-Layer In-App Updater (Fixed-Signature Release APK + Persistent Web Bundle Hot-Update).
 * - Checks GitHub Releases latest manifest with China-friendly mirror fallback.
 * - Downloads silently in background while the user keeps using the app (never force-exits!).
 * - Marks update ready and prompts user with a gentle pulsing "Restart" CTA.
 * - Only applies on user tap:
 *   - Web update: atomically swaps persistent filesDir/web_active/index.html & refreshes UI (survives kill/reopen!).
 *   - APK update: launches FileProvider in-place overwrite install using the fixed release keystore (preserves all data!).
 */
class AppUpdateManager(private val appContext: Context) {

    private val prefs = appContext.getSharedPreferences("codeplant_updater_prefs", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val updatesDir: File
        get() = File(appContext.filesDir, "updates").apply { mkdirs() }

    private val activeWebStorageDir: File
        get() = File(appContext.filesDir, "web_active").apply { mkdirs() }

    private val webPendingDir: File
        get() = File(appContext.filesDir, "web_pending").apply { mkdirs() }

    init {
        // If user installed a newer native APK, invalidate any older web hot-update bundle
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
        put("canInstallPackages", canInstallPackages())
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
        val manifest = fetchManifest(repo)
            ?: return@withContext JSONObject()
                .put("ok", false)
                .put("status", "error")
                .put("error", "无法连接更新服务器（GitHub Release 暂不可达，请检查网络后重试）")
                .put("currentVersion", BuildConfig.VERSION_NAME)
                .put("currentCode", BuildConfig.VERSION_CODE)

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

        val updateType = when {
            remoteCode > BuildConfig.VERSION_CODE -> "apk"
            remoteWebVer.isNotBlank() && remoteWebVer != curWebVer && manifest.optString("webBundleUrl").isNotBlank() -> "web"
            else -> "none"
        }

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
            put("readyToRestart", ready)
            put("canInstallPackages", canInstallPackages())
        }
    }

    suspend fun downloadUpdate(
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long, stage: String) -> Unit,
    ): JSONObject = withContext(Dispatchers.IO) {
        val raw = prefs.getString("cached_manifest", null)
        val manifest = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: fetchManifest(BuildConfig.GITHUB_REPO)
            ?: return@withContext JSONObject().put("ok", false).put("error", "未获取到更新清单，请先点击「检查更新」")

        val remoteCode = manifest.optInt("versionCode", 0)
        val remoteName = manifest.optString("versionName", "")
        val remoteWebVer = manifest.optString("webVersion", remoteName)
        val notes = manifest.optString("notes", "")

        val isApk = remoteCode > BuildConfig.VERSION_CODE
        val targetUrl = if (isApk) manifest.optString("apkUrl") else manifest.optString("webBundleUrl")
        val expectedSha = if (isApk) manifest.optString("apkSha256") else manifest.optString("webSha256")
        if (targetUrl.isBlank()) {
            return@withContext JSONObject().put("ok", false).put("error", "更新清单中缺少下载地址")
        }

        val destFile = if (isApk) {
            File(updatesDir, "CodePlant-v${remoteName.ifBlank { remoteCode.toString() }}.apk")
        } else {
            File(webPendingDir, "index.html")
        }
        val tmpFile = File(destFile.parentFile, "${destFile.name}.part")
        tmpFile.delete()

        onProgress(2, 0L, manifest.optLong("apkSize", 0L), if (isApk) "正在连接更新包..." else "正在获取界面增量包...")

        val urls = buildCandidateUrls(targetUrl)
        var lastErr = "下载失败"
        var downloaded = false

        for (u in urls) {
            val res = downloadFileWithProgress(u, tmpFile, manifest.optLong("apkSize", 0L)) { pct, read, total ->
                onProgress(pct, read, total, if (isApk) "后台下载安装包 $pct%" else "后台下载界面更新 $pct%")
            }
            if (res.first) {
                downloaded = true
                break
            } else {
                lastErr = res.second
                tmpFile.delete()
            }
        }

        if (!downloaded || !tmpFile.exists()) {
            return@withContext JSONObject().put("ok", false).put("error", "更新下载失败：$lastErr")
        }

        onProgress(98, tmpFile.length(), tmpFile.length(), "校验安装包完整性...")
        if (expectedSha.isNotBlank()) {
            val actualSha = sha256Of(tmpFile)
            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                tmpFile.delete()
                return@withContext JSONObject().put("ok", false).put("error", "SHA-256 完整性校验未通过，已丢弃损坏文件，请重试")
            }
        }

        if (destFile.exists()) destFile.delete()
        if (!tmpFile.renameTo(destFile)) {
            tmpFile.copyTo(destFile, overwrite = true)
            tmpFile.delete()
        }

        prefs.edit()
            .putString("pending_type", if (isApk) "apk" else "web")
            .putString("pending_version", if (isApk) remoteName else remoteWebVer)
            .putInt("pending_version_code", remoteCode)
            .putString("pending_notes", notes)
            .putString("pending_apk_path", if (isApk) destFile.absolutePath else "")
            .apply()

        onProgress(100, destFile.length(), destFile.length(), "更新已就绪，点击「立即重启」生效")

        JSONObject().apply {
            put("ok", true)
            put("status", "ready_to_restart")
            put("updateType", if (isApk) "apk" else "web")
            put("version", if (isApk) remoteName else remoteWebVer)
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

        if (type == "web") {
            val src = File(webPendingDir, "index.html")
            val dst = File(activeWebStorageDir, "index.html")
            src.copyTo(dst, overwrite = true)
            src.delete()
            prefs.edit()
                .putString("active_web_version", ver)
                .putInt("active_web_for_code", BuildConfig.VERSION_CODE)
                .apply()
            clearPendingState()
            onReloadWebUi(getWebEntryUrl())
            return JSONObject().put("ok", true).put("mode", "web_reloaded").put("version", ver)
        }

        // Native APK in-place overwrite installation via fixed release signature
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
            context.startActivity(installIntent)
            JSONObject().put("ok", true).put("mode", "apk_installer_launched").put("version", ver)
        }.getOrElse { e ->
            JSONObject().put("ok", false).put("error", "拉起系统安装器失败：${e.message}")
        }
    }

    /**
     * Lists historical GitHub Releases + locally cached versions for the 5-tap Version Rollback drawer (#11).
     */
    suspend fun listReleaseVersions(): JSONObject = withContext(Dispatchers.IO) {
        val repo = BuildConfig.GITHUB_REPO
        val out = org.json.JSONArray()
        val apiBody = httpGetString("https://api.github.com/repos/$repo/releases?per_page=10")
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
     * Rolls back Web UI bundle immediately (zero uninstall needed!) or downloads historical APK for manual install.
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
            for (u in buildCandidateUrls(webBundleUrl)) {
                onProgress(15, 0, 0, "正在拉取 $versionName 界面包...")
                val (ok, err) = downloadFileWithProgress(u, tmpWeb, 200_000L) { pct, r, t ->
                    onProgress(pct, r, t, "下载回溯包 $pct%")
                }
                if (ok) {
                    downloaded = true
                    break
                }
                lastErr = err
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
            for (u in buildCandidateUrls(apkUrl)) {
                onProgress(10, 0, 0, "正在下载 v$versionName 历史安装包...")
                val (ok, err) = downloadFileWithProgress(u, destApk, 8_500_000L) { pct, r, t ->
                    onProgress(pct, r, t, "下载历史 APK $pct%")
                }
                if (ok) {
                    downloaded = true
                    break
                }
                lastErr = err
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

    private fun buildCandidateUrls(rawUrl: String): List<String> {
        val list = mutableListOf(rawUrl)
        if (rawUrl.startsWith("https://github.com/")) {
            list.add("https://ghfast.top/$rawUrl")
            list.add("https://gh-proxy.com/$rawUrl")
        }
        return list
    }

    private fun fetchManifest(repo: String): JSONObject? {
        val directManifest = "https://github.com/$repo/releases/latest/download/update-manifest.json"
        for (url in buildCandidateUrls(directManifest)) {
            val body = httpGetString(url)
            if (!body.isNullOrBlank()) {
                val parsed = runCatching { JSONObject(body) }.getOrNull()
                if (parsed != null && (parsed.has("versionCode") || parsed.has("versionName"))) {
                    return parsed
                }
            }
        }
        // Fallback: GitHub Releases REST API
        val apiBody = httpGetString("https://api.github.com/repos/$repo/releases/latest") ?: return null
        val rel = runCatching { JSONObject(apiBody) }.getOrNull() ?: return null
        val tag = rel.optString("tag_name").removePrefix("v")
        val assets = rel.optJSONArray("assets") ?: return null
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
                httpGetString(mUrl)?.let { runCatching { JSONObject(it) }.getOrNull() }?.let { return it }
            }
        }
        if (tag.isBlank() || apkUrl.isBlank()) return null
        val inferredCode = Regex("Build\\s*(\\d+)").find(rel.optString("name"))?.groupValues?.get(1)?.toIntOrNull()
            ?: (BuildConfig.VERSION_CODE + 1)
        return JSONObject().apply {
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

    private fun httpGetString(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "CodePlant-Android/${BuildConfig.VERSION_NAME}")
            .header("Accept", "application/json, */*")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.string()
        }
    }.getOrNull()

    private fun downloadFileWithProgress(
        url: String,
        dest: File,
        fallbackTotal: Long,
        onProgress: (Int, Long, Long) -> Unit,
    ): Pair<Boolean, String> = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "CodePlant-Android/${BuildConfig.VERSION_NAME}")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use false to "HTTP ${resp.code}"
            val body = resp.body ?: return@use false to "空响应体"
            val total = body.contentLength().takeIf { it > 0 } ?: fallbackTotal
            var read = 0L
            var lastPct = -1
            val buf = ByteArray(16 * 1024)
            body.byteStream().use { input ->
                FileOutputStream(dest).use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        read += n
                        val pct = if (total > 0) ((read * 95) / total).toInt().coerceIn(3, 96) else 50
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct, read, total)
                        }
                    }
                    out.flush()
                }
            }
            (dest.length() > 1024) to ""
        }
    }.getOrElse { e -> false to (e.message ?: e.javaClass.simpleName) }

    private fun sha256Of(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
