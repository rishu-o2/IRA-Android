package com.ira.device

import com.ira.device.WakeListener.Companion.Word as W
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Real Vosk results for recorded sentences (Indian voices), and what IRA must do with them. */
class WakeDecideTest {
    @Test fun realIraWakesWithTheRightCommand() {
        // "Hey IRA, open YouTube." (the full model wrote IRA as "iraq")
        assertEquals("open youtube", WakeListener.decide(
            listOf(W("hey", 0.15, 0.33), W("ira", 0.42, 0.81), W("okay", 0.93, 1.24), W("ira", 1.29, 1.50), W("ira", 1.59, 1.86)),
            listOf(W("iraq", 0.42, 0.84), W("open", 0.93, 1.32), W("youtube", 1.32, 1.86))))
        // "IRA, what is the time?"
        assertEquals("what is the time", WakeListener.decide(
            listOf(W("[unk]", 0.00, 0.12), W("ira", 0.18, 0.57)),
            listOf(W("what", 0.63, 0.99), W("is", 0.99, 1.14), W("the", 1.14, 1.26), W("time", 1.26, 1.68))))
        // "IRA." alone (written "sera") -> "Yes?"
        assertEquals("", WakeListener.decide(listOf(W("ira", 0.21, 0.72)), listOf(W("sera", 0.18, 0.72))))
    }

    @Test fun ordinaryTalkNeverWakesIt() {
        // "Hi Rishu, I am going to the market now."
        assertNull(WakeListener.decide(
            listOf(W("hi", 0.18, 0.48), W("[unk]", 1.53, 1.68), W("[unk]", 2.07, 2.32), W("ira", 2.37, 2.54), W("[unk]", 2.54, 2.91)),
            listOf(W("hi", 0.18, 0.48), W("reissue", 0.48, 1.05), W("i", 1.20, 1.41), W("am", 1.41, 1.50), W("going", 1.53, 1.86),
                W("to", 1.86, 1.95), W("the", 1.95, 2.07), W("market", 2.07, 2.52), W("now", 2.52, 2.94))))
        // "I told her that IRA is my assistant." (IRA in the middle)
        assertNull(WakeListener.decide(
            listOf(W("[unk]", 0.00, 0.12), W("ira", 1.38, 1.77), W("[unk]", 2.40, 2.94)),
            listOf(W("i", 0.15, 0.36), W("told", 0.36, 0.75), W("her", 0.75, 1.02), W("that", 1.02, 1.35), W("iran", 1.38, 1.80),
                W("is", 1.86, 2.07), W("my", 2.07, 2.37), W("assistant", 2.37, 3.12))))
        // "Hira is coming home tomorrow evening."
        assertNull(WakeListener.decide(
            listOf(W("hi", 0.15, 0.35), W("ira", 0.35, 0.57), W("[unk]", 0.78, 1.05), W("hey", 1.08, 1.29), W("[unk]", 1.53, 2.10), W("hi", 2.16, 2.40)),
            listOf(W("he", 0.15, 0.36), W("is", 0.60, 0.75), W("coming", 0.75, 1.08), W("home", 1.08, 1.35), W("tomorrow", 1.38, 1.86), W("evening", 1.86, 2.40))))
        assertNull(WakeListener.decide(listOf(W("[unk]", 0.0, 1.0)), listOf(W("your", 0.1, 0.3), W("baby", 0.3, 0.7))))
    }
}
