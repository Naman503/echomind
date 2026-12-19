package app.echomind.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.echomind.App
import app.echomind.ai.Prompts
import app.echomind.capture.CaptureService
import app.echomind.util.Js
import kotlinx.coroutines.flow.first
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.time.LocalDate

/**
 * Every 15 minutes: notices when listening stopped although the user wants it
 * (offers "tap to resume" — the silent-failure guard), picks up new call
 * recordings, and makes sure waiting work gets done even with no service.
 */
private var lastTravelCheck = 0L

class WatchdogWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = app.echomind.telemetry.Usage.worker("watchdog") { work() }

    private suspend fun work(): Result {
        val g = App.graph
        val s = g.settings.awaitLoaded()
        if (s.captureWanted && !s.isPaused() && !CaptureService.running) {
            val beat = g.capture.lastHeartbeat()
            if (beat == 0L || System.currentTimeMillis() - beat > 5 * 60_000L) {
                // Say for how long: "since Thu 9:53 PM — about 3 days" makes a long gap obvious at a glance.
                val since = if (beat > 0) {
                    val h = (System.currentTimeMillis() - beat) / 3_600_000L
                    " Not listening since ${app.echomind.ui.Fmt.dayTime(beat)}" + when { h >= 48 -> " — about ${h / 24} days."; h >= 2 -> " — about $h hours."; else -> "." }
                } else ""
                g.notifier.resumePrompt("Android stopped listening in the background.$since")
                app.echomind.capture.ListenLog.add("prompt", since.trim())
            }
        }
        runCatching { remindIfOff(g, s) }
        // Travel: planned trips and, about every 30 minutes, whether you're away.
        if (System.currentTimeMillis() - lastTravelCheck >= 25 * 60_000L) { lastTravelCheck = System.currentTimeMillis(); runCatching { g.travel.check() } }
        runCatching { g.places.maybeRecord() }
        if (g.settings.value.travel) { g.travel.showOngoing(); if (!g.brain.hasWork()) { reschedule(g); return Result.success() } }
        runCatching { g.calls.scan() }
        runCatching { g.nudges.check() }
        runCatching { g.recordings.sweep() }
        runCatching { g.agenda.checkUpcoming() }
        runCatching { g.sounds.identifyPending() }
        runCatching { g.checkIns.quick() }
        // At night the review should start promptly, not whenever Android gets round to it; a job
        // already running is kept, never replaced.
        val night = java.time.LocalTime.now().let { it.hour * 60 + it.minute }.let { it >= g.settings.value.nightReviewAt || it < 7 * 60 }
        if (!CaptureService.running && g.brain.hasWork()) ProcessWorker.enqueue(applicationContext, now = night, replace = false)
        reschedule(g)
        return Result.success()
    }

    private suspend fun reschedule(g: app.echomind.Graph) = runCatching { schedule(applicationContext, relaxed(g.settings.value, g.brain.hasWork())) }

    /**
     * Listening that is off never says so by itself, and weeks can pass. Once a day at most
     * (then every few days, then weekly), in the daytime: a reminder with a way back.
     * The same for travel mode you switched on yourself and may have forgotten.
     */
    private suspend fun remindIfOff(g: app.echomind.Graph, s: app.echomind.core.Settings) {
        if (!s.onboarded || !s.remindWhenOff) return
        val now = System.currentTimeMillis()
        val minute = java.time.LocalTime.now().let { it.hour * 60 + it.minute }
        if (minute < maxOf(s.morningBriefAt, 7 * 60) || minute > 21 * 60 || s.inQuietHours(minute)) return
        suspend fun due(key: String, days: Int): Boolean {
            val last = g.db.memory().kv(key)?.toLongOrNull() ?: 0
            if (now - last < offReminderGapDays(days) * 86_400_000L - 2 * 3_600_000L) return false
            g.db.memory().putKv(app.echomind.data.Kv(key, now.toString(), now))
            return true
        }
        if (s.travel) {
            val days = ((now - s.travelSince) / 86_400_000L).toInt()
            if (s.travelReason == "manual" && days >= 3 && due("travelReminder:last", days)) g.notifier.travelStill(days)
            return
        }
        // Wanted but stopped by Android: the resume prompt above covers it. Paused: your choice, with an end.
        if (s.captureWanted) return
        val since = g.db.audio().lastMicAt() ?: return
        val days = ((now - since) / 86_400_000L).toInt()
        if (days < 1 || !due("offReminder:last", days)) return
        g.notifier.offReminder(days, app.echomind.ui.Fmt.dayTime(since))
        app.echomind.capture.ListenLog.add("reminder", "off $days days")
    }

    companion object {
        /** Days between reminders: daily at first, then every third day, then weekly. */
        fun offReminderGapDays(daysOff: Int) = when { daysOff <= 3 -> 1; daysOff <= 14 -> 3; else -> 7 }

        /** Nothing to watch closely: resting in travel mode, or listening off with no location features — and no work waiting. */
        fun relaxed(s: app.echomind.core.Settings, hasWork: Boolean) = !hasWork &&
            (if (s.travel) s.travelProfile == "rest" && !s.travelRecords else !s.captureWanted && !s.travelAuto && !s.locationHistory)

        /** Every 15 minutes while there is something to watch; hourly while EchoMind rests. */
        fun schedule(context: Context, relaxed: Boolean) {
            val prefs = context.getSharedPreferences("watchdog", Context.MODE_PRIVATE)
            val minutes = if (relaxed) 60L else 15L
            val same = prefs.getLong("every", 0) == minutes
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "watchdog", if (same) androidx.work.ExistingPeriodicWorkPolicy.KEEP else androidx.work.ExistingPeriodicWorkPolicy.UPDATE,
                androidx.work.PeriodicWorkRequestBuilder<WatchdogWorker>(minutes, java.util.concurrent.TimeUnit.MINUTES).setConstraints(Constraints.NONE).build(),
            )
            if (!same) prefs.edit().putLong("every", minutes).apply()
        }
    }
}

