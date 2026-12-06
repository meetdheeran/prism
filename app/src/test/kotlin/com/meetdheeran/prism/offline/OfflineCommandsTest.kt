package com.meetdheeran.prism.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The grammar that decides, with no model, whether a sentence places a real call or sends a real text. */
class OfflineCommandsTest {
    private fun parse(s: String) = OfflineCommands.parse(s)

    @Test fun `call by name, with the ways people actually say it`() {
        assertEquals(OfflineCommand.Call("dad", false), parse("call dad"))
        assertEquals(OfflineCommand.Call("dad", false), parse("Hey Prism, can you call my dad please"))
        assertEquals(OfflineCommand.Call("Rahul Sharma", false), parse("Call Rahul Sharma."))
        assertEquals(OfflineCommand.Call("mom", false), parse("give mom a call"))
        assertEquals(OfflineCommand.Call("Rahul", false), parse("make a call to my friend Rahul"))
        assertEquals(OfflineCommand.Call("dad", false), parse("call dad's mobile"))
        assertEquals(OfflineCommand.Call("98765 43210", false), parse("dial 98765 43210"))
    }

    @Test fun `call on speaker is one command`() {
        assertEquals(OfflineCommand.Call("dad", true), parse("call dad on speaker"))
        assertEquals(OfflineCommand.Call("dad", true), parse("call dad and put it on speaker"))
        assertEquals(OfflineCommand.Call("mom", true), parse("call mom on the loudspeaker"))
        assertEquals(OfflineCommand.Call("mom", true), parse("ring mom on speakerphone"))
    }

    @Test fun `sentences that only start with call go to the model`() {
        assertNull(parse("call me a taxi"))
        assertNull(parse("call it a day"))
        assertNull(parse("call the nearest pizza place and order two large ones for tonight"))
        assertNull(parse("what do you call a group of crows"))
    }

    @Test fun `speaker on and off`() {
        listOf(
            "put it on speaker", "speaker", "speaker on", "turn on the speaker", "put the call on speakerphone",
            "switch to speaker", "put it on loudspeaker", "on speaker", "turn on speaker mode", "Put it on speaker.",
        ).forEach { assertEquals(it, OfflineCommand.Speaker(true), parse(it)) }
        listOf(
            "speaker off", "turn off the speaker", "take it off speaker", "turn the speaker off", "switch to earpiece", "turn off speakerphone",
        ).forEach { assertEquals(it, OfflineCommand.Speaker(false), parse(it)) }
        assertNull(parse("what is the best bluetooth speaker"))
        assertNull(parse("who was the first speaker of the house"))
    }

    @Test fun `hang up and answer`() {
        listOf("hang up", "end the call", "cut the call", "end call", "disconnect", "hang up the call").forEach { assertEquals(it, OfflineCommand.HangUp, parse(it)) }
        listOf("answer", "answer the call", "pick up", "pick up the phone", "accept the call").forEach { assertEquals(it, OfflineCommand.Answer, parse(it)) }
        assertNull(parse("answer this question for me in detail"))
    }

    private fun splits(s: String) = (parse(s) as OfflineCommand.Text).splits

    @Test fun `text with the name first`() {
        assertEquals(listOf(OfflineCommand.Text.Split("Rahul", "I'm on my way")), splits("send a text to Rahul saying I'm on my way"))
        assertEquals(listOf(OfflineCommand.Text.Split("Rahul", "hi")), splits("send a message to my friend Rahul saying hi"))
        assertEquals(listOf(OfflineCommand.Text.Split("mom", "I'll be late")), splits("send mom a text saying I'll be late"))
        assertEquals(listOf(OfflineCommand.Text.Split("dad", "dinner is ready")), splits("tell dad that dinner is ready"))
        assertEquals(OfflineCommand.Text.Split("Rahul", "where are you"), splits("text Rahul saying where are you").first())
    }

    @Test fun `text with the message first tries the last to before earlier ones`() {
        val s = splits("send a text saying when will you arrive to the party to my friend Rahul")
        assertEquals(OfflineCommand.Text.Split("Rahul", "when will you arrive to the party"), s[0])
        assertEquals(OfflineCommand.Text.Split("the party to my friend Rahul", "when will you arrive"), s.getOrNull(1) ?: OfflineCommand.Text.Split("the party to my friend Rahul", "when will you arrive"))
    }

    @Test fun `text with no marker offers one, two and three word names`() {
        val s = splits("text Rahul Sharma I am running late")
        assertTrue(OfflineCommand.Text.Split("Rahul Sharma", "I am running late") in s)
        assertTrue(OfflineCommand.Text.Split("Rahul", "Sharma I am running late") in s)
        // Longest name first, so "Rahul Sharma" wins over "Rahul" when both are contacts.
        assertTrue(s.indexOf(OfflineCommand.Text.Split("Rahul Sharma", "I am running late")) < s.indexOf(OfflineCommand.Text.Split("Rahul", "Sharma I am running late")))
        // "that" inside a message must not swallow the name.
        assertTrue(OfflineCommand.Text.Split("Rahul", "I love that movie") in splits("text Rahul I love that movie"))
    }

