package app.echomind

import app.echomind.brain.Tasks
import app.echomind.brain.Tasks.Companion.Strength
import org.junit.Assert.assertEquals
import org.junit.Test

/** Real tasks EchoMind made from conversations in Oct–Nov 2026, and what should have happened to them. */
class TaskStrengthTest {
    private fun s(title: String, quote: String, owner: String = "me", time: Boolean = false, reminder: Boolean = false) = Tasks.strength(title, quote, owner, time, reminder)

    @Test fun chatIsNotATask() {
        assertEquals(Strength.DROP, s("Eat dinner", "me: Bhai khana."))
        assertEquals(Strength.DROP, s("Determine what is going on", "?: Chal raha hai."))
        assertEquals(Strength.DROP, s("Decide where to go", "Kahan Chalna."))
        assertEquals(Strength.DROP, s("Check flight status", "तो खली दिखा रहा है। 25 लिखा रहा है।"))
        assertEquals(Strength.DROP, s("Tell the person to think about it now", "तो उसको बोल देना अभी उसको ई थिंक लाइक है।"))
        assertEquals(Strength.DROP, s("Take medication for fever", "खाना खाओ और फिर सो जाओ सरा बुखार से हो जाएगा।"))
    }

    @Test fun realCommitmentsStay() {
        assertEquals(Strength.STRONG, s("Add text to speech functionality", "I want to add text to speech functionity as well. I will add that read aloud thing."))
        assertEquals(Strength.STRONG, s("Send the invoice to Priya", "Kal Priya ko invoice bhej dena hai yaar"))
        assertEquals(Strength.STRONG, s("Bring clothes from the terrace", "Remind me to bring the clothes from the terrace", reminder = true))
        assertEquals(Strength.STRONG, s("Call the CA about GST", "मुझे कल CA को GST के बारे में कॉल करना है", time = true))
    }

    @Test fun unclearOnesWaitForReview() {
        // Said, but not clearly a commitment of yours.
        assertEquals(Strength.WEAK, s("Update transcription sorting to latest first", "In the latest first order we can select that or change that in the settings, transcription sorting"))
        assertEquals(Strength.WEAK, s("Send the report", "He will send the report tomorrow", owner = "other"))
    }
}

class NotePointTest {
    @Test fun recordingTalkAndLineNumbersAreRemoved() {
        val g = app.echomind.brain.Grounding
        org.junit.Assert.assertNull(g.cleanPoint("Conversation occurred around 12:01 PM to 12:02 PM."))
        org.junit.Assert.assertNull(g.cleanPoint("Said at 5:48 PM"))
        org.junit.Assert.assertNull(g.cleanPoint("Speaker is experiencing a fever."))
        org.junit.Assert.assertNull(g.cleanPoint("for that would be around"))
        assertEquals("Planning the Diwali trip with travel and stay", g.cleanPoint("- Planning the Diwali trip with travel and stay (32)"))
        assertEquals("Took a pill for the headache; it helped for a while", g.cleanPoint("Took a pill for the headache; it helped for a while L12"))
    }
}

class DiaryStockTest {
    @Test fun stockSentencesGoRealOnesStay() {
        val d = "We went over the cleanup and the two tracks. Mandir sent a group message.\n\nIt was a short trip, maybe two kilometers, and the air felt different there. We settled on the two-day mountain plan. Tomorrow, the mountains will call, and I will prepare for that."
        val out = app.echomind.brain.Journal.dropStock(d)
        org.junit.Assert.assertFalse(out, out.contains("air felt"))
        org.junit.Assert.assertFalse(out, out.contains("mountains will call"))
        org.junit.Assert.assertTrue(out, out.contains("Mandir sent a group message.") && out.contains("two-day mountain plan"))
    }
}

class ReadAloudTest {
    @Test fun splitsSharedTextIntoParagraphs() {
        val p = app.echomind.surfaces.ReadAloudActivity.paragraphs("First line.\n\nSecond para\nthird line\n\n  ---  \n")
        org.junit.Assert.assertEquals(listOf("First line.", "Second para", "third line"), p)
        org.junit.Assert.assertTrue(app.echomind.surfaces.ReadAloudActivity.isBareLink(" https://example.com/a?b=c "))
        org.junit.Assert.assertFalse(app.echomind.surfaces.ReadAloudActivity.isBareLink("read https://example.com"))
    }
}

class ListeningTest {
    @org.junit.Test fun listenLogLinesRoundTrip() {
        val e = app.echomind.capture.ListenLog.parse("1700000000000|stop|from=notification mic=true")!!
        org.junit.Assert.assertEquals("stop", e.event)
        org.junit.Assert.assertEquals("Stopped from the notification", app.echomind.capture.ListenLog.label(e))
        org.junit.Assert.assertNull(app.echomind.capture.ListenLog.parse("garbage"))
        org.junit.Assert.assertEquals("Stopped by travel mode", app.echomind.capture.ListenLog.label(app.echomind.capture.ListenLog.Entry(1, "stop", "from=travel mic=false")))
    }

