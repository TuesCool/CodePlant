package com.codeplant.portal.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.codeplant.portal.MainActivity
import com.codeplant.portal.engine.CodePlantDb
import com.codeplant.portal.engine.NativeAgentRuntime
import com.codeplant.portal.notification.NativeNotifier
import com.codeplant.portal.shell.ShizukuBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Standalone Background Runtime & Code-Driven Reminder Scheduler.
 *
 * SECURITY UPGRADE (per APK_PLAN.md M0/T01/T07):
 * - The legacy 127.0.0.1:18788 debug HTTP port and hardcoded `codeplant-dev-token` are REMOVED!
 * - Zero open TCP ports: UI, Agent, SQLite, Scheduler, and Accessibility run 100% in-process inside the APK.
 * - Reminders fire purely from Kotlin code (08:30 morning plan, time-block starts, 21:30 evening review,
 *   23:00-08:00 quiet hours) — even when offline or when LLM balance is zero!
 */
class PortalForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastMorningDate = ""
    private var lastEveningDate = ""

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ShizukuBridge.init(this)
        startForegroundNotification()
        startCodeDrivenReminderLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundNotification() {
        NativeNotifier.ensureChannels(this)
        val openIntent = android.app.PendingIntent.getActivity(
            this,
            101,
            Intent(this, MainActivity::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(this, NativeNotifier.CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("CodePlant 独立管家运行中")
            .setContentText("零端口直连模式 · 本地定时督促与控屏引擎就绪")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(101, notif)
        }
    }

    private fun startCodeDrivenReminderLoop() {
        scope.launch {
            val rt = NativeAgentRuntime.get(applicationContext)
            val hmFmt = SimpleDateFormat("HH:mm", Locale.US)
            while (isActive) {
                runCatching {
                    val cal = Calendar.getInstance()
                    val hour = cal.get(Calendar.HOUR_OF_DAY)
                    val nowHm = hmFmt.format(Date())
                    val today = CodePlantDb.todayDateStr()

                    // Quiet hours: 23:00 - 08:00 silent per guide!
                    if (hour in 8..22) {
                        if (nowHm == "08:30" && lastMorningDate != today) {
                            lastMorningDate = today
                            val pending = rt.db.listTasks("todo").length()
                            NativeNotifier.showReminder(
                                applicationContext,
                                2001,
                                "☀️ 晨间计划提醒",
                                "今天还有 $pending 项待办，点开 CodePlant 一键生成含 30% 余量的时间块吧。",
                            )
                        }
                        if (nowHm == "21:30" && lastEveningDate != today) {
                            lastEveningDate = today
                            NativeNotifier.showReminder(
                                applicationContext,
                                2002,
                                "🌙 晚间复盘时间",
                                "花 2 分钟勾选今日完成项并做 1 道话术情境复习。",
                            )
                        }

                        // Check today's scheduled time-block slots
                        val slots = rt.db.getTodayPlan().optJSONArray("slots")
                        if (slots != null) {
                            for (i in 0 until slots.length()) {
                                val s = slots.optJSONObject(i) ?: continue
                                if (s.optBoolean("done") || s.optBoolean("reminded")) continue
                                val st = s.optString("startTime")
                                if (st.isNotBlank() && nowHm >= st) {
                                    rt.db.markSlotReminded(s.optString("id"))
                                    NativeNotifier.showReminder(
                                        applicationContext,
                                        s.optString("id").hashCode(),
                                        "⏰ 开始时间块：${s.optString("title")}",
                                        "计划时段 $st - ${s.optString("endTime")}，立刻做 15 分钟第一步！",
                                    )
                                }
                            }
                        }

                        // Check due WeChat Project Timelines (always notify user; never silent background auto-send!)
                        val nowYmdHm = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
                        val dueTimelines = rt.db.listDueWeChatTimelines(nowYmdHm)
                        for (tl in dueTimelines) {
                            val tlId = tl.optLong("id")
                            val chatName = tl.optString("chatName")
                            val target = tl.optString("targetPerson")
                            val title = tl.optString("milestoneTitle")
                            rt.db.updateWeChatTimeline(tlId, status = "notified")
                            NativeNotifier.showReminder(
                                applicationContext,
                                (4000 + tlId).toInt(),
                                "💬 项目时间线到点：$chatName",
                                "节点「$title」已到点，请点开 CodePlant 确认后半自动向 ${target.ifBlank { chatName }} 发送提醒。",
                            )
                            rt.emitEvent("status_changed", org.json.JSONObject().put("source", "wechat_timeline"))
                        }

                        // Check tasks with deadline reminders enabled (#21 lock-screen visible!)
                        val remindTasks = rt.db.listDueRemindTasks()
                        for (t in remindTasks) {
                            val tid = t.optLong("id")
                            NativeNotifier.showReminder(
                                applicationContext,
                                (6000 + tid).toInt(),
                                "⏰ 待办截止提醒：${t.optString("title")}",
                                "截止时间：${t.optString("dueAt")} · 优先级 ${t.optString("priority")}，请立即处理或调整排期！",
                            )
                            rt.db.updateTask(tid, remindEnabled = false)
                            rt.emitEvent("status_changed", org.json.JSONObject().put("source", "task_remind"))
                        }
                    }
                }
                delay(45_000L)
            }
        }
    }

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, PortalForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
