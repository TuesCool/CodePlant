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
class CodePlantDb(context: Context) : SQLiteOpenHelper(context.applicationContext, "codeplant_v1.db", null, 4) {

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
                task_type TEXT DEFAULT 'normal',
                next_remind_at TEXT DEFAULT '',
                remind_stage TEXT DEFAULT '',
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        createV2Tables(db)
        createV3Tables(db)
        createV4Tables(db)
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

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Strictly non-destructive upgrade: NEVER drop user tasks, items, progress, or history!
        if (oldVersion < 2) {
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN task_type TEXT DEFAULT 'normal'") }
            createV2Tables(db)
        }
        if (oldVersion < 3) {
            createV3Tables(db)
        }
        if (oldVersion < 4) {
            createV4Tables(db)
        }
    }

    private fun createV4Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS wechat_messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                chat_name TEXT NOT NULL,
                sender TEXT DEFAULT '',
                content TEXT NOT NULL,
                is_group INTEGER DEFAULT 0,
                extracted_urls TEXT DEFAULT '',
                source TEXT DEFAULT 'notify',
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS wechat_timelines (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                project_name TEXT NOT NULL,
                chat_name TEXT NOT NULL,
                target_person TEXT DEFAULT '',
                milestone_title TEXT NOT NULL,
                remind_at TEXT NOT NULL,
                tone_style TEXT DEFAULT '温和职场',
                draft_message TEXT DEFAULT '',
                auto_send INTEGER DEFAULT 0,
                status TEXT DEFAULT 'pending',
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun createV3Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS practice_progress (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                domain TEXT NOT NULL,
                topic TEXT NOT NULL,
                current_level INTEGER DEFAULT 1,
                cleared_levels_json TEXT DEFAULT '[]',
                history_json TEXT DEFAULT '[]',
                best_score INTEGER DEFAULT 0,
                updated_at TEXT NOT NULL,
                UNIQUE(domain, topic)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS viz_nodes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                node_type TEXT NOT NULL DEFAULT 'idea',
                title TEXT NOT NULL,
                icon TEXT DEFAULT '💡',
                category TEXT DEFAULT '综合灵感',
                topic TEXT DEFAULT '',
                content TEXT DEFAULT '',
                url TEXT DEFAULT '',
                event_label TEXT DEFAULT '',
                related_ids TEXT DEFAULT '[]',
                archived INTEGER DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun createV2Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS task_steps (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id INTEGER NOT NULL,
                seq INTEGER DEFAULT 0,
                title TEXT NOT NULL,
                status TEXT DEFAULT 'todo',
                problem TEXT DEFAULT '',
                solution TEXT DEFAULT '',
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS wechat_contacts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                remark_name TEXT DEFAULT '',
                nickname TEXT DEFAULT '',
                wechat_id TEXT DEFAULT '',
                group_real_name TEXT DEFAULT '',
                group_my_name TEXT DEFAULT '',
                tags TEXT DEFAULT '',
                is_group INTEGER DEFAULT 0,
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS health_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                log_date TEXT NOT NULL,
                sleep_min INTEGER DEFAULT 0,
                deep_min INTEGER DEFAULT 0,
                light_min INTEGER DEFAULT 0,
                rem_min INTEGER DEFAULT 0,
                awake_min INTEGER DEFAULT 0,
                workout_type TEXT DEFAULT '',
                workout_min INTEGER DEFAULT 0,
                aerobic_min INTEGER DEFAULT 0,
                anaerobic_min INTEGER DEFAULT 0,
                avg_hr INTEGER DEFAULT 0,
                max_hr INTEGER DEFAULT 0,
                plan_note TEXT DEFAULT '',
                source TEXT DEFAULT 'mi_health',
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS model_knowledge_updates (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                model_key TEXT NOT NULL,
                title TEXT NOT NULL,
                summary TEXT NOT NULL,
                source_url TEXT DEFAULT '',
                fetched_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
    }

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
        taskType: String = "normal",
    ): JSONObject {
        val now = isoNow()
        val cv = ContentValues().apply {
            put("title", title.trim())
            put("priority", priority.ifBlank { "P1" })
            put("estimate_min", estimateMin.coerceIn(5, 480))
            put("due_at", dueAt.trim())
            put("notes", notes.trim())
            put("task_type", if (taskType == "project") "project" else "normal")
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

    fun updateTask(
        id: Long,
        status: String? = null,
        blocker: String? = null,
        dueAt: String? = null,
        taskType: String? = null,
    ): JSONObject? {
        val cv = ContentValues().apply {
            status?.let { put("status", it) }
            blocker?.let { put("blocker", it) }
            dueAt?.let { put("due_at", it) }
            taskType?.let { put("task_type", if (it == "project") "project" else "normal") }
            put("updated_at", isoNow())
        }
        writableDatabase.update("tasks", cv, "id = ?", arrayOf(id.toString()))
        return getTaskById(id)
    }

    fun deleteTask(id: Long): Boolean {
        writableDatabase.delete("task_steps", "task_id = ?", arrayOf(id.toString()))
        return writableDatabase.delete("tasks", "id = ?", arrayOf(id.toString())) > 0
    }

    // ==================== Project Task Sub-Steps ====================

    fun addTaskStep(taskId: Long, title: String, problem: String = "", solution: String = ""): JSONObject {
        var nextSeq = 1
        readableDatabase.rawQuery("SELECT COALESCE(MAX(seq), 0) FROM task_steps WHERE task_id = ?", arrayOf(taskId.toString())).use { c ->
            if (c.moveToFirst()) nextSeq = c.getInt(0) + 1
        }
        val now = isoNow()
        val cv = ContentValues().apply {
            put("task_id", taskId)
            put("seq", nextSeq)
            put("title", title.trim())
            put("status", "todo")
            put("problem", problem.trim())
            put("solution", solution.trim())
            put("updated_at", now)
        }
        val id = writableDatabase.insert("task_steps", null, cv)
        // Ensure parent task is marked as project
        updateTask(taskId, taskType = "project")
        return JSONObject()
            .put("id", id)
            .put("taskId", taskId)
            .put("seq", nextSeq)
            .put("title", title.trim())
            .put("status", "todo")
            .put("problem", problem.trim())
            .put("solution", solution.trim())
            .put("updatedAt", now)
    }

    fun updateTaskStep(stepId: Long, title: String? = null, status: String? = null, problem: String? = null, solution: String? = null): Boolean {
        val cv = ContentValues().apply {
            title?.let { put("title", it.trim()) }
            status?.let { put("status", it) }
            problem?.let { put("problem", it.trim()) }
            solution?.let { put("solution", it.trim()) }
            put("updated_at", isoNow())
        }
        return writableDatabase.update("task_steps", cv, "id = ?", arrayOf(stepId.toString())) > 0
    }

    fun deleteTaskStep(stepId: Long): Boolean {
        return writableDatabase.delete("task_steps", "id = ?", arrayOf(stepId.toString())) > 0
    }

    fun listTaskSteps(taskId: Long): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery(
            "SELECT * FROM task_steps WHERE task_id = ? ORDER BY seq ASC, id ASC",
            arrayOf(taskId.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        .put("taskId", c.getLong(c.getColumnIndexOrThrow("task_id")))
                        .put("seq", c.getInt(c.getColumnIndexOrThrow("seq")))
                        .put("title", c.getString(c.getColumnIndexOrThrow("title")))
                        .put("status", c.getString(c.getColumnIndexOrThrow("status")))
                        .put("problem", c.getString(c.getColumnIndexOrThrow("problem")))
                        .put("solution", c.getString(c.getColumnIndexOrThrow("solution")))
                        .put("updatedAt", c.getString(c.getColumnIndexOrThrow("updated_at"))),
                )
            }
        }
        return arr
    }

    // ==================== WeChat Multi-Attribute Contact Directory ====================

    fun upsertWeChatContact(
        remarkName: String = "",
        nickname: String = "",
        wechatId: String = "",
        groupRealName: String = "",
        groupMyName: String = "",
        tags: String = "",
        isGroup: Boolean = false,
    ): JSONObject {
        val now = isoNow()
        val matchKey = remarkName.ifBlank { groupMyName }.ifBlank { nickname }.ifBlank { groupRealName }.ifBlank { wechatId }.trim()
        var existingId = 0L
        if (matchKey.isNotBlank()) {
            readableDatabase.rawQuery(
                "SELECT id FROM wechat_contacts WHERE remark_name = ? OR nickname = ? OR wechat_id = ? OR group_my_name = ? OR group_real_name = ? LIMIT 1",
                arrayOf(matchKey, matchKey, matchKey, matchKey, matchKey),
            ).use { c ->
                if (c.moveToFirst()) existingId = c.getLong(0)
            }
        }
        val cv = ContentValues().apply {
            if (remarkName.isNotBlank()) put("remark_name", remarkName.trim())
            if (nickname.isNotBlank()) put("nickname", nickname.trim())
            if (wechatId.isNotBlank()) put("wechat_id", wechatId.trim())
            if (groupRealName.isNotBlank()) put("group_real_name", groupRealName.trim())
            if (groupMyName.isNotBlank()) put("group_my_name", groupMyName.trim())
            if (tags.isNotBlank()) put("tags", tags.trim())
            put("is_group", if (isGroup) 1 else 0)
            put("updated_at", now)
        }
        val finalId = if (existingId > 0L) {
            writableDatabase.update("wechat_contacts", cv, "id = ?", arrayOf(existingId.toString()))
            existingId
        } else {
            writableDatabase.insert("wechat_contacts", null, cv)
        }
        return JSONObject().put("id", finalId).put("ok", true)
    }

    fun listWeChatContacts(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM wechat_contacts ORDER BY updated_at DESC LIMIT 200", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        .put("remarkName", c.getString(c.getColumnIndexOrThrow("remark_name")))
                        .put("nickname", c.getString(c.getColumnIndexOrThrow("nickname")))
                        .put("wechatId", c.getString(c.getColumnIndexOrThrow("wechat_id")))
                        .put("groupRealName", c.getString(c.getColumnIndexOrThrow("group_real_name")))
                        .put("groupMyName", c.getString(c.getColumnIndexOrThrow("group_my_name")))
                        .put("tags", c.getString(c.getColumnIndexOrThrow("tags")))
                        .put("isGroup", c.getInt(c.getColumnIndexOrThrow("is_group")) == 1),
                )
            }
        }
        return arr
    }

    // ==================== Mi Health / Sleep & Workout Logs ====================

    fun saveHealthLog(
        logDate: String = todayDateStr(),
        sleepMin: Int = 0,
        deepMin: Int = 0,
        lightMin: Int = 0,
        remMin: Int = 0,
        awakeMin: Int = 0,
        workoutType: String = "",
        workoutMin: Int = 0,
        aerobicMin: Int = 0,
        anaerobicMin: Int = 0,
        avgHr: Int = 0,
        maxHr: Int = 0,
        planNote: String = "",
        source: String = "mi_health",
    ): Long {
        val cv = ContentValues().apply {
            put("log_date", logDate.ifBlank { todayDateStr() })
            put("sleep_min", sleepMin.coerceAtLeast(0))
            put("deep_min", deepMin.coerceAtLeast(0))
            put("light_min", lightMin.coerceAtLeast(0))
            put("rem_min", remMin.coerceAtLeast(0))
            put("awake_min", awakeMin.coerceAtLeast(0))
            put("workout_type", workoutType.trim())
            put("workout_min", workoutMin.coerceAtLeast(0))
            put("aerobic_min", aerobicMin.coerceAtLeast(0))
            put("anaerobic_min", anaerobicMin.coerceAtLeast(0))
            put("avg_hr", avgHr.coerceAtLeast(0))
            put("max_hr", maxHr.coerceAtLeast(0))
            put("plan_note", planNote.trim())
            put("source", source)
            put("created_at", isoNow())
        }
        return writableDatabase.insert("health_logs", null, cv)
    }

    fun listRecentHealthLogs(limit: Int = 14): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM health_logs ORDER BY log_date DESC, id DESC LIMIT $limit", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        .put("logDate", c.getString(c.getColumnIndexOrThrow("log_date")))
                        .put("sleepMin", c.getInt(c.getColumnIndexOrThrow("sleep_min")))
                        .put("deepMin", c.getInt(c.getColumnIndexOrThrow("deep_min")))
                        .put("lightMin", c.getInt(c.getColumnIndexOrThrow("light_min")))
                        .put("remMin", c.getInt(c.getColumnIndexOrThrow("rem_min")))
                        .put("awakeMin", c.getInt(c.getColumnIndexOrThrow("awake_min")))
                        .put("workoutType", c.getString(c.getColumnIndexOrThrow("workout_type")))
                        .put("workoutMin", c.getInt(c.getColumnIndexOrThrow("workout_min")))
                        .put("aerobicMin", c.getInt(c.getColumnIndexOrThrow("aerobic_min")))
                        .put("anaerobicMin", c.getInt(c.getColumnIndexOrThrow("anaerobic_min")))
                        .put("avgHr", c.getInt(c.getColumnIndexOrThrow("avg_hr")))
                        .put("maxHr", c.getInt(c.getColumnIndexOrThrow("max_hr")))
                        .put("planNote", c.getString(c.getColumnIndexOrThrow("plan_note")))
                        .put("source", c.getString(c.getColumnIndexOrThrow("source")))
                        .put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at"))),
                )
            }
        }
        return arr
    }

    // ==================== 原理明 Incremental Model Official Updates ====================

    fun appendModelKnowledgeUpdate(modelKey: String, title: String, summary: String, sourceUrl: String): JSONObject {
        val now = isoNow()
        // Dedup by model_key + title to avoid duplicating identical sync entries
        readableDatabase.rawQuery(
            "SELECT id FROM model_knowledge_updates WHERE model_key = ? AND title = ? LIMIT 1",
            arrayOf(modelKey, title.take(120)),
        ).use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                val cv = ContentValues().apply {
                    put("summary", summary.take(1800))
                    put("source_url", sourceUrl)
                    put("fetched_at", now)
                }
                writableDatabase.update("model_knowledge_updates", cv, "id = ?", arrayOf(id.toString()))
                return JSONObject().put("id", id).put("title", title).put("summary", summary).put("sourceUrl", sourceUrl).put("fetchedAt", now)
            }
        }
        val cv = ContentValues().apply {
            put("model_key", modelKey)
            put("title", title.take(120))
            put("summary", summary.take(1800))
            put("source_url", sourceUrl)
            put("fetched_at", now)
        }
        val id = writableDatabase.insert("model_knowledge_updates", null, cv)
        return JSONObject().put("id", id).put("title", title).put("summary", summary).put("sourceUrl", sourceUrl).put("fetchedAt", now)
    }

    fun listModelKnowledgeUpdates(modelKey: String = ""): JSONArray {
        val arr = JSONArray()
        val sql = if (modelKey.isBlank()) {
            "SELECT * FROM model_knowledge_updates ORDER BY fetched_at DESC LIMIT 80"
        } else {
            "SELECT * FROM model_knowledge_updates WHERE model_key = ? ORDER BY fetched_at DESC LIMIT 30"
        }
        val args = if (modelKey.isBlank()) null else arrayOf(modelKey)
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        .put("modelKey", c.getString(c.getColumnIndexOrThrow("model_key")))
                        .put("title", c.getString(c.getColumnIndexOrThrow("title")))
                        .put("summary", c.getString(c.getColumnIndexOrThrow("summary")))
                        .put("sourceUrl", c.getString(c.getColumnIndexOrThrow("source_url")))
                        .put("fetchedAt", c.getString(c.getColumnIndexOrThrow("fetched_at"))),
                )
            }
        }
        return arr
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

    // ==================== WeChat Captured Messages & Project Push Timelines ====================

    fun recordWeChatMessage(
        chatName: String,
        sender: String,
        content: String,
        isGroup: Boolean,
        source: String = "notify",
    ) {
        val urls = Regex("https?://[^\\s\\u4e00-\\u9fa5]+").findAll(content).map { it.value }.distinct().joinToString(",")
        val cv = ContentValues().apply {
            put("chat_name", chatName.trim().take(100))
            put("sender", sender.trim().take(80))
            put("content", content.trim().take(1000))
            put("is_group", if (isGroup) 1 else 0)
            put("extracted_urls", urls.take(500))
            put("source", source)
            put("created_at", isoNow())
        }
        writableDatabase.insert("wechat_messages", null, cv)
        writableDatabase.execSQL("DELETE FROM wechat_messages WHERE id NOT IN (SELECT id FROM wechat_messages ORDER BY id DESC LIMIT 400)")
    }

    fun listWeChatMessages(chatFilter: String = "", limit: Int = 50): JSONArray {
        val arr = JSONArray()
        val sql = if (chatFilter.isBlank()) {
            "SELECT * FROM wechat_messages ORDER BY id DESC LIMIT $limit"
        } else {
            "SELECT * FROM wechat_messages WHERE chat_name LIKE ? OR sender LIKE ? OR content LIKE ? ORDER BY id DESC LIMIT $limit"
        }
        val args = if (chatFilter.isBlank()) null else arrayOf("%$chatFilter%", "%$chatFilter%", "%$chatFilter%")
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        .put("chatName", c.getString(c.getColumnIndexOrThrow("chat_name")))
                        .put("sender", c.getString(c.getColumnIndexOrThrow("sender")))
                        .put("content", c.getString(c.getColumnIndexOrThrow("content")))
                        .put("isGroup", c.getInt(c.getColumnIndexOrThrow("is_group")) == 1)
                        .put("extractedUrls", c.getString(c.getColumnIndexOrThrow("extracted_urls")))
                        .put("source", c.getString(c.getColumnIndexOrThrow("source")))
                        .put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at"))),
                )
            }
        }
        return arr
    }

    fun addWeChatTimeline(
        projectName: String,
        chatName: String,
        targetPerson: String,
        milestoneTitle: String,
        remindAt: String,
        toneStyle: String = "温和职场",
        draftMessage: String = "",
        autoSend: Boolean = false,
    ): JSONObject {
        val now = isoNow()
        val cv = ContentValues().apply {
            put("project_name", projectName.trim().ifBlank { chatName.trim() })
            put("chat_name", chatName.trim())
            put("target_person", targetPerson.trim())
            put("milestone_title", milestoneTitle.trim())
            put("remind_at", remindAt.trim())
            put("tone_style", toneStyle.trim().ifBlank { "温和职场" })
            put("draft_message", draftMessage.trim())
            put("auto_send", if (autoSend) 1 else 0)
            put("status", "pending")
            put("created_at", now)
        }
        val id = writableDatabase.insert("wechat_timelines", null, cv)
        return getWeChatTimelineById(id) ?: JSONObject().put("id", id)
    }

    fun getWeChatTimelineById(id: Long): JSONObject? {
        readableDatabase.rawQuery("SELECT * FROM wechat_timelines WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return null
            return cursorToTimeline(c)
        }
    }

    fun listWeChatTimelines(limit: Int = 50): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM wechat_timelines ORDER BY CASE status WHEN 'pending' THEN 0 WHEN 'notified' THEN 1 ELSE 2 END, remind_at ASC LIMIT $limit", null).use { c ->
            while (c.moveToNext()) arr.put(cursorToTimeline(c))
        }
        return arr
    }

    fun listDueWeChatTimelines(nowIsoPrefix: String): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        readableDatabase.rawQuery(
            "SELECT * FROM wechat_timelines WHERE status = 'pending' AND remind_at != '' AND remind_at <= ? ORDER BY remind_at ASC LIMIT 10",
            arrayOf(nowIsoPrefix),
        ).use { c ->
            while (c.moveToNext()) out.add(cursorToTimeline(c))
        }
        return out
    }

    fun updateWeChatTimeline(id: Long, status: String? = null, draftMessage: String? = null, autoSend: Boolean? = null): Boolean {
        val cv = ContentValues().apply {
            status?.let { put("status", it) }
            draftMessage?.let { put("draft_message", it) }
            autoSend?.let { put("auto_send", if (it) 1 else 0) }
        }
        return writableDatabase.update("wechat_timelines", cv, "id = ?", arrayOf(id.toString())) > 0
    }

    fun deleteWeChatTimeline(id: Long): Boolean {
        return writableDatabase.delete("wechat_timelines", "id = ?", arrayOf(id.toString())) > 0
    }

    private fun cursorToTimeline(c: android.database.Cursor): JSONObject = JSONObject().apply {
        put("id", c.getLong(c.getColumnIndexOrThrow("id")))
        put("projectName", c.getString(c.getColumnIndexOrThrow("project_name")))
        put("chatName", c.getString(c.getColumnIndexOrThrow("chat_name")))
        put("targetPerson", c.getString(c.getColumnIndexOrThrow("target_person")))
        put("milestoneTitle", c.getString(c.getColumnIndexOrThrow("milestone_title")))
        put("remindAt", c.getString(c.getColumnIndexOrThrow("remind_at")))
        put("toneStyle", c.getString(c.getColumnIndexOrThrow("tone_style")))
        put("draftMessage", c.getString(c.getColumnIndexOrThrow("draft_message")))
        put("autoSend", c.getInt(c.getColumnIndexOrThrow("auto_send")) == 1)
        put("status", c.getString(c.getColumnIndexOrThrow("status")))
        put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at")))
    }

    fun appendRunLog(level: String, message: String) {
        val enriched = if (level == "ERR" || level == "WARN") enrichDiagnosticMessage(message) else message
        val cv = ContentValues().apply {
            put("level", level)
            put("message", enriched.take(650))
            put("created_at", isoNow())
        }
        writableDatabase.insert("run_logs", null, cv)
        writableDatabase.execSQL("DELETE FROM run_logs WHERE id NOT IN (SELECT id FROM run_logs ORDER BY id DESC LIMIT 200)")
    }

    private fun enrichDiagnosticMessage(raw: String): String {
        if (raw.contains("可能方案：") || raw.contains("建议：")) return raw
        val low = raw.lowercase()
        val (action, fix) = when {
            low.contains("401") || low.contains("invalid_api_key") || low.contains("unauthorized") ->
                "模型 API 鉴权" to "API Key 无效或已失效，请在「设置 → 主模型/辅模型」核对 Key 后重新保存并测试连通。"
            low.contains("402") || low.contains("429") || low.contains("quota") || low.contains("balance") || low.contains("rate") ->
                "模型额度调度" to "当前模型额度耗尽或限流，请补充已连通的「辅模型」或更换其他已存 Key 的主模型。"
            low.contains("无障碍") || low.contains("accessibility") ->
                "无障碍控屏通道" to "前往「设置 → 手机权限状态」先放行受限设置，再开启 CodePlant 无障碍控屏服务。"
            low.contains("微信") && low.contains("多") ->
                "微信联系人消歧" to "检测到多个近似联系人/群聊，请补充更完整备注名或在「可视化 → 微信备注映射」绑定唯一标识。"
            low.contains("timeout") || low.contains("timed out") || low.contains("connect") || low.contains("unknownhost") ->
                "网络请求" to "网络连接超时或无法访问目标域名，请切换 Wi-Fi/5G 或检查是否需要代理访问海外模型/文档。"
            low.contains("后台弹出") || low.contains("前台") ->
                "应用拉起切换" to "在小米手机「应用设置 → 权限管理 → 后台弹出界面」中将 CodePlant 设为「始终允许」。"
            else ->
                "端侧任务执行" to "可先点击「复制」导出日志排查，或检查模型连通与权限状态后重试。"
        }
        return "【异常】$raw | 动作：$action | 可能方案：$fix"
    }

    // ==================== Practice RPG Memory (Survives Updates!) ====================

    fun getPracticeProgress(domain: String, topic: String): JSONObject {
        readableDatabase.rawQuery(
            "SELECT * FROM practice_progress WHERE domain = ? AND topic = ? LIMIT 1",
            arrayOf(domain, topic),
        ).use { c ->
            if (c.moveToFirst()) {
                return JSONObject()
                    .put("domain", c.getString(c.getColumnIndexOrThrow("domain")))
                    .put("topic", c.getString(c.getColumnIndexOrThrow("topic")))
                    .put("currentLevel", c.getInt(c.getColumnIndexOrThrow("current_level")))
                    .put("clearedLevels", runCatching { JSONArray(c.getString(c.getColumnIndexOrThrow("cleared_levels_json"))) }.getOrElse { JSONArray() })
                    .put("history", runCatching { JSONArray(c.getString(c.getColumnIndexOrThrow("history_json"))) }.getOrElse { JSONArray() })
                    .put("bestScore", c.getInt(c.getColumnIndexOrThrow("best_score")))
                    .put("updatedAt", c.getString(c.getColumnIndexOrThrow("updated_at")))
            }
        }
        return JSONObject()
            .put("domain", domain)
            .put("topic", topic)
            .put("currentLevel", 1)
            .put("clearedLevels", JSONArray())
            .put("history", JSONArray())
            .put("bestScore", 0)
            .put("updatedAt", "")
    }

    fun listAllPracticeProgress(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM practice_progress ORDER BY updated_at DESC LIMIT 80", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("domain", c.getString(c.getColumnIndexOrThrow("domain")))
                        .put("topic", c.getString(c.getColumnIndexOrThrow("topic")))
                        .put("currentLevel", c.getInt(c.getColumnIndexOrThrow("current_level")))
                        .put("clearedLevels", runCatching { JSONArray(c.getString(c.getColumnIndexOrThrow("cleared_levels_json"))) }.getOrElse { JSONArray() })
                        .put("bestScore", c.getInt(c.getColumnIndexOrThrow("best_score")))
                        .put("attemptsCount", runCatching { JSONArray(c.getString(c.getColumnIndexOrThrow("history_json"))).length() }.getOrDefault(0))
                        .put("updatedAt", c.getString(c.getColumnIndexOrThrow("updated_at"))),
                )
            }
        }
        return arr
    }

    fun recordPracticeChallengeResult(
        domain: String,
        topic: String,
        level: Int,
        question: String,
        userAnswer: String,
        feedback: String,
        score: Int,
        passed: Boolean,
    ): JSONObject {
        val cur = getPracticeProgress(domain, topic)
        val cleared = cur.optJSONArray("clearedLevels") ?: JSONArray()
        val clearedSet = mutableSetOf<Int>()
        for (i in 0 until cleared.length()) clearedSet.add(cleared.optInt(i))
        if (passed) clearedSet.add(level)
        val nextLevel = if (passed) maxOf(cur.optInt("currentLevel", 1), (level + 1).coerceAtMost(5)) else cur.optInt("currentLevel", 1)
        val best = maxOf(cur.optInt("bestScore", 0), score)

        val hist = cur.optJSONArray("history") ?: JSONArray()
        hist.put(
            JSONObject()
                .put("level", level)
                .put("question", question.take(180))
                .put("answer", userAnswer.take(240))
                .put("score", score)
                .put("passed", passed)
                .put("at", isoNow()),
        )
        // Keep last 20 attempts in memory for angle-variation
        val trimmedHist = JSONArray()
        val startIdx = (hist.length() - 20).coerceAtLeast(0)
        for (i in startIdx until hist.length()) trimmedHist.put(hist.get(i))

        val now = isoNow()
        val cv = ContentValues().apply {
            put("domain", domain)
            put("topic", topic)
            put("current_level", nextLevel)
            put("cleared_levels_json", JSONArray(clearedSet.sorted()).toString())
            put("history_json", trimmedHist.toString())
            put("best_score", best)
            put("updated_at", now)
        }
        writableDatabase.insertWithOnConflict("practice_progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        return getPracticeProgress(domain, topic)
    }

    // ==================== Visualization Custom Nodes (Ideas / Links) + Auto-Clustering Star Chain ====================

    private fun inferCategoryAndTopic(title: String, content: String, url: String): Pair<String, String> {
        val hay = "$title $content $url".lowercase()
        return when {
            Regex("ai|llm|gpt|claude|gemini|deepseek|glm|qwen|prompt|agent|模型|代码|开发|github").containsMatchIn(hay) -> "AI与效率" to "技术工具"
            Regex("工作|项目|周报|汇报|职场|客户|会议|需求|排期|推进|协作").containsMatchIn(hay) -> "职场项目" to "任务推进"
            Regex("运动|跑步|健身|睡眠|心率|有氧|无氧|饮食|手环|健康").containsMatchIn(hay) -> "健康运动" to "体能状态"
            Regex("情侣|恋爱|情话|对象|约会|伴侣|纪念日|情感").containsMatchIn(hay) -> "情感关系" to "亲密互动"
            Regex("买|钱|理财|基金|投资|消费|记账|省钱|租房|装修").containsMatchIn(hay) -> "生活财务" to "生活规划"
            Regex("书|课|学习|论文|教程|笔记|文章|知识|复习|英语").containsMatchIn(hay) -> "学习成长" to "知识沉淀"
            Regex("音乐|电影|视频|游戏|旅行|拍照|美食|做饭|咖啡").containsMatchIn(hay) -> "生活娱乐" to "兴趣体验"
            else -> "日常灵感" to title.take(8).ifBlank { "随手记" }
        }
    }

    fun saveVizNode(
        id: Long = 0,
        nodeType: String = "idea",
        title: String,
        icon: String = "💡",
        content: String = "",
        url: String = "",
        customCategory: String = "",
        customTopic: String = "",
    ): JSONObject {
        val now = isoNow()
        val (autoCat, autoTopic) = inferCategoryAndTopic(title, content, url)
        val finalCat = customCategory.trim().ifBlank { autoCat }
        val finalTopic = customTopic.trim().ifBlank { autoTopic }
        val typeLabel = if (nodeType == "link") "场景链接" else if (nodeType == "custom") "自定义主题" else "日常想法"
        val eventLabel = "${now.replace('T', ' ').take(16)} 新增$typeLabel · $finalCat"

        val cv = ContentValues().apply {
            put("node_type", nodeType)
            put("title", title.trim().ifBlank { if (nodeType == "link") "链接" else "想法" })
            put("icon", icon.ifBlank { if (nodeType == "link") "🔗" else "💡" })
            put("category", finalCat)
            put("topic", finalTopic)
            put("content", content.trim())
            put("url", url.trim())
            put("event_label", eventLabel)
            put("updated_at", now)
        }
        val finalId = if (id > 0L) {
            writableDatabase.update("viz_nodes", cv, "id = ?", arrayOf(id.toString()))
            id
        } else {
            cv.put("created_at", now)
            cv.put("archived", 0)
            cv.put("related_ids", "[]")
            writableDatabase.insert("viz_nodes", null, cv)
        }
        recomputeVizRelations()
        return getVizNodeById(finalId) ?: JSONObject().put("id", finalId).put("title", title)
    }

    fun getVizNodeById(id: Long): JSONObject? {
        readableDatabase.rawQuery("SELECT * FROM viz_nodes WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return null
            return cursorToVizNode(c)
        }
    }

    fun deleteVizNode(id: Long): Boolean {
        val ok = writableDatabase.delete("viz_nodes", "id = ?", arrayOf(id.toString())) > 0
        if (ok) recomputeVizRelations()
        return ok
    }

    fun listVizNodes(includeArchived: Boolean = false, query: String = ""): JSONArray {
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (!includeArchived) where.add("archived = 0")
        if (query.isNotBlank()) {
            val like = "%${query.trim()}%"
            where.add("(title LIKE ? OR content LIKE ? OR category LIKE ? OR topic LIKE ? OR url LIKE ?)")
            repeat(5) { args.add(like) }
        }
        val sql = buildString {
            append("SELECT * FROM viz_nodes")
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY updated_at DESC LIMIT 160")
        }
        val arr = JSONArray()
        readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) arr.put(cursorToVizNode(c))
        }
        return arr
    }

    /**
     * Automatically links nodes sharing category, topic, or significant keywords so Star Chain grows 1 -> 2 -> many!
     */
    private fun recomputeVizRelations() {
        val all = mutableListOf<JSONObject>()
        readableDatabase.rawQuery("SELECT * FROM viz_nodes WHERE archived = 0 ORDER BY id DESC LIMIT 120", null).use { c ->
            while (c.moveToNext()) all.add(cursorToVizNode(c))
        }
        for (a in all) {
            val aId = a.optLong("id")
            val aCat = a.optString("category")
            val aTopic = a.optString("topic")
            val aTokens = extractTokens("${a.optString("title")} ${a.optString("content")} $aTopic")
            val rel = mutableListOf<Long>()
            for (b in all) {
                val bId = b.optLong("id")
                if (bId == aId) continue
                var score = 0
                if (aCat.isNotBlank() && aCat == b.optString("category")) score += 3
                if (aTopic.isNotBlank() && aTopic == b.optString("topic")) score += 4
                val bTokens = extractTokens("${b.optString("title")} ${b.optString("content")} ${b.optString("topic")}")
                val overlap = aTokens.intersect(bTokens).size
                score += overlap * 2
                if (score >= 3) rel.add(bId)
                if (rel.size >= 6) break
            }
            val cv = ContentValues().apply { put("related_ids", JSONArray(rel).toString()) }
            writableDatabase.update("viz_nodes", cv, "id = ?", arrayOf(aId.toString()))
        }
    }

    private fun extractTokens(s: String): Set<String> {
        val clean = s.lowercase().replace(Regex("[^a-z0-9\\u4e00-\\u9fa5]+"), " ")
        val out = HashSet<String>()
        clean.split(" ").filter { it.length >= 2 }.forEach { w ->
            out.add(w)
            if (w.length >= 4 && w.all { it.code > 127 }) {
                for (i in 0 until w.length - 1 step 2) out.add(w.substring(i, (i + 2).coerceAtMost(w.length)))
            }
        }
        return out
    }

    /**
     * Space-saving compression strategy: archives long old nodes (>30 days) into a compact summary digest!
     */
    fun compactOldVizNodes(): JSONObject {
        val cutoff = addDaysIso(-30)
        val candidates = mutableListOf<JSONObject>()
        readableDatabase.rawQuery(
            "SELECT * FROM viz_nodes WHERE archived = 0 AND updated_at < ? ORDER BY updated_at ASC",
            arrayOf(cutoff),
        ).use { c ->
            while (c.moveToNext()) candidates.add(cursorToVizNode(c))
        }
        if (candidates.isEmpty()) {
            return JSONObject().put("ok", true).put("archivedCount", 0).put("message", "当前没有超过 30 天的旧节点，空间已保持轻量状态！")
        }
        val digest = buildString {
            appendLine("# 历史星盘灵感与链接归档摘要（${todayDateStr()}）")
            candidates.forEach { n ->
                appendLine("- [${n.optString("category")}] ${n.optString("title")}：${n.optString("content").take(80)} ${n.optString("url")}")
            }
        }
        saveItem(kind = "kb", category = "archive", title = "星盘历史归档摘要 (${todayDateStr()})", content = digest, tags = "归档,星盘压缩")
        val cv = ContentValues().apply { put("archived", 1) }
        writableDatabase.update("viz_nodes", cv, "archived = 0 AND updated_at < ?", arrayOf(cutoff))
        return JSONObject().put("ok", true).put("archivedCount", candidates.size).put("message", "已将 ${candidates.size} 条超 30 天旧节点压缩归档到知识库，星盘恢复轻快！")
    }

    fun exportVizNodesMarkdown(): String {
        val nodes = listVizNodes(includeArchived = true)
        return buildString {
            appendLine("# CodePlant 星盘想法与场景链接导出 (${todayDateStr()})")
            appendLine()
            for (i in 0 until nodes.length()) {
                val n = nodes.getJSONObject(i)
                appendLine("## ${n.optString("icon")} ${n.optString("title")} [${n.optString("category")} · ${n.optString("topic")}]")
                appendLine("- 事件：${n.optString("eventLabel")}")
                if (n.optString("url").isNotBlank()) appendLine("- 链接：${n.optString("url")}")
                if (n.optString("content").isNotBlank()) appendLine("- 内容：${n.optString("content")}")
                appendLine()
            }
        }
    }

    fun getStorageMetrics(): JSONObject {
        var vizCount = 0
        var vizChars = 0
        readableDatabase.rawQuery("SELECT COUNT(*), COALESCE(SUM(LENGTH(content)+LENGTH(title)),0) FROM viz_nodes", null).use { c ->
            if (c.moveToFirst()) { vizCount = c.getInt(0); vizChars = c.getInt(1) }
        }
        var itemCount = 0
        var itemChars = 0
        readableDatabase.rawQuery("SELECT COUNT(*), COALESCE(SUM(LENGTH(content)+LENGTH(title)),0) FROM items", null).use { c ->
            if (c.moveToFirst()) { itemCount = c.getInt(0); itemChars = c.getInt(1) }
        }
        return JSONObject()
            .put("vizNodesCount", vizCount)
            .put("itemsCount", itemCount)
            .put("totalChars", vizChars + itemChars)
            .put("approxKb", ((vizChars + itemChars) * 2 / 1024).coerceAtLeast(4))
    }

    private fun cursorToVizNode(c: android.database.Cursor): JSONObject = JSONObject().apply {
        put("id", c.getLong(c.getColumnIndexOrThrow("id")))
        put("nodeType", c.getString(c.getColumnIndexOrThrow("node_type")))
        put("title", c.getString(c.getColumnIndexOrThrow("title")))
        put("icon", c.getString(c.getColumnIndexOrThrow("icon")))
        put("category", c.getString(c.getColumnIndexOrThrow("category")))
        put("topic", c.getString(c.getColumnIndexOrThrow("topic")))
        put("content", c.getString(c.getColumnIndexOrThrow("content")))
        put("url", c.getString(c.getColumnIndexOrThrow("url")))
        put("eventLabel", c.getString(c.getColumnIndexOrThrow("event_label")))
        put("relatedIds", runCatching { JSONArray(c.getString(c.getColumnIndexOrThrow("related_ids"))) }.getOrElse { JSONArray() })
        put("archived", c.getInt(c.getColumnIndexOrThrow("archived")) == 1)
        put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at")))
        put("updatedAt", c.getString(c.getColumnIndexOrThrow("updated_at")))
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
        val id = c.getLong(c.getColumnIndexOrThrow("id"))
        val typeIdx = c.getColumnIndex("task_type")
        val taskType = if (typeIdx >= 0) c.getString(typeIdx).orEmpty().ifBlank { "normal" } else "normal"
        put("id", id)
        put("title", c.getString(c.getColumnIndexOrThrow("title")))
        put("dueAt", c.getString(c.getColumnIndexOrThrow("due_at")))
        put("estimateMin", c.getInt(c.getColumnIndexOrThrow("estimate_min")))
        put("priority", c.getString(c.getColumnIndexOrThrow("priority")))
        put("status", c.getString(c.getColumnIndexOrThrow("status")))
        put("blocker", c.getString(c.getColumnIndexOrThrow("blocker")))
        put("notes", c.getString(c.getColumnIndexOrThrow("notes")))
        put("taskType", taskType)
        put("steps", if (taskType == "project") listTaskSteps(id) else JSONArray())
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
