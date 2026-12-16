package com.ira.device

/**
 * The "IRA" wake word for hands-free use, matched on what the phone's speech recognizer wrote.
 * The spellings are the laptop's (backend/ira/ears.py), which were measured on several voices, plus
 * the ones Google's recognizer writes. "era" and "ada" are left out: they start ordinary sentences.
 */
object WakeWord {
    private val spellings = listOf("ira", "iraa", "irah", "eira", "eyra", "ayra", "aira", "aera", "eera", "i ra", "i\\.r\\.a", "hira",
        "eda", "ida", "iia", "i\\.i\\.a", "irra", "ayira", "ayeera",
        // what Google's on-device recognizer (en-IN) wrote for "IRA" on the owner's phone
        "aloe ?vera", "alvira", "elvira", "ayera", "aayra", "iyra", "eyera", "hey ?ra")
    private const val GREETING = "(?:hey|hi|hello|he|ok|okay|oye|o|hai)"
    private val wake = Regex("^\\W*(?:$GREETING\\W+)?(?:${spellings.joinToString("|")})\\b\\W*", RegexOption.IGNORE_CASE)
    private val stop = Regex("^\\W*(stop|wait|enough|quiet|shut up|cancel|ruko|ruk jao|bas|chup|that's all|never ?mind)\\b\\W*$", RegexOption.IGNORE_CASE)

    /** The command after the wake word ("" for the wake word alone), or null when it wasn't said. */
    fun command(heard: String): String? {
        val match = wake.find(heard) ?: return null
        return heard.substring(match.range.last + 1).trim()
    }

    private val yes = Regex("^\\W*(yes|yeah|yep|yup|sure|ok|okay|go ahead|do it|send it|send|confirm|confirmed|haan|han|haa|ha|ji|haan ji|ji haan|theek hai|kar do|bhej do|yes please|please do)\\W*(please|ira|sir|ji)?\\W*$", RegexOption.IGNORE_CASE)
    private val no = Regex("^\\W*(no|nope|nah|don't|do not|cancel|stop|wait|nahi|nahin|mat|mat karo|rehne do|leave it|never ?mind)\\b.*$", RegexOption.IGNORE_CASE)

    /** A spoken yes to "Send ... ?" (English or Hindi), as on the laptop. */
    fun isYes(heard: String): Boolean = yes.matches(heard.trim())
    /** A spoken no. */
    fun isNo(heard: String): Boolean = no.matches(heard.trim())

    /** "Stop", "wait", "bas"...: cut IRA off instead of asking anything. */
    fun isStop(heard: String): Boolean = stop.matches(heard.trim())

    /**
     * How long after IRA answers (or says "Yes?") the owner can keep talking without the wake word.
     * 5 s, shorter than the laptop's 8: the phone's listener picked up background talk as follow-ups.
     */
    const val FOLLOW_UP_MS = 5_000L
}
