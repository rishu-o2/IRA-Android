package com.ira.device

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class InstantTest {
    private val all = CapabilityPolicy.names
    private val now = LocalDateTime.of(2026, 12, 16, 7, 5)
    private fun match(text: String) = Instant.match(text, "phone", all, now)
    private fun act(text: String): Pair<String, String> {
        val action = match(text)!!.action!!
        assertEquals("phone", action.device)
        CapabilityPolicy.validate(action.capability, action.args)  // the same checks as the brain's actions
        return action.capability to action.args.toString()
    }

    @Test fun timeAndDateAreAnsweredOnThePhone() {
        assertEquals("It's 7:05 AM.", match("Hey IRA, what's the time?")!!.reply)
        assertEquals("Today is Wednesday, 16 December 2026.", match("what's the date today")!!.reply)
    }

    @Test fun simplePhoneRequestsBecomeActions() {
        assertEquals("get_battery" to "{}", act("how much battery is left"))
        assertEquals("flashlight" to """{"on":true}""", act("turn on the torch please"))
        assertEquals("flashlight" to """{"on":false}""", act("flashlight off"))
        assertEquals("set_volume" to """{"level":40}""", act("set the volume to 40%"))
        assertEquals("open_app_named" to """{"name":"instagram"}""", act("open Instagram"))
        assertEquals("open_app_named" to """{"name":"google maps"}""", act("launch the google maps app"))
    }

    @Test fun alarmsUnderstandAmPmAndPartsOfTheDay() {
        assertEquals("set_alarm" to """{"hour":7,"label":"IRA","minute":0}""", sorted(act("set an alarm for 7 am")))
        assertEquals("set_alarm" to """{"hour":18,"label":"IRA","minute":30}""", sorted(act("alarm at 6:30 pm")))
        assertEquals("set_alarm" to """{"hour":21,"label":"IRA","minute":0}""", sorted(act("set alarm for 9 at night")))
        assertEquals("set_alarm" to """{"hour":0,"label":"IRA","minute":15}""", sorted(act("set an alarm for 12:15 am")))
    }

    @Test fun timers() {
        assertEquals("set_timer" to """{"label":"IRA","seconds":600}""", sorted(act("set a timer for 10 minutes")))
        assertEquals("set_timer" to """{"label":"IRA","seconds":30}""", sorted(act("timer for thirty seconds")))
        assertEquals("set_timer" to """{"label":"IRA","seconds":3600}""", sorted(act("start a timer for an hour")))
        assertEquals("10 minutes", Instant.spokenDuration(600))
        assertEquals("1 hour and 30 minutes", Instant.spokenDuration(5400))
    }

    @Test fun everythingElseGoesToTheBrain() {
        for (text in listOf("open chrome and search for cats", "what's the weather in Delhi", "remind me at 6 to call mum",
                "set the volume to 400", "tell me a joke", "", "check my email")) assertNull(text, match(text))
    }

    @Test fun onlyCapabilitiesThePhoneHasAreUsed() {
        assertNull(Instant.match("flashlight on", "phone", listOf("get_battery"), now))
        assertTrue(Instant.match("what time is it", "phone", emptyList(), now)!!.reply.startsWith("It's"))
    }

    @Test fun appsAreFoundByName() {
        val apps = listOf("Instagram" to "com.instagram.android", "Google Maps" to "com.google.android.apps.maps",
            "Maps Lite" to "com.example.maps", "Spotify" to "com.spotify.music", "Phone" to "com.android.dialer")
        assertEquals("com.instagram.android", AppNames.best("instagram", apps)!!.second)
        assertEquals("com.google.android.apps.maps", AppNames.best("Google Maps", apps)!!.second)
        assertEquals("com.spotify.music", AppNames.best("spotify app", apps)!!.second)
        assertNull(AppNames.best("snapchat", apps))
    }

    @Test fun newActionsCheckTheirArguments() {
        fun ok(capability: String, args: String) = CapabilityPolicy.validate(capability, JSONObject(args))
        fun bad(capability: String, args: String) { assertThrows(Exception::class.java) { ok(capability, args) } }
        ok("dial_number", """{"number":"+91 98765 43210"}""")
        ok("dial_number", """{"number":"Mum"}""")  // a contact name: the phone looks it up
        bad("dial_number", """{"number":"<mum>"}""")
        ok("compose_whatsapp", """{"number":"+919876543210","message":"On my way"}""")
        bad("compose_sms", """{"number":"12345","message":""}""")
        bad("set_alarm", """{"hour":25,"minute":0,"label":""}""")
        bad("set_timer", """{"seconds":0,"label":""}""")
        bad("navigate", """{"destination":"x","extra":1}""")
        ok("announce", """{"text":"Reminder: call mum"}""")
        // the brain is told each action's exact arguments
        val specs = CapabilityPolicy.specs(CapabilityPolicy.names, emptySet()).associateBy { it.name }
        assertEquals(setOf("number", "message"), specs.getValue("compose_whatsapp").args.keys)
        assertEquals(setOf("hour", "minute", "label"), specs.getValue("set_alarm").args.keys)
    }

    @Test fun nothingThatSendsOrCallsBySelfNeedsAnExtraYes() {
        // these only open a ready-to-send screen; the owner's tap is the confirmation
        for (name in listOf("dial_number", "compose_sms", "compose_whatsapp"))
            assertTrue(!CapabilityPolicy.requiresConfirmation(DeviceAction("phone", name, JSONObject(), false)))
        assertTrue(CapabilityPolicy.opensScreen.containsAll(listOf("dial_number", "compose_sms", "set_alarm", "open_app_named")))
        assertTrue("announce" !in CapabilityPolicy.opensScreen)
    }

    private fun sorted(pair: Pair<String, String>): Pair<String, String> {
        val obj = JSONObject(pair.second)
        val keys = obj.keys().asSequence().sorted().toList()
        return pair.first to keys.joinToString(",", "{", "}") { k -> "\"$k\":" + JSONObject.wrap(obj.get(k)).let { if (it is String) "\"$it\"" else it.toString() } }
    }
}

