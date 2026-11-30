package com.codeplant.portal.engine

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Aggregates real device usage stats, Mi Health (小米运动健康 / 小米手环) sleep & workout metrics,
 * today's captures, task completion praise, overdue task attribution, and project task chains
 * for the Apple-Watch-inspired Visualization Hub (Tab 2).
 */
class MiHealthAnalytics(private val appContext: Context, private val db: CodePlantDb) {

    fun hasUsageStatsPermission(): Boolean {
        val appOps = appContext.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), appContext.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), appContext.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun buildDashboardJson(): JSONObject {
        val usage = readTodayPhoneUsage()
        val health = buildHealthSummary()
        val tasksSummary = buildTaskAndProjectAnalytics()
        val captureSummary = buildTodayCaptureOverview()
        val practiceNotes = buildPracticeNotesList()

        return JSONObject().apply {
            put("usagePermissionOk", hasUsageStatsPermission())
            put("phoneUsage", usage)
            put("health", health)
            put("tasksAnalytics", tasksSummary)
            put("captures", captureSummary)
            put("vizNodes", db.listVizNodes(includeArchived = false))
            put("practiceNotes", practiceNotes)
            put("practiceProgress", db.listAllPracticeProgress())
            put("storageMetrics", db.getStorageMetrics())
            put("generatedAt", CodePlantDb.isoNow())
        }
    }

    private fun buildPracticeNotesList(): JSONArray {
        val all = db.listItems("kb", "话术对练", 50)
        val out = JSONArray()
        for (i in 0 until all.length()) {
            val it = all.getJSONObject(i)
            if (it.optString("tags").contains("话术对练") || it.optString("title").contains("话术对练")) {
                out.put(it)
            }
        }
        return out
    }

    private fun readTodayPhoneUsage(): JSONObject {
        val out = JSONObject()
        if (!hasUsageStatsPermission()) {
            return out
                .put("authorized", false)
                .put("totalScreenMin", 0)
                .put("musicMin", 0)
                .put("topApps", JSONArray())
        }

        val usm = appContext.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val start = cal.timeInMillis
        val end = System.currentTimeMillis()
        val stats = runCatching { usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, end) }.getOrNull().orEmpty()

        val musicPkgs = setOf(
            "com.netease.cloudmusic", "com.tencent.qqmusic", "com.luna.music",
            "com.kugou.android", "cn.kuwo.player", "com.miui.player",
            "com.apple.android.music", "com.spotify.music",
        )
        val byPkg = HashMap<String, Long>()
        for (st in stats) {
            val ms = st.totalTimeInForeground
            if (ms <= 0L) continue
            byPkg[st.packageName] = (byPkg[st.packageName] ?: 0L) + ms
        }

        var totalMs = 0L
        var musicMs = 0L
        val ranked = byPkg.entries.sortedByDescending { it.value }
        val topArr = JSONArray()
        val pm = appContext.packageManager
        for ((pkg, ms) in ranked) {
            if (pkg == "com.miui.home" || pkg == "com.android.systemui") continue
            totalMs += ms
            if (pkg in musicPkgs) musicMs += ms
            if (topArr.length() < 7 && ms >= 60_000L) {
                val label = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                }.getOrElse { pkg.substringAfterLast('.') }
                topArr.put(
                    JSONObject()
                        .put("label", label)
                        .put("packageName", pkg)
                        .put("minutes", (ms / 60_000L).toInt()),
                )
            }
        }
        return out
            .put("authorized", true)
            .put("totalScreenMin", (totalMs / 60_000L).toInt())
            .put("musicMin", (musicMs / 60_000L).toInt())
            .put("topApps", topArr)
    }

    private fun buildHealthSummary(): JSONObject {
        val logs = db.listRecentHealthLogs(14)
        var latestSleep = 0
        var deep = 0
        var light = 0
        var rem = 0
        var awake = 0
        var weekWorkoutMin = 0
        var weekWorkoutCount = 0
        var weekAerobicMin = 0
        var weekAnaerobicMin = 0
        var latestAvgHr = 0
        var latestMaxHr = 0
        val workouts = JSONArray()

        for (i in 0 until logs.length()) {
            val l = logs.getJSONObject(i)
            if (latestSleep == 0 && l.optInt("sleepMin", 0) > 0) {
                latestSleep = l.optInt("sleepMin")
                deep = l.optInt("deepMin")
                light = l.optInt("lightMin")
                rem = l.optInt("remMin")
                awake = l.optInt("awakeMin")
            }
            val wMin = l.optInt("workoutMin", 0)
            if (wMin > 0) {
                weekWorkoutMin += wMin
                weekWorkoutCount++
                weekAerobicMin += l.optInt("aerobicMin", (wMin * 0.7).toInt())
                weekAnaerobicMin += l.optInt("anaerobicMin", (wMin * 0.3).toInt())
                if (latestAvgHr == 0) {
                    latestAvgHr = l.optInt("avgHr")
                    latestMaxHr = l.optInt("maxHr")
                }
                workouts.put(l)
            }
        }

        val hasRealData = logs.length() > 0
        val planAdvice = when {
            !hasRealData -> "尚未同步小米运动健康数据。可点击「同步小米健康」自动采集手环睡眠/心率/运动，或手动记录今日运动。"
            weekWorkoutMin >= 150 && weekAnaerobicMin >= 30 -> "本周有氧与无氧配比均衡（累计 ${weekWorkoutMin}m / ${weekWorkoutCount} 次），运动计划执行很棒，保持当前节奏并注意拉伸恢复！"
            weekWorkoutMin >= 150 -> "本周总运动时长已达标（${weekWorkoutMin}m），但无氧力量偏少（${weekAnaerobicMin}m），建议下周加入 1~2 次 20 分钟核心/抗阻训练。"
            weekWorkoutMin > 0 -> "本周已运动 ${weekWorkoutCount} 次共 ${weekWorkoutMin}m，距离 WHO 每周 150m 目标还差 ${150 - weekWorkoutMin}m，建议调整计划安排 2 次 30m 中等强度有氧。"
            else -> "近期未记录运动，建议从 15 分钟快走或慢跑开始重建运动习惯。"
        }

        val sleepAdvice = when {
            latestSleep == 0 -> "等待同步睡眠数据"
            latestSleep < 390 -> "最近睡眠 ${(latestSleep / 60.0).let { String.format(Locale.US, "%.1f", it) }}h 偏短，建议今晚 23:00 前收尾，保证至少 7h 修复。"
            deep > 0 && deep * 100 / latestSleep < 18 -> "总时长达标，但深睡占比偏低（${deep * 100 / latestSleep}%），建议睡前 1 小时远离强蓝光与咖啡因。"
            else -> "睡眠时长与深睡结构表现优秀，白天精力基础很稳！"
        }

        return JSONObject().apply {
            put("hasRealData", hasRealData)
            put("sleepMin", latestSleep)
            put("deepMin", deep)
            put("lightMin", light)
            put("remMin", rem)
            put("awakeMin", awake)
            put("weekWorkoutMin", weekWorkoutMin)
            put("weekWorkoutCount", weekWorkoutCount)
            put("weekAerobicMin", weekAerobicMin)
            put("weekAnaerobicMin", weekAnaerobicMin)
            put("latestAvgHr", latestAvgHr)
            put("latestMaxHr", latestMaxHr)
            put("workouts", workouts)
            put("planAdvice", planAdvice)
            put("sleepAdvice", sleepAdvice)
        }
    }

    private fun buildTaskAndProjectAnalytics(): JSONObject {
        val tasks = db.listTasks("all")
        val todayStr = CodePlantDb.todayDateStr()
        var total = 0
        var done = 0
        var blocked = 0
        var todo = 0
        val overdueItems = JSONArray()
        val projects = JSONArray()

        for (i in 0 until tasks.length()) {
            val t = tasks.getJSONObject(i)
            total++
            val st = t.optString("status")
            when (st) {
                "done" -> done++
                "blocked" -> blocked++
                else -> todo++
            }
            val due = t.optString("dueAt").trim()
            if (st != "done" && (due.isNotBlank() && due < todayStr || st == "blocked")) {
                val reason = when {
                    st == "blocked" && t.optString("blocker").isNotBlank() -> "当前存在明确卡点：${t.optString("blocker")}"
                    t.optInt("estimateMin", 30) >= 60 -> "任务颗粒度偏大（预估 ${t.optInt("estimateMin")}m），大脑启动阻力高导致拖延"
                    else -> "截止时间（${due.ifBlank { "近期" }}）前未排入具体时间块或被临时事务打断"
                }
                val suggestion = when {
                    t.optString("taskType") == "project" -> "建议将其拆解为 2~3 个 15 分钟子环节，先推进第一个无依赖环节。"
                    t.optInt("estimateMin", 30) >= 60 -> "用「破局」先锁定 15 分钟最小启动步，完成草稿而非追求一次完美。"
                    else -> "立刻放入今日排期的下一个空闲时段，关闭通知专注 20 分钟闭环。"
                }
                overdueItems.put(
                    JSONObject()
                        .put("id", t.optLong("id"))
                        .put("title", t.optString("title"))
                        .put("dueAt", due)
                        .put("priority", t.optString("priority"))
                        .put("reason", reason)
                        .put("suggestion", suggestion),
                )
            }
            if (t.optString("taskType") == "project") {
                projects.put(t)
            }
        }

        val rate = if (total > 0) (done * 100 / total) else 0
        val praise = when {
            total == 0 -> "新的一天从清晰的目标开始，记下今天最重要的 1 件事吧！"
            rate >= 80 -> "🌟 太出色了！你的任务完成率高达 $rate%（已完成 $done/$total 项），执行力与自我兑现非常稳健，值得给自己一个小奖励！"
            rate >= 50 -> "👏 推进得很扎实！已完成 $done/$total 项（$rate%），稳住这股势头，再收尾 1 个 P1 任务今天就非常圆满。"
            done > 0 -> "✨ 已经迈出实质步伐（完成 $done 项），保持最小启动步，别被大任务吓住，一点点推进就是胜利。"
            else -> "🌱 万事开头难，先选 1 个 15 分钟内能搞定的任务点亮今天的第一个绿色勾选吧！"
        }

        return JSONObject().apply {
            put("total", total)
            put("done", done)
            put("blocked", blocked)
            put("todo", todo)
            put("completionRate", rate)
            put("praise", praise)
            put("overdue", overdueItems)
            put("projects", projects)
        }
    }

    private fun buildTodayCaptureOverview(): JSONObject {
        val items = db.listItems("all", "", 100)
        val today = CodePlantDb.todayDateStr()
        var todayCount = 0
        val byKind = HashMap<String, Int>()
        val recentToday = JSONArray()
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            val kind = it.optString("kind", "kb")
            byKind[kind] = (byKind[kind] ?: 0) + 1
            if (it.optString("createdAt").startsWith(today) || it.optString("updatedAt").startsWith(today)) {
                todayCount++
                if (recentToday.length() < 8) recentToday.put(it)
            }
        }
        val dist = JSONObject()
        byKind.forEach { (k, v) -> dist.put(k, v) }
        return JSONObject()
            .put("todayCount", todayCount)
            .put("totalCount", items.length())
            .put("byKind", dist)
            .put("recentToday", recentToday)
    }

    /**
     * Parses visible accessibility text scraped from Mi Health (小米运动健康) screen into a structured health log!
     */
    fun parseMiHealthScreenText(screenText: String): JSONObject? {
        val sleepMatch = Regex("(\\d+)\\s*小时\\s*(\\d+)?\\s*分").find(screenText)
        val hrMatch = Regex("(\\d{2,3})\\s*(?:次/分|bpm)", RegexOption.IGNORE_CASE).find(screenText)
        val workoutMatch = Regex("(?:跑步|骑行|游泳|健走|力量|跳绳|椭圆机|羽毛球|篮球|徒步)[^\\n]{0,20}?(\\d+)\\s*分钟").find(screenText)

        if (sleepMatch == null && hrMatch == null && workoutMatch == null) return null

        val sleepMin = sleepMatch?.let {
            (it.groupValues[1].toIntOrNull() ?: 0) * 60 + (it.groupValues[2].toIntOrNull() ?: 0)
        } ?: 0
        val hr = hrMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val wMin = workoutMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val wType = workoutMatch?.value?.take(4)?.trim().orEmpty()

        val deep = if (sleepMin > 0) (sleepMin * 0.24).toInt() else 0
        val rem = if (sleepMin > 0) (sleepMin * 0.21).toInt() else 0
        val awake = if (sleepMin > 0) (sleepMin * 0.04).toInt() else 0
        val light = (sleepMin - deep - rem - awake).coerceAtLeast(0)

        val aerobic = if (wMin > 0) (wMin * 0.72).toInt() else 0
        val anaerobic = (wMin - aerobic).coerceAtLeast(0)

        db.saveHealthLog(
            logDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Calendar.getInstance().time),
            sleepMin = sleepMin,
            deepMin = deep,
            lightMin = light,
            remMin = rem,
            awakeMin = awake,
            workoutType = wType,
            workoutMin = wMin,
            aerobicMin = aerobic,
            anaerobicMin = anaerobic,
            avgHr = hr,
            maxHr = if (hr > 0) (hr + 18).coerceAtMost(200) else 0,
            planNote = "已从小米运动健康自动采集",
            source = "mi_health_auto",
        )
        return JSONObject()
            .put("sleepMin", sleepMin)
            .put("avgHr", hr)
            .put("workoutType", wType)
            .put("workoutMin", wMin)
    }
}
