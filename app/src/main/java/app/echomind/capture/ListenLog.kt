package app.echomind.capture

import android.content.Context
import java.io.File

/**
 * Why and when listening started and stopped: the last few hundred events, kept on
 * the phone only. Without it a stop from weeks ago can't be told apart — a tap on
 * Stop, Android ending the service, or travel mode all look the same afterwards.
 */
object ListenLog {
    data class Entry(val at: Long, val event: String, val detail: String)

    private const val KEEP = 400
    @Volatile private var file: File? = null

    fun init(context: Context) { file = File(context.filesDir, "listen.log") }

    @Synchronized
    fun add(event: String, detail: String = "") {
        val f = file ?: return
        runCatching {
            f.appendText("${System.currentTimeMillis()}|$event|${detail.replace('\n', ' ').replace('|', '/').take(140)}\n")
            if (f.length() > 48_000) f.writeText(f.readLines().takeLast(KEEP).joinToString("\n", postfix = "\n"))
        }
    }

    @Synchronized
    fun recent(n: Int = 40): List<Entry> = runCatching {
        file?.takeIf { it.exists() }?.readLines().orEmpty().takeLast(n).mapNotNull(::parse).reversed()
    }.getOrDefault(emptyList())

    fun parse(line: String): Entry? {
        val p = line.split('|', limit = 3)
        return Entry(p.getOrNull(0)?.toLongOrNull() ?: return null, p.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null, p.getOrNull(2).orEmpty())
    }

    /** What an event means, in words for the Phone health screen. */
    fun label(e: Entry): String = when (e.event) {
        "start" -> "Started listening"
        "resume" -> "Resumed"
        "pause" -> "Paused"
        "stop" -> "Stopped" + when (e.detail.substringAfter("from=", "").substringBefore(' ')) {
            "notification" -> " from the notification"; "widget" -> " from the widget"; "travel" -> " by travel mode"; "app" -> " in the app"; else -> ""
        }
        "listening" -> "Microphone on"
        "restart" -> "Android restarted EchoMind"
        "refused" -> "Android refused the microphone in the background"
        "destroyed" -> "Android ended listening"
        "timeout" -> "Android's daily background limit was reached"
        "recorder_died" -> "The recorder stopped by itself and was reopened"
        "mic_failed" -> "The microphone couldn't be opened"
        "prompt" -> "Asked you to resume"
        "reminder" -> "Reminded you that listening is off"
        "killed" -> "EchoMind was closed while listening"
        else -> e.event.replace('_', ' ')
    }
}
