package app.echomind.brain

import app.echomind.core.SettingsStore
import app.echomind.data.Db
import app.echomind.data.TaskRow
import app.echomind.util.Js
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.coroutines.flow.first
import kotlinx.serialization.builtins.serializer

/** Schedules and cancels reminder alarms; implemented by the notification layer. */
interface ReminderScheduler {
    fun schedule(task: TaskRow)
    fun cancel(taskId: Long)
}

/**
 * Tasks and reminders. What the AI hears goes straight onto your list (unless
 * you turned on Review), and each of your tasks gets a reminder: at the time
 * you said, or at the moment the AI judges most useful.
 */
class Tasks(private val db: Db, private val settings: SettingsStore, private val reminders: ReminderScheduler) {

    data class Found(
        val title: String,
        val owner: String,
        val dueText: String?,
        val due: When.Resolved?,
        val isReminder: Boolean,
        val confidence: Float,
        val quote: String?,
        val sourceIds: List<Long>,
        /** The AI's pick of when to remind (already resolved), and why. */
        val remind: When.Resolved? = null,
        val remindWhy: String? = null,
    )

    private fun key(s: String) = TextNorm.keyTerms(s).toSet()

    private fun sameTask(a: String, b: String): Boolean {
        val x = key(a); val y = key(b)
        if (x.isEmpty() || y.isEmpty()) return a.equals(b, true)
        return x.intersect(y).size.toDouble() / minOf(x.size, y.size) >= 0.6
    }

    /** Adds what a conversation produced; returns how many tasks were added. */
    suspend fun addFound(found: List<Found>, conversationId: Long, at: Long, origin: String = "ai"): Int {
        val known = db.tasks().live().map { it.title }.toMutableList()
        val s = settings.value
        val now = System.currentTimeMillis()
        var added = 0
        for (f in found) {
            if (f.title.isBlank() || f.confidence < 0.35f) continue
            // Found in conversation: checked against the words that were said (see strength()).
            val strength = if (origin == "ai") strength(f.title, f.quote, f.owner, f.due?.hasTime == true, f.isReminder) else Strength.STRONG
            if (strength == Strength.DROP) continue
            // Also catches the same task found twice in one conversation (two parts of a long one).
            if (known.any { sameTask(it, f.title) }) continue
            val confident = f.owner == "me" && f.confidence >= 0.85f && f.due != null
            val review = (origin != "voice" && s.reviewAiTasks && !(s.autoAcceptConfident && confident)) || strength == Strength.WEAK
            // Without a review step, only clear commitments go on the list.
            if (!review && origin == "ai" && f.confidence < 0.5f) continue
            // Weak ones wait quietly in Suggestions: never with a reminder until accepted.
            known.add(f.title)
            val remindAt = pickReminder(f.due, f.remind, f.isReminder || origin == "voice", f.owner == "me", s.smartReminders, now)
            val aiPicked = remindAt != null && remindAt == f.remind?.at && f.due?.hasTime != true
            val row = TaskRow(
                title = f.title.trim().take(140),
                owner = f.owner,
                status = if (review) "suggested" else "open",
                dueAt = f.due?.at,
                dueText = f.dueText?.trim()?.takeIf { it.isNotBlank() && it.lowercase().trimEnd('.') !in PLACEHOLDERS },
                remindAt = remindAt,
                confidence = f.confidence,
                conversationId = conversationId.takeIf { it > 0 },
                sources = Js.json.encodeToString(ListSerializer(Long.serializer()), f.sourceIds),
                quote = f.quote?.takeIf { it.isNotBlank() }?.take(240),
                createdAt = at,
                updatedAt = at,
                origin = origin,
                aiNote = if (aiPicked) "Reminder picked by the AI${f.remindWhy?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}" else null,
            )
            val id = db.tasks().insert(row)
            if (row.status == "open" && row.remindAt != null) reminders.schedule(row.copy(id = id))
            added++
        }
        // Anonymous usage: how many tasks conversations produced (a count; never the tasks).
        if (added > 0) app.echomind.telemetry.Usage.count("tasks_found", mapOf("origin" to if (origin == "voice") "voice" else "ai"), added)
        return added
    }

