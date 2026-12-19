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
