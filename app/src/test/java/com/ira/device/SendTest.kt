package com.ira.device

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SendTest {
    private val send = DeviceAction("phone", "send_whatsapp", JSONObject("""{"to":"Sonia","message":"On my way"}"""), false)

    @Test fun sendingAlwaysNeedsAYesFirst() {
        assertTrue(CapabilityPolicy.requiresConfirmation(send))
        assertEquals("Send \"On my way\" to Sonia on WhatsApp?", CapabilityPolicy.confirmationPhrase(send))
        assertTrue(!CapabilityPolicy.requiresConfirmation(DeviceAction("phone", "compose_whatsapp", JSONObject(), false)))
    }

    @Test fun sendArgumentsAreChecked() {
        CapabilityPolicy.validate("send_whatsapp", send.args)
        CapabilityPolicy.validate("send_whatsapp", JSONObject("""{"to":"+91 98765 43210","message":"hi"}"""))
        CapabilityPolicy.validate("send_whatsapp", JSONObject("""{"to":"me","message":"hi"}"""))
        CapabilityPolicy.validate("compose_whatsapp", JSONObject("""{"number":"Sonia","message":"hi"}"""))
        assertThrows(Exception::class.java) { CapabilityPolicy.validate("send_whatsapp", JSONObject("""{"number":"Sonia","message":"hi"}""")) }
        assertThrows(Exception::class.java) { CapabilityPolicy.validate("send_whatsapp", JSONObject("""{"to":"<script>","message":"hi"}""")) }
    }

    @Test fun spokenYesAndNo() {
        for (yes in listOf("yes", "Yes please", "haan", "send it", "bhej do", "okay IRA")) assertTrue(yes, WakeWord.isYes(yes))
        for (no in listOf("no", "nahi", "cancel", "don't send it", "wait")) assertTrue(no, WakeWord.isNo(no))
        for (other in listOf("yes and also call mom", "what's the time")) assertFalse(other, WakeWord.isYes(other))
    }

    @Test fun sendIsPressedOnlyForTheApprovedText() {
        assertTrue(WhatsAppSender.sameText("On my way ", "On my  way"))
        assertFalse(WhatsAppSender.sameText("On my way, love", "On my way"))
        assertFalse(WhatsAppSender.sameText("", "On my way"))
    }

    @Test fun sendingToYourselfIsSaidPlainly() {
        assertEquals("Send \"hi\" to yourself on WhatsApp?", CapabilityPolicy.confirmationPhrase(DeviceAction("phone", "send_whatsapp", JSONObject("""{"to":"myself","message":"hi"}"""), false)))
    }

    @Test fun contactsAreFoundByNameAndNumbersGetTheCountryCode() {
        val people = listOf("Sonia Sharma" to "98765 43210", "Soniya Gupta" to "+91 91234 56789", "Mom" to "099999 11111")
        assertEquals("98765 43210", Contacts.best("sonia", people))
        assertEquals("+91 91234 56789", Contacts.best("Soniya", people))
        assertEquals("099999 11111", Contacts.best("mom", people))
        assertEquals(null, Contacts.best("Rahul", people))
        assertEquals("919876543210", Contacts.withCountryCode("9876543210", "91"))
        assertEquals("919876543210", Contacts.withCountryCode("09876543210", "91"))
        assertEquals("919123456789", Contacts.withCountryCode("+919123456789", "91"))
        assertTrue(Contacts.isMe("Myself") && Contacts.isNumber("+91 98765 43210") && !Contacts.isNumber("Sonia"))
    }

    @Test fun everyDescriptionFitsWhatTheBrainKeeps() {
        for (spec in CapabilityPolicy.specs(CapabilityPolicy.names, setOf("com.example"))) assertTrue("${spec.name}: ${spec.description.length}", spec.description.length <= 200)
    }

    @Test fun callsAreConfirmedFirst() {
        val call = DeviceAction("phone", "call_contact", JSONObject("""{"to":"Jaan"}"""), false)
        val wa = DeviceAction("phone", "whatsapp_call", JSONObject("""{"to":"Soniya"}"""), false)
        assertTrue(CapabilityPolicy.requiresConfirmation(call) && CapabilityPolicy.requiresConfirmation(wa))
        assertEquals("Call Jaan?", CapabilityPolicy.confirmationPhrase(call))
        assertEquals("WhatsApp call Soniya?", CapabilityPolicy.confirmationPhrase(wa))
        CapabilityPolicy.validate("call_contact", call.args)
        assertThrows(Exception::class.java) { CapabilityPolicy.validate("call_contact", JSONObject("""{"to":"Jaan","video":true}""")) }
    }
}