    /**
     * Once, for tasks made before the commitment check existed: open AI tasks that wouldn't pass it
     * go back to Suggestions (and lose their reminder), where they can be accepted or dismissed.
     * Nothing is deleted. Returns how many moved.
     */
    suspend fun recheckOld(): Int {
        // "2": the first pass was undone at the next start (acceptWaiting put everything back on the list).
        if (db.memory().kv("tasksRechecked2") != null) return 0
        var moved = 0
        val now = System.currentTimeMillis()
        for (t in db.tasks().live().filter { it.status == "open" && it.origin == "ai" }) {
            if (strength(t.title, t.quote, t.owner, t.remindAt != null, false) == Strength.STRONG) continue
            // A reminder still to come was set or kept on purpose.
            if (t.remindAt != null && t.remindAt > now) continue
            reminders.cancel(t.id)
            // "kept": it was on your list, so it waits in Suggestions instead of expiring like a fresh one.
            db.tasks().update(t.copy(status = "suggested", remindAt = null, dismissReason = "kept", updatedAt = System.currentTimeMillis()))
            moved++
        }
        db.memory().putKv(app.echomind.data.Kv("tasksRechecked2", "$moved", System.currentTimeMillis()))
        return moved
    }

    /**
     * Open tasks that say the same thing become one: the one you made yourself wins, then
     * one with a reminder, then the oldest. The others are dismissed as duplicates.
     */
    suspend fun mergeDuplicates(): Int {
        val open = db.tasks().live().filter { it.status == "open" && it.parentId == null }
            .sortedWith(compareByDescending<TaskRow> { it.origin == "user" }.thenByDescending { it.remindAt != null }.thenBy { it.createdAt })
        val kept = ArrayList<TaskRow>()
        var merged = 0
        for (t in open) {
            val twin = kept.firstOrNull { Dedup.same(it.title, t.title, 0.8) }
            if (twin == null) { kept.add(t); continue }
            dismiss(t, "Duplicate of “${twin.title.take(60)}”")
            merged++
        }
        return merged
    }

    /**
     * With Review off, clear commitments still waiting from before go onto the list.
     * Unclear ones stay in Suggestions: they wait there on purpose, whatever the Review setting.
     */
    suspend fun acceptWaiting(force: Boolean = false) {
        if (!force && settings.value.reviewAiTasks) return
        val onList = db.tasks().live().filter { it.status == "open" }.map { it.title }
        for (t in db.tasks().observeByStatus("suggested").first()) {
            if (t.origin == "ai" && strength(t.title, t.quote, t.owner, t.remindAt != null, false) != Strength.STRONG) continue
            if (onList.any { sameTask(it, t.title) }) dismiss(t, "Already on the list", auto = true) else accept(t, auto = true)
        }
    }

    suspend fun accept(t: TaskRow, auto: Boolean = false) {
        app.echomind.telemetry.Usage.count("task_review", mapOf("action" to "accepted", "auto" to auto))
        val now = System.currentTimeMillis()
        val updated = t.copy(status = "open", dismissReason = null, updatedAt = now)
        db.tasks().update(updated)
        if (updated.remindAt != null && updated.remindAt > now) reminders.schedule(updated)
    }

    suspend fun dismiss(t: TaskRow, reason: String, auto: Boolean = false) {
        app.echomind.telemetry.Usage.count("task_review", mapOf("action" to "dismissed", "auto" to auto))
        db.tasks().update(t.copy(status = "dismissed", dismissReason = reason, updatedAt = System.currentTimeMillis()))
        reminders.cancel(t.id)
    }

    /**
     * Completes a task. A repeating task is kept as done (so history is real)
     * and its next occurrence is created, subtasks reset, reminder moved along.
     */
    suspend fun complete(t: TaskRow): Long? {
        val now = System.currentTimeMillis()
        db.tasks().update(t.copy(status = "done", completedAt = now, updatedAt = now))
        reminders.cancel(t.id)
        app.echomind.telemetry.Usage.count("task_completed", mapOf("origin" to when (t.origin) { "user" -> "user"; "voice" -> "voice"; else -> "ai" }, "recurring" to (t.recurrence != null), "had_reminder" to (t.remindAt != null)))
        val rule = t.recurrence ?: return null
        val base = t.dueAt ?: t.remindAt ?: now
        val nextDue = Recurrence.next(rule, base, now) ?: return null
        val offset = (t.remindAt ?: base) - base
        val next = t.copy(
            id = 0, status = "open", dueAt = nextDue, remindAt = t.remindAt?.let { nextDue + offset },
            completedAt = null, createdAt = now, updatedAt = now, dismissReason = null,
        )
        val id = db.tasks().insert(next)
        for (sub in db.tasks().subtasks(t.id)) db.tasks().insert(sub.copy(id = 0, parentId = id, status = "open", completedAt = null, createdAt = now, updatedAt = now))
        if (next.remindAt != null) reminders.schedule(next.copy(id = id))
        return id
    }

    suspend fun save(t: TaskRow) {
        val updated = t.copy(updatedAt = System.currentTimeMillis())
        db.tasks().update(updated)
        if (updated.status == "open" && updated.remindAt != null && updated.remindAt > System.currentTimeMillis()) reminders.schedule(updated)
        else reminders.cancel(updated.id)
    }