/** Catch-up processing when no service is running; Android decides when (charging / idle). */
class ProcessWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = app.echomind.telemetry.Usage.worker("process") { work() }

    private suspend fun work(): Result {
        if (CaptureService.running) return Result.success()
        // As a foreground job (a quiet notification) it may run past ten minutes and isn't
        // killed as an idle background app, so a night review isn't cut off mid-answer.
        val foreground = runCatching { setForeground(info()) }.isSuccess
        App.graph.brain.drain(System.currentTimeMillis() + if (foreground) 3 * 3_600_000L else 6 * 60_000L)
        return Result.success()
    }

    private fun info(): androidx.work.ForegroundInfo {
        val n = androidx.core.app.NotificationCompat.Builder(applicationContext, app.echomind.notify.Notifier.CAPTURE)
            .setSmallIcon(app.echomind.R.drawable.ic_stat_idle)
            .setContentTitle("Working through your day")
            .setContentText("Reading conversations and writing the review — paused when the phone is hot")
            .setOngoing(true).setSilent(true)
            .build()
        return androidx.work.ForegroundInfo(4970, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    companion object {
        /**
         * [now]: you asked for it (Review now), so it runs straight away as an expedited job;
         * otherwise Android picks a good moment (Android 15 may hold ordinary jobs back for a while).
         */
        fun enqueue(context: Context, now: Boolean = false, replace: Boolean = now) {
            val s = App.graph.settings.value
            val req = if (now) OneTimeWorkRequestBuilder<ProcessWorker>().setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build()
            else OneTimeWorkRequestBuilder<ProcessWorker>().setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).setRequiresCharging(s.onlyWhileCharging).build()).build()
            WorkManager.getInstance(context).enqueueUniqueWork("process", if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, req)
        }
    }

    override suspend fun getForegroundInfo(): androidx.work.ForegroundInfo = info()

}

/** Morning brief (no AI needed) and evening journal + recap. */
class DailyWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = app.echomind.telemetry.Usage.worker("daily") { work() }

    private suspend fun work(): Result {
        val g = App.graph
        val s = g.settings.awaitLoaded()
        val today = LocalDate.now()
        // Suggestions nobody reviewed still expire on a trip (they'd greet you as "21 things to review").
        if (s.travel) { if (inputData.getString("kind") != "morning") g.tasks.expireOld(); return Result.success() }
        if (inputData.getString("kind") == "morning") {
            if (s.autoPlans) runCatching { g.plans.morning() }
            if (!s.notifyMorning) return Result.success()
            val (_, to) = g.journal.bounds(today)
            val reminders = g.db.tasks().upcomingReminders(System.currentTimeMillis()).filter { (it.remindAt ?: 0) < to }
            val due = g.db.tasks().live().filter { it.status == "open" && it.dueAt != null && it.dueAt < to && it.remindAt == null }
            val yesterday = g.db.days().get(today.minusDays(1).toString())
            val carry = yesterday?.tomorrow?.let { runCatching { Js.json.decodeFromString(ListSerializer(String.serializer()), it) }.getOrNull() }.orEmpty()
            val plan = g.plans.get("day")
            val weather = runCatching { g.places.morningWeather() }.getOrNull()
            val lines = listOfNotNull(weather?.let { "Weather · $it" }, plan?.focus?.takeIf { it.isNotBlank() }?.let { "Focus · $it" }) + reminders.map { "${Prompts.time(it.remindAt!!)} · ${it.title}" } +
                due.map { "Due · ${it.title}" } + carry.take(3).map { "From yesterday · $it" } + plan?.missing.orEmpty().take(2).map { "Missing? · ${it.title}" }
            val suggested = g.db.tasks().suggestedCount().first()
            if (lines.isEmpty() && suggested == 0) return Result.success()
            g.notifier.brief(
                if (reminders.isEmpty()) "Good morning" else "Today: ${reminders.size} reminder${if (reminders.size == 1) "" else "s"}",
                lines + if (suggested > 0) listOf("$suggested suggestion${if (suggested == 1) "" else "s"} to review") else emptyList(),
            )
        } else {
            if (g.db.audio().pendingCount().first() == 0 && g.db.conversations().readyCount().first() == 0) {
                // A silent day gets no journal and no recap.
                if (g.journal.hadTalk(today) && g.journal.nightly(today)) g.brain.recap(today)
            } else if (!CaptureService.running) {
                ProcessWorker.enqueue(applicationContext)
            }
            g.tasks.expireOld()
        }
        return Result.success()
    }
}
