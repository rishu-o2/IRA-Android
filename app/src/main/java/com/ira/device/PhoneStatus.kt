package com.ira.device

/** The phone's status in spoken sentences ("IRA, status report"): the verdict first, then the numbers. */
object PhoneStatus {
    data class Stats(val battery: Int?, val plugged: Boolean, val temperatureC: Int, val freeGb: Double, val totalGb: Double,
                     val memoryUsedPercent: Int?, val network: String?, val brainConnected: Boolean)

    fun report(s: Stats): String {
        val problems = mutableListOf<String>()
        if (s.battery != null && !s.plugged && s.battery <= 20) problems += "the battery is at ${s.battery} percent and not charging"
        if (s.temperatureC >= 45) problems += "the battery is hot, ${s.temperatureC} degrees"
        if (s.totalGb > 0 && s.freeGb / s.totalGb < 0.10) problems += "storage is nearly full, ${"%.0f".format(s.freeGb)} gigabytes left"
        if (s.memoryUsedPercent != null && s.memoryUsedPercent >= 90) problems += "memory is ${s.memoryUsedPercent} percent full"
        if (s.network == null) problems += "there is no internet connection"
        if (!s.brainConnected) problems += "I'm not connected to my brain"
        val lines = mutableListOf(if (problems.isEmpty()) "Phone systems normal, boss." else "Attention needed: ${problems.joinToString("; ")}.")
        if (s.battery != null) lines += "Battery ${s.battery} percent, ${if (s.plugged) "charging" else "on battery"}."
        lines += "Storage ${"%.0f".format(s.freeGb)} of ${"%.0f".format(s.totalGb)} gigabytes free."
        if (s.memoryUsedPercent != null) lines += "Memory ${s.memoryUsedPercent} percent used."
        if (s.network != null) lines += "Online over ${s.network}."
        return lines.joinToString(" ")
    }
}