class SpeakerUrlTest {
    @Test fun theSpeechAddressComesFromTheBrainAddress() {
        assertEquals("http://10.0.2.2:8765/v1/speak", Speaker.speakUrl("ws://10.0.2.2:8765/v1/device"))
        assertEquals("https://ira-brain.tail1234.ts.net/v1/speak", Speaker.speakUrl("wss://ira-brain.tail1234.ts.net/v1/device"))
        assertNull(Speaker.speakUrl("ftp://example.com/v1/device"))
        assertNull(Speaker.speakUrl("not a url"))
    }
}

class IraCoreTest {
    @Test fun particlesCoverTheWholeSphereEvenly() {
        val points = spherePoints(900)
        assertEquals(900, points.size)
        for (p in points) assertEquals(1.0, Math.sqrt((p[0] * p[0] + p[1] * p[1] + p[2] * p[2]).toDouble()), 1e-4)
        assertTrue(points.count { it[1] > 0 } in 440..460)  // half on top, half below
        assertTrue(points.count { it[0] > 0 } in 420..480)
    }

    @Test fun everyStateHasItsOwnColour() {
        assertEquals(CoreState.values().size, CoreState.values().map { CorePalette.of(it) }.toSet().size)
    }
}

class WakeWordTest {
    @Test fun theWakeWordStartsACommand() {
        assertEquals("open Instagram", WakeWord.command("IRA, open Instagram"))
        assertEquals("what's the time", WakeWord.command("hey Ira what's the time"))
        assertEquals("set a timer for 5 minutes", WakeWord.command("Okay Aira set a timer for 5 minutes"))
        assertEquals("", WakeWord.command("IRA"))
        assertEquals("", WakeWord.command("Hey Eira!"))
    }

    @Test fun otherSpeechIsIgnored() {
        for (heard in listOf("what's the time", "the era of computers", "Ada Lovelace was first", "Irani chai please", "I rather not", ""))
            assertNull(heard, WakeWord.command(heard))
    }

    @Test fun stopWordsCutIraOff() {
        assertTrue(WakeWord.isStop("stop"))
        assertTrue(WakeWord.isStop("bas"))
        assertTrue(!WakeWord.isStop("stop the music on spotify"))
    }
}

class WakeWordMishearingTest {
    @Test fun whatThePhoneHeardForIraWakesIt() {
        assertEquals("how are you", WakeWord.command("aloevera how are you"))
        assertEquals("what's the time", WakeWord.command("Aloe Vera what's the time"))
        assertEquals("open YouTube", WakeWord.command("Elvira open YouTube"))
    }
}

class FollowUpTest {
    @Test fun followUpsAreAShortWindow() {
        assertEquals(5_000L, WakeWord.FOLLOW_UP_MS)
    }
}
