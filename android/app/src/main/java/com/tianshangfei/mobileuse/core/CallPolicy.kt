package com.tianshangfei.mobileuse.core

import org.json.JSONObject

internal object CallPolicy {
    private val ordinary = Regex("(?:1[3-9][0-9]{9}|0(?:10|2[0-57-9]|[3-9][0-9]{2})[2-8][0-9]{6,7})")

    private val ownerId = Regex("S_[a-zA-Z0-9_-]{4,96}")

    fun validVoice(action: JSONObject): Boolean {
        val setting = action.optString("type") == ActionType.CALL_VOICE
        if (setting && (action.opt("userDirected") != true || action.has("number") || action.has("goal"))) return false
        if (action.has("ownerVoice") && (!setting || action.opt("voice") != "owner" ||
                !ownerId.matches(action.opt("ownerVoice") as? String ?: return false))) return false
        val tuning = action.has("speedPct") || action.has("volumePct")
        if (tuning && !setting && action.optString("type") != ActionType.CALL_DIAL) return false
        for (field in listOf("speedPct", "volumePct")) {
            if (action.has(field) && (action.opt(field) as? Int ?: return false) !in 50..200) return false
        }
        if (!action.has("voice")) return !setting || tuning
        return (setting || action.optString("type") == ActionType.CALL_DIAL) &&
            (action.opt("voice") == "owner" || action.opt("voice") == "vivi")
    }

    fun valid(action: JSONObject): Boolean {
        val number = action.opt("number") as? String ?: return false
        val goal = action.opt("goal") as? String ?: return false
        val sentence = action.opt("firstSentence") as? String ?: return false
        if (sentence.isBlank() || sentence.length > 120 || sentence.any { it.isISOControl() }) return false
        return action.opt("userDirected") == true && ordinary.matches(number) && !number.startsWith("168") && !number.startsWith("179") &&
            goal.isNotBlank() && goal.length <= 500
    }

    fun matches(expected: String, actual: String?, outgoing: Boolean, redirected: Boolean): Boolean =
        outgoing && !redirected && actual != null && ordinary.matches(expected) &&
            actual.removePrefix("+86").replace(Regex("[ ()-]"), "") == expected

    enum class Decision { END, RELEASE, MUTE, WAIT, CONNECT, RUN }

    fun decide(authorized: Boolean, single: Boolean, active: Boolean, answered: Boolean,
               muted: Boolean, voiceStarted: Boolean, muteRequested: Boolean, waitMs: Long): Decision = when {
        !authorized || !single -> Decision.END
        !active && answered -> Decision.END
        !active -> Decision.WAIT
        voiceStarted && !muted -> Decision.RELEASE
        voiceStarted -> Decision.RUN
        muted -> Decision.CONNECT
        waitMs > 2500 -> Decision.END
        muteRequested -> Decision.WAIT
        else -> Decision.MUTE
    }

    fun correlated(expectedToken: String, token: String?, sameSim: Boolean, expected: String,
                   actual: String?, outgoing: Boolean, redirected: Boolean): Boolean =
        expectedToken.isNotBlank() && token == expectedToken && sameSim && matches(expected, actual, outgoing, redirected)
}
