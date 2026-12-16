package com.ira.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Turns who the owner named ("Sonia", "me", "+91 98765 43210") into a phone number, on the phone.
 * The brain never has the owner's contacts: it passes the name and the phone looks it up here.
 */
object Contacts {
    private val phoneNumber = Regex("\\+?[0-9][0-9 ()-]{2,19}")
    private val myself = setOf("me", "myself", "my number", "mine", "self", "my own number", "to me")

    fun permitted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** True when [who] is already a number (no lookup needed). */
    fun isNumber(who: String): Boolean = who.trim().matches(phoneNumber)

    /** True when [who] means the owner. */
    fun isMe(who: String): Boolean = who.trim().lowercase(Locale.ROOT) in myself

    /** Digits for WhatsApp (country code, no "+"), or null if [who] can't be found. */
    fun resolve(context: Context, who: String): String? {
        val raw = when {
            isNumber(who) -> who
            !permitted(context) -> return null
            isMe(who) -> ownNumber(context)
            else -> byName(context, who)
        } ?: return null
        return withCountryCode(raw.filter { it.isDigit() || it == '+' }, countryCode(context))
    }

    /** Why [who] couldn't be found, said out loud. */
    fun problem(context: Context, who: String): String = when {
        !permitted(context) -> "Allow IRA to read your contacts (in IRA's settings) so I can find ${if (isMe(who)) "your number" else "$who's number"}."
        isMe(who) -> "I couldn't find your own number. Save it in your contacts under your name, or add a \"Me\" card."
        else -> "I couldn't find $who in your contacts."
    }

    /** 98765 43210 -> 919876543210 (the phone's country); +91 98765 43210 -> 919876543210. */
    fun withCountryCode(number: String, country: String): String {
        if (number.startsWith("+")) return number.drop(1)
        val digits = number.trimStart('0')
        return if (digits.length == 10 && country.isNotEmpty()) country + digits else digits
    }

    /** The best match by name: exact, then starting with it, then containing it. */
    fun best(wanted: String, people: List<Pair<String, String>>): String? {
        val w = wanted.trim().lowercase(Locale.ROOT)
        if (w.isEmpty()) return null
        fun name(p: Pair<String, String>) = p.first.lowercase(Locale.ROOT)
        return (people.firstOrNull { name(it) == w }
            ?: people.filter { name(it).startsWith(w) || name(it).split(" ").firstOrNull() == w }.minByOrNull { it.first.length }
            ?: people.filter { name(it).contains(w) }.minByOrNull { it.first.length })?.second
    }

    private fun byName(context: Context, name: String): String? {
        val people = mutableListOf<Pair<String, String>>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%${name.trim()}%"), null,
        )?.use { cursor ->
            while (cursor.moveToNext()) people += (cursor.getString(0) ?: "") to (cursor.getString(1) ?: "")
        }
        return best(name, people.filter { it.second.isNotBlank() })
    }

    /** The owner's "Me" card in Contacts, if they have one. */
    private fun ownNumber(context: Context): String? = runCatching {
        context.contentResolver.query(
            android.net.Uri.withAppendedPath(ContactsContract.Profile.CONTENT_URI, ContactsContract.Contacts.Data.CONTENT_DIRECTORY),
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER), "${ContactsContract.Data.MIMETYPE} = ?",
            arrayOf(ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE), null,
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()

    private fun countryCode(context: Context): String {
        val iso = runCatching { context.getSystemService(TelephonyManager::class.java)?.simCountryIso }.getOrNull()?.lowercase(Locale.ROOT)
        return mapOf("in" to "91", "us" to "1", "ca" to "1", "gb" to "44", "ae" to "971", "au" to "61", "np" to "977",
            "pk" to "92", "bd" to "880", "sg" to "65", "de" to "49", "fr" to "33").getOrElse(iso ?: "in") { "91" }
    }
}