    suspend fun delete(t: TaskRow) {
        reminders.cancel(t.id)
        for (sub in db.tasks().subtasks(t.id)) db.tasks().delete(sub.id)
        db.tasks().delete(t.id)
    }

    suspend fun addSubtask(parent: TaskRow, title: String) {
        val now = System.currentTimeMillis()
        db.tasks().insert(TaskRow(title = title.trim(), status = "open", parentId = parent.id, projectId = parent.projectId, confidence = 1f, createdAt = now, updatedAt = now, origin = "user"))
    }

    suspend fun toggleSubtask(sub: TaskRow) {
        val now = System.currentTimeMillis()
        db.tasks().update(if (sub.status == "done") sub.copy(status = "open", completedAt = null, updatedAt = now) else sub.copy(status = "done", completedAt = now, updatedAt = now))
    }

    /** Moves a task (and its reminder) to a new time, keeping the gap between due and reminder. */
    suspend fun reschedule(t: TaskRow, newDue: Long?) {
        val remind = when {
            newDue == null -> null
            t.remindAt != null && t.dueAt != null -> newDue + (t.remindAt - t.dueAt)
            t.remindAt != null -> newDue
            else -> null
        }
        save(t.copy(dueAt = newDue, remindAt = remind, dueText = null))
    }

    /**
     * Adds a task typed in quick-add syntax; creates the list if it is new. A task you type
     * without a date lands on Today (unless you turned that off), so it never disappears.
     */
    /** [via]: where it was typed, for anonymous usage (fixed names: typed, today, quick_add, command, nudge, insight, note). */
    suspend fun addQuick(text: String, defaultProjectId: Long? = null, toToday: Boolean = settings.value.undatedToToday, via: String = "typed"): Long? {
        if (text.isBlank()) return null
        val parsed = QuickAdd.parse(text)
        val p = if (parsed.due == null && toToday) parsed.copy(due = When.Resolved(todayNoTime(), false)) else parsed
        val now = System.currentTimeMillis()
        val projectId = p.list?.let { name ->
            db.projects().byName(name)?.id ?: db.projects().insert(app.echomind.data.Project(name = name.replaceFirstChar { it.uppercase() }, color = (name.hashCode() and 0x7fffffff) % 8 + 1, createdAt = now))
        } ?: defaultProjectId
        val row = TaskRow(
            title = p.title, status = "open", priority = p.priority, dueAt = p.due?.at,
            remindAt = if (p.remind) p.due?.at?.takeIf { it > now } else null,
            projectId = projectId, labels = Js.json.encodeToString(ListSerializer(String.serializer()), p.labels),
            recurrence = p.recurrence, confidence = 1f, createdAt = now, updatedAt = now, origin = "user",
        )
        val id = db.tasks().insert(row)
        if (row.remindAt != null) reminders.schedule(row.copy(id = id))
        app.echomind.telemetry.Usage.count("capture_added", mapOf("type" to "task", "source" to via, "reminder" to (row.remindAt != null), "dated" to (row.dueAt != null), "recurring" to (row.recurrence != null)))
        return id
    }

