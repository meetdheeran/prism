package com.meetdheeran.prism.local

import com.meetdheeran.prism.offline.OfflineCommand
import com.meetdheeran.prism.offline.OfflineCommands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The on-device model may only answer in shapes the instant rules understand. */
class LocalBrainTest {
    private fun fill(form: String) = form
        .replace("NAME", "Rahul").replace("MESSAGE", "I am on my way").replace("APP", "Spotify")
        .replace("SONG", "despacito").replace("DEVICE", "my headphones").replace(Regex("\\bN\\b"), "5")

    @Test fun `every form in the prompt is a command the rules understand`() {
        LocalBrain.FORMS.forEach { form -> assertNotNull(form, OfflineCommands.parse(fill(form))) }
    }

    @Test fun `the examples in the prompt parse too`() {
        val prompt = LocalBrain.prompt("x")
        Regex("Command: (.+)").findAll(prompt).map { it.groupValues[1] }.filter { it != "NONE" }
            .forEach { assertNotNull(it, OfflineCommands.parse(it)) }
    }

    @Test fun `a clean answer becomes a command`() {
        assertEquals(OfflineCommand.Call("father", true), LocalBrain.read(" call father on speaker\n")?.command)
        assertEquals(OfflineCommand.Call("father", true), LocalBrain.read("Command: \"call father on speaker.\"")?.command)
        assertEquals(OfflineCommand.Flashlight(true), LocalBrain.read("flashlight on\nRequest: something else\nCommand: call mom")?.command)
        assertTrue(LocalBrain.read("text Priya saying I'll be ten minutes late")?.command is OfflineCommand.Text)
    }

    @Test fun `none, rambling and unfilled placeholders are not commands`() {
        assertNull(LocalBrain.read("NONE"))
        assertNull(LocalBrain.read("none."))
        assertNull(LocalBrain.read(""))
        assertNull(LocalBrain.read("The capital of France is Paris."))
        assertNull(LocalBrain.read("call NAME"))
        assertNull(LocalBrain.read("set a timer for N minutes"))
    }

    @Test fun `calls and texts are confirmed, switches are not`() {
        assertTrue(LocalBrain.needsConfirmation(OfflineCommand.Call("dad", false)))
        assertTrue(LocalBrain.needsConfirmation(LocalBrain.read("text Rahul saying hi")!!.command))
        assertTrue(!LocalBrain.needsConfirmation(OfflineCommand.Flashlight(true)))
    }

    @Test fun `the prompt carries the request on one line and stays short`() {
        val p = LocalBrain.prompt("call\nmom")
        assertTrue(p.endsWith("Request: call mom\nCommand:"))
        assertTrue(p.length < 1500)
    }
}
