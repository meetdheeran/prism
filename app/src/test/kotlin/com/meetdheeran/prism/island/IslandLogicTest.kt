package com.meetdheeran.prism.island

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IslandLogicTest {
    @Test fun `navigation is split into distance, turn and arrival`() {
        assertEquals(NavInfo("200 m", "Turn left onto Main St", "12 min · 5 km · 14:32 ETA"), NavInfo.parse("200 m · Turn left onto Main St", "", "12 min · 5 km · 14:32 ETA"))
        assertEquals(NavInfo("1.2 km", "towards Beach Rd", "9:05 pm"), NavInfo.parse("1.2 km", "towards Beach Rd", "9:05 pm"))
        assertEquals(NavInfo("0,5 mi", "Keep right", ""), NavInfo.parse("0,5 mi - Keep right", "", ""))
    }

    @Test fun `minutes are not metres and a bare trip has no turn`() {
        assertEquals("", NavInfo.parse("5 min", "Head north", "").distance)
        assertEquals(NavInfo("", "Rerouting", ""), NavInfo.parse("Rerouting", "", ""))
    }

    @Test fun `call buttons are found by their labels`() {
        val ongoing = listOf("Speaker", "Mute", "End call")
        assertEquals(2, CallButtons.hangUp(ongoing))
        assertEquals(1, CallButtons.mute(ongoing))
        assertEquals(0, CallButtons.speaker(ongoing))
        assertEquals(-1, CallButtons.answer(ongoing))
        assertEquals(0, CallButtons.hangUp(listOf("Hang up")))
        assertEquals(1, CallButtons.answer(listOf("Decline", "Answer")))
        assertEquals(-1, CallButtons.hangUp(listOf("Send message", "Add call")))
    }

    @Test fun `quick replies are the app's, topped up to three`() {
        assertEquals(listOf("OK", "On my way", "Call you later"), Reply.quickReplies(emptyList()))
        assertEquals(listOf("Yes!", "ok", "On my way"), Reply.quickReplies(listOf("Yes!", "ok")))
        assertEquals(3, Reply.quickReplies(listOf("a", "b", "c", "d")).size)
    }

    @Test fun `the yes button says what it does`() {
        assertEquals("Send", IslandConfirm.yesLabel("Send this text to Mom?"))
        assertEquals("Call", IslandConfirm.yesLabel("I heard \"mark\". Call Mary?"))
        assertEquals("Yes", IslandConfirm.yesLabel("Turn everything off?"))
    }

    @Test fun `a question splits into title and message`() = runBlocking {
        val asked = async { IslandConfirm.ask("Send this text to Mom?\n\nOn my way") }
        yield()
        val q = IslandConfirm.question.value!!
        assertEquals("Send this text to Mom?", q.title)
        assertEquals("On my way", q.body)
        IslandConfirm.answer(q, true)
        assertTrue(asked.await())
        assertNull(IslandConfirm.question.value)
    }

    @Test fun `a newer question, a timeout and a cancel are all no`() = runBlocking {
        val first = async { IslandConfirm.ask("Send one?") }
        yield()
        val old = IslandConfirm.question.value!!
        val second = async { IslandConfirm.ask("Send two?") }
        yield()
        assertFalse(first.await())
        // A late tap on the old card must not answer the new question.
        IslandConfirm.answer(old, true)
        assertEquals("Send two?", IslandConfirm.question.value?.title)
        second.cancel()
        yield()
        assertNull(IslandConfirm.question.value)
        assertFalse(IslandConfirm.ask("Send three?", timeoutMs = 10))
    }

    @Test fun `one pop per sound mode change`() {
        val ring = SoundMode(Ringer.NORMAL, dnd = false)
        assertEquals("Silent", ring.popFor(SoundMode(Ringer.SILENT, false))?.second)
        assertEquals("Do Not Disturb on", ring.popFor(SoundMode(Ringer.SILENT, true))?.second)
        assertNull(ring.popFor(ring))
    }
}
