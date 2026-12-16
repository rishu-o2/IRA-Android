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