    /** Today at the "no time" hour, the convention for a date without a time. */
    fun todayNoTime(): Long = java.time.LocalDate.now().atTime(When.DEFAULT_HOUR, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

    suspend fun reopen(t: TaskRow) = db.tasks().update(t.copy(status = "open", completedAt = null, updatedAt = System.currentTimeMillis()))

    suspend fun setReminder(t: TaskRow, at: Long?) {
        val updated = t.copy(remindAt = at, dueAt = t.dueAt ?: at, status = if (t.status == "suggested") "open" else t.status, updatedAt = System.currentTimeMillis())
        db.tasks().update(updated)
        if (at != null) reminders.schedule(updated) else reminders.cancel(t.id)
    }

    suspend fun snooze(id: Long, minutes: Int) {
        val t = db.tasks().get(id) ?: return
        setReminder(t, System.currentTimeMillis() + minutes * 60_000L)
    }

    suspend fun addByUser(title: String, remindAt: Long?): Long {
        val now = System.currentTimeMillis()
        val row = TaskRow(title = title.trim(), status = "open", remindAt = remindAt, dueAt = remindAt, confidence = 1f, createdAt = now, updatedAt = now, origin = "user")
        app.echomind.telemetry.Usage.count("capture_added", mapOf("type" to "task", "source" to "reminder_form", "reminder" to (remindAt != null)))
        val id = db.tasks().insert(row)
        if (remindAt != null) reminders.schedule(row.copy(id = id))
        return id
    }

    /** Re-arms every future reminder (after a reboot or an app update). */
    suspend fun rescheduleAll() {
        for (t in db.tasks().upcomingReminders(System.currentTimeMillis())) reminders.schedule(t)
    }

    suspend fun expireOld() {
        val now = System.currentTimeMillis()
        db.tasks().expireSuggestions(now - 72 * 3_600_000L, now)
    }

    companion object {
        /** What a small model writes when there is no value. */
        val PLACEHOLDERS = setOf("not specified", "none", "n/a", "na", "unknown", "not mentioned", "empty", "null", "-", "no date", "not said")

        enum class Strength { STRONG, WEAK, DROP }

        /** Words that make a line a commitment or a request, in English, Hinglish and Hindi. */
        private val commitment = Regex(
            "\\b(i'?ll|i will|i'?m going to|gonna|will do|have to|has to|had to|need to|needs to|must|should|let'?s|let me|remind|don'?t forget|make sure|please|can you|could you|by (tomorrow|tonight|monday|tuesday|wednesday|thursday|friday|saturday|sunday)|" +
                "karna|karunga|karungi|karenge|kar dena|kar do|kar lena|kar lo|kar dunga|bhej|bhejna|bhejo|dena hai|lena hai|jana hai|jaana hai|hai karna|yaad dila|yaad rakh|bol dena|bata dena|call karna|milna hai|lana hai|le aana|dekh lena|check karna)\\b" +
                "|करना|करूंगा|करूँगा|करेंगे|कर देना|कर दो|कर लेना|कर लो|कर दूंगा|भेज|देना है|लेना है|जाना है|याद दिला|याद रख|बोल देना|बता देना|कॉल करना|मिलना है|लाना है|ले आना|देख लेना",
            RegexOption.IGNORE_CASE,
        )

        /** Titles a small model writes for chat that isn't a task ("Eat dinner", "Determine what is going on"). */
        private val vague = Regex(
            "^(determine|decide|find out|figure out|confirm|clarify|understand|think about|discuss|talk about|consider|explore|see|know|tell the person|ask the person|" +
                "eat|have (lunch|dinner|breakfast|food|tea|coffee)|drink|sleep|rest|go home|go out|come|sit|wait|watch|relax|take rest|check what|check if)\\b",
            RegexOption.IGNORE_CASE,
        )

        /**
         * How sure a task found in conversation is to be real, from the words alone. DROP: chat a
         * small model mistook for a task (a two-word quote, a vague everyday title with no time, a
         * title the quote doesn't back up). STRONG: a clear commitment or request for you. Anything
         * else is WEAK and waits in Suggestions rather than going straight on the list.
         */
        fun strength(title: String, quote: String?, owner: String, hasTime: Boolean, isReminder: Boolean): Strength {
            val q = quote?.substringAfter(": ")?.trim().orEmpty()
            val words = TextNorm.words(q)
            if (words < 3 && !isReminder) return Strength.DROP
            if (vague.containsMatchIn(title.trim()) && !hasTime && !isReminder) return Strength.DROP
            val backed = TextNorm.keyTerms(title).toSet().intersect(TextNorm.keyTerms(q).toSet()).isNotEmpty()
            if (!backed && !hasTime && !isReminder) return Strength.DROP
            val committed = commitment.containsMatchIn(q) || isReminder
            return if (committed && owner == "me" && (backed || hasTime)) Strength.STRONG else Strength.WEAK
        }
        private val zone get() = java.time.ZoneId.systemDefault()

        /**
         * When to remind about a task. A time you said wins. Otherwise (with smart reminders on)
         * the AI's pick is used if it is in the future and not after the due day; failing that,
         * a dated task of yours is reminded at the next of 9 AM, 1 PM or 6 PM on its day.
         */
        fun pickReminder(due: When.Resolved?, ai: When.Resolved?, askedToRemind: Boolean, mine: Boolean, smart: Boolean, now: Long): Long? {
            val soon = now + 60_000L
            if (due != null && due.hasTime && askedToRemind) return due.at.takeIf { it > soon }
            if (!smart) return due?.takeIf { askedToRemind || it.hasTime }?.at?.takeIf { it > soon }
            if (!mine && !askedToRemind) return null
            val dueDayEnd = due?.let { java.time.Instant.ofEpochMilli(it.at).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() }
            ai?.at?.takeIf { it > soon && (due == null || (if (due.hasTime) it <= due.at else it < dueDayEnd!!)) }?.let { return it }
            if (due == null) return null
            if (due.hasTime) return due.at.takeIf { it > soon }
            val day = java.time.Instant.ofEpochMilli(due.at).atZone(zone).toLocalDate()
            return listOf(9, 13, 18).map { day.atTime(it, 0).atZone(zone).toInstant().toEpochMilli() }.firstOrNull { it > now + 30 * 60_000L }
        }
    }
}