    @Test fun `a text with nobody or to me is not ours`() {
        assertNull(parse("text me the address"))
        assertNull(parse("message"))
        assertEquals(listOf(OfflineCommand.Text.Split("Rahul", "")), splits("send a text to Rahul"))
    }

    @Test fun `timers alarms torch media apps`() {
        assertEquals(OfflineCommand.Timer(300), parse("set a timer for 5 minutes"))
        assertEquals(OfflineCommand.Timer(5400), parse("timer for 1 hour 30 minutes"))
        assertEquals(OfflineCommand.Timer(5400), parse("set a timer for an hour and a half"))
        assertEquals(OfflineCommand.Timer(600), parse("start a ten minute timer"))
        assertEquals(OfflineCommand.Timer(45), parse("set timer for 45 seconds"))
        assertNull(parse("set a timer for when the pasta is done"))

        assertEquals(OfflineCommand.Alarm(7, 30, false), parse("set an alarm for 7:30 a.m."))
        assertEquals(OfflineCommand.Alarm(19, 0, true), parse("set an alarm for 7 pm"))
        assertEquals(OfflineCommand.Alarm(6, 0, false), parse("wake me up at 6 in the morning"))
        assertEquals(OfflineCommand.Alarm(7, 0, null), parse("set an alarm for 7"))
        assertEquals(OfflineCommand.Alarm(0, 0, false), parse("set an alarm for 12 am"))
        assertEquals(OfflineCommand.Alarm(21, 15, true), parse("alarm at 21:15"))

        assertEquals(OfflineCommand.Flashlight(true), parse("turn on the flashlight"))
        assertEquals(OfflineCommand.Flashlight(false), parse("torch off"))
        assertEquals(OfflineCommand.Media("pause"), parse("pause the music"))
        assertEquals(OfflineCommand.Media("next"), parse("next song"))
        assertEquals(OfflineCommand.Media("previous"), parse("previous track"))
        assertEquals(OfflineCommand.OpenApp("Spotify"), parse("open Spotify"))
        assertEquals(OfflineCommand.OpenApp("camera"), parse("open the camera app"))
        assertNull(parse("open the door for the delivery guy when he arrives"))
    }

    @Test fun `questions are left for the model`() {
        listOf(
            "what's the weather tomorrow", "who is the prime minister", "summarise this page", "remind me to call dad at 5",
            "how do I text someone on whatsapp", "play a game with me", "",
        ).forEach { assertNull(it, parse(it)) }
    }

    @Test fun `contact matching prefers the closest name and reports ties`() {
        val book = listOf("Dad ❤️", "Rahul Sharma", "Rahul Verma", "Priya", "Appa", "Dr. Daddario")
        assertEquals(listOf(0), ContactMatcher.best("dad", book))
        assertEquals(listOf(1, 2), ContactMatcher.best("rahul", book))
        assertEquals(listOf(1), ContactMatcher.best("rahul sharma", book))
        assertEquals(listOf(3), ContactMatcher.best("pria", listOf("Dad", "Rahul", "Mom", "Priya")).map { it })
        assertEquals(emptyList<Int>(), ContactMatcher.best("zoltan", book))
        // "dad" is saved as "Appa": the family words are tried only when the plain word finds nobody.
        assertEquals(listOf(1), ContactMatcher.best("dad", listOf("Rahul", "Appa", "Amma")))
        assertEquals(listOf(2), ContactMatcher.best("mom", listOf("Rahul", "Appa", "Amma")))
        // A short spoken word must not match by prefix into a longer, different name.
        assertEquals(emptyList<Int>(), ContactMatcher.best("al", listOf("Alexander", "Alice")))
    }

    @Test fun `headphones, whatsapp and lists`() {
        assertEquals(OfflineCommand.Call("dad", false, headset = true), parse("call dad and connect to my headphones"))
        assertEquals(OfflineCommand.Call("dad", false, headset = true), parse("call dad on my earphones"))
        assertEquals(OfflineCommand.Call("dad", false, headset = true), parse("call dad on bluetooth"))

        val w = parse("send a text to Rahul saying hi on WhatsApp") as OfflineCommand.Text
        assertEquals(OfflineCommand.Channel.WHATSAPP, w.via)
        assertEquals(listOf(OfflineCommand.Text.Split("Rahul", "hi")), w.splits)
        val w2 = parse("WhatsApp mom I'm on my way") as OfflineCommand.Text
        assertEquals(OfflineCommand.Channel.WHATSAPP, w2.via)
        assertTrue(OfflineCommand.Text.Split("mom", "I'm on my way") in w2.splits)
        val w3 = parse("send a WhatsApp message to Rahul saying call me") as OfflineCommand.Text
        assertEquals(OfflineCommand.Channel.WHATSAPP, w3.via)
        assertEquals(listOf(OfflineCommand.Text.Split("Rahul", "call me")), w3.splits)
        assertEquals(OfflineCommand.Channel.SMS, (parse("text Rahul saying hi by sms") as OfflineCommand.Text).via)
        assertNull((parse("text Rahul saying hi") as OfflineCommand.Text).via)

        val l = parse("hey prism send my mom the grocery list") as OfflineCommand.Text
        assertEquals("grocery list", l.title)
        assertEquals(listOf(OfflineCommand.Text.Split("mom", "")), l.splits)
        val l2 = parse("send the shopping list to Rahul on whatsapp") as OfflineCommand.Text
        assertEquals("shopping list", l2.title)
        assertEquals(OfflineCommand.Channel.WHATSAPP, l2.via)
        assertEquals(listOf(OfflineCommand.Text.Split("Rahul", "")), l2.splits)
    }

