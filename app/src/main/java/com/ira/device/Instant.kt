package com.ira.device

import org.json.JSONObject
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Instant commands: simple requests answered on the phone without asking the brain, like the
 * laptop's instant path (adapted from OpenUltron). Each pattern must match the whole request, so
 * anything compound still goes to IRA-OS. Actions go through the same checks as the brain's.
 */
object Instant {
    data class Result(val reply: String, val action: DeviceAction? = null)

    private val leading = Regex("^\\W*(?:(?:hey|hi|hello|ok|okay|ira|please|can you|could you|would you|will you|just|now)\\b\\W*)+", RegexOption.IGNORE_CASE)
    private val trailing = Regex("(?:\\W*\\b(?:please|now|for me|ira|thanks|thank you)\\b)+\\W*$", RegexOption.IGNORE_CASE)

    fun clean(text: String): String = trailing.replace(leading.replace(text.trim().replace(Regex("\\s+"), " "), ""), "")
        .trim(' ', '.', '!', '?', ',').lowercase(Locale.ROOT)

    fun spokenDuration(seconds: Int): String {
        val h = seconds / 3600; val m = seconds % 3600 / 60; val s = seconds % 60
        val parts = listOfNotNull(h.takeIf { it > 0 }?.let { "$it hour${if (it == 1) "" else "s"}" },
            m.takeIf { it > 0 }?.let { "$it minute${if (it == 1) "" else "s"}" },
            s.takeIf { it > 0 }?.let { "$it second${if (it == 1) "" else "s"}" })
        return parts.joinToString(" and ").ifEmpty { "0 seconds" }
    }

    private fun action(device: String, capability: String, args: JSONObject) = DeviceAction(device, capability, args, false)

    private val numbers = mapOf("one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8,
        "nine" to 9, "ten" to 10, "fifteen" to 15, "twenty" to 20, "thirty" to 30, "forty" to 40, "forty five" to 45, "sixty" to 60, "a" to 1, "an" to 1)
    private fun number(word: String): Int? = word.toIntOrNull() ?: numbers[word]

    private val time = Regex("(?:what(?:'s| is) the time|what time is it|tell me the time|(?:the )?time|time kya hai|kitne baje hai[n]?|current time)")
    private val date = Regex("(?:what(?:'s| is) (?:the |today's )?date(?: today)?|what day is (?:it|today)|today's date|(?:the )?date|aaj kya date hai)")
    private val battery = Regex("(?:how much |what(?:'s| is) (?:the |my )?)?battery(?: level| status| percentage)?(?: is)?(?: left)?|is (?:the |my )?phone charging")
    private val status = Regex("(?:give me (?:a |the )?|run (?:a |the )?)?(?:full |system |phone )?(?:status|status report|diagnostics?|system check|systems? status)(?: report)?")
    private val readMessages = Regex("(?:read (?:me )?(?:my |the )?(?:new |latest |last |unread )?messages?|(?:any|do i have(?: any)?) (?:new |unread )?messages?|what did (?:he|she|they) say|read (?:it|that) again)")
    private val reply = Regex("^(?:(?:hey |ok |okay )?ira[, ]+)?(?:reply|respond|answer|write back|tell (?:him|her|them))(?: (?:to (?:him|her|them)|back))?(?: (?:saying|with|that))?[,: ]+(.+)$", RegexOption.IGNORE_CASE)
    private val mediaNext = Regex("(?:play (?:the )?)?(?:next|skip)(?: (?:the |this )?(?:song|track|one|video))?|skip (?:it|this)")
    private val mediaPrevious = Regex("(?:play (?:the )?)?(?:previous|last)(?: (?:song|track|one|video))?|go back(?: one)?(?: song| track)?")
    private val mediaPause = Regex("(?:pause|stop)(?: (?:the |this |my )?(?:music|song|track|video|playback))?")
    private val mediaPlay = Regex("(?:resume|continue|play)(?: (?:the |my )?(?:music|song|track|video|playback))?|play (?:some )?music")
    private val look = Regex("what(?:'s| is) (?:this|that)(?: thing)?|what am i (?:looking at|holding)|what do you see|(?:take a )?look at (?:this|that)|" +
        "(?:read|translate|identify|describe) (?:this|that)(?: for me| to me)?|what does (?:this|that|it) say|what (?:colou?r|brand|plant|animal|food) is (?:this|that)")
    private val torch = Regex("(?:turn |switch )?(?:the )?(?:flashlight|torch|flash) (on|off)|turn (on|off) (?:the )?(?:flashlight|torch|flash)")
    private val volume = Regex("(?:set |change |put )?(?:the )?volume (?:to |at )?(\\d{1,3})\\s*(?:%|percent)?")
    private val alarm = Regex("(?:set |make |create )?(?:an |a )?alarm (?:for |at )?(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.)?(?: (?:in the |at |tonight|this )?(morning|evening|night|afternoon))?")
    private val timer = Regex("(?:set |start )?(?:a )?timer (?:for )?(\\d+|[a-z ]+?) (second|seconds|sec|minute|minutes|min|mins|hour|hours)")
    private val open = Regex("(?:open|launch|start)\\s+(.+)")

