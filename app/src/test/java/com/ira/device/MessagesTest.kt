package com.ira.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MessagesTest {
    @Before fun clear() { Messages.clearForTest() }

    @Test fun onlyRealMessagesAreRead() {
        assertTrue(Messages.worthReading("Soniya", "Ghar pahunch gayi"))
        for ((from, text) in listOf("WhatsApp" to "Checking for new messages", "Soniya" to "3 new messages",
                "WhatsApp" to "5 messages from 2 chats", "Soniya" to "Missed voice call", "" to "hi", "Soniya" to ""))
            assertFalse("$from / $text", Messages.worthReading(from, text))
    }

    @Test fun aRepostedNotificationIsReadOnce() {
        val first = Messages.Message("k1", "WhatsApp", "Soniya", "Hi", 1000)
        assertTrue(Messages.remember(first))
        assertFalse(Messages.remember(first.copy(at = 2000)))
        assertTrue(Messages.remember(first.copy(text = "Kahan ho?")))
        assertEquals("Soniya says: Hi. Soniya says: Kahan ho?.", Messages.summary())
    }

    @Test fun messagesAreSpokenBySenderAndLongOnesAreCut() {
        assertEquals("Soniya says: Hi", Messages.spoken(Messages.Message("k", "WhatsApp", "Soniya", "Hi", 0)))
        assertTrue(Messages.spoken(Messages.Message("k", "WhatsApp", "A", "x".repeat(400), 0)).endsWith(" and more"))
        assertEquals("No new messages since I started listening.", Messages.summary())
    }

    @Test fun readAndReplyAreInstantCommandsAndReplyAlwaysAsksFirst() {
        val names = CapabilityPolicy.names
        for (said in listOf("read my messages", "any new messages", "IRA, read me my latest messages"))
            assertEquals(said, "read_messages", Instant.match(said, "phone", names)?.action?.capability)
        // nothing to reply to yet: "reply ..." goes to the brain
        assertNull(Instant.match("reply I'm on my way", "phone", names))
        assertTrue(CapabilityPolicy.requiresConfirmation(DeviceAction("phone", "reply_message", org.json.JSONObject().put("message", "ok"), false)))
    }
}

class MediaTest {
    private fun media(said: String) = Instant.match(said, "phone", CapabilityPolicy.names)?.action?.takeIf { it.capability == "media_control" }?.args?.optString("action")
    @Test fun musicIsControlledByShortPhrases() {
        assertEquals("next", media("next song")); assertEquals("next", media("IRA, skip this"))
        assertEquals("previous", media("previous track")); assertEquals("pause", media("pause the music"))
        assertEquals("play", media("resume")); assertEquals("play", media("play some music"))
        assertNull(media("play despacito on spotify")); assertNull(media("stop the timer"))
    }
    @Test fun onlyTheFourActionsAreAllowed() {
        CapabilityPolicy.validate("media_control", org.json.JSONObject().put("action", "next"))
        org.junit.Assert.assertThrows(Exception::class.java) { CapabilityPolicy.validate("media_control", org.json.JSONObject().put("action", "delete")) }
    }
}

class EyesTest {
    @Test fun lookingIsAnInstantCommandWithTheQuestion() {
        val names = CapabilityPolicy.names
        for (said in listOf("what is this", "IRA, what's that", "read this for me", "what does this say", "translate this", "what am I looking at"))
            assertEquals(said, "look", Instant.match(said, "phone", names)?.action?.capability)
        assertEquals("What does this say?", Instant.match("what does this say", "phone", names)!!.action!!.args.getString("question"))
        assertNull(Instant.match("what is this song called", "phone", names))
    }
    @Test fun thePhotoGoesToTheBrainsSeeAddress() {
        assertEquals("http://rishu.tail434be4.ts.net:8765/v1/see", Eyes.seeUrl("ws://rishu.tail434be4.ts.net:8765/v1/device"))
        assertTrue("look" in CapabilityPolicy.opensScreen)
    }
}