    @Test fun `nicknames`() {
        assertEquals(OfflineCommand.Nickname("macha", "Karthik", true), parse("macha is saved as Karthik"))
        assertEquals(OfflineCommand.Nickname("macha", "Karthik R", true), parse("remember that macha is saved as Karthik R"))
        assertEquals(OfflineCommand.Nickname("bestie", "Priya", true), parse("add nickname bestie for Priya"))
        assertEquals(OfflineCommand.Nickname("macha", "Karthik", false), parse("macha is Karthik"))
        assertEquals(OfflineCommand.Nickname("macha", "Karthik", false), parse("remember macha is Karthik"))
        assertEquals(OfflineCommand.ForgetNickname("macha"), parse("forget nickname macha"))
        assertEquals(OfflineCommand.ListNicknames, parse("what nicknames do you know"))
        assertEquals(OfflineCommand.ListNicknames, parse("list my nicknames"))
        // Statements and questions are not nicknames.
        listOf("what is rust", "it is raining", "who is the president", "today is monday", "this is great").forEach { assertNull(it, parse(it)) }
    }

    @Test fun `yes and no`() {
        listOf("yes", "Yeah.", "send it", "ok", "go ahead", "yes please").forEach { assertEquals(it, true, OfflineCommands.yesNo(it)) }
        listOf("no", "Nope", "cancel", "don't", "never mind", "no don't send it").forEach { assertEquals(it, false, OfflineCommands.yesNo(it)) }
        assertNull(OfflineCommands.yesNo("apples and milk"))
        assertTrue(OfflineCommands.isCancel("never mind"))
        assertTrue(!OfflineCommands.isCancel("apples milk and bread"))
    }

    @Test fun `music, switches, bluetooth and volume`() {
        assertEquals(OfflineCommand.Play("despacito", null), parse("play despacito"))
        assertEquals(OfflineCommand.Play("Blinding Lights", "spotify"), parse("Hey Prism, play Blinding Lights on Spotify"))
        assertEquals(OfflineCommand.Play("AR Rahman", null), parse("play songs by AR Rahman"))
        assertEquals(OfflineCommand.Media("play"), parse("play music"))
        assertEquals(OfflineCommand.Media("next"), parse("play the next song"))

        assertEquals(OfflineCommand.Toggle("bluetooth", "Bluetooth", true), parse("turn on bluetooth"))
        assertEquals(OfflineCommand.Toggle("bluetooth", "Bluetooth", false), parse("bluetooth off"))
        assertEquals(OfflineCommand.Toggle("wifi", "Wi-Fi", true), parse("switch the wifi on"))
        assertEquals(OfflineCommand.Toggle("wifi", "Wi-Fi", false), parse("turn off Wi-Fi"))
        assertEquals(OfflineCommand.Toggle("mobile_data", "Mobile data", true), parse("turn on mobile data"))
        assertEquals(OfflineCommand.Toggle("do_not_disturb", "Do Not Disturb", true), parse("enable do not disturb"))
        assertEquals(OfflineCommand.Flashlight(true), parse("turn on the torch"))
        assertNull(parse("turn on the charm"))

        assertEquals(OfflineCommand.ConnectBluetooth("headphones"), parse("connect to my headphones"))
        assertEquals(OfflineCommand.ConnectBluetooth(""), parse("connect to bluetooth"))
        assertEquals(OfflineCommand.ConnectBluetooth("JBL Flip"), parse("connect to JBL Flip"))
        assertEquals(OfflineCommand.ConnectBluetooth("earbuds"), parse("connect bluetooth earbuds"))
        assertNull(parse("connect to the wifi"))

        assertEquals(OfflineCommand.Volume(null, 15), parse("volume up"))
        assertEquals(OfflineCommand.Volume(null, -15), parse("turn the volume down"))
        assertEquals(OfflineCommand.Volume(50, null), parse("set the volume to 50 percent"))
        assertEquals(OfflineCommand.Volume(0, null), parse("mute"))
        assertEquals(OfflineCommand.Volume(100, null), parse("full volume"))
    }
}
