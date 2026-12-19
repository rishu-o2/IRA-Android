package com.ira.device

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LocationTest {
    @Test fun requestsCarryTheLocationRoundedToAboutOneKilometre() {
        val frame = JSONObject(Protocol.requestFrame("r1", "will it rain?", 31.224567 to 75.771234))
        assertEquals(31.22, frame.getJSONObject("location").getDouble("lat"), 0.0)
        assertEquals(75.77, frame.getJSONObject("location").getDouble("lon"), 0.0)
        val oneShot = JSONObject(Protocol.request("will it rain?", "phone", emptyList(), 31.226 to 75.775))
        assertEquals(31.23, oneShot.getJSONObject("location").getDouble("lat"), 0.0)
    }

    @Test fun withoutSharingNoLocationIsSent() {
        assertFalse(JSONObject(Protocol.requestFrame("r1", "hi")).has("location"))
        assertFalse(JSONObject(Protocol.request("hi", "phone", emptyList())).has("location"))
    }
}

class SpeakerPiecesTest {
    @Test fun aLongReplyStartsWithItsFirstSentence() {
        val long = "It's 16 degrees in Phagwara right now. It's quite overcast out there, with a high of 17 today. Only a 6 percent chance of rain. Tomorrow looks foggy."
        val pieces = Speaker.pieces(long)
        assertEquals("It's 16 degrees in Phagwara right now.", pieces[0])
        assertEquals(2, pieces.size)
        assertEquals(long, pieces.joinToString(" "))
        assertEquals(listOf("Sure. Opening Chrome."), Speaker.pieces("Sure. Opening Chrome."))
    }
}

class LowBatteryTest {
    @Test fun theWarningNamesThePercent() {
        assertEquals("Your phone is down to 15 percent, boss. You may want to charge it.", LinkService.lowBatteryLine(15))
        assertEquals("Your phone's battery is running low. You may want to charge it.", LinkService.lowBatteryLine(null))
    }
}

class PhoneStatusTest {
    private val ok = PhoneStatus.Stats(62, false, 31, 80.0, 256.0, 55, "Wi-Fi", true)
    @Test fun aHealthyPhoneReportsNormal() {
        assertEquals("Phone systems normal, boss. Battery 62 percent, on battery. Storage 80 of 256 gigabytes free. Memory 55 percent used. Online over Wi-Fi.",
            PhoneStatus.report(ok))
    }
    @Test fun problemsComeFirst() {
        val text = PhoneStatus.report(ok.copy(battery = 12, freeGb = 9.0, network = null, brainConnected = false))
        assertEquals(true, text.startsWith("Attention needed: the battery is at 12 percent and not charging; storage is nearly full, 9 gigabytes left; there is no internet connection; I'm not connected to my brain."))
    }
    @Test fun statusReportIsAnInstantCommand() {
        for (said in listOf("status report", "IRA, give me a status report", "diagnostics", "system status"))
            assertEquals(said, "status_report", Instant.match(said, "phone", CapabilityPolicy.names)?.action?.capability)
        assertEquals(null, Instant.match("what is the status of my order", "phone", CapabilityPolicy.names))
    }
}
