package app.echomind.brain

import android.util.Log
import app.echomind.ai.Ai
import app.echomind.ai.LlmException
import app.echomind.ai.LlmRequest
import app.echomind.ai.Prompts
import app.echomind.ai.Schemas
import app.echomind.core.Feature
import app.echomind.core.SettingsStore
import app.echomind.data.Conversation
import app.echomind.data.Db
import app.echomind.data.Utterance
import app.echomind.stt.VoiceId
import app.echomind.util.Js
import app.echomind.util.bool
import app.echomind.util.dbl
import app.echomind.util.int
import app.echomind.util.objects
import app.echomind.util.str
import app.echomind.util.strings
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.time.Instant
import java.time.ZoneId

/**
 * Turns one finished conversation into everything else: title and summary,
 * who was there, memories, tasks and reminders, and updates to living notes.
 *
 * Lines are numbered L1…Ln in the prompt and the model cites numbers, which
 * this class maps back to real transcript lines — so every derived item links
 * to the exact moment it came from, and the prompt stays small. Long
 * conversations are split into parts that fit the model, then merged.
 */
class Enricher(
    private val db: Db,
    private val ai: Ai,
    private val settings: SettingsStore,
    private val memory: Memory,
    private val notes: Notes,
    private val tasks: Tasks,
    private val embedder: Embedder,
    private val nudges: () -> Nudges,
    private val people: () -> People,
    private val agenda: () -> Agenda,
    private val voicePrints: VoicePrints,
    private val voice: VoiceId,
    private val analyzer: Analyzer,
    private val things: () -> Things,
) {
    data class Result(val tasks: Int, val facts: Int, val notes: Int)

    suspend fun enrich(c: Conversation): Result {
        val lines = db.utterances().forConversation(c.id)
        if (lines.isEmpty()) {
            db.conversations().update(c.copy(state = "skipped"))
            return Result(0, 0, 0)
        }
        db.conversations().update(c.copy(state = "working", attempts = c.attempts + 1))
        groupSpeakers(c, lines)
        val utts = db.utterances().forConversation(c.id)
        val llm = ai.llm(Feature.NOTES)
        val local = llm.local
        val lang = settings.value.notesLanguage

        val liveTasks = db.tasks().live().filter { it.status == "open" || it.status == "suggested" }.sortedByDescending { it.updatedAt }.take(if (local) 10 else 40)
        val ctx = Prompts.Context(
            profile = (settings.value.aboutMe.trim().let { if (it.isEmpty()) "" else "In their own words: $it\n" } + memory.profile()).take(if (local) 900 else 4_000),
            people = memory.peopleContext(if (local) 600 else 3_000),
            openTasks = liveTasks.map { t -> t.title + (t.dueAt?.let { " (due ${Prompts.day(it).substringBefore(',')})" } ?: "") },
            noteTitles = notes.titles().take(if (local) 12 else 30),
            earlier = earlierToday(c, if (local) 400 else 2_500),
        )
        val outputs = ArrayList<JsonObject>()
        if (local) {
            // A small model reads in focused passes sized to its context (see Analyzer).
            outputs.addAll(analyzer.extract(c, utts, ctx.openTasks, ctx.noteTitles, ctx.people))
        } else {
            val fixed = Prompts.extractSystem(lang).length + Prompts.extractUser(ctx, c.startAt, c.endAt, c.source, c.contact, "").length
            val budget = (llm.promptBudgetChars - fixed).coerceAtLeast(1_800)
            val parts = split(analyzer.numbered(utts), budget)
            for ((i, part) in parts.withIndex()) {
                val purpose = (if (c.source == "call") "Call notes" else "Notes") + " · ${Prompts.time(c.startAt)}" + if (parts.size > 1) " (part ${i + 1}/${parts.size})" else ""
                val user = Prompts.extractUser(ctx, c.startAt, c.endAt, c.source, c.contact, part.joinToString("\n"), (i + 1) to parts.size)
                outputs.add(ai.json(LlmRequest(Feature.NOTES, purpose, Prompts.extractSystem(lang), user, Schemas.extract, maxTokens = 2_500, deep = true)))
            }
            if (ai.bestQuality) runCatching { review(analyzer.numbered(utts), outputs, llm.promptBudgetChars) }.onFailure { Log.w(TAG, "review failed", it) }
        }

        val idOf = { n: Int -> utts.getOrNull(n - 1)?.id }
        fun sources(o: JsonObject): List<Long> = ((o["lines"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull?.let(idOf) }).orEmpty()

        // Title / summary
        var title = outputs.first().str("title").orEmpty()
        var summary = outputs.joinToString(" ") { it.str("summary").orEmpty() }.trim()
        var keyPoints = outputs.flatMap { it.strings("key_points") }
        if (outputs.size > 1) {
            runCatching {
                val m = ai.json(LlmRequest(Feature.NOTES, "Combining parts · ${Prompts.time(c.startAt)}", Prompts.mergeSystem(lang),
                    outputs.mapIndexed { i, o -> "Part ${i + 1}: ${o.str("title")}\n${o.str("summary")}" }.joinToString("\n\n"), Schemas.merge, maxTokens = 500))
                m.str("title")?.takeIf { it.isNotBlank() }?.let { title = it }
                m.str("summary")?.takeIf { it.isNotBlank() }?.let { summary = it }
                m.strings("key_points").takeIf { it.isNotEmpty() }?.let { keyPoints = it }
            }.onFailure { Log.w(TAG, "merge failed", it) }
        }
        summary = Plain.summary(summary)
        val media = outputs.count { it.bool("is_media") == true } * 2 > outputs.size
        // Every part was background chatter: kept as "chatter", left out of the diary and the night's coaching.
        val chatter = outputs.isNotEmpty() && outputs.all { it.str("signal") == "noise" }
        val moods = outputs.mapNotNull { it.dbl("mood") }
        val category = if (media) "media" else if (chatter) "chatter" else outputs.groupingBy { it.str("category") ?: "other" }.eachCount().maxByOrNull { it.value }?.key

        // Speaker names the model recognised.
        for (o in outputs) for (s in o.objects("speakers")) {
            val label = s.str("label")?.trim() ?: continue
            val name = s.str("name")?.trim()?.takeIf { it.length in 2..40 } ?: continue
            if (label.startsWith("S")) db.utterances().renameSpeaker(c.id, label, name)
        }

        // Named things: from the focused passes, or one extra pass when the all-in-one extraction ran.
        if (settings.value.extractThings && !media && !chatter) runCatching {
            val thingOuts = if (outputs.any { it.containsKey("things") }) outputs else analyzer.thingsOnly(c, utts)
            things().record(c, utts, thingOuts)
        }.onFailure { Log.w(TAG, "things failed", it) }

        val at = c.endAt
        var factCount = 0
        var taskCount = 0
        var noteIds = emptyList<Long>()
        val found = outputs.flatMap { it.objects("people") }.mapNotNull { p ->
            p.str("name")?.trim()?.takeIf { it.length >= 2 && !Memory.isJunkName(it) }?.let { People.Info(it, p.str("who"), p.str("role"), p.str("org"), p.str("circle")) }
        }.distinctBy { it.name.lowercase() }
        val people = found.map { it.name to it.who }
        if (!media) {
            val links = outputs.flatMap { it.objects("relations") }.mapNotNull { r ->
                val from = r.str("from")?.trim().orEmpty(); val to = r.str("to")?.trim().orEmpty(); val type = r.str("type")?.trim().orEmpty()
                if (from.isEmpty() || to.isEmpty() || type.isEmpty()) null else People.Link(from, type, to)
            }
            runCatching { people().absorb(found, links, c.id, title.ifBlank { "a conversation" }, at) }.onFailure { Log.w(TAG, "people failed", it) }
            val events = outputs.flatMap { it.objects("events") }.mapNotNull { e ->
                val start = When.resolve(e.str("start_iso"), null, c.startAt) ?: return@mapNotNull null
                Agenda.Found(e.str("title").orEmpty(), start.at, When.resolve(e.str("end_iso"), null, c.startAt)?.at, !start.hasTime, e.str("location")?.takeIf { it.isNotBlank() },
                    e.strings("people"), (e.dbl("confidence") ?: 0.6).toFloat(), e.str("quote"))
            }
            if (settings.value.eventsFromConversations) runCatching { agenda().addFound(events, c.id, at) }.onFailure { Log.w(TAG, "events failed", it) }
            val candidates = outputs.flatMap { it.objects("facts") }.mapNotNull { f ->
                val st = f.str("statement")?.trim().orEmpty()
                // The prompt's own header ("Date: … Time: …") is not a fact.
                if (st.length < 6 || Memory.isJunkName(f.str("subject").orEmpty()) || Regex("(?i)\\d{1,2}:\\d{2}\\s?(am|pm)\\s+to\\s+\\d").containsMatchIn(st)) null
                else Memory.Candidate(f.str("subject").orEmpty().ifBlank { "Me" }, st, f.str("kind") ?: "fact", f.int("importance") ?: 3, sources(f))
            }
            factCount = memory.reconcile(candidates, c.id, at)

            val found = outputs.flatMap { it.objects("tasks") }.map { t ->
                Tasks.Found(
                    title = t.str("title").orEmpty(),
                    owner = t.str("owner") ?: "unclear",
                    dueText = t.str("due_text"),
                    due = When.resolve(t.str("due_iso"), t.str("due_text"), c.startAt),
                    isReminder = t.bool("is_reminder") == true,
                    confidence = (t.dbl("confidence") ?: 0.6).toFloat(),
                    quote = t.str("quote"),
                    sourceIds = sources(t),
                    remind = t.str("remind_iso")?.let { When.iso(it) }?.takeIf { it.hasTime },
                    remindWhy = t.str("remind_why"),
                )
            }.filter { it.owner != "other" || it.isReminder }
            taskCount = tasks.addFound(found, c.id, at)
            if (settings.value.taskFollowUps) runCatching { applyTaskUpdates(outputs, liveTasks, c) }.onFailure { Log.w(TAG, "task updates failed", it) }

            val updates = outputs.flatMap { it.objects("note_updates") }.groupBy { it.str("topic").orEmpty().trim() }.mapNotNull { (topic, list) ->
                if (topic.isBlank()) null else Notes.Update(topic, list.flatMap { it.strings("points") }.distinct(), list.flatMap { sources(it) },
                    list.firstNotNullOfOrNull { it.str("folder")?.takeIf { f -> f.isNotBlank() } }, list.flatMap { it.strings("tags") })
            }
            // A few words or a fragment of overheard chat doesn't change a note.
            val words = utts.sumOf { TextNorm.words(it.text) }
            noteIds = if (words >= 60) notes.apply(updates, c.id, title.ifBlank { "a conversation" }, at) else emptyList()
        }

        val done = c.copy(
            // A blank answer never replaces what an earlier reading wrote.
            title = title.ifBlank { c.title?.takeIf { it.isNotBlank() } ?: "Conversation" }.take(90),
            summary = summary.ifBlank { c.summary.orEmpty() }.take(1_500),
            category = category,
            mood = moods.takeIf { it.isNotEmpty() }?.average()?.toFloat(),
            keyPoints = Js.json.encodeToString(ListSerializer(String.serializer()), keyPoints.take(8)),
            people = Js.json.encodeToString(ListSerializer(String.serializer()), people.map { it.first }.take(12)),
            state = "done",
            attempts = c.attempts + 1,
            provider = llm.id,
            error = null,
            processedAt = System.currentTimeMillis(),
            ignored = media,
        )
        db.conversations().update(done)
        runCatching { analyzer.saveConversation(done, utts, outputs) }.onFailure { Log.w(TAG, "analysis save failed", it) }
        if (!media) {
            if (settings.value.recognisePeople) runCatching { voicePrints.learnFromConversation(c.id, c.contact) }
            index(done, utts)
            val questions = outputs.flatMap { it.objects("open_questions") }.mapNotNull { q -> q.str("question")?.trim()?.takeIf { it.length > 5 }?.let { it to q.str("asked_by") } }
            runCatching { nudges().fromConversation(done, questions, taskCount) }
        }
        return Result(taskCount, factCount, noteIds.size)
    }

    /** "Best" quality: a second, careful pass drops tasks, events and facts the transcript doesn't support. */
    private suspend fun review(numbered: List<String>, outputs: MutableList<JsonObject>, budget: Int) {
        val kinds = listOf("tasks" to "T", "events" to "E", "facts" to "F")
        val items = kinds.associate { (k, _) -> k to outputs.flatMapIndexed { part, o -> o.objects(k).indices.map { part to it } } }
        if (items.values.all { it.isEmpty() }) return
        val user = buildString {
            append("Transcript:\n")
            var size = 0
            for (l in numbered) { if (size + l.length > budget - 4_000) { append("…\n"); break }; append(l).append('\n'); size += l.length + 1 }
            for ((k, p) in kinds) {
                val list = items[k].orEmpty()
                if (list.isEmpty()) continue
                append("\n${k.replaceFirstChar { it.uppercase() }}:\n")
                list.forEachIndexed { i, (part, idx) ->
                    val o = outputs[part].objects(k)[idx]
                    val text = o.str("title") ?: o.str("statement") ?: ""
                    append("$p${i + 1}. $text${o.str("quote")?.takeIf { it.isNotBlank() }?.let { q -> " — “$q”" } ?: ""}\n")
                }
            }
        }
        val r = ai.json(LlmRequest(Feature.NOTES, "Double-checking the notes", Prompts.reviewSystem(), user, Schemas.review, maxTokens = 300, deep = true))
        for ((k, _) in kinds) {
            val list = items[k].orEmpty()
            if (list.isEmpty()) continue
            val keep = (r["keep_$k"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull?.minus(1) }?.toSet() ?: continue
            val keepByPart = list.withIndex().filter { it.index in keep }.groupBy({ it.value.first }, { it.value.second })
            for (part in outputs.indices) {
                val arr = outputs[part].objects(k)
                val kept = keepByPart[part].orEmpty().toSet()
                outputs[part] = JsonObject(outputs[part] + (k to JsonArray(arr.filterIndexed { i, _ -> i in kept })))
            }
        }
    }

    /** What a conversation says about tasks already on the list: done is offered for a tap, the rest goes in the task's log. */
    private suspend fun applyTaskUpdates(outputs: List<JsonObject>, live: List<app.echomind.data.TaskRow>, c: Conversation) {
        val now = System.currentTimeMillis()
        for (u in outputs.flatMap { it.objects("task_updates") }) {
            val t = live.getOrNull((u.int("task") ?: 0) - 1)?.let { db.tasks().get(it.id) } ?: continue
            if (t.status != "open" && t.status != "suggested") continue
            val note = u.str("note")?.trim().orEmpty()
            val quote = u.str("quote")?.trim()?.takeIf { it.isNotEmpty() }?.let { " — “${it.take(120)}”" }.orEmpty()
            val stamp = "${Prompts.day(c.startAt).substringBefore(',')} ${Prompts.time(c.startAt)}"
            val log = "• $stamp: ${note.ifBlank { u.str("status") }}$quote"
            val detail = listOfNotNull(t.detail?.takeIf { it.isNotBlank() }, log).joinToString("\n")
            when (u.str("status")) {
                "done" -> db.tasks().update(t.copy(doneSuggestedAt = now, aiNote = "Sounds done$quote ($stamp)", detail = detail, updatedAt = now))
                "dropped" -> db.tasks().update(t.copy(doneSuggestedAt = now, aiNote = "Sounds dropped: ${note.ifBlank { "no longer needed" }} ($stamp)", detail = detail, updatedAt = now))
                "moved" -> {
                    val due = When.resolve(u.str("due_iso"), null, c.startAt)
                    if (due != null) tasks.reschedule(t.copy(detail = detail, aiNote = "Moved to ${Prompts.day(due.at).substringBefore(',')} in a conversation ($stamp)"), due.at)
                    else db.tasks().update(t.copy(detail = detail, aiNote = note, updatedAt = now))
                }
                else -> db.tasks().update(t.copy(detail = detail, aiNote = note.ifBlank { null }, updatedAt = now))
            }
        }
    }

    suspend fun markFailed(c: Conversation, e: Throwable) {
        val latest = db.conversations().get(c.id) ?: c
        val permanent = (e as? LlmException)?.retryable == false
        db.conversations().update(latest.copy(state = if (permanent || latest.attempts >= 3) "failed" else "ready", error = e.message?.take(300)))
    }

    /**
     * Who said each line, decided per voice rather than per line: all automatically labelled
     * lines are grouped by voice, and a group is "me" when its voice as a whole (more audio,
     * so more reliable) is the owner's. A single line keeps its own label only when its own
     * score is clearly against its group. Other groups get a known person's name or Speaker 1, 2…
     * Lines you confirmed are never changed. Lines too short to measure take their neighbours' speaker.
     */
    private suspend fun groupSpeakers(c: Conversation, lines: List<Utterance>) {
        fun auto(s: String?) = s == null || s == "me" || Regex("S\\d{1,2}").matches(s)
        val fixed = lines.filter { db.memory().kv("voiceok:${it.id}") != null }.map { it.id }.toSet()
        val pool = lines.filter { auto(it.speaker) && it.id !in fixed }
        if (pool.isEmpty()) return
        val prints = pool.map { it.id }.chunked(500).flatMap { db.vectors().forOwners("s", it) }.associateBy { it.ownerId }
        val vec = pool.map { u -> prints[u.id]?.let { VoiceId.normalize(Vectors.dequantize(it.vector, it.scale)) } }
        val labels = HashMap<Long, String?>()
        if (vec.any { it != null }) {
            val clusters = VoiceId.cluster(vec)
            val members = pool.indices.filter { clusters[it] != null }.groupBy { clusters[it]!! }
            val thr = voice.threshold()
            var next = 1
            for ((_, idx) in members.entries.sortedBy { it.value.first() }) {
                // Longer lines count more in the group's voice.
                val avg = FloatArray(vec[idx[0]]!!.size)
                var wsum = 0f
                for (i in idx) { val w = ((pool[i].endAt - pool[i].startAt) / 1000f).coerceIn(1f, 15f); val p = vec[i]!!; for (k in avg.indices) avg[k] += p[k] * w; wsum += w }
                val center = VoiceId.normalize(avg)
                val talkMs = idx.sumOf { pool[it].endAt - pool[it].startAt }
                val enough = idx.size >= 2 || talkMs >= 4_000
                val known = if (settings.value.recognisePeople && enough) voicePrints.match(center) else null
                // Never you when the voice is closer to someone you've talked to before.
                val groupIsMe = voice.enrolled() && enough && voice.isMe(center) && (known == null || known.second < (voice.meScore(center) ?: 0f))
                val other = if (groupIsMe) null else known?.first?.name ?: "S${next++}"
                for (i in idx) {
                    val own = voice.meScore(vec[i]!!) ?: 0f
                    labels[pool[i].id] = when {
                        groupIsMe -> if (own < thr - 0.1f) "S${next++}" else "me"
                        pool[i].speaker == "me" && own >= thr + 0.05f -> "me" // clearly you, whatever the group
                        else -> other
                    }
                }
            }
        }
        // Too short to measure: same speaker as the lines right around it.
        val all = lines.sortedBy { it.startAt }
        val unmeasured = pool.filter { !prints.containsKey(it.id) }.map { it.id }.toSet()
        fun labelOf(u: Utterance) = if (u.id in labels) labels[u.id] else u.speaker
        for ((i, u) in all.withIndex()) {
            if (u.id !in unmeasured) continue
            val before = all.getOrNull(i - 1)?.takeIf { it.id !in unmeasured }; val after = all.getOrNull(i + 1)?.takeIf { it.id !in unmeasured }
            val gapBefore = before?.let { u.startAt - it.endAt } ?: Long.MAX_VALUE; val gapAfter = after?.let { it.startAt - u.endAt } ?: Long.MAX_VALUE
            val prev = before?.let(::labelOf); val next = after?.let(::labelOf)
            labels[u.id] = when {
                prev != null && prev == next && gapBefore <= 1_500 && gapAfter <= 1_500 -> prev
                prev != null && gapBefore <= 800 && gapBefore <= gapAfter -> prev
                next != null && gapAfter <= 800 -> next
                else -> u.speaker
            }
        }
        for (u in pool) {
            val l = labels[u.id] ?: continue
            if (l != u.speaker) db.utterances().update(u.copy(speaker = l))
        }
    }

    private suspend fun earlierToday(c: Conversation, maxChars: Int): String {
        val dayStart = Instant.ofEpochMilli(c.startAt).atZone(ZoneId.systemDefault()).toLocalDate().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val sb = StringBuilder()
        for (e in db.conversations().doneBefore(dayStart, c.startAt, 12).reversed()) {
            val line = "- ${Prompts.time(e.startAt)} ${e.title.orEmpty()}${e.summary?.let { ": " + it.take(140) } ?: ""}\n"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
        }
        return sb.toString().trimEnd()
    }

    private fun split(lines: List<String>, budget: Int): List<List<String>> {
        val parts = ArrayList<List<String>>()
        var cur = ArrayList<String>()
        var size = 0
        for (l in lines) {
            val line = if (l.length > budget / 2) l.take(budget / 2) else l
            if (size + line.length + 1 > budget && cur.isNotEmpty()) {
                parts.add(cur); cur = ArrayList(); size = 0
            }
            cur.add(line); size += line.length + 1
        }
        if (cur.isNotEmpty()) parts.add(cur)
        return parts
    }

    /** Search vectors: the summary, plus chunks of a few lines each. */
    private suspend fun index(c: Conversation, utts: List<Utterance>) {
        if (!settings.value.semanticSearch || !embedder.ready()) return
        val items = ArrayList<Embedder.Item>()
        items.add(Embedder.Item("c", c.id, c.title.orEmpty(), "${c.summary.orEmpty()}\n${c.keyPoints.orEmpty()}"))
        var chunk = ArrayList<Utterance>()
        var size = 0
        for (u in utts) {
            chunk.add(u); size += u.text.length
            if (size > 450 || chunk.size >= 8) {
                items.add(Embedder.Item("u", chunk.first().id, c.title.orEmpty(), chunk.joinToString("\n") { "${it.speaker ?: ""}: ${it.text}" }))
                chunk = ArrayList(); size = 0
            }
        }
        if (chunk.isNotEmpty()) items.add(Embedder.Item("u", chunk.first().id, c.title.orEmpty(), chunk.joinToString("\n") { "${it.speaker ?: ""}: ${it.text}" }))
        embedder.index(items)
    }

    companion object {
        private const val TAG = "EchoEnricher"
    }
}
