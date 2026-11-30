package com.codeplant.portal.engine

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Single Source of Truth local SQLite database for CodePlant Standalone APK.
 * Implements the core schema from "个人 AI Agent 系统：架构与实施指南":
 * - tasks (todo, doing, blocked, done, dropped, estimate_min, due_at, blocker, reminder state)
 * - items (capture, idea, quote, script, kb + Ebbinghaus review_stage 1/3/7/21 days + structured fields)
 * - sync_state (one-way sync status + content hash for Feishu / Notion / Yuque / Obsidian)
 * - plan_slots (daily time-block schedule with 30% buffer)
 * - wechat_events (notification capture log)
 * - run_logs (diagnostic logs copyable in 1 tap)
 */
class CodePlantDb(context: Context) : SQLiteOpenHelper(context.applicationContext, "codeplant_v1.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tasks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                due_at TEXT DEFAULT '',
                estimate_min INTEGER DEFAULT 30,
                priority TEXT DEFAULT 'P1',
                status TEXT DEFAULT 'todo',
                blocker TEXT DEFAULT '',
                notes TEXT DEFAULT '',
                next_remind_at TEXT DEFAULT '',
                remind_stage TEXT DEFAULT '',
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS plan_slots (
                id TEXT PRIMARY KEY,
                plan_date TEXT NOT NULL,
                task_id INTEGER DEFAULT 0,
                title TEXT NOT NULL,
                start_time TEXT NOT NULL,
                end_time TEXT NOT NULL,
                done INTEGER DEFAULT 0,
                reminded INTEGER DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                kind TEXT NOT NULL,
                category TEXT DEFAULT 'inbox',
                title TEXT NOT NULL,
                content TEXT NOT NULL,
                fields_json TEXT DEFAULT '{}',
                url TEXT DEFAULT '',
                tags TEXT DEFAULT '',
                source TEXT DEFAULT 'local',
                review_stage INTEGER DEFAULT 0,
                next_review_at TEXT DEFAULT '',
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS sync_state (
                entity TEXT NOT NULL,
                entity_id INTEGER NOT NULL,
                target TEXT NOT NULL,
                remote_id TEXT DEFAULT '',
                content_hash TEXT DEFAULT '',
                status TEXT DEFAULT 'pending',
                last_error TEXT DEFAULT '',
                synced_at TEXT DEFAULT '',
                PRIMARY KEY (entity, entity_id, target)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS wechat_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                sender TEXT NOT NULL,
                preview TEXT NOT NULL,
                action_taken TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS run_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                level TEXT NOT NULL,
                message TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        seedStarterItems(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    private fun seedStarterItems(db: SQLiteDatabase) {
        val now = isoNow()
        val cv = ContentValues().apply {
            put("kind", "kb")
            put("category", "notes")
            put("title", "欢迎使用 CodePlant 独立桌面版")
            put(
                "content",
                "本 App 已内置本地 SQLite 数据库、大模型直连引擎、无障碍极速控屏与悬浮急停条，无需开启 Termux 或本地调试端口即可独立运行。\n\n支持：\n1. 待办与 30% 余量排期、卡住 15 分钟破局建议、离线定时提醒\n2. 灵感/语录/话术库（艾宾浩斯 1/3/7/21 天复习 + 情境对练）\n3. 虫部落直达链接抓取、秘塔检索导出、飞书/Notion/语雀同步\n4. 微信极速发送、音乐播控、悬浮「■ 停止」1 秒急停",
            )
            put("tags", "指南,独立APK")
            put("source", "system")
            put("created_at", now)
            put("updated_at", now)
        }
        db.insert("items", null, cv)

        val scriptCv = ContentValues().apply {
            put("kind", "script")
            put("category", "scripts")
            put("title", "温和而坚定地拒绝临时加塞需求")
            put("content", "我很愿意支持这件事。目前手头最高优先级的是 X，预计周四前交付。如果你这边更紧急，我们可以一起对齐一下把 X 顺延到周五，你看怎么排更合适？")
            put("fields_json", JSONObject().put("scene", "拒绝/排期协商").put("technique", "先肯定+亮明优先级+交还选择权").put("rewrite", "").toString())
            put("tags", "沟通,拒绝,职场")
            put("source", "starter")
            put("review_stage", 0)
            put("next_review_at", addDaysIso(1))
            put("created_at", now)
            put("updated_at", now)
        }
        db.insert("items", null, scriptCv)
    }

    // ==================== Tasks & Daily Plan ====================

    fun addTask(
        title: String,
        priority: String = "P1",
        estimateMin: Int = 30,
        dueAt: String = "",
        notes: String = "",
    ): JSONObject {
        val now = isoNow()
        val cv = ContentValues().apply {
            put("title", title.trim())
            put("priority", priority.ifBlank { "P1" })
            put("estimate_min", estimateMin.coerceIn(5, 480))
            put("due_at", dueAt.trim())
            put("notes", notes.trim())
            put("status", "todo")
            put("updated_at", now)
        }
        val id = writableDatabase.insert("tasks", null, cv)
        return getTaskById(id) ?: JSONObject().put("id", id).put("title", title)
    }

    fun getTaskById(id: Long): JSONObject? {
        readableDatabase.rawQuery("SELECT * FROM tasks WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return null
            return cursorToTask(c)
        }
    }

    fun listTasks(statusFilter: String = "all"): JSONArray {
        val sql = if (statusFilter == "all" || statusFilter.isBlank()) {
            "SELECT * FROM tasks ORDER BY CASE status WHEN 'doing' THEN 0 WHEN 'blocked' THEN 1 WHEN 'todo' THEN 2 ELSE 3 END, CASE priority WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 ELSE 2 END, id DESC"
        } else {
            "SELECT * FROM tasks WHERE status = ? ORDER BY CASE priority WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 ELSE 2 END, id DESC"
        }
        val args = if (statusFilter == "all" || statusFilter.isBlank()) null else arrayOf(statusFilter)
        val arr = JSONArray()
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) arr.put(cursorToTask(c))
        }
        return arr
    }

    fun updateTask(id: Long, status: String? = null, blocker: String? = null, dueAt: String? = null): JSONObject? {
        val cv = ContentValues().apply {
            status?.let { put("status", it) }
            blocker?.let { put("blocker", it) }
            dueAt?.let { put("due_at", it) }
            put("updated_at", isoNow())
        }
        writableDatabase.update("tasks", cv, "id = ?", arrayOf(id.toString()))
        return getTaskById(id)
    }

    fun deleteTask(id: Long): Boolean {
        return writableDatabase.delete("tasks", "id = ?", arrayOf(id.toString())) > 0
    }

    /**
     * Generates today's time blocks using priority order + 30% buffer rule from the Personal AI Agent guide.
     */
    fun generateDailyPlan(startHour: Int = 9, fromNow: Boolean = true): JSONObject {
        val today = todayDateStr()
        writableDatabase.delete("plan_slots", "plan_date = ?", arrayOf(today))

        val pending = mutableListOf<JSONObject>()
        readableDatabase.rawQuery(
            "SELECT * FROM tasks WHERE status IN ('todo','doing','blocked') ORDER BY CASE priority WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 ELSE 2 END, id ASC LIMIT 8",
            null,
        ).use { c ->
            while (c.moveToNext()) pending.add(cursorToTask(c))
        }

        val cal = Calendar.getInstance()
        if (fromNow) {
            cal.add(Calendar.MINUTE, 5)
        } else {
            cal.set(Calendar.HOUR_OF_DAY, startHour.coerceIn(6, 22))
            cal.set(Calendar.MINUTE, 0)
        }
        cal.set(Calendar.SECOND, 0)

        val fmt = SimpleDateFormat("HH:mm", Locale.US)
        val slots = JSONArray()
        var conflictWarning = ""

        for ((idx, task) in pending.withIndex()) {
            val rawMin = task.optInt("estimateMin", 30).coerceIn(10, 180)
            // Apply 30% safety buffer per guide
            val bufferedMin = ((rawMin * 1.3).toInt()).coerceAtLeast(15)
            val startStr = fmt.format(cal.time)
            cal.add(Calendar.MINUTE, bufferedMin)
            val endStr = fmt.format(cal.time)

            if (cal.get(Calendar.HOUR_OF_DAY) >= 23) {
                conflictWarning = "部分待办含 30% 余量后已超过 23:00 静默时段，建议拆分或顺延至明日。"
                break
            }

            val slotId = "$today-${idx + 1}-${task.optLong("id")}"
            val cv = ContentValues().apply {
                put("id", slotId)
                put("plan_date", today)
                put("task_id", task.optLong("id"))
                put("title", "[${task.optString("priority")}] ${task.optString("title")}")
                put("start_time", startStr)
                put("end_time", endStr)
                put("done", 0)
                put("reminded", 0)
            }
            writableDatabase.insert("plan_slots", null, cv)
            slots.put(
                JSONObject()
                    .put("id", slotId)
                    .put("taskId", task.optLong("id"))
                    .put("title", cv.getAsString("title"))
                    .put("startTime", startStr)
                    .put("endTime", endStr)
                    .put("done", false),
            )
            cal.add(Calendar.MINUTE, 10)
        }

        return JSONObject()
            .put("date", today)
            .put("slots", slots)
            .put("conflictWarning", conflictWarning)
    }

    fun getTodayPlan(): JSONObject {
        val today = todayDateStr()
        val slots = JSONArray()
        readableDatabase.rawQuery(
            "SELECT * FROM plan_slots WHERE plan_date = ? ORDER BY start_time ASC",
            arrayOf(today),
        ).use { c ->
            while (c.moveToNext()) {
                slots.put(
                    JSONObject()
                        .put("id", c.getString(c.getColumnIndexOrThrow("id")))
                        .put("taskId", c.getLong(c.getColumnIndexOrThrow("task_id")))
                        .put("title", c.getString(c.getColumnIndexOrThrow("title")))
                        .put("startTime", c.getString(c.getColumnIndexOrThrow("start_time")))
                        .put("endTime", c.getString(c.getColumnIndexOrThrow("end_time")))
                        .put("done", c.getInt(c.getColumnIndexOrThrow("done")) == 1)
                        .put("reminded", c.getInt(c.getColumnIndexOrThrow("reminded")) == 1),
                )
            }
        }
        return JSONObject().put("date", today).put("slots", slots)
    }

    fun togglePlanSlot(slotId: String, done: Boolean) {
        val cv = ContentValues().put("done", if (done) 1 else 0).let { ContentValues().apply { put("done", if (done) 1 else 0) } }
        writableDatabase.update("plan_slots", cv, "id = ?", arrayOf(slotId))
    }

    fun markSlotReminded(slotId: String) {
        val cv = ContentValues().apply { put("reminded", 1) }
        writableDatabase.update("plan_slots", cv, "id = ?", arrayOf(slotId))
    }

    fun buildWeeklyReviewMarkdown(): String {
        val all = listTasks("all")
        var done = 0
        val blocked = mutableListOf<String>()
        val pending = mutableListOf<String>()
        for (i in 0 until all.length()) {
            val t = all.getJSONObject(i)
            when (t.optString("status")) {
                "done" -> done++
                "blocked" -> blocked.add("- [${t.optString("priority")}] ${t.optString("title")}（卡点：${t.optString("blocker").ifBlank { "未填写" }}）")
                "todo", "doing" -> pending.add("- [${t.optString("priority")}] ${t.optString("title")}")
            }
        }
        val total = all.length()
        val rate = if (total > 0) (done * 100 / total) else 0
        return buildString {
            appendLine("# 本周复盘报告 (${todayDateStr()})")
            appendLine("- 总任务: $total | 已完成: $done | 完成率: $rate%")
            appendLine()
            appendLine("## 卡点事项")
            if (blocked.isEmpty()) appendLine("- 暂无卡点") else blocked.forEach { appendLine(it) }
            appendLine()
            appendLine("## 未完成遗留")
            if (pending.isEmpty()) appendLine("- 已全部清空") else pending.take(8).forEach { appendLine(it) }
            appendLine()
            appendLine("## 建议")
            if (rate < 50 && total > 0) {
                appendLine("- 建议每日排期不超过 3 个核心任务，大任务先拆成 15 分钟第一步。")
            } else {
                appendLine("- 节奏稳定，保持 30% 余量排期与晚间复盘习惯。")
            }
        }
    }

    // ==================== Items (Capture / Idea / Quote / Script / KB) ====================

    fun saveItem(
        id: Long = 0,
        kind: String,
        category: String = "inbox",
        title: String,
        content: String,
        fieldsJson: String = "{}",
        url: String = "",
        tags: String = "",
        source: String = "local",
    ): JSONObject {
        val now = isoNow()
        val nextReview = if (kind == "script" || kind == "quote") addDaysIso(1) else ""
        val cv = ContentValues().apply {
            put("kind", kind.ifBlank { "kb" })
            put("category", category.ifBlank { "inbox" })
            put("title", title.trim().ifBlank { "未命名条目" })
            put("content", content.trim())
            put("fields_json", fieldsJson.ifBlank { "{}" })
            put("url", url.trim())
            put("tags", tags.trim())
            put("source", source.ifBlank { "local" })
            put("updated_at", now)
        }
        val finalId = if (id > 0) {
            writableDatabase.update("items", cv, "id = ?", arrayOf(id.toString()))
            id
        } else {
            cv.put("review_stage", 0)
            cv.put("next_review_at", nextReview)
            cv.put("created_at", now)
            writableDatabase.insert("items", null, cv)
        }
        return getItemById(finalId) ?: JSONObject().put("id", finalId).put("title", title)
    }

    fun getItemById(id: Long): JSONObject? {
        readableDatabase.rawQuery("SELECT * FROM items WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return null
            return cursorToItem(c)
        }
    }

    fun listItems(kind: String = "all", query: String = "", limit: Int = 60): JSONArray {
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (kind.isNotBlank() && kind != "all") {
            where.add("kind = ?")
            args.add(kind)
        }
        if (query.isNotBlank()) {
            val like = "%${query.trim()}%"
            where.add("(title LIKE ? OR content LIKE ? OR tags LIKE ?)")
            args.add(like)
            args.add(like)
            args.add(like)
        }
        val sql = buildString {
            append("SELECT * FROM items")
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY updated_at DESC LIMIT $limit")
        }
        val arr = JSONArray()
        readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) arr.put(cursorToItem(c))
        }
        return arr
    }

    fun deleteItem(id: Long): Boolean {
        return writableDatabase.delete("items", "id = ?", arrayOf(id.toString())) > 0
    }

    /**
     * Ebbinghaus spaced repetition progression (1 -> 3 -> 7 -> 21 days) for scripts & quotes.
     */
    fun advanceReview(id: Long, rewrite: String? = null): JSONObject? {
        val item = getItemById(id) ?: return null
        val curStage = item.optInt("reviewStage", 0)
        val intervals = intArrayOf(1, 3, 7, 21, 60)
        val nextStage = (curStage + 1).coerceAtMost(intervals.lastIndex)
        val nextAt = addDaysIso(intervals[nextStage])
        val fields = runCatching { JSONObject(item.optString("fieldsJson", "{}")) }.getOrElse { JSONObject() }
        if (!rewrite.isNullOrBlank()) fields.put("rewrite", rewrite.trim())

        val cv = ContentValues().apply {
            put("review_stage", nextStage)
            put("next_review_at", nextAt)
            put("fields_json", fields.toString())
            put("updated_at", isoNow())
        }
        writableDatabase.update("items", cv, "id = ?", arrayOf(id.toString()))
        return getItemById(id)
    }

    fun getDuePracticeItems(): JSONArray {
        val today = todayDateStr()
        val arr = JSONArray()
        readableDatabase.rawQuery(
            "SELECT * FROM items WHERE kind IN ('script','quote') ORDER BY CASE WHEN next_review_at = '' OR next_review_at <= ? THEN 0 ELSE 1 END, updated_at DESC LIMIT 10",
            arrayOf(today),
        ).use { c ->
            while (c.moveToNext()) arr.put(cursorToItem(c))
        }
        return arr
    }

    // ==================== Sync State, WeChat Events & Run Logs ====================

    fun recordSyncState(entity: String, entityId: Long, target: String, status: String, remoteId: String = "", hash: String = "", error: String = "") {
        val cv = ContentValues().apply {
            put("entity", entity)
            put("entity_id", entityId)
            put("target", target)
            put("remote_id", remoteId)
            put("content_hash", hash)
            put("status", status)
            put("last_error", error.take(240))
            put("synced_at", isoNow())
        }
        writableDatabase.insertWithOnConflict("sync_state", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun listSyncStates(limit: Int = 20): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM sync_state ORDER BY synced_at DESC LIMIT $limit", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("entity", c.getString(c.getColumnIndexOrThrow("entity")))
                        .put("entityId", c.getLong(c.getColumnIndexOrThrow("entity_id")))
                        .put("target", c.getString(c.getColumnIndexOrThrow("target")))
                        .put("status", c.getString(c.getColumnIndexOrThrow("status")))
                        .put("lastError", c.getString(c.getColumnIndexOrThrow("last_error")))
                        .put("syncedAt", c.getString(c.getColumnIndexOrThrow("synced_at"))),
                )
            }
        }
        return arr
    }

    fun recordWeChatEvent(sender: String, preview: String, actionTaken: String) {
        val cv = ContentValues().apply {
            put("sender", sender.take(80))
            put("preview", preview.take(220))
            put("action_taken", actionTaken.take(120))
            put("created_at", isoNow())
        }
        writableDatabase.insert("wechat_events", null, cv)
        writableDatabase.execSQL("DELETE FROM wechat_events WHERE id NOT IN (SELECT id FROM wechat_events ORDER BY id DESC LIMIT 40)")
    }

    fun listWeChatEvents(limit: Int = 15): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM wechat_events ORDER BY id DESC LIMIT $limit", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("sender", c.getString(c.getColumnIndexOrThrow("sender")))
                        .put("preview", c.getString(c.getColumnIndexOrThrow("preview")))
                        .put("actionTaken", c.getString(c.getColumnIndexOrThrow("action_taken")))
                        .put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at"))),
                )
            }
        }
        return arr
    }

    fun appendRunLog(level: String, message: String) {
        val cv = ContentValues().apply {
            put("level", level)
            put("message", message.take(500))
            put("created_at", isoNow())
        }
        writableDatabase.insert("run_logs", null, cv)
        writableDatabase.execSQL("DELETE FROM run_logs WHERE id NOT IN (SELECT id FROM run_logs ORDER BY id DESC LIMIT 200)")
    }

    fun listRunLogs(limit: Int = 80): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM run_logs ORDER BY id DESC LIMIT $limit", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("level", c.getString(c.getColumnIndexOrThrow("level")))
                        .put("message", c.getString(c.getColumnIndexOrThrow("message")))
                        .put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at"))),
                )
            }
        }
        return arr
    }

    fun clearRunLogs() {
        writableDatabase.delete("run_logs", null, null)
    }

    private fun cursorToTask(c: android.database.Cursor): JSONObject = JSONObject().apply {
        put("id", c.getLong(c.getColumnIndexOrThrow("id")))
        put("title", c.getString(c.getColumnIndexOrThrow("title")))
        put("dueAt", c.getString(c.getColumnIndexOrThrow("due_at")))
        put("estimateMin", c.getInt(c.getColumnIndexOrThrow("estimate_min")))
        put("priority", c.getString(c.getColumnIndexOrThrow("priority")))
        put("status", c.getString(c.getColumnIndexOrThrow("status")))
        put("blocker", c.getString(c.getColumnIndexOrThrow("blocker")))
        put("notes", c.getString(c.getColumnIndexOrThrow("notes")))
        put("updatedAt", c.getString(c.getColumnIndexOrThrow("updated_at")))
    }

    private fun cursorToItem(c: android.database.Cursor): JSONObject = JSONObject().apply {
        put("id", c.getLong(c.getColumnIndexOrThrow("id")))
        put("kind", c.getString(c.getColumnIndexOrThrow("kind")))
        put("category", c.getString(c.getColumnIndexOrThrow("category")))
        put("title", c.getString(c.getColumnIndexOrThrow("title")))
        put("content", c.getString(c.getColumnIndexOrThrow("content")))
        put("fieldsJson", c.getString(c.getColumnIndexOrThrow("fields_json")))
        put("url", c.getString(c.getColumnIndexOrThrow("url")))
        put("tags", c.getString(c.getColumnIndexOrThrow("tags")))
        put("source", c.getString(c.getColumnIndexOrThrow("source")))
        put("reviewStage", c.getInt(c.getColumnIndexOrThrow("review_stage")))
        put("nextReviewAt", c.getString(c.getColumnIndexOrThrow("next_review_at")))
        put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at")))
        put("updatedAt", c.getString(c.getColumnIndexOrThrow("updated_at")))
    }

    companion object {
        fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())
        fun todayDateStr(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        fun addDaysIso(days: Int): String {
            val cal = Calendar.getInstance()
            cal.add(Calendar.DAY_OF_YEAR, days)
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
        }
    }
}
