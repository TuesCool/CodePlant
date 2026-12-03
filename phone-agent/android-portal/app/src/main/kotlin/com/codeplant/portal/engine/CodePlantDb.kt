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
class CodePlantDb(context: Context) : SQLiteOpenHelper(context.applicationContext, "codeplant_v1.db", null, 10) {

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
                created_at TEXT DEFAULT '',
                started_at TEXT DEFAULT '',
                completed_at TEXT DEFAULT '',
                category TEXT DEFAULT '',
                keywords TEXT DEFAULT '',
                remind_enabled INTEGER DEFAULT 0,
                will_level TEXT DEFAULT 'medium',
                link_url TEXT DEFAULT '',
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        createV2Tables(db)
        createV3Tables(db)
        createV4Tables(db)
        createV5Tables(db)
        createV8Tables(db)
        createV9Tables(db)
        createV10Tables(db)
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
        if (oldVersion < 5) {
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN created_at TEXT DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN started_at TEXT DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN completed_at TEXT DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN category TEXT DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN keywords TEXT DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN remind_enabled INTEGER DEFAULT 0") }
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN will_level TEXT DEFAULT 'medium'") }
            createV5Tables(db)
        }
        if (oldVersion < 6) {
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN link_url TEXT DEFAULT ''") }
            // Re-extract clean domain keywords for existing tasks (wipes legacy garbage slices like "而且我希")
            runCatching {
                db.rawQuery("SELECT id, title, notes, category FROM tasks", null).use { c ->
                    while (c.moveToNext()) {
                        val tid = c.getLong(0)
                        val title = c.getString(1).orEmpty()
                        val notes = c.getString(2).orEmpty()
                        val cat = c.getString(3).orEmpty().ifBlank { inferTaskCategory(title, notes) }
                        val cleanKw = extractTaskKeywords(title, notes, cat)
                        val cv = ContentValues().apply {
                            put("category", cat)
                            put("keywords", cleanKw)
                        }
                        db.update("tasks", cv, "id = ?", arrayOf(tid.toString()))
                    }
                }
            }
        }
        if (oldVersion < 7) {
            runCatching { seedV7CuratedInfoSources(db) }
        }
        if (oldVersion < 8) {
            createV8Tables(db)
        }
        if (oldVersion < 9) {
            createV9Tables(db)
        }
        if (oldVersion < 10) {
            createV10Tables(db)
        }
    }

    private fun createV10Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS craft_entries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                domain TEXT NOT NULL DEFAULT 'cooking',
                category TEXT NOT NULL,
                title TEXT NOT NULL,
                summary TEXT DEFAULT '',
                steps_text TEXT DEFAULT '',
                principle TEXT DEFAULT '',
                method_tips TEXT DEFAULT '',
                tags TEXT DEFAULT '',
                link_url TEXT DEFAULT '',
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS craft_tag_links (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                target_key TEXT NOT NULL,
                title TEXT NOT NULL,
                url TEXT NOT NULL,
                note TEXT DEFAULT '',
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun createV9Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS room_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                category TEXT NOT NULL,
                sub_category TEXT DEFAULT '',
                style_tags TEXT DEFAULT '',
                status TEXT DEFAULT 'in_use',
                quantity INTEGER DEFAULT 1,
                location TEXT DEFAULT '',
                purchased_at TEXT DEFAULT '',
                shelf_life_days INTEGER DEFAULT 0,
                expires_at TEXT DEFAULT '',
                remind_enabled INTEGER DEFAULT 1,
                half_reminded INTEGER DEFAULT 0,
                prev_day_reminded INTEGER DEFAULT 0,
                notes TEXT DEFAULT '',
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun createV8Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS qq_messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                package_name TEXT DEFAULT 'com.tencent.mobileqq',
                chat_name TEXT NOT NULL,
                sender TEXT DEFAULT '',
                content TEXT NOT NULL,
                is_group INTEGER DEFAULT 0,
                has_file INTEGER DEFAULT 0,
                file_name TEXT DEFAULT '',
                file_ext TEXT DEFAULT '',
                reply_status TEXT DEFAULT 'captured',
                reply_text TEXT DEFAULT '',
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS qq_files (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                file_name TEXT NOT NULL,
                file_ext TEXT DEFAULT '未知格式',
                file_category TEXT DEFAULT '其他文件',
                file_size INTEGER DEFAULT 0,
                source_chat TEXT NOT NULL,
                source_sender TEXT DEFAULT '',
                is_group INTEGER DEFAULT 0,
                local_path TEXT DEFAULT '',
                content_uri TEXT DEFAULT '',
                source_kind TEXT DEFAULT 'notify',
                jump_key TEXT DEFAULT '',
                forwarded_pc INTEGER DEFAULT 0,
                forwarded_groups TEXT DEFAULT '',
                status TEXT DEFAULT 'captured',
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS qq_contacts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                chat_name TEXT NOT NULL UNIQUE,
                qq_uin TEXT DEFAULT '',
                is_group INTEGER DEFAULT 0,
                is_self_group INTEGER DEFAULT 0,
                whitelist_reply INTEGER DEFAULT 0,
                auto_forward_target INTEGER DEFAULT 0,
                notes TEXT DEFAULT '',
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS qq_reply_rules (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                keyword TEXT NOT NULL,
                reply_text TEXT NOT NULL,
                scope TEXT DEFAULT 'all',
                enabled INTEGER DEFAULT 1,
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        // Seed 2 practical starter rules only if empty
        val count = db.rawQuery("SELECT COUNT(*) FROM qq_reply_rules", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
        if (count == 0) {
            val now = isoNow()
            listOf(
                Triple("在吗", "在的，我现在正专注处理任务，你直接留言说明事情或发文件，我稍后第一时间回复你～", "private"),
                Triple("发一下文件", "收到！我已记录你的文件需求，稍后整理好发给你。", "all"),
            ).forEach { (kw, rep, scope) ->
                db.insert(
                    "qq_reply_rules",
                    null,
                    ContentValues().apply {
                        put("keyword", kw)
                        put("reply_text", rep)
                        put("scope", scope)
                        put("enabled", 1)
                        put("created_at", now)
                    },
                )
            }
        }
    }

    private fun createV5Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS info_sources (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                icon TEXT DEFAULT '🌐',
                url TEXT NOT NULL,
                category TEXT DEFAULT '常用检索',
                note TEXT DEFAULT '',
                sort_order INTEGER DEFAULT 0,
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS health_dimensions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                dim_key TEXT NOT NULL,
                title TEXT NOT NULL,
                icon TEXT DEFAULT '💚',
                value_text TEXT DEFAULT '',
                score INTEGER DEFAULT 5,
                note TEXT DEFAULT '',
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS j_plan_progress (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                stage_idx INTEGER DEFAULT 1,
                stage_title TEXT NOT NULL,
                milestone_title TEXT NOT NULL,
                logic_note TEXT DEFAULT '',
                action_plan TEXT DEFAULT '',
                feasibility_pct INTEGER DEFAULT 85,
                completed INTEGER DEFAULT 0,
                reflection TEXT DEFAULT '',
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        seedV5Defaults(db)
    }

    private fun seedV5Defaults(db: SQLiteDatabase) {
        val now = isoNow()
        seedV7CuratedInfoSources(db)
        var hCount = 0
        db.rawQuery("SELECT COUNT(*) FROM health_dimensions", null).use { c -> if (c.moveToFirst()) hCount = c.getInt(0) }
        if (hCount == 0) {
            listOf(
                arrayOf("diet_plate", "饮食与餐盘", "🥗", "211餐盘：2拳蔬菜 / 1掌蛋白 / 1拳主食", "7", "少精制糖，保证优质蛋白与饮水"),
                arrayOf("schedule", "作息节律", "🌙", "目标 23:30 入睡 · 07:30 起床", "7", "睡前30分钟远离强蓝光"),
                arrayOf("exercise", "运动习惯", "🏃", "本周有氧+力量 3 次", "7", "同步小米健康自动补充记录"),
                arrayOf("learning", "学习输入", "📚", "每日深度阅读/复盘 30 分钟", "8", "输入后沉淀 1 条检索库笔记"),
                arrayOf("stress", "压力源头与当前压力值", "🧠", "当前压力值 4/10 · 来源：项目节点与睡眠波动", "4", "高压力时先拆 15 分钟第一步"),
                arrayOf("body", "身体指标", "🩺", "静息心率 / 体重 / 体脂 / 精力状态", "7", "按周记录趋势而非单日焦虑"),
            ).forEach { row ->
                val cv = ContentValues().apply {
                    put("dim_key", row[0])
                    put("title", row[1])
                    put("icon", row[2])
                    put("value_text", row[3])
                    put("score", row[4].toInt())
                    put("note", row[5])
                    put("updated_at", now)
                }
                db.insert("health_dimensions", null, cv)
            }
        }
        var jCount = 0
        db.rawQuery("SELECT COUNT(*) FROM j_plan_progress", null).use { c -> if (c.moveToFirst()) jCount = c.getInt(0) }
        if (jCount == 0) {
            listOf(
                arrayOf("1", "Lv.1 微启动锚点", "每天只给 1 件最重要的事设截止时间并点击「启动」", "P向J转变最忌一次排满全天导致逆反；用极小阻力建立『启动即进入排期』的掌控感。", "每天早上选 1 条 P0/P1 任务，用滚轮设好今日截止时间并点启动，完成后勾选。", "94"),
                arrayOf("2", "Lv.2 30% 缓冲余量", "使用 AI 加权排期并诚实评估强/弱意愿", "计划崩溃的核心原因是低估耗时与忽略情绪阻力；给每块留 30% 缓冲并补偿弱意愿任务。", "连续 3 天在排期前回答 3 个前置问题，把弱意愿任务拆成 15 分钟起手式。", "88"),
                arrayOf("3", "Lv.3 闭环反馈习惯", "睡前 2 分钟在「需求史」补 1 句经验备注", "让每一次完成和延期都变成资产而不是愧疚，形成正向多巴胺循环。", "每天完成或结束任务后补 1 句『卡点/解法』，周末一键导出 Markdown 复盘。", "84"),
                arrayOf("4", "Lv.4 精力节律匹配", "把高认知任务对齐高精力时段，低谷只做收尾", "J 人不是靠意志力硬扛，而是靠环境与节律自动化。", "结合健康页的作息与压力值，上午放强攻任务，下午低谷放整理/回复类事务。", "80"),
                arrayOf("5", "Lv.5 游刃有余自洽系统", "周计划留白 20%，建立个人稳定秩序感", "真正的 J 人系统是温柔而有弹性的：有序却不紧绷，计划服务人而非奴役人。", "每周日花 10 分钟清空过期任务、归类关键词，并同步最顺手的专属布局。", "78"),
            ).forEach { row ->
                val cv = ContentValues().apply {
                    put("stage_idx", row[0].toInt())
                    put("stage_title", row[1])
                    put("milestone_title", row[2])
                    put("logic_note", row[3])
                    put("action_plan", row[4])
                    put("feasibility_pct", row[5].toInt())
                    put("completed", 0)
                    put("reflection", "")
                    put("updated_at", now)
                }
                db.insert("j_plan_progress", null, cv)
            }
        }
    }

    private fun seedV7CuratedInfoSources(db: SQLiteDatabase) {
        val now = isoNow()
        // Gracefully tidy legacy v5 default categories into the new unified structure (never touching user custom links)
        runCatching {
            db.execSQL("UPDATE info_sources SET category = '编程开发与代码社区' WHERE category = '技术与代码' AND url LIKE '%github.com%'")
            db.execSQL("UPDATE info_sources SET category = 'AI' WHERE category = '深度信息' AND url LIKE '%zhihu.com%'")
            db.execSQL("UPDATE info_sources SET category = '百科、气象与资源工具' WHERE category IN ('搜索引擎','效率工具') AND (url LIKE '%bing.com%' OR url LIKE '%sspai.com%')")
        }

        val existingUrls = HashSet<String>()
        db.rawQuery("SELECT url FROM info_sources", null).use { c ->
            while (c.moveToNext()) {
                val u = c.getString(0).orEmpty().trim().lowercase().trimEnd('/')
                if (u.isNotBlank()) existingUrls.add(u)
            }
        }

        // Format: arrayOf(title, icon, url, category, note)
        val curated = listOf(
            // 1. AI（AI前沿 + 全网热榜统一收纳）
            arrayOf("WayToAGI", "🧠", "https://www.waytoagi.com/", "AI", "通往 AGI 之路知识库与 AI 导航"),
            arrayOf("AIHot", "🔥", "https://aihot.virxact.com/", "AI", "每日 AI 热点资讯聚合"),
            arrayOf("今日热榜 TopHub", "📊", "https://tophub.today/", "AI", "全网各大平台热榜聚合"),
            arrayOf("NewsNow", "⚡", "https://newsnow.busiyi.world/", "AI", "实时热点新闻阅读器"),
            arrayOf("MuchRank", "📈", "https://www.muchrank.com/", "AI", "多维度榜单聚合"),
            arrayOf("知乎热榜", "💡", "https://www.zhihu.com/", "AI", "专业问答与行业观察"),

            // 2. 编程开发与代码社区（托管 / Git / 教程 / 社区 / Build Your Own X）
            arrayOf("GitHub", "🐙", "https://github.com/", "编程开发与代码社区", "全球最大开源代码托管与协作平台"),
            arrayOf("Gitee 码云", "🦊", "https://gitee.com/", "编程开发与代码社区", "国内高速 Git 代码托管与开源社区"),
            arrayOf("Build Your Own X", "🚀", "https://github.com/codecrafters-io/build-your-own-x", "编程开发与代码社区", "从零手写数据库/OS/Git 等硬核实战合集"),
            arrayOf("Learn Git Branching", "🌿", "https://learngitbranching.js.org/?locale=zh_CN", "编程开发与代码社区", "交互式 Git 分支可视化练习神器"),
            arrayOf("Pro Git 中文手册", "📘", "https://git-scm.com/book/zh/v2", "编程开发与代码社区", "Git 官方权威教程与命令速查"),
            arrayOf("菜鸟教程 Runoob", "🐣", "https://www.runoob.com/", "编程开发与代码社区", "全栈编程语言与基础语法速查教程"),
            arrayOf("MDN Web Docs", "🌐", "https://developer.mozilla.org/zh-CN/", "编程开发与代码社区", "前端 HTML/CSS/JS 权威中文文档"),
            arrayOf("QuickRef 速查表", "⚡", "https://quickref.me/", "编程开发与代码社区", "编程/Linux/Git/Docker 一页速查清单"),
            arrayOf("Roadmap.sh", "🗺️", "https://roadmap.sh/", "编程开发与代码社区", "开发者全栈与 AI 系统学习路线图"),
            arrayOf("Stack Overflow", "💬", "https://stackoverflow.com/", "编程开发与代码社区", "全球程序员技术问答社区"),
            arrayOf("稀土掘金", "🧱", "https://juejin.cn/", "编程开发与代码社区", "中文开发者技术文章与实战社区"),
            arrayOf("SegmentFault 思否", "🧩", "https://segmentfault.com/", "编程开发与代码社区", "中文专业技术问答与专栏社区"),
            arrayOf("V2EX", "🍊", "https://www.v2ex.com/", "编程开发与代码社区", "程序员与创意工作者交流社区"),
            arrayOf("HelloGitHub", "⭐", "https://hellogithub.com/", "编程开发与代码社区", "有趣、入门级开源项目月刊精选"),

            // 3. 健身与人体解剖
            arrayOf("MuscleWiki", "💪", "https://musclewiki.com/zh-cn", "健身与人体解剖", "点选人体肌群查看对应训练动作"),
            arrayOf("3DBody 肌肉系统", "🧬", "https://www.d-d-d.cn/3DBody/System/Muscle/index.html", "健身与人体解剖", "交互式 3D 肌肉系统图谱"),
            arrayOf("3Dbody 解剖资源", "🦴", "https://www.3dbody.com/anatomy/resource-detail/1/10710/6625", "健身与人体解剖", "人体解剖结构资源详情"),
            arrayOf("医维度 3D 解剖", "🩺", "https://www.evdo.vip/web/", "健身与人体解剖", "3D 医学人体解剖仿真系统"),
            arrayOf("Visible Body 骨骼", "🩻", "https://www.visiblebody.com/zh/learn/skeleton", "健身与人体解剖", "人体骨骼系统学习指南"),
            arrayOf("ZygoteBody 3D", "🧍", "https://www.coolexplore.com/zh/item/zygotebody", "健身与人体解剖", "浏览器端 3D 人体分层透视"),
            arrayOf("Complete Anatomy", "🔬", "https://completeanatomy.cn/", "健身与人体解剖", "专业 3D 人体解剖平台"),

            // 4. 食物挑选与营养
            arrayOf("选食物网", "🥬", "https://www.xuanshiwu.com/foods/1/", "食物挑选与营养", "按分类与营养特征挑选食材"),
            arrayOf("唤醒食物", "🥑", "https://www.foodwake.cn/", "食物挑选与营养", "食物营养成分与升糖指数（GI）查询"),
            arrayOf("食物热量查询", "🔥", "https://www.shenqiku.cn/tools/health/food-calories", "食物挑选与营养", "常见食材与餐品卡路里速查"),
            arrayOf("中国居民膳食指南", "📘", "http://dg.cnsoc.org/gzdtnewslist_0403_2_1.htm", "食物挑选与营养", "中国营养学会官方膳食指导"),
            arrayOf("疾控·食物成分查询", "🧪", "https://nlc.chinanutri.cn/fq/", "食物挑选与营养", "中国疾控营养所官方食物成分库"),
            arrayOf("浙大膳食营养表", "🎓", "https://nutrition.zju.edu.cn/#/layout/foodcompositiontable/foodClassify", "食物挑选与营养", "浙江大学食物成分分类数据库"),
            arrayOf("哈佛健康饮食餐盘", "🍽️", "https://nutritionsource.hsph.harvard.edu/healthy-eating-plate/translations/chinese-simplified/", "食物挑选与营养", "哈佛公卫学院科学餐盘搭配指南"),
            arrayOf("怎么吃", "🥣", "https://howtoeat.cn/diet", "食物挑选与营养", "日常健康饮食方案参考"),

            // 5. 饮食与菜谱
            arrayOf("AI 食谱生成器", "✨", "https://aigconly.com/recipe-generator", "饮食与菜谱", "免费在线 AI 生成食谱与营养信息"),
            arrayOf("食用手册", "🧊", "https://cook.yunyoujun.cn/", "饮食与菜谱", "勾选冰箱现有食材，自动匹配能做的菜"),
            arrayOf("下厨房", "🥘", "https://www.xiachufang.com/", "饮食与菜谱", "热门家常与烘焙菜谱社区"),
            arrayOf("美食天下", "🍜", "https://www.meishichina.com/", "饮食与菜谱", "综合菜谱与食材做法大全"),
            arrayOf("唤醒食物·菜谱检索", "🥗", "https://www.foodwake.cn/cookbook/cookbook-search", "饮食与菜谱", "结合营养数据的菜谱搜索"),
            arrayOf("运动减脂食谱", "🏃", "https://keeprun.cn/fuzu/shipu", "饮食与菜谱", "运动/跑步人群营养食谱"),
            arrayOf("Cookidoo 美善品", "🍲", "https://cookidoo.com.cn/foundation/zh-Hans-CN", "饮食与菜谱", "官方标准化步骤食谱库"),
            arrayOf("小厨说", "👨‍🍳", "https://www.xiaochushuo.com/", "饮食与菜谱", "烹饪教学与家常食谱"),
            arrayOf("香哈菜谱", "🥢", "https://www.xiangha.com/", "饮食与菜谱", "图文家常菜谱与饮食百科"),
            arrayOf("大众美食网", "🍱", "https://www.dzmeishi.com/", "饮食与菜谱", "大众家常菜与地方美食做法"),
            arrayOf("做饭吃", "🍳", "https://www.zuofanchi.cn/", "饮食与菜谱", "快手菜与家常做法合集"),
            arrayOf("聚餐网菜谱", "🍛", "https://www.jucanw.com/", "饮食与菜谱", "聚餐宴客与家常菜谱大全"),
            arrayOf("在线菜谱大全", "📖", "https://www.toolapi.cc/cookbook/", "饮食与菜谱", "轻量快速菜谱检索工具"),
            arrayOf("家常菜谱库", "🍺", "http://caipu.chinabeer.com/caipu/index.htm", "饮食与菜谱", "传统分类家常菜谱索引"),

            // 6. 购物策略
            arrayOf("买购网选购攻略", "🏷️", "https://www.maigoo.com/goomai/222104.html", "购物策略", "商品挑选指南与品牌选购知识"),
            arrayOf("一亩田市场行情", "🥕", "https://www.ymt.com/hangqing/shichang", "购物策略", "全国蔬菜/水果/肉蛋批发市场实时菜价"),
            arrayOf("线报优惠监控", "💸", "https://xb.teem9.cn/", "购物策略", "实时优惠与省钱线报信息流"),

            // 7. 百科、气象与资源工具
            arrayOf("wikiHow 中文", "📗", "https://zh.wikihow.com/%E9%A6%96%E9%A1%B5", "百科、气象与资源工具", "各类生活与动手技能分步教程"),
            arrayOf("全历史", "⏳", "https://www.allhistory.com/", "百科、气象与资源工具", "交互式历史时间轴与人物关系图谱"),
            arrayOf("全球实时闪电地图", "⛈️", "https://www.lightningmaps.org/", "百科、气象与资源工具", "全球雷电落点与雷暴实时监测"),
            arrayOf("晚霞火烧云预报", "🌇", "https://sunsetbot.top/detailed/", "百科、气象与资源工具", "日出日落朝霞/晚霞质量指数预报"),
            arrayOf("33台词", "🎬", "https://33tc.net/", "百科、气象与资源工具", "按影视台词搜索对应电影画面与片段"),
            arrayOf("合众盘", "☁️", "https://hezhongpan.com/", "百科、气象与资源工具", "综合网盘资源聚合搜索"),
            arrayOf("必应首页", "🔎", "https://cn.bing.com/", "百科、气象与资源工具", "内置必应浏览器默认入口"),
            arrayOf("少数派", "✨", "https://sspai.com/", "百科、气象与资源工具", "数字生活与效率工作流灵感"),
        )

        curated.forEachIndexed { idx, row ->
            val normUrl = row[2].trim().lowercase().trimEnd('/')
            if (normUrl !in existingUrls) {
                val cv = ContentValues().apply {
                    put("title", row[0])
                    put("icon", row[1])
                    put("url", row[2])
                    put("category", row[3])
                    put("note", row[4])
                    put("sort_order", idx)
                    put("created_at", now)
                }
                db.insert("info_sources", null, cv)
                existingUrls.add(normUrl)
            }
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

    private val domainKeywordLexicon = listOf(
        "需求", "架构", "布局", "交互", "排版", "排期", "时间线", "复盘", "破局", "项目",
        "开发", "代码", "接口", "测试", "调试", "上线", "发布", "版本", "优化", "重构",
        "微信", "通话", "通知", "权限", "隐私", "安全", "备份", "导出", "同步", "离线",
        "大模型", "模型", "检索", "知识库", "信息源", "必应", "飞书", "GitHub", "Notion", "Obsidian", "语雀",
        "学习", "阅读", "读书", "笔记", "英语", "写作", "算法", "论文", "课程", "面试", "简历",
        "健康", "睡眠", "作息", "运动", "跑步", "健身", "饮食", "餐盘", "压力", "体检", "心理",
        "沟通", "话术", "谈判", "汇报", "评审", "会议", "客户", "合同", "社交", "家庭", "恋爱",
        "财务", "理财", "预算", "账单", "购物", "出行", "机票", "旅游", "装修", "整理", "效率", "习惯",
    )

    private val cnStopWords = setOf(
        "而且", "而且我", "而且我希", "我希望", "希望", "不然", "不然这个", "这个", "那个", "这些", "那些",
        "需要", "完成", "一下", "进行", "处理", "关于", "今天", "明天", "后天", "目前", "现在", "当前",
        "然后", "之后", "之前", "可以", "应该", "能够", "已经", "还是", "或者", "因为", "所以", "如果",
        "虽然", "但是", "不过", "只是", "就是", "不是", "没有", "不要", "不能", "怎么", "什么", "如何",
        "一个", "一些", "东西", "地方", "时候", "问题", "事情", "内容", "方面", "这样", "那样", "这里",
        "那里", "上面", "下面", "里面", "外面", "自己", "我们", "你们", "他们", "别人", "大家", "非常",
        "比较", "可能", "一定", "必须", "最好", "先按", "具体", "相关", "对应", "所有", "全部", "其他",
    )

    private val cnFillerBoundary = Regex(
        "(?:而且|但是|不过|不然|因为|所以|如果|虽然|并且|同时|另外|然后|或者|以及|还有|希望|想要|需要|可以|应该|能够|必须|最好|这个|那个|这些|那些|什么|怎么|如何|一下|一个|一些|目前|现在|当前|就是|不是|没有|不要|不能|把|被|让|给|向|的|了|着|过|是|在|和|与|及|就|都|也|很|太|再|先|再把|再去)+",
    )

    private fun inferTaskCategory(title: String, notes: String): String {
        val text = "$title $notes"
        return when {
            Regex("需求|产品|原型|交互|体验|评审").containsMatchIn(text) -> "产品需求"
            Regex("开发|代码|接口|测试|上线|架构|Bug|GitHub|APK|脚本|算法").containsMatchIn(text) -> "技术研发"
            Regex("项目|排期|汇报|会议|客户|合同|推进|交付|方案|文档").containsMatchIn(text) -> "工作推进"
            Regex("学习|阅读|复盘|课程|英语|笔记|论文|模型|AI|面试|读书").containsMatchIn(text) -> "学习成长"
            Regex("运动|跑步|健身|睡眠|饮食|体检|医院|早睡|压力|健康").containsMatchIn(text) -> "健康生活"
            Regex("微信|沟通|话术|谈判|朋友|聚餐|社交|恋爱").containsMatchIn(text) -> "沟通社交"
            Regex("理财|账单|缴费|投资|报销|预算|财务").containsMatchIn(text) -> "财务理财"
            Regex("旅游|机票|火车|出差|路线|出行|预约").containsMatchIn(text) -> "出行安排"
            Regex("买|快递|打扫|整理|装修|家|家庭").containsMatchIn(text) -> "日常事务"
            else -> "个人规划"
        }
    }

    private fun extractTaskKeywords(title: String, notes: String, category: String): String {
        val tokens = LinkedHashSet<String>()
        val combined = "$title $notes"

        // 1. High-signal curated domain lexicon hits
        for (term in domainKeywordLexicon) {
            if (combined.contains(term, ignoreCase = true)) {
                tokens.add(term)
                if (tokens.size >= 5) break
            }
        }

        // 2. Clean English / tech identifiers (e.g. GitHub, API, SQLite, Bing, UI)
        Regex("\\b[A-Za-z][A-Za-z0-9_+.-]{1,16}\\b").findAll(combined).forEach { m ->
            val w = m.value.trim()
            if (w.lowercase() !in setOf("http", "https", "www", "com", "cn", "org", "html", "the", "and", "for", "with")) {
                tokens.add(w)
            }
        }

        // 3. Clean short Chinese phrases split by punctuation & filler words (NEVER blind .take(4)!)
        val stripped = title
            .replace(Regex("https?://\\S+"), " ")
            .replace(Regex("[，,。！？!?：:；;（）()\\[\\]【】「」\"'、/\\\\|\\n\\r]+"), " ")
        stripped.split(Regex("\\s+")).forEach { seg ->
            seg.split(cnFillerBoundary).forEach { frag ->
                val clean = frag.trim()
                if (clean.length in 2..6 &&
                    clean !in cnStopWords &&
                    !clean.all { it.isDigit() } &&
                    !Regex("^[我你他她它这那某每各不很都也就还再先]+").containsMatchIn(clean)
                ) {
                    tokens.add(clean)
                }
            }
        }

        if (tokens.isEmpty() && category.isNotBlank()) tokens.add(category)
        return tokens.take(5).joinToString(",")
    }

    fun addTask(
        title: String,
        priority: String = "P1",
        estimateMin: Int = 30,
        dueAt: String = "",
        notes: String = "",
        taskType: String = "normal",
        category: String = "",
        willLevel: String = "medium",
        linkUrl: String = "",
    ): JSONObject {
        val now = isoNow()
        val cleanTitle = title.trim()
        val cleanNotes = notes.trim()
        val resolvedCat = category.trim().ifBlank { inferTaskCategory(cleanTitle, cleanNotes) }
        val resolvedKw = extractTaskKeywords(cleanTitle, cleanNotes, resolvedCat)
        val cv = ContentValues().apply {
            put("title", cleanTitle)
            put("priority", priority.ifBlank { "P1" })
            put("estimate_min", estimateMin.coerceIn(5, 480))
            put("due_at", dueAt.trim())
            put("notes", cleanNotes)
            put("task_type", if (taskType == "project") "project" else "normal")
            put("status", "todo")
            put("created_at", now)
            put("started_at", "")
            put("completed_at", "")
            put("category", resolvedCat)
            put("keywords", resolvedKw)
            put("remind_enabled", 0)
            put("will_level", willLevel.ifBlank { "medium" })
            put("link_url", linkUrl.trim())
            put("updated_at", now)
        }
        val id = writableDatabase.insert("tasks", null, cv)
        return getTaskById(id) ?: JSONObject().put("id", id).put("title", cleanTitle)
    }

    fun getTaskById(id: Long): JSONObject? {
        readableDatabase.rawQuery("SELECT * FROM tasks WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return null
            return cursorToTask(c)
        }
    }

    fun listTasks(statusFilter: String = "all"): JSONArray {
        val sql = when (statusFilter) {
            "done" -> "SELECT * FROM tasks WHERE status = 'done' ORDER BY COALESCE(NULLIF(completed_at,''), updated_at) DESC, id DESC"
            "all", "" -> "SELECT * FROM tasks ORDER BY CASE WHEN status = 'done' THEN 1 ELSE 0 END ASC, CASE WHEN status = 'done' THEN COALESCE(NULLIF(completed_at,''), updated_at) ELSE '' END DESC, id DESC"
            else -> "SELECT * FROM tasks WHERE status = ? ORDER BY id DESC"
        }
        val args = if (statusFilter == "all" || statusFilter.isBlank() || statusFilter == "done") null else arrayOf(statusFilter)
        val arr = JSONArray()
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) arr.put(cursorToTask(c))
        }
        return arr
    }

    fun updateTask(
        id: Long,
        title: String? = null,
        priority: String? = null,
        notes: String? = null,
        status: String? = null,
        blocker: String? = null,
        dueAt: String? = null,
        taskType: String? = null,
        category: String? = null,
        keywords: String? = null,
        remindEnabled: Boolean? = null,
        willLevel: String? = null,
        linkUrl: String? = null,
    ): JSONObject? {
        val existing = getTaskById(id) ?: return null
        val now = isoNow()
        val finalTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: existing.optString("title")
        val finalNotes = notes?.trim() ?: existing.optString("notes")
        val finalCat = category?.trim()?.ifBlank { inferTaskCategory(finalTitle, finalNotes) }
            ?: existing.optString("category").ifBlank { inferTaskCategory(finalTitle, finalNotes) }
        val finalKw = keywords?.trim() ?: if (title != null || notes != null || category != null) {
            extractTaskKeywords(finalTitle, finalNotes, finalCat)
        } else {
            existing.optString("keywords")
        }

        val cv = ContentValues().apply {
            if (title != null) put("title", finalTitle)
            priority?.let { put("priority", it.ifBlank { "P1" }) }
            if (notes != null) put("notes", finalNotes)
            status?.let { st ->
                put("status", st)
                if (st == "doing" && existing.optString("startedAt").isBlank()) {
                    put("started_at", now)
                }
                if (st == "done") {
                    put("completed_at", now)
                } else if (st == "todo") {
                    put("completed_at", "")
                }
            }
            blocker?.let { put("blocker", it) }
            dueAt?.let { put("due_at", it.trim()) }
            taskType?.let { put("task_type", if (it == "project") "project" else "normal") }
            put("category", finalCat)
            put("keywords", finalKw)
            remindEnabled?.let { put("remind_enabled", if (it) 1 else 0) }
            willLevel?.let { put("will_level", it) }
            linkUrl?.let { put("link_url", it.trim()) }
            put("updated_at", now)
        }
        writableDatabase.update("tasks", cv, "id = ?", arrayOf(id.toString()))

        val updated = getTaskById(id) ?: return null
        if (title != null || priority != null) {
            val slotCv = ContentValues().apply {
                put("title", "[${updated.optString("priority")}] ${updated.optString("title")}")
            }
            writableDatabase.update("plan_slots", slotCv, "task_id = ?", arrayOf(id.toString()))
        }
        if (status == "doing") {
            enqueueStartedTaskIntoTodayPlan(updated)
        } else if (status == "done") {
            val doneCv = ContentValues().apply { put("done", 1) }
            writableDatabase.update("plan_slots", doneCv, "task_id = ?", arrayOf(id.toString()))
        }
        return updated
    }

    /**
     * When a task is started (#18), automatically adds it into today's schedule sorted chronologically.
     */
    fun enqueueStartedTaskIntoTodayPlan(task: JSONObject) {
        val today = todayDateStr()
        val taskId = task.optLong("id")
        var exists = false
        readableDatabase.rawQuery(
            "SELECT id FROM plan_slots WHERE plan_date = ? AND task_id = ? LIMIT 1",
            arrayOf(today, taskId.toString()),
        ).use { c -> if (c.moveToFirst()) exists = true }
        if (exists) return

        val fmt = SimpleDateFormat("HH:mm", Locale.US)
        val cal = Calendar.getInstance()
        val startStr = fmt.format(cal.time)
        val estMin = task.optInt("estimateMin", 30).coerceIn(15, 180)
        cal.add(Calendar.MINUTE, (estMin * 1.3).toInt().coerceAtLeast(15))
        val endStr = fmt.format(cal.time)
        val slotId = "$today-start-$taskId-${System.currentTimeMillis() % 10000}"
        val cv = ContentValues().apply {
            put("id", slotId)
            put("plan_date", today)
            put("task_id", taskId)
            put("title", "[${task.optString("priority")}] ${task.optString("title")}")
            put("start_time", startStr)
            put("end_time", endStr)
            put("done", 0)
            put("reminded", 0)
        }
        writableDatabase.insert("plan_slots", null, cv)
    }

    fun deleteTask(id: Long): Boolean {
        writableDatabase.delete("task_steps", "task_id = ?", arrayOf(id.toString()))
        writableDatabase.delete("plan_slots", "task_id = ?", arrayOf(id.toString()))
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

    fun updatePlanSlotTime(slotId: String, startTime: String, endTime: String): Boolean {
        val cv = ContentValues().apply {
            if (startTime.isNotBlank()) put("start_time", startTime.trim())
            if (endTime.isNotBlank()) put("end_time", endTime.trim())
        }
        return writableDatabase.update("plan_slots", cv, "id = ?", arrayOf(slotId)) > 0
    }

    fun togglePlanSlot(slotId: String, done: Boolean) {
        val cv = ContentValues().apply { put("done", if (done) 1 else 0) }
        writableDatabase.update("plan_slots", cv, "id = ?", arrayOf(slotId))
        // Sync linked task completion & timestamp (#16 / #18)!
        readableDatabase.rawQuery("SELECT task_id FROM plan_slots WHERE id = ? LIMIT 1", arrayOf(slotId)).use { c ->
            if (c.moveToFirst()) {
                val tid = c.getLong(0)
                if (tid > 0L) {
                    updateTask(tid, status = if (done) "done" else "doing")
                }
            }
        }
    }

    /**
     * Weighted AI/Offline Schedule Generator (#20 / #22):
     * Incorporates urgency, quadrant importance (P0/P1/P2 combo), strong/weak will, energy match,
     * and procrastination compensation coefficient.
     */
    fun generateWeightedDailyPlan(
        strategy: String = "balanced",
        energyLevel: String = "medium",
        strongWillHint: String = "",
        weakWillHint: String = "",
        busyWindow: String = "",
    ): JSONObject {
        val today = todayDateStr()
        writableDatabase.delete("plan_slots", "plan_date = ?", arrayOf(today))

        val wUrgency = when (strategy) {
            "sprint" -> 0.42
            "will" -> 0.25
            else -> 0.32
        }
        val wImportance = when (strategy) {
            "sprint" -> 0.28
            "will" -> 0.25
            else -> 0.30
        }
        val wWill = when (strategy) {
            "will" -> 0.35
            "sprint" -> 0.15
            else -> 0.23
        }
        val wEnergy = (1.0 - wUrgency - wImportance - wWill).coerceAtLeast(0.10)
        val compCoeff = when (energyLevel) {
            "high" -> 1.15
            "low" -> 1.45
            else -> 1.30
        }

        val candidates = mutableListOf<JSONObject>()
        readableDatabase.rawQuery(
            "SELECT * FROM tasks WHERE status IN ('doing','todo','blocked') ORDER BY id ASC LIMIT 16",
            null,
        ).use { c ->
            while (c.moveToNext()) candidates.add(cursorToTask(c))
        }

        val nowMs = System.currentTimeMillis()
        val scored = candidates.map { t ->
            val pri = t.optString("priority", "P1")
            val title = t.optString("title")
            val impScore = when {
                pri.contains("P0") && pri.contains("P1") -> 100.0
                pri.contains("P0") -> 88.0
                pri.contains("P1") -> 76.0
                else -> 52.0
            }
            val due = t.optString("dueAt")
            val urgScore = if (due.isBlank()) {
                45.0
            } else {
                val dueMs = parseDueMillis(due)
                val hrs = if (dueMs > 0L) (dueMs - nowMs) / 3_600_000.0 else 48.0
                when {
                    hrs <= 0 -> 100.0
                    hrs <= 6 -> 95.0
                    hrs <= 24 -> 85.0
                    hrs <= 72 -> 68.0
                    else -> 50.0
                }
            }
            val isStrong = strongWillHint.isNotBlank() && strongWillHint.split(Regex("[,，、\\s]+")).any { it.isNotBlank() && title.contains(it, true) }
            val isWeak = weakWillHint.isNotBlank() && weakWillHint.split(Regex("[,，、\\s]+")).any { it.isNotBlank() && title.contains(it, true) }
            val willScore = when {
                isStrong -> 96.0
                isWeak -> if (strategy == "sprint") 78.0 else 48.0
                t.optString("status") == "doing" -> 86.0
                else -> 68.0
            }
            val energyMatch = when (energyLevel) {
                "high" -> if (impScore >= 85) 95.0 else 72.0
                "low" -> if (t.optInt("estimateMin", 30) <= 30) 92.0 else 58.0
                else -> 78.0
            }
            val score = (urgScore * wUrgency + impScore * wImportance + willScore * wWill + energyMatch * wEnergy)
            Triple(t, score, isWeak)
        }.sortedByDescending { it.second }.take(8)

        val cal = Calendar.getInstance()
        cal.add(Calendar.MINUTE, 5)
        cal.set(Calendar.SECOND, 0)
        val fmt = SimpleDateFormat("HH:mm", Locale.US)
        val slots = JSONArray()
        var conflictWarning = if (busyWindow.isNotBlank()) "已参考你的固定时段说明：$busyWindow" else ""

        for ((idx, triple) in scored.withIndex()) {
            val (task, score, isWeak) = triple
            val rawMin = task.optInt("estimateMin", 30).coerceIn(10, 180)
            val weakBonus = if (isWeak) 1.15 else 1.0
            val bufferedMin = (rawMin * compCoeff * weakBonus).toInt().coerceIn(15, 180)
            val startStr = fmt.format(cal.time)
            cal.add(Calendar.MINUTE, bufferedMin)
            val endStr = fmt.format(cal.time)
            if (cal.get(Calendar.HOUR_OF_DAY) >= 23) {
                conflictWarning = "部分待办含补偿余量后已接近 23:00 静默时段，建议拆分至明日。"
                break
            }
            val tid = task.optLong("id")
            val slotId = "$today-w${idx + 1}-$tid"
            val scoreTag = "%.0f分".format(score)
            val titleOut = "[${task.optString("priority")}·$scoreTag] ${task.optString("title")}"
            val cv = ContentValues().apply {
                put("id", slotId)
                put("plan_date", today)
                put("task_id", tid)
                put("title", titleOut)
                put("start_time", startStr)
                put("end_time", endStr)
                put("done", 0)
                put("reminded", 0)
            }
            writableDatabase.insert("plan_slots", null, cv)
            // Ensure scheduled tasks reflect started state chronologically
            if (task.optString("status") == "todo") {
                val ucv = ContentValues().apply {
                    put("status", "doing")
                    put("started_at", isoNow())
                    put("updated_at", isoNow())
                }
                writableDatabase.update("tasks", ucv, "id = ?", arrayOf(tid.toString()))
            }
            slots.put(
                JSONObject()
                    .put("id", slotId)
                    .put("taskId", tid)
                    .put("title", titleOut)
                    .put("startTime", startStr)
                    .put("endTime", endStr)
                    .put("score", score.toInt())
                    .put("done", false),
            )
            cal.add(Calendar.MINUTE, 10)
        }

        val avgScore = if (scored.isNotEmpty()) scored.map { it.second }.average() else 0.0
        val modelMeta = JSONObject()
            .put("strategy", strategy)
            .put("energyLevel", energyLevel)
            .put("weights", JSONObject()
                .put("urgency", (wUrgency * 100).toInt())
                .put("importance", (wImportance * 100).toInt())
                .put("will", (wWill * 100).toInt())
                .put("energy", (wEnergy * 100).toInt()))
            .put("scoreCoeff", "%.2f".format(avgScore / 100.0))
            .put("compCoeff", "%.2f".format(compCoeff))
            .put("summary", "权重：紧迫 ${(wUrgency * 100).toInt()}% · 重要 ${(wImportance * 100).toInt()}% · 意愿 ${(wWill * 100).toInt()}% · 精力 ${(wEnergy * 100).toInt()}% ｜ 评分系数 ${"%.2f".format(avgScore / 100.0)} ｜ 补偿系数 ${"%.2f".format(compCoeff)}x")

        return JSONObject()
            .put("ok", true)
            .put("date", today)
            .put("slots", slots)
            .put("conflictWarning", conflictWarning)
            .put("modelMeta", modelMeta)
    }

    private fun parseDueMillis(due: String): Long {
        val clean = due.trim().replace("T", " ")
        for (pat in listOf("yyyy-MM-dd HH:mm", "yyyy-MM-dd")) {
            val d = runCatching { SimpleDateFormat(pat, Locale.US).parse(clean) }.getOrNull()
            if (d != null) return d.time
        }
        return 0L
    }

    fun listDueRemindTasks(): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        val nowMs = System.currentTimeMillis()
        readableDatabase.rawQuery("SELECT * FROM tasks WHERE remind_enabled = 1 AND status != 'done' AND due_at != ''", null).use { c ->
            while (c.moveToNext()) {
                val t = cursorToTask(c)
                val dueMs = parseDueMillis(t.optString("dueAt"))
                if (dueMs > 0L && dueMs - nowMs <= 15 * 60 * 1000L) {
                    out.add(t)
                }
            }
        }
        return out
    }

    fun exportTasksMarkdown(taskIds: List<Long> = emptyList()): String {
        val all = listTasks("all")
        val selected = mutableListOf<JSONObject>()
        for (i in 0 until all.length()) {
            val t = all.getJSONObject(i)
            if (taskIds.isEmpty() || t.optLong("id") in taskIds) selected.add(t)
        }
        return buildString {
            appendLine("---")
            appendLine("title: CodePlant 需求史与待办档案")
            appendLine("exported_at: ${isoNow()}")
            appendLine("scope: ${if (taskIds.isEmpty()) "全局全量导出" else "局部筛选导出 (${selected.size} 项)"}")
            appendLine("---")
            appendLine()
            appendLine("# CodePlant 需求史与待办追踪文档 (${todayDateStr()})")
            appendLine()
            appendLine("| 序号 | 优先级 | 状态 | 分类 | 标题 | 设定时间 | 开始时间 | 截止时间 | 完成时间 |")
            appendLine("| :---: | :---: | :---: | :---: | :--- | :---: | :---: | :---: | :---: |")
            selected.forEachIndexed { idx, t ->
                val stZh = when (t.optString("status")) {
                    "done" -> "✅ 已完成"
                    "doing" -> "▶ 进行中"
                    "blocked" -> "⚠️ 待破局"
                    else -> "○ 未启动"
                }
                appendLine(
                    "| ${idx + 1} | `${t.optString("priority")}` | $stZh | ${t.optString("category").ifBlank { "默认" }} | ${t.optString("title")} | ${t.optString("createdAt").take(16).replace("T", " ")} | ${t.optString("startedAt").take(16).replace("T", " ")} | ${t.optString("dueAt").ifBlank { "-" }} | ${t.optString("completedAt").take(16).replace("T", " ")} |",
                )
            }
            appendLine()
            appendLine("## 详细需求节点与经验之谈")
            selected.forEachIndexed { idx, t ->
                appendLine("### ${idx + 1}. ${t.optString("title")} (`${t.optString("priority")}` · #${t.optString("category").ifBlank { "默认" }})")
                val kws = t.optString("keywords").split(",").filter { it.isNotBlank() }
                if (kws.isNotEmpty()) appendLine("- **双向关联关键词**：${kws.joinToString(" ") { "[[$it]]" }}")
                if (t.optString("blocker").isNotBlank()) appendLine("- **阻塞/坑点**：${t.optString("blocker")}")
                if (t.optString("notes").isNotBlank()) appendLine("- **备注与经验**：${t.optString("notes")}")
                val steps = t.optJSONArray("steps")
                if (steps != null && steps.length() > 0) {
                    appendLine("- **项目子步骤**：")
                    for (j in 0 until steps.length()) {
                        val s = steps.getJSONObject(j)
                        val mark = if (s.optString("status") == "done") "x" else " "
                        appendLine("  - [$mark] ${s.optInt("seq")}. ${s.optString("title")}${if (s.optString("solution").isNotBlank()) "（解法：${s.optString("solution")}）" else ""}")
                    }
                }
                appendLine()
            }
        }
    }

    // ==================== V5: Info Sources, Health Dimensions & J-Person Plan ====================

    fun listInfoSources(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM info_sources ORDER BY category ASC, sort_order ASC, id DESC", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        .put("title", c.getString(c.getColumnIndexOrThrow("title")))
                        .put("icon", c.getString(c.getColumnIndexOrThrow("icon")))
                        .put("url", c.getString(c.getColumnIndexOrThrow("url")))
                        .put("category", c.getString(c.getColumnIndexOrThrow("category")))
                        .put("note", c.getString(c.getColumnIndexOrThrow("note")))
                        .put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at"))),
                )
            }
        }
        return arr
    }

    fun saveInfoSource(id: Long = 0L, title: String, icon: String = "🌐", url: String, category: String = "自定义", note: String = ""): JSONObject {
        val cleanUrl = url.trim().let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }
        val cv = ContentValues().apply {
            put("title", title.trim().ifBlank { cleanUrl.take(24) })
            put("icon", icon.trim().ifBlank { "🌐" })
            put("url", cleanUrl)
            put("category", category.trim().ifBlank { "自定义" })
            put("note", note.trim())
            if (id <= 0L) put("created_at", isoNow())
        }
        val finalId = if (id > 0L) {
            writableDatabase.update("info_sources", cv, "id = ?", arrayOf(id.toString()))
            id
        } else {
            writableDatabase.insert("info_sources", null, cv)
        }
        return JSONObject().put("ok", true).put("id", finalId)
    }

    fun deleteInfoSource(id: Long): Boolean = writableDatabase.delete("info_sources", "id = ?", arrayOf(id.toString())) > 0

    fun listHealthDimensions(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM health_dimensions ORDER BY id ASC", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        .put("dimKey", c.getString(c.getColumnIndexOrThrow("dim_key")))
                        .put("title", c.getString(c.getColumnIndexOrThrow("title")))
                        .put("icon", c.getString(c.getColumnIndexOrThrow("icon")))
                        .put("valueText", c.getString(c.getColumnIndexOrThrow("value_text")))
                        .put("score", c.getInt(c.getColumnIndexOrThrow("score")))
                        .put("note", c.getString(c.getColumnIndexOrThrow("note")))
                        .put("updatedAt", c.getString(c.getColumnIndexOrThrow("updated_at"))),
                )
            }
        }
        return arr
    }

    fun saveHealthDimension(id: Long = 0L, dimKey: String = "custom", title: String, icon: String = "💚", valueText: String, score: Int = 7, note: String = ""): JSONObject {
        val cv = ContentValues().apply {
            put("dim_key", dimKey.trim().ifBlank { "custom" })
            put("title", title.trim())
            put("icon", icon.trim().ifBlank { "💚" })
            put("value_text", valueText.trim())
            put("score", score.coerceIn(1, 10))
            put("note", note.trim())
            put("updated_at", isoNow())
        }
        val finalId = if (id > 0L) {
            writableDatabase.update("health_dimensions", cv, "id = ?", arrayOf(id.toString()))
            id
        } else {
            writableDatabase.insert("health_dimensions", null, cv)
        }
        return JSONObject().put("ok", true).put("id", finalId)
    }

    fun deleteHealthDimension(id: Long): Boolean = writableDatabase.delete("health_dimensions", "id = ?", arrayOf(id.toString())) > 0

    fun listJPlanStages(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM j_plan_progress ORDER BY stage_idx ASC, id ASC", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        .put("stageIdx", c.getInt(c.getColumnIndexOrThrow("stage_idx")))
                        .put("stageTitle", c.getString(c.getColumnIndexOrThrow("stage_title")))
                        .put("milestoneTitle", c.getString(c.getColumnIndexOrThrow("milestone_title")))
                        .put("logicNote", c.getString(c.getColumnIndexOrThrow("logic_note")))
                        .put("actionPlan", c.getString(c.getColumnIndexOrThrow("action_plan")))
                        .put("feasibilityPct", c.getInt(c.getColumnIndexOrThrow("feasibility_pct")))
                        .put("completed", c.getInt(c.getColumnIndexOrThrow("completed")) == 1)
                        .put("reflection", c.getString(c.getColumnIndexOrThrow("reflection")))
                        .put("updatedAt", c.getString(c.getColumnIndexOrThrow("updated_at"))),
                )
            }
        }
        return arr
    }

    fun toggleJPlanStage(id: Long, completed: Boolean, reflection: String? = null): Boolean {
        val cv = ContentValues().apply {
            put("completed", if (completed) 1 else 0)
            if (reflection != null) put("reflection", reflection.trim())
            put("updated_at", isoNow())
        }
        return writableDatabase.update("j_plan_progress", cv, "id = ?", arrayOf(id.toString())) > 0
    }

    fun addJPlanStage(stageTitle: String, milestoneTitle: String, logicNote: String, actionPlan: String, feasibilityPct: Int = 85): JSONObject {
        var nextIdx = 1
        readableDatabase.rawQuery("SELECT COALESCE(MAX(stage_idx), 0) FROM j_plan_progress", null).use { c ->
            if (c.moveToFirst()) nextIdx = c.getInt(0) + 1
        }
        val cv = ContentValues().apply {
            put("stage_idx", nextIdx)
            put("stage_title", stageTitle.trim().ifBlank { "Lv.$nextIdx 自定义进阶" })
            put("milestone_title", milestoneTitle.trim())
            put("logic_note", logicNote.trim())
            put("action_plan", actionPlan.trim())
            put("feasibility_pct", feasibilityPct.coerceIn(10, 100))
            put("completed", 0)
            put("reflection", "")
            put("updated_at", isoNow())
        }
        val id = writableDatabase.insert("j_plan_progress", null, cv)
        return JSONObject().put("ok", true).put("id", id)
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

    // ==================== QQ Bot, File Capture & Forwarding Ledger (v1.6.0 / SQLite v8) ====================

    fun recordQqMessage(
        packageName: String,
        chatName: String,
        sender: String,
        content: String,
        isGroup: Boolean,
        hasFile: Boolean = false,
        fileName: String = "",
        fileExt: String = "",
        replyStatus: String = "captured",
        replyText: String = "",
    ): Long {
        val cv = ContentValues().apply {
            put("package_name", packageName.ifBlank { "com.tencent.mobileqq" })
            put("chat_name", chatName.trim().take(100))
            put("sender", sender.trim().take(80))
            put("content", content.trim().take(1200))
            put("is_group", if (isGroup) 1 else 0)
            put("has_file", if (hasFile) 1 else 0)
            put("file_name", fileName.trim().take(160))
            put("file_ext", fileExt.trim().take(24))
            put("reply_status", replyStatus)
            put("reply_text", replyText.trim().take(600))
            put("created_at", isoNow())
        }
        return writableDatabase.insert("qq_messages", null, cv)
    }

    fun updateQqMessageReply(id: Long, replyStatus: String, replyText: String) {
        val cv = ContentValues().apply {
            put("reply_status", replyStatus)
            put("reply_text", replyText.trim().take(600))
        }
        writableDatabase.update("qq_messages", cv, "id = ?", arrayOf(id.toString()))
    }

    fun listQqMessages(limit: Int = 30): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery(
            "SELECT * FROM qq_messages ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject().apply {
                        put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        put("packageName", c.getString(c.getColumnIndexOrThrow("package_name")))
                        put("chatName", c.getString(c.getColumnIndexOrThrow("chat_name")))
                        put("sender", c.getString(c.getColumnIndexOrThrow("sender")))
                        put("content", c.getString(c.getColumnIndexOrThrow("content")))
                        put("isGroup", c.getInt(c.getColumnIndexOrThrow("is_group")) == 1)
                        put("hasFile", c.getInt(c.getColumnIndexOrThrow("has_file")) == 1)
                        put("fileName", c.getString(c.getColumnIndexOrThrow("file_name")))
                        put("fileExt", c.getString(c.getColumnIndexOrThrow("file_ext")))
                        put("replyStatus", c.getString(c.getColumnIndexOrThrow("reply_status")))
                        put("replyText", c.getString(c.getColumnIndexOrThrow("reply_text")))
                        put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at")))
                    },
                )
            }
        }
        return arr
    }

    fun recordQqFile(
        fileName: String,
        fileExt: String,
        fileCategory: String,
        fileSize: Long,
        sourceChat: String,
        sourceSender: String,
        isGroup: Boolean,
        localPath: String = "",
        contentUri: String = "",
        sourceKind: String = "notify",
        jumpKey: String = "",
    ): Long {
        val cleanName = fileName.trim().take(180)
        val cleanChat = sourceChat.trim().ifBlank { "QQ本地目录" }.take(100)
        val now = isoNow()

        // Deduplicate: if exact local_path already recorded, update timestamp/size and return existing id
        if (localPath.isNotBlank()) {
            readableDatabase.rawQuery(
                "SELECT id FROM qq_files WHERE local_path = ? LIMIT 1",
                arrayOf(localPath),
            ).use { c ->
                if (c.moveToFirst()) {
                    val existingId = c.getLong(0)
                    writableDatabase.update(
                        "qq_files",
                        ContentValues().apply {
                            if (fileSize > 0) put("file_size", fileSize)
                            put("updated_at", now)
                        },
                        "id = ?",
                        arrayOf(existingId.toString()),
                    )
                    return existingId
                }
            }
        }

        // Deduplicate recent notify-only record with same file_name & source_chat within latest 20 entries
        readableDatabase.rawQuery(
            "SELECT id, local_path, source_chat FROM qq_files WHERE file_name = ? ORDER BY id DESC LIMIT 3",
            arrayOf(cleanName),
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val curPath = c.getString(1).orEmpty()
                val curChat = c.getString(2).orEmpty()
                if (curPath.isBlank() && localPath.isNotBlank()) {
                    // Upgrade notify record with discovered local file binary!
                    writableDatabase.update(
                        "qq_files",
                        ContentValues().apply {
                            put("local_path", localPath)
                            if (contentUri.isNotBlank()) put("content_uri", contentUri)
                            if (fileSize > 0) put("file_size", fileSize)
                            put("status", "ready")
                            put("updated_at", now)
                        },
                        "id = ?",
                        arrayOf(id.toString()),
                    )
                    return id
                }
                if (curChat.equals(cleanChat, ignoreCase = true) && localPath.isBlank()) {
                    if (jumpKey.isNotBlank()) {
                        writableDatabase.update(
                            "qq_files",
                            ContentValues().apply {
                                put("jump_key", jumpKey)
                                put("updated_at", now)
                            },
                            "id = ?",
                            arrayOf(id.toString()),
                        )
                    }
                    return id
                }
            }
        }

        val cv = ContentValues().apply {
            put("file_name", cleanName)
            put("file_ext", fileExt.trim().ifBlank { "未知格式" }.take(24))
            put("file_category", fileCategory.trim().ifBlank { "其他文件" }.take(40))
            put("file_size", fileSize.coerceAtLeast(0L))
            put("source_chat", cleanChat)
            put("source_sender", sourceSender.trim().take(80))
            put("is_group", if (isGroup) 1 else 0)
            put("local_path", localPath)
            put("content_uri", contentUri)
            put("source_kind", sourceKind)
            put("jump_key", jumpKey)
            put("forwarded_pc", 0)
            put("forwarded_groups", "")
            put("status", if (localPath.isNotBlank() || contentUri.isNotBlank()) "ready" else "captured")
            put("created_at", now)
            put("updated_at", now)
        }
        return writableDatabase.insert("qq_files", null, cv)
    }

    fun updateQqFileLocal(id: Long, localPath: String, contentUri: String = "", fileSize: Long = 0L) {
        val cv = ContentValues().apply {
            if (localPath.isNotBlank()) put("local_path", localPath)
            if (contentUri.isNotBlank()) put("content_uri", contentUri)
            if (fileSize > 0L) put("file_size", fileSize)
            put("status", "ready")
            put("updated_at", isoNow())
        }
        writableDatabase.update("qq_files", cv, "id = ?", arrayOf(id.toString()))
    }

    fun markQqFileForwarded(id: Long, pcDone: Boolean? = null, groupsAdded: List<String> = emptyList()) {
        val existing = getQqFile(id) ?: return
        val curGroups = existing.optString("forwardedGroups")
            .split(",", "，")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableSet()
        curGroups.addAll(groupsAdded.map { it.trim() }.filter { it.isNotEmpty() })
        val cv = ContentValues().apply {
            if (pcDone != null) put("forwarded_pc", if (pcDone) 1 else 0)
            if (groupsAdded.isNotEmpty()) put("forwarded_groups", curGroups.joinToString(", "))
            put("updated_at", isoNow())
        }
        writableDatabase.update("qq_files", cv, "id = ?", arrayOf(id.toString()))
    }

    fun getQqFile(id: Long): JSONObject? {
        readableDatabase.rawQuery("SELECT * FROM qq_files WHERE id = ? LIMIT 1", arrayOf(id.toString())).use { c ->
            return if (c.moveToFirst()) cursorToQqFile(c) else null
        }
    }

    fun listQqFiles(limit: Int = 80, extFilter: String = "", query: String = ""): JSONArray {
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (extFilter.isNotBlank() && extFilter != "ALL") {
            where.add("UPPER(file_ext) = ?")
            args.add(extFilter.trim().uppercase(Locale.US))
        }
        if (query.isNotBlank()) {
            val like = "%${query.trim()}%"
            where.add("(file_name LIKE ? OR source_chat LIKE ? OR source_sender LIKE ? OR file_category LIKE ?)")
            args.addAll(listOf(like, like, like, like))
        }
        val sql = buildString {
            append("SELECT * FROM qq_files")
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY id DESC LIMIT ?")
        }
        args.add(limit.toString())
        val arr = JSONArray()
        readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) arr.put(cursorToQqFile(c))
        }
        return arr
    }

    fun deleteQqFile(id: Long): Boolean =
        writableDatabase.delete("qq_files", "id = ?", arrayOf(id.toString())) > 0

    private fun cursorToQqFile(c: android.database.Cursor): JSONObject = JSONObject().apply {
        val localPath = c.getString(c.getColumnIndexOrThrow("local_path")).orEmpty()
        val contentUri = c.getString(c.getColumnIndexOrThrow("content_uri")).orEmpty()
        put("id", c.getLong(c.getColumnIndexOrThrow("id")))
        put("fileName", c.getString(c.getColumnIndexOrThrow("file_name")))
        put("fileExt", c.getString(c.getColumnIndexOrThrow("file_ext")))
        put("fileCategory", c.getString(c.getColumnIndexOrThrow("file_category")))
        put("fileSize", c.getLong(c.getColumnIndexOrThrow("file_size")))
        put("sourceChat", c.getString(c.getColumnIndexOrThrow("source_chat")))
        put("sourceSender", c.getString(c.getColumnIndexOrThrow("source_sender")))
        put("isGroup", c.getInt(c.getColumnIndexOrThrow("is_group")) == 1)
        put("localPath", localPath)
        put("contentUri", contentUri)
        put("hasLocalFile", localPath.isNotBlank() || contentUri.isNotBlank())
        put("sourceKind", c.getString(c.getColumnIndexOrThrow("source_kind")))
        put("jumpKey", c.getString(c.getColumnIndexOrThrow("jump_key")))
        put("forwardedPc", c.getInt(c.getColumnIndexOrThrow("forwarded_pc")) == 1)
        put("forwardedGroups", c.getString(c.getColumnIndexOrThrow("forwarded_groups")))
        put("status", c.getString(c.getColumnIndexOrThrow("status")))
        put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at")))
        put("updatedAt", c.getString(c.getColumnIndexOrThrow("updated_at")))
    }

    fun upsertQqContact(
        chatName: String,
        qqUin: String = "",
        isGroup: Boolean = false,
        isSelfGroup: Boolean = false,
        whitelistReply: Boolean = false,
        autoForwardTarget: Boolean = false,
        notes: String = "",
    ): JSONObject {
        val clean = chatName.trim()
        if (clean.isEmpty()) return JSONObject().put("ok", false).put("error", "请填写 QQ 好友名或群名")
        val cv = ContentValues().apply {
            put("chat_name", clean)
            put("qq_uin", qqUin.trim().filter { it.isDigit() })
            put("is_group", if (isGroup) 1 else 0)
            put("is_self_group", if (isSelfGroup) 1 else 0)
            put("whitelist_reply", if (whitelistReply) 1 else 0)
            put("auto_forward_target", if (autoForwardTarget) 1 else 0)
            put("notes", notes.trim().take(200))
            put("updated_at", isoNow())
        }
        val id = writableDatabase.insertWithOnConflict("qq_contacts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        return JSONObject().put("ok", id > 0).put("id", id).put("chatName", clean)
    }

    fun findQqContact(chatName: String): JSONObject? {
        val clean = chatName.trim()
        if (clean.isEmpty()) return null
        readableDatabase.rawQuery(
            "SELECT * FROM qq_contacts WHERE chat_name = ? COLLATE NOCASE LIMIT 1",
            arrayOf(clean),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return JSONObject().apply {
                put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                put("chatName", c.getString(c.getColumnIndexOrThrow("chat_name")))
                put("qqUin", c.getString(c.getColumnIndexOrThrow("qq_uin")))
                put("isGroup", c.getInt(c.getColumnIndexOrThrow("is_group")) == 1)
                put("isSelfGroup", c.getInt(c.getColumnIndexOrThrow("is_self_group")) == 1)
                put("whitelistReply", c.getInt(c.getColumnIndexOrThrow("whitelist_reply")) == 1)
                put("autoForwardTarget", c.getInt(c.getColumnIndexOrThrow("auto_forward_target")) == 1)
                put("notes", c.getString(c.getColumnIndexOrThrow("notes")))
            }
        }
    }

    fun listQqContacts(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM qq_contacts ORDER BY is_self_group DESC, id DESC LIMIT 100", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject().apply {
                        put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        put("chatName", c.getString(c.getColumnIndexOrThrow("chat_name")))
                        put("qqUin", c.getString(c.getColumnIndexOrThrow("qq_uin")))
                        put("isGroup", c.getInt(c.getColumnIndexOrThrow("is_group")) == 1)
                        put("isSelfGroup", c.getInt(c.getColumnIndexOrThrow("is_self_group")) == 1)
                        put("whitelistReply", c.getInt(c.getColumnIndexOrThrow("whitelist_reply")) == 1)
                        put("autoForwardTarget", c.getInt(c.getColumnIndexOrThrow("auto_forward_target")) == 1)
                        put("notes", c.getString(c.getColumnIndexOrThrow("notes")))
                    },
                )
            }
        }
        return arr
    }

    fun deleteQqContact(id: Long): Boolean =
        writableDatabase.delete("qq_contacts", "id = ?", arrayOf(id.toString())) > 0

    fun addQqReplyRule(keyword: String, replyText: String, scope: String = "all"): JSONObject {
        val kw = keyword.trim()
        val rep = replyText.trim()
        if (kw.isEmpty() || rep.isEmpty()) return JSONObject().put("ok", false).put("error", "请填写触发关键词与回复内容")
        val id = writableDatabase.insert(
            "qq_reply_rules",
            null,
            ContentValues().apply {
                put("keyword", kw.take(60))
                put("reply_text", rep.take(500))
                put("scope", if (scope in setOf("all", "private", "group")) scope else "all")
                put("enabled", 1)
                put("created_at", isoNow())
            },
        )
        return JSONObject().put("ok", id > 0).put("id", id)
    }

    fun listQqReplyRules(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM qq_reply_rules ORDER BY id DESC LIMIT 60", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject().apply {
                        put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        put("keyword", c.getString(c.getColumnIndexOrThrow("keyword")))
                        put("replyText", c.getString(c.getColumnIndexOrThrow("reply_text")))
                        put("scope", c.getString(c.getColumnIndexOrThrow("scope")))
                        put("enabled", c.getInt(c.getColumnIndexOrThrow("enabled")) == 1)
                        put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at")))
                    },
                )
            }
        }
        return arr
    }

    fun toggleQqReplyRule(id: Long, enabled: Boolean): Boolean {
        val cv = ContentValues().apply { put("enabled", if (enabled) 1 else 0) }
        return writableDatabase.update("qq_reply_rules", cv, "id = ?", arrayOf(id.toString())) > 0
    }

    fun deleteQqReplyRule(id: Long): Boolean =
        writableDatabase.delete("qq_reply_rules", "id = ?", arrayOf(id.toString())) > 0

    // ==================== Rental Room Inventory & Dual-Node Expiry Reminders (v1.6.1 / SQLite v9) ====================

    fun saveRoomItem(
        id: Long = 0L,
        name: String,
        category: String,
        subCategory: String = "",
        styleTags: String = "",
        status: String = "in_use",
        quantity: Int = 1,
        location: String = "",
        purchasedAt: String = "",
        shelfLifeDays: Int = 0,
        expiresAt: String = "",
        remindEnabled: Boolean = true,
        notes: String = "",
    ): JSONObject {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return JSONObject().put("ok", false).put("error", "请输入物品名称")
        val validStatus = if (status in setOf("in_use", "stored", "low_stock", "need_care", "consumed")) status else "in_use"
        val cleanCat = category.trim().ifBlank { "杂项" }
        val cleanShelf = shelfLifeDays.coerceAtLeast(0)
        val cleanBuy = purchasedAt.trim().take(10)
        val cleanExp = expiresAt.trim().take(10)
        val effectiveBuy = if (cleanBuy.isBlank() && (cleanShelf > 0 || cleanExp.isNotBlank())) todayDateStr() else cleanBuy
        val now = isoNow()

        val cv = ContentValues().apply {
            put("name", cleanName.take(80))
            put("category", cleanCat.take(40))
            put("sub_category", subCategory.trim().take(40))
            put("style_tags", styleTags.trim().take(120))
            put("status", validStatus)
            put("quantity", quantity.coerceAtLeast(0))
            put("location", location.trim().take(60))
            put("purchased_at", effectiveBuy)
            put("shelf_life_days", cleanShelf)
            put("expires_at", cleanExp)
            put("remind_enabled", if (remindEnabled) 1 else 0)
            put("notes", notes.trim().take(300))
            put("updated_at", now)
        }

        val finalId = if (id > 0L) {
            var resetRemind = false
            readableDatabase.rawQuery(
                "SELECT purchased_at, shelf_life_days, expires_at FROM room_items WHERE id = ?",
                arrayOf(id.toString()),
            ).use { c ->
                if (c.moveToFirst()) {
                    val oldBuy = c.getString(0).orEmpty()
                    val oldShelf = c.getInt(1)
                    val oldExp = c.getString(2).orEmpty()
                    if (oldBuy != effectiveBuy || oldShelf != cleanShelf || oldExp != cleanExp) {
                        resetRemind = true
                    }
                }
            }
            if (resetRemind) {
                cv.put("half_reminded", 0)
                cv.put("prev_day_reminded", 0)
            }
            writableDatabase.update("room_items", cv, "id = ?", arrayOf(id.toString()))
            id
        } else {
            cv.put("half_reminded", 0)
            cv.put("prev_day_reminded", 0)
            cv.put("created_at", now)
            writableDatabase.insert("room_items", null, cv)
        }

        return JSONObject()
            .put("ok", finalId > 0L)
            .put("id", finalId)
            .put("item", getRoomItem(finalId))
    }

    fun updateRoomItemStatus(id: Long, status: String): Boolean {
        val validStatus = if (status in setOf("in_use", "stored", "low_stock", "need_care", "consumed")) status else return false
        val cv = ContentValues().apply {
            put("status", validStatus)
            put("updated_at", isoNow())
        }
        return writableDatabase.update("room_items", cv, "id = ?", arrayOf(id.toString())) > 0
    }

    fun updateRoomItemQuantity(id: Long, delta: Int): Boolean {
        var cur = 1
        readableDatabase.rawQuery("SELECT quantity FROM room_items WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return false
            cur = c.getInt(0)
        }
        val next = (cur + delta).coerceAtLeast(0)
        val cv = ContentValues().apply {
            put("quantity", next)
            put("updated_at", isoNow())
        }
        return writableDatabase.update("room_items", cv, "id = ?", arrayOf(id.toString())) > 0
    }

    fun deleteRoomItem(id: Long): Boolean =
        writableDatabase.delete("room_items", "id = ?", arrayOf(id.toString())) > 0

    fun getRoomItem(id: Long): JSONObject? {
        readableDatabase.rawQuery("SELECT * FROM room_items WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) return cursorToRoomItem(c)
        }
        return null
    }

    fun listRoomItems(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM room_items ORDER BY updated_at DESC, id DESC LIMIT 400", null).use { c ->
            while (c.moveToNext()) {
                arr.put(cursorToRoomItem(c))
            }
        }
        return arr
    }

    fun listDueRoomItemReminders(): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        readableDatabase.rawQuery(
            "SELECT * FROM room_items WHERE remind_enabled = 1 AND status != 'consumed' AND (expires_at != '' OR shelf_life_days > 0)",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val obj = cursorToRoomItem(c)
                if (obj.optString("dueTrigger") in setOf("half", "prev_day")) {
                    out.add(obj)
                }
            }
        }
        return out
    }

    fun markRoomItemReminded(id: Long, triggerKind: String) {
        val cv = ContentValues().apply {
            if (triggerKind == "prev_day") {
                put("prev_day_reminded", 1)
                put("half_reminded", 1)
            } else if (triggerKind == "half") {
                put("half_reminded", 1)
            }
            put("updated_at", isoNow())
        }
        writableDatabase.update("room_items", cv, "id = ?", arrayOf(id.toString()))
    }

    fun seedRoomItemSamples(): Int {
        val existingCount = readableDatabase.rawQuery("SELECT COUNT(*) FROM room_items", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
        if (existingCount > 0) return 0
        val dMinus4 = addDaysIso(-4)
        val dMinus2 = addDaysIso(-2)
        val dMinus20 = addDaysIso(-20)
        var added = 0
        fun add(
            name: String,
            cat: String,
            sub: String,
            tags: String,
            status: String,
            qty: Int,
            loc: String,
            buy: String = "",
            shelf: Int = 0,
            notes: String = "",
        ) {
            if (saveRoomItem(
                    name = name,
                    category = cat,
                    subCategory = sub,
                    styleTags = tags,
                    status = status,
                    quantity = qty,
                    location = loc,
                    purchasedAt = buy,
                    shelfLifeDays = shelf,
                    remindEnabled = shelf > 0,
                    notes = notes,
                ).optBoolean("ok")
            ) {
                added++
            }
        }
        add("白色长袖衬衫", "衣物穿搭", "上衣-长袖", "正装,春秋装", "in_use", 2, "衣柜-挂区", notes = "面试/正式场合穿搭")
        add("纯棉短袖T恤", "衣物穿搭", "上衣-短袖", "休闲,夏装", "stored", 3, "衣柜-叠放/抽屉", notes = "日常休闲换洗")
        add("防风薄外套", "衣物穿搭", "薄外套", "休闲,春秋装", "in_use", 1, "衣柜-挂区", notes = "早晚通勤")
        add("加厚羽绒服", "衣物穿搭", "厚外套", "休闲,冬装", "stored", 1, "床底/换季收纳箱", notes = "换季收纳")
        add("巴氏鲜牛奶", "食品与饮品", "短保生鲜/食品", "需效期管理", "in_use", 1, "冰箱-冷藏", dMinus4, 7, "示例：购入4天/保质期7天，触发过半提醒")
        add("全麦吐司面包", "食品与饮品", "短保生鲜/食品", "需效期管理", "in_use", 1, "厨房台面/橱柜", dMinus2, 3, "示例：购入2天/保质期3天，触发明日到期提醒")
        add("氨基酸洗面奶", "护肤与个护", "护肤个护", "需效期管理", "in_use", 1, "卫生间/洗漱台", dMinus20, 180, "开封后180天效期")
        add("电动牙刷刷头", "洗漱用品", "洗漱清洁", "高频补货", "low_stock", 1, "卫生间/洗漱台", notes = "仅剩1支待补货")
        add("精密螺丝刀套装", "硬件工具", "硬件工具/耗材", "四季通用", "in_use", 1, "工具箱/储物柜", notes = "常用拆修工具")
        add("可调哑铃/弹力带", "健身与运动", "健身器材/补剂", "运动", "in_use", 1, "阳台/健身角", notes = "居家力量训练")
        return added
    }

    private fun cursorToRoomItem(c: android.database.Cursor): JSONObject {
        val status = c.getString(c.getColumnIndexOrThrow("status")).orEmpty().ifBlank { "in_use" }
        val purchasedAt = c.getString(c.getColumnIndexOrThrow("purchased_at")).orEmpty()
        val shelfLifeDays = c.getInt(c.getColumnIndexOrThrow("shelf_life_days"))
        val expiresAt = c.getString(c.getColumnIndexOrThrow("expires_at")).orEmpty()
        val remindEnabled = c.getInt(c.getColumnIndexOrThrow("remind_enabled")) == 1
        val halfReminded = c.getInt(c.getColumnIndexOrThrow("half_reminded")) == 1
        val prevDayReminded = c.getInt(c.getColumnIndexOrThrow("prev_day_reminded")) == 1
        val eval = RoomExpiryEngine.evaluate(
            status = status,
            purchasedAt = purchasedAt,
            shelfLifeDays = shelfLifeDays,
            expiresAt = expiresAt,
            remindEnabled = remindEnabled,
            halfReminded = halfReminded,
            prevDayReminded = prevDayReminded,
        )
        return JSONObject().apply {
            put("id", c.getLong(c.getColumnIndexOrThrow("id")))
            put("name", c.getString(c.getColumnIndexOrThrow("name")))
            put("category", c.getString(c.getColumnIndexOrThrow("category")))
            put("subCategory", c.getString(c.getColumnIndexOrThrow("sub_category")))
            put("styleTags", c.getString(c.getColumnIndexOrThrow("style_tags")))
            put("status", status)
            put("quantity", c.getInt(c.getColumnIndexOrThrow("quantity")))
            put("location", c.getString(c.getColumnIndexOrThrow("location")))
            put("purchasedAt", purchasedAt)
            put("shelfLifeDays", shelfLifeDays)
            put("expiresAt", expiresAt)
            put("effectiveExpiresAt", eval.effectiveExpiresAt)
            put("halfRemindDate", eval.halfRemindDate)
            put("prevDayRemindDate", eval.prevDayRemindDate)
            put("totalDays", eval.totalDays)
            put("remainingDays", eval.remainingDays ?: JSONObject.NULL)
            put("expiryStage", eval.stage.code)
            put("expiryLabel", eval.label)
            put("dueTrigger", eval.dueTrigger.code)
            put("remindEnabled", remindEnabled)
            put("halfReminded", halfReminded)
            put("prevDayReminded", prevDayReminded)
            put("notes", c.getString(c.getColumnIndexOrThrow("notes")))
            put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at")))
            put("updatedAt", c.getString(c.getColumnIndexOrThrow("updated_at")))
        }
    }

    private fun cursorToTask(c: android.database.Cursor): JSONObject = JSONObject().apply {
        val id = c.getLong(c.getColumnIndexOrThrow("id"))
        fun optCol(name: String, def: String = ""): String {
            val idx = c.getColumnIndex(name)
            return if (idx >= 0) c.getString(idx).orEmpty().ifBlank { def } else def
        }
        fun optIntCol(name: String, def: Int = 0): Int {
            val idx = c.getColumnIndex(name)
            return if (idx >= 0) c.getInt(idx) else def
        }
        val taskType = optCol("task_type", "normal")
        val updatedAt = c.getString(c.getColumnIndexOrThrow("updated_at"))
        put("id", id)
        put("title", c.getString(c.getColumnIndexOrThrow("title")))
        put("dueAt", c.getString(c.getColumnIndexOrThrow("due_at")))
        put("estimateMin", c.getInt(c.getColumnIndexOrThrow("estimate_min")))
        put("priority", c.getString(c.getColumnIndexOrThrow("priority")))
        put("status", c.getString(c.getColumnIndexOrThrow("status")))
        put("blocker", c.getString(c.getColumnIndexOrThrow("blocker")))
        put("notes", c.getString(c.getColumnIndexOrThrow("notes")))
        put("taskType", taskType)
        put("createdAt", optCol("created_at", updatedAt))
        put("startedAt", optCol("started_at", ""))
        put("completedAt", optCol("completed_at", ""))
        put("category", optCol("category", "个人规划"))
        put("keywords", optCol("keywords", ""))
        put("remindEnabled", optIntCol("remind_enabled", 0) == 1)
        put("willLevel", optCol("will_level", "medium"))
        put("linkUrl", optCol("link_url", ""))
        put("steps", if (taskType == "project") listTaskSteps(id) else JSONArray())
        put("updatedAt", updatedAt)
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

    // ==================== MISC-4.6: Craft Process & Culinary Engineering (v1.6.2) ====================

    fun saveCraftEntry(
        id: Long = 0L,
        domain: String,
        category: String,
        title: String,
        summary: String = "",
        stepsText: String = "",
        principle: String = "",
        methodTips: String = "",
        tags: String = "",
        linkUrl: String = "",
    ): JSONObject {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return JSONObject().put("ok", false).put("error", "请输入工艺/菜谱名称")
        val validDomain = if (domain in setOf("pcb", "cooking", "custom")) domain else "cooking"
        val cleanCat = category.trim().ifBlank { "自定义工艺" }
        val safeUrl = CraftGuideUtils.sanitizeCraftLinkUrl(linkUrl)
        val now = isoNow()

        val cv = ContentValues().apply {
            put("domain", validDomain)
            put("category", cleanCat.take(60))
            put("title", cleanTitle.take(100))
            put("summary", summary.trim().take(240))
            put("steps_text", stepsText.trim().take(3000))
            put("principle", principle.trim().take(1500))
            put("method_tips", methodTips.trim().take(1500))
            put("tags", tags.trim().take(200))
            put("link_url", safeUrl.take(500))
            put("updated_at", now)
        }

        val finalId = if (id > 0L) {
            writableDatabase.update("craft_entries", cv, "id = ?", arrayOf(id.toString()))
            id
        } else {
            cv.put("created_at", now)
            writableDatabase.insert("craft_entries", null, cv)
        }
        return JSONObject().put("ok", finalId > 0L).put("id", finalId)
    }

    fun deleteCraftEntry(id: Long): Boolean =
        writableDatabase.delete("craft_entries", "id = ?", arrayOf(id.toString())) > 0

    fun listCraftEntries(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM craft_entries ORDER BY updated_at DESC, id DESC LIMIT 300", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject().apply {
                        put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        put("domain", c.getString(c.getColumnIndexOrThrow("domain")))
                        put("category", c.getString(c.getColumnIndexOrThrow("category")))
                        put("title", c.getString(c.getColumnIndexOrThrow("title")))
                        put("summary", c.getString(c.getColumnIndexOrThrow("summary")))
                        put("stepsText", c.getString(c.getColumnIndexOrThrow("steps_text")))
                        put("principle", c.getString(c.getColumnIndexOrThrow("principle")))
                        put("methodTips", c.getString(c.getColumnIndexOrThrow("method_tips")))
                        put("tags", c.getString(c.getColumnIndexOrThrow("tags")))
                        put("linkUrl", c.getString(c.getColumnIndexOrThrow("link_url")))
                        put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at")))
                        put("updatedAt", c.getString(c.getColumnIndexOrThrow("updated_at")))
                    },
                )
            }
        }
        return arr
    }

    fun saveCraftTagLink(
        targetKey: String,
        title: String,
        url: String,
        note: String = "",
    ): JSONObject {
        val cleanKey = targetKey.trim()
        val safeUrl = CraftGuideUtils.sanitizeCraftLinkUrl(url)
        if (cleanKey.isEmpty()) return JSONObject().put("ok", false).put("error", "缺少标签标识")
        if (safeUrl.isEmpty()) return JSONObject().put("ok", false).put("error", "请输入有效的网页链接或检索关键词")
        val cleanTitle = title.trim().ifBlank { safeUrl.removePrefix("https://").removePrefix("http://").take(40) }
        val cv = ContentValues().apply {
            put("target_key", cleanKey.take(120))
            put("title", cleanTitle.take(80))
            put("url", safeUrl.take(500))
            put("note", note.trim().take(200))
            put("created_at", isoNow())
        }
        val rowId = writableDatabase.insert("craft_tag_links", null, cv)
        return JSONObject().put("ok", rowId > 0L).put("id", rowId).put("url", safeUrl)
    }

    fun deleteCraftTagLink(id: Long): Boolean =
        writableDatabase.delete("craft_tag_links", "id = ?", arrayOf(id.toString())) > 0

    fun listCraftTagLinks(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM craft_tag_links ORDER BY id DESC LIMIT 500", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject().apply {
                        put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        put("targetKey", c.getString(c.getColumnIndexOrThrow("target_key")))
                        put("title", c.getString(c.getColumnIndexOrThrow("title")))
                        put("url", c.getString(c.getColumnIndexOrThrow("url")))
                        put("note", c.getString(c.getColumnIndexOrThrow("note")))
                        put("createdAt", c.getString(c.getColumnIndexOrThrow("created_at")))
                    },
                )
            }
        }
        return arr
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