    /** A reply (and maybe an action) for a simple request, or null to ask the brain. */
    fun match(text: String, device: String, capabilities: List<String>, now: LocalDateTime = LocalDateTime.now()): Result? {
        val command = clean(text)
        if (command.isEmpty()) return null
        fun can(name: String) = name in capabilities
        time.matchEntire(command)?.let { return Result("It's ${now.format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH))}.") }
        date.matchEntire(command)?.let { return Result("Today is ${now.format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", Locale.ENGLISH))}.") }
        if (can("read_messages")) readMessages.matchEntire(command)?.let { return Result("", action(device, "read_messages", JSONObject())) }
        if (can("reply_message")) reply.matchEntire(text.trim().trim('.', '!', '?'))?.let { m ->
            val message = m.groupValues[1].trim()
            if (message.isNotEmpty() && Messages.replyTarget() != null)
                return Result("", action(device, "reply_message", JSONObject().put("message", message.replaceFirstChar { it.uppercase() })))
        }
        if (can("media_control")) {
            val media = when {
                mediaNext.matches(command) -> "next"
                mediaPrevious.matches(command) -> "previous"
                mediaPause.matches(command) -> "pause"
                mediaPlay.matches(command) -> "play"
                else -> null
            }
            if (media != null) return Result("", action(device, "media_control", JSONObject().put("action", media)))
        }
        if (can("look") && look.matches(command)) return Result("", action(device, "look", JSONObject().put("question", command.replaceFirstChar { it.uppercase() } + "?")))
        if (can("status_report")) status.matchEntire(command)?.let { return Result("", action(device, "status_report", JSONObject())) }
        if (can("get_battery")) battery.matchEntire(command)?.let { return Result("", action(device, "get_battery", JSONObject())) }
        if (can("flashlight")) torch.matchEntire(command)?.let { m ->
            val on = (m.groupValues[1].ifEmpty { m.groupValues[2] }) == "on"
            return Result("", action(device, "flashlight", JSONObject().put("on", on)))
        }
        if (can("set_volume")) volume.matchEntire(command)?.let { m ->
            val level = m.groupValues[1].toInt()
            return if (level in 0..100) Result("", action(device, "set_volume", JSONObject().put("level", level))) else null
        }
        if (can("set_alarm")) alarm.matchEntire(command)?.let { m ->
            var hour = m.groupValues[1].toInt()
            val minute = m.groupValues[2].ifEmpty { "0" }.toInt()
            val meridiem = m.groupValues[3].replace(".", "")
            val part = m.groupValues[4]
            if (hour !in 0..23 || minute !in 0..59) return null
            val pm = meridiem == "pm" || (meridiem.isEmpty() && part in setOf("evening", "night", "afternoon"))
            if (pm && hour < 12) hour += 12
            if (meridiem == "am" && hour == 12) hour = 0
            return Result("", action(device, "set_alarm", JSONObject().put("hour", hour).put("minute", minute).put("label", "IRA")))
        }
        if (can("set_timer")) timer.matchEntire(command)?.let { m ->
            val amount = number(m.groupValues[1].trim()) ?: return null
            val unit = m.groupValues[2]
            val seconds = amount * when { unit.startsWith("h") -> 3600; unit.startsWith("m") -> 60; else -> 1 }
            return if (seconds in 1..86400) Result("", action(device, "set_timer", JSONObject().put("seconds", seconds).put("label", "IRA"))) else null
        }
        if (can("open_app_named")) open.matchEntire(command)?.let { m ->
            val name = m.groupValues[1].removePrefix("the ").removeSuffix(" app").trim()
            if (name.isEmpty() || name.split(" ").size > 4 || name.contains(" and ")) return null  // compound: ask the brain
            return Result("", action(device, "open_app_named", JSONObject().put("name", name)))
        }
        return null
    }
}

/** Finding an installed app by the name the owner says. */
object AppNames {
    private fun norm(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")

    /** The best (label, package) for [wanted], or null when nothing is close. */
    fun best(wanted: String, apps: List<Pair<String, String>>): Pair<String, String>? {
        val w = norm(wanted)
        if (w.isEmpty()) return null
        return apps.firstOrNull { norm(it.first) == w }
            ?: apps.filter { norm(it.first).startsWith(w) }.minByOrNull { it.first.length }
            ?: apps.filter { norm(it.first).contains(w) }.minByOrNull { it.first.length }
            ?: apps.filter { w.contains(norm(it.first)) && norm(it.first).length >= 4 }.maxByOrNull { it.first.length }
    }
}