    @org.junit.Test fun offReminderBacksOff() {
        val gap = app.echomind.work.WatchdogWorker::offReminderGapDays
        org.junit.Assert.assertEquals(1, gap(1)); org.junit.Assert.assertEquals(1, gap(3))
        org.junit.Assert.assertEquals(3, gap(4)); org.junit.Assert.assertEquals(3, gap(14))
        org.junit.Assert.assertEquals(7, gap(19))
    }

    @org.junit.Test fun watchdogRestsOnlyWhenNothingToWatch() {
        val s = app.echomind.core.Settings()
        val relaxed = app.echomind.work.WatchdogWorker::relaxed
        org.junit.Assert.assertTrue(relaxed(s.copy(travel = true, travelProfile = "rest"), false))
        org.junit.Assert.assertFalse(relaxed(s.copy(travel = true, travelProfile = "rest"), true))
        org.junit.Assert.assertFalse(relaxed(s.copy(travel = true, travelProfile = "places"), false))
        org.junit.Assert.assertFalse(relaxed(s.copy(captureWanted = true), false))
        org.junit.Assert.assertFalse(relaxed(s.copy(travelAuto = true), false))
        org.junit.Assert.assertTrue(relaxed(s, false))
    }

    @org.junit.Test fun unansweredQuestionsStopComing() {
        val may = app.echomind.brain.CheckIns::mayAskQuick
        org.junit.Assert.assertTrue(may(0, 0)); org.junit.Assert.assertTrue(may(2, 3_600_000L))
        org.junit.Assert.assertFalse(may(3, 2 * 86_400_000L))
        org.junit.Assert.assertTrue(may(5, 8 * 86_400_000L))
    }
}

class PlainSummaryTest {
    private fun p(s: String) = app.echomind.brain.Plain.summary(s)
    @org.junit.Test fun dropsHedgingOpeners() {
        org.junit.Assert.assertEquals("You and Rahul planned Sunday lunch.", p("It sounds like you and Rahul planned Sunday lunch."))
        org.junit.Assert.assertEquals("Priya will send the invoice tomorrow.", p("It seems that Priya will send the invoice tomorrow."))
    }
    @org.junit.Test fun dropsEmptySentences() {
        org.junit.Assert.assertEquals("You agreed to call the plumber.", p("You agreed to call the plumber. It's unclear what else was discussed."))
        org.junit.Assert.assertEquals("You talked about the bus fare.", p("You talked about the bus fare. The transcript is hard to follow."))
    }
    @org.junit.Test fun keepsSomethingWhenAllIsHedging() {
        org.junit.Assert.assertEquals("A brief, casual exchange.", p("It sounds like a brief, casual exchange."))
        org.junit.Assert.assertEquals("", p(""))
    }
    @org.junit.Test fun dropsTheFrame() {
        org.junit.Assert.assertEquals("Talk of the GST login and app settings.", p("The conversation covered the GST login and app settings."))
        org.junit.Assert.assertEquals("Someone confirmed a number and the owner shared a payment update.", p("A brief, casual exchange happened where someone confirmed a number and the owner shared a payment update."))
        org.junit.Assert.assertEquals("You were joking about deleting the build.", p("The owner was joking about deleting the build."))
        org.junit.Assert.assertEquals("Talk of a recent trip.", p("The conversation revolved around a recent trip."))
        org.junit.Assert.assertEquals("Started with you mentioning a trek.", p("The conversation started with you mentioning a trek."))
    }
    @org.junit.Test fun diaryKeepsOrdinarySentences() {
        val t = "The air ticket was booked for Friday. Dad fixed the air conditioner. Mom fell and bruised her knee, so you took her to the doctor. The sky was clear, so you walked 2.5 km."
        org.junit.Assert.assertEquals(t, app.echomind.brain.Journal.dropStock(t))
    }
    @org.junit.Test fun diaryDropsTheAirFelt() {
        val t = "Khatm bhai and Yashwant were there. The air in the room felt thick with all the things to fix. We fixed the login by six."
        org.junit.Assert.assertEquals("Khatm bhai and Yashwant were there. We fixed the login by six.", app.echomind.brain.Journal.dropStock(t))
    }
    @org.junit.Test fun keepsRealContent() {
        // From the review: none of these may change.
        listOf(
            "You paid Rahul 2.5 lakh. Meet at 10.30 at Dr. Sharma's clinic, Rs. 500 fee.",
            "You and Priya planned the podcast recording for Sunday.",
            "Your phone's audio kept cutting out during the call with Amit.",
            "You agreed to send the invoice, but it's unclear when.",
            "You asked the owner of the flat about the rent.",
            "The owner of the flat called about the rent.",
            "The owner's dog barked all through the call.",
            "Rahul said what he told you is true.",
            "माँ ने दूध लाने को कहा। आप आठ बजे तक घर आएँगे।",
        ).forEach { org.junit.Assert.assertEquals(it, p(it)) }
    }
    @org.junit.Test fun dropsLabelRanges() {
        org.junit.Assert.assertEquals("Several speakers talked about the match.", p("Several speakers (S1 to S22) talked about the match."))
    }
    @org.junit.Test fun leavesPlainTextAlone() {
        val s = "Mom asked you to bring milk. You said you'd be home by eight."
        org.junit.Assert.assertEquals(s, p(s))
    }
}
