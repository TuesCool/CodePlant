package com.codeplant.portal.wechat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.codeplant.portal.BuildConfig
import com.codeplant.portal.engine.CodePlantDb
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

data class NotificationProbeRecord(
    val timestamp: String,
    val chatName: String,
    val actionsCount: Int,
    val wearActionsCount: Int,
    val hasCarExtender: Boolean,
    val replySource: String,
)

/**
 * In-app WeChat diagnostic recorder & local exporter (C06).
 * Exports redacted/structured node tree, notification reply-entry structure, health status, and navigation trace.
 * Saved ONLY locally under app filesDir/exports/ (never uploaded automatically).
 */
object WeChatDiagnostics {

    @Volatile
    private var lastSnapshot: WxSnapshot? = null

    @Volatile
    private var lastSnapshotAt: String = ""

    @Volatile
    private var lastOutcome: String = "尚未执行"

    @Volatile
    private var lastTrace: List<String> = emptyList()

    @Volatile
    private var lastHealthStatus: String = "未检测"

    private val notifProbes = CopyOnWriteArrayList<NotificationProbeRecord>()

    fun recordSnapshot(snap: WxSnapshot) {
        lastSnapshot = snap
        lastSnapshotAt = CodePlantDb.isoNow()
    }

    fun recordTrace(outcome: Outcome, detail: String, trace: List<WxPage>) {
        lastOutcome = "${outcome.labelZh}：${detail.take(160)}"
        lastTrace = trace.map { it.name }
    }

    fun recordHealth(status: String) {
        lastHealthStatus = status
    }

    fun recordNotificationProbe(
        chatName: String,
        actionsCount: Int,
        wearActionsCount: Int,
        hasCarExtender: Boolean,
        replySource: String,
    ) {
        notifProbes.add(
            0,
            NotificationProbeRecord(
                timestamp = CodePlantDb.isoNow(),
                chatName = redactName(chatName),
                actionsCount = actionsCount,
                wearActionsCount = wearActionsCount,
                hasCarExtender = hasCarExtender,
                replySource = replySource,
            ),
        )
        while (notifProbes.size > 20) {
            notifProbes.removeAt(notifProbes.size - 1)
        }
    }

    fun getWeChatVersion(context: Context): String = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(WxPageClassifier.WECHAT_PKG, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(WxPageClassifier.WECHAT_PKG, 0)
        }
        "${info.versionName ?: "unknown"} (${info.longVersionCode})"
    }.getOrDefault("未安装或无法读取")

    fun summaryJson(context: Context): JSONObject = JSONObject().apply {
        val snap = lastSnapshot
        val latestProbe = notifProbes.firstOrNull()
        put("codeplantVersion", "${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})")
        put("wechatVersion", getWeChatVersion(context))
        put("healthStatus", lastHealthStatus)
        put("lastPage", snap?.page?.name ?: "NONE")
        put("lastNodeCount", snap?.nodes?.size ?: 0)
        put("lastLabeledCount", snap?.nodes?.count { it.label.isNotEmpty() } ?: 0)
        put("lastOutcome", lastOutcome)
        put("lastTrace", JSONArray(lastTrace))
        put(
            "lastNotifProbe",
            if (latestProbe != null) {
                "actions=${latestProbe.actionsCount}, wear=${latestProbe.wearActionsCount}, car=${latestProbe.hasCarExtender}, source=${latestProbe.replySource}"
            } else {
                "暂无微信通知样本"
            },
        )
    }

    fun exportReport(context: Context, liveSnapshot: WxSnapshot? = null): JSONObject {
        if (liveSnapshot != null) recordSnapshot(liveSnapshot)
        val snap = lastSnapshot
        val reportObj = JSONObject().apply {
            put("exportedAt", CodePlantDb.isoNow())
            put("codeplantVersion", "${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})")
            put("androidSdk", Build.VERSION.SDK_INT)
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("wechatVersion", getWeChatVersion(context))
            put("healthStatus", lastHealthStatus)
            put("lastOutcome", lastOutcome)
            put("lastTrace", JSONArray(lastTrace))
            put(
                "notificationProbes",
                JSONArray().apply {
                    notifProbes.forEach { p ->
                        put(
                            JSONObject()
                                .put("time", p.timestamp)
                                .put("chat", p.chatName)
                                .put("actions", p.actionsCount)
                                .put("wearActions", p.wearActionsCount)
                                .put("hasCarExtender", p.hasCarExtender)
                                .put("replySource", p.replySource),
                        )
                    }
                },
            )
            put(
                "nodeSnapshot",
                JSONObject().apply {
                    put("capturedAt", lastSnapshotAt)
                    put("pkg", snap?.pkg.orEmpty())
                    put("page", snap?.page?.name ?: "NONE")
                    put("title", snap?.title.orEmpty())
                    put("onChatsTab", snap?.onChatsTab ?: false)
                    put("totalNodes", snap?.nodes?.size ?: 0)
                    put("labeledNodes", snap?.nodes?.count { it.label.isNotEmpty() } ?: 0)
                    put(
                        "nodes",
                        JSONArray().apply {
                            snap?.nodes?.take(120)?.forEach { n ->
                                put(
                                    JSONObject()
                                        .put("label", n.label.take(40))
                                        .put("cx", "%.3f".format(n.cx))
                                        .put("cy", "%.3f".format(n.cy))
                                        .put("editable", n.editable)
                                        .put("clickable", n.clickable)
                                        .put("selected", n.selected)
                                        .put("viewId", n.viewId.substringAfterLast("/")),
                                )
                            }
                        },
                    )
                },
            )
        }

        val pretty = reportObj.toString(2)
        val dir = File(context.filesDir, "exports").apply { mkdirs() }
        val file = File(dir, "wechat-diag-${CodePlantDb.todayDateStr()}.json")
        file.writeText(pretty, Charsets.UTF_8)

        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("codeplant_wechat_diag", pretty))
        }

        return JSONObject()
            .put("ok", true)
            .put("filePath", file.absolutePath)
            .put("report", pretty)
            .put("message", "已导出微信诊断报告（含节点树、通知结构与执行轨迹）到 ${file.name} 并复制到剪贴板，注意勿上传含隐私的原文。")
    }

    private fun redactName(raw: String): String {
        val t = raw.trim()
        if (t.length <= 1) return t
        return "${t.first()}***(${t.length}字)"
    }
}
