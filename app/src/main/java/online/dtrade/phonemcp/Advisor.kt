package online.dtrade.phonemcp

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Recommended improvements for a finished run, worked out from its log and statistics
 * and compared with earlier runs of the same task. Most important first.
 */
object Advisor {

    private fun dur(ms: Long) = RunStats.dur(ms)
    private fun pct(d: Double) = String.format(Locale.US, "%.0f%%", d * 100)
    private val tf = SimpleDateFormat("HH:mm", Locale.US)

    private fun near(a: JSONObject, b: JSONObject): Boolean {
        val pa = a.optJSONObject("args") ?: return false
        val pb = b.optJSONObject("args") ?: return false
        return abs(pa.optDouble("x", -1000.0) - pb.optDouble("x", 1000.0)) <= 12 &&
            abs(pa.optDouble("y", -1000.0) - pb.optDouble("y", 1000.0)) <= 12
    }

    fun recommend(stats: JSONObject, entries: List<JSONObject>, previous: List<JSONObject>, updateNote: String?): List<String> {
        val recs = ArrayList<Pair<Int, String>>() // priority (lower = more important), text
        val actions = entries.filter { it.optString("kind") == "action" }
        val nActions = actions.size
        val outcome = stats.optString("outcome")
        val duration = stats.optLong("duration_ms")

        // How the run ended
        when (outcome) {
            "stopped by owner" -> {
                val stopAt = entries.lastOrNull { it.optString("kind") == "stop" && it.optString("tool") == "stopped" }
                recs += 0 to "You stopped this run" + (stopAt?.let { " at ${tf.format(Date(it.optLong("t")))}" } ?: "") +
                    " after $nActions actions. Check its last steps in the log and add what went wrong to the task's instructions."
            }
            "ended without summary" -> recs += 1 to "The run ended without a summary, so the report may be missing. " +
                "Make sure the task always ends with log_note kind=summary, even when something fails."
        }
        val refusals = stats.optInt("stop_refusals")
        if (refusals > 1) recs += 1 to "Claude made $refusals phone calls after you pressed Stop. It should stop at the first STOPPED answer."

        // Accessibility / connection problems
        val accOff = actions.count { it.optString("text").contains("Accessibility service is off") }
        if (accOff > 0) recs += 0 to "Control permission was off for $accOff actions. Turn on Phone MCP control, set battery to Unrestricted " +
            "and allow Autostart in HyperOS so it is not switched off in the background."

        // Errors
        val errRate = stats.optDouble("error_rate")
        val errors = stats.optInt("action_errors") - refusals
        if (errors >= 3 && errRate >= 0.05) {
            val worst = actions.filter { it.optBoolean("error") && !it.optString("text").startsWith("STOPPED") }
                .groupingBy { it.optString("tool") }.eachCount().maxByOrNull { it.value }
            recs += 1 to "$errors of $nActions actions failed (${pct(errRate)})" +
                (worst?.let { ", most of them ${it.key} (${it.value})" } ?: "") + ". Open the Errors filter of this run to see why."
        }

        // Cancelled gestures
        val cancelled = actions.count { it.optString("text").contains("cancelled", ignoreCase = true) }
        if (cancelled >= 2) recs += 2 to "$cancelled taps or swipes were cancelled by the system. The screen was probably changing: " +
            "wait for it to settle before acting, and keep gestures away from the screen edges."

        // Same spot tapped again and again
        var bestRun = 0; var bestAt = ""; var run = 1
        for (i in 1 until actions.size) {
            val a = actions[i]; val b = actions[i - 1]
            val same = a.optString("tool") == "tap" && b.optString("tool") == "tap" && near(a, b)
            if (same) {
                run++
                if (run > bestRun) {
                    bestRun = run
                    val args = a.optJSONObject("args")
                    bestAt = "(${args?.optInt("x")}, ${args?.optInt("y")}) around step #${a.optInt("n")}"
                }
            } else run = 1
        }
        if (bestRun >= 5) recs += 2 to "The same spot $bestAt was tapped $bestRun times in a row. If that was not a deliberate repeat " +
            "(like spinning a wheel), the screen was stuck: check the screenshot and use another way to close it."

        // Back presses
        val backs = actions.count { it.optString("tool") == "press_key" && it.optJSONObject("args")?.optString("key") == "back" }
        if (backs >= 8) recs += 3 to "Back was pressed $backs times. In games Back can open an exit dialog: prefer each popup's own X or close button."

        // Waiting and pauses
        val waitMs = stats.optLong("wait_ms")
        if (duration > 5 * 60_000 && waitMs > duration * 0.4) recs += 3 to "${dur(waitMs)} of ${dur(duration)} was spent in wait calls " +
            "(${pct(waitMs.toDouble() / duration)}). Shorter waits followed by a screenshot would finish sooner."
        val gap = stats.optLong("longest_gap_ms")
        if (gap > 5 * 60_000) recs += 2 to "There was a pause of ${dur(gap)} between two steps. The phone may have slept, " +
            "lost its connection, or Claude was waiting for something."

        // Screenshot load
        val shots = stats.optInt("screenshots")
        if (nActions >= 40 && shots > nActions * 0.9) recs += 4 to "$shots screenshots for $nActions actions. Batching sure taps " +
            "without screenshot_after (and checking once at the end) would make runs faster."

        // Compared with earlier runs of the same task
        val prev = previous.filter { it.optString("outcome") == "completed" }.take(10)
        if (prev.size >= 2 && outcome == "completed") {
            val avgDur = prev.sumOf { it.optLong("duration_ms") } / prev.size
            val avgErr = prev.sumOf { it.optDouble("error_rate") } / prev.size
            if (avgDur > 0 && duration > avgDur * 1.5) recs += 2 to "This run took ${dur(duration)}, ${String.format(Locale.US, "%.1f", duration.toDouble() / avgDur)}x " +
                "the usual ${dur(avgDur)} for this task. Look for the step that took longest."
            else if (avgDur > 0 && duration < avgDur * 0.6) recs += 5 to "This run took ${dur(duration)}, much less than the usual ${dur(avgDur)}. " +
                "Check that nothing on the list was skipped."
            if (errRate > avgErr + 0.08 && errors >= 3) recs += 2 to "Errors were higher than usual for this task " +
                "(${pct(errRate)} against ${pct(avgErr)})."
        }

        // Claude's own notes
        entries.filter { it.optString("kind") == "issue" }.takeLast(4).forEach {
            recs += 2 to "Fix: " + it.optString("text").take(220)
        }
        entries.filter { it.optString("kind") == "improvement" }.takeLast(4).forEach {
            recs += 3 to "Next time: " + it.optString("text").take(220)
        }

        if (updateNote != null) recs += 4 to updateNote

        if (recs.isEmpty()) recs += 9 to "No problems found: ${nActions} actions, ${errors.coerceAtLeast(0)} errors in ${dur(duration)}."
        return recs.sortedBy { it.first }.map { it.second }.distinct().take(10)
    }
}
