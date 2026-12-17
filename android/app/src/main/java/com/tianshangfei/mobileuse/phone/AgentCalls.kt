package com.tianshangfei.mobileuse.phone

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import com.tianshangfei.mobileuse.MobileUseForegroundService
import com.tianshangfei.mobileuse.background.BackgroundHelperHub
import com.tianshangfei.mobileuse.core.ActionType
import com.tianshangfei.mobileuse.core.CallPolicy
import com.tianshangfei.mobileuse.core.TaskOwner
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Android delivers companion callbacks on main. We never answer, adopt, or end an unrelated call. */
class AgentInCallService : InCallService() {
    private val changes = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = AgentCalls.observe(this@AgentInCallService, call)
        override fun onDetailsChanged(call: Call, details: Call.Details) = AgentCalls.observe(this@AgentInCallService, call)
    }
    override fun onCallAdded(call: Call) {
        call.registerCallback(changes)
        AgentCalls.observe(this, call)
    }
    override fun onCallRemoved(call: Call) {
        call.unregisterCallback(changes)
        AgentCalls.removed(call)
    }
    override fun onDestroy() {
        AgentCalls.detached(this)
        super.onDestroy()
    }
}

/** Main-thread serialized SIM lease. History is local and separate from task results. */
internal object AgentCalls {
    private const val TAG = "com.tianshangfei.mobileuse.CALL_ID"
    private val main = Handler(Looper.getMainLooper())
    private var current: Job? = null
    private val results = LinkedHashMap<TaskOwner, JSONObject>()
    private fun now() = SystemClock.elapsedRealtime()
    private fun fail(code: String) = JSONObject().put("failure", code)

    private class Job(
        val service: MobileUseForegroundService, val owner: TaskOwner, val number: String,
        val goal: String, val firstSentence: String,
        val sim: PhoneAccountHandle, val authorized: () -> Boolean,
        val time: Long, val voiceName: String, val voiceId: String, val settings: SpeechSettings,
    ) {
        val retain = CallHistory.keepText(service)
        val transcript = Transcript()
        val tape = CallTape(CallHistory.keepAudio(service))
        val token = UUID.randomUUID().toString()
        val started = now()
        var connected = 0L
        var state = "dialing"
        var call: Call? = null
        var companion: AgentInCallService? = null
        var voice: VoiceSession? = null
        var requestedMute = false
        var ending = false
        var endCommand = false
        var finalState: String? = null
        var finalReason = ""
        var requestedBy: String? = null
        var voiceFailure: String? = null
        var handingOff = false
        var speech = ""
        var assistant = ""
        val answers = ArrayDeque<String>()

        fun view() = settings.report(JSONObject()).put("voice", voiceName).put("active", current === this).put("state", state)
            .put("answered", connected > 0).put("elapsedSeconds", (now() - started) / 1000)
            .put("remoteSpeech", answers.joinToString("\n").takeLast(1600))
            .put("firstSentenceSent", voice?.firstSentenceSent == true)
            .put("latestSpeech", speech).put("assistant", assistant)
            .put("audioSignal", tape.signal().let { JSONObject().put("caller", it.caller).put("assistant", it.assistant) })
            .put("dialogue", transcript.report()).put("keepText", retain && CallHistory.keepText(service))
    }

    private fun voiceStatus(key: VoiceKey) = key.speech.report(JSONObject())
        .put("defaultVoice", key.defaultVoice).put("ownerConfigured", key.hasOwner)

    fun run(service: MobileUseForegroundService, owner: TaskOwner, action: JSONObject, authorized: () -> Boolean): JSONObject {
        val deadline = now() + 7000
        val request = FutureTask {
            val job = current?.takeIf { it.owner == owner }
            when (action.getString("type")) {
                ActionType.CALL_VOICE -> {
                    val key = VoiceKey(service)
                    val name = action.optString("voice", key.defaultVoice)
                    val binding = action.opt("ownerVoice") as? String
                    when {
                        current != null -> fail("phone_busy")
                        !authorized() || now() > deadline -> fail("call_not_authorized")
                        !AgentAccess.ready(service) -> fail("enable_agent_calls_on_phone")
                        !key.configured -> fail("missing_voice_key")
                        name == "owner" && binding == null && !key.hasOwner -> fail("owner_voice_missing")
                        else -> runCatching {
                            key.select(name, binding, key.speech.overrideWith(action))
                            voiceStatus(key)
                        }.getOrElse { fail("voice_save_failed") }
                    }
                }
                ActionType.CALL_STATUS -> (job?.view() ?: results[owner] ?: JSONObject()
                    .put("active", false).put("state", "unknown").put("enabled", AgentAccess.ready(service))
                    .put("keepText", CallHistory.keepText(service))
                    .put("keyConfigured", VoiceKey(service).configured)
                    .put("helperReady", BackgroundHelperHub.get(service).ready))
                    .put("directSpeech", true)
                    .put("recordAudio", CallHistory.keepAudio(service))
                    .put("voiceSettings", voiceStatus(VoiceKey(service)))
                ActionType.CALL_END -> if (job == null) results[owner] ?: fail("no_owned_call")
                    else {
                        job.endCommand = true
                        job.ending = true
                        if (job.call != null) finish(job, "ended_by_agent", true) else job.state = "cancelling"
                        results[owner] ?: job.view()
                    }
                ActionType.CALL_DIAL -> when {
                    job != null -> job.view().put("duplicate", true)
                    current != null -> fail("phone_busy")
                    !authorized() || now() > deadline -> fail("call_not_authorized")
                    else -> start(service, owner, action, authorized, deadline)
                }
                else -> fail("unknown_action")
            }
        }
        main.post(request)
        return try { request.get(9, TimeUnit.SECONDS) } catch (_: Exception) {
            request.cancel(false)
            fail("call_state_uncertain")
        }
    }

    private fun start(s: MobileUseForegroundService, owner: TaskOwner, action: JSONObject,
                      authorized: () -> Boolean, deadline: Long): JSONObject {
        if (!AgentAccess.ready(s)) return fail("enable_agent_calls_on_phone")
        if (!BackgroundHelperHub.get(s).ready) return fail("helper_unavailable")
        if (!CallPolicy.valid(action)) return fail("invalid_call")
        val voices = VoiceKey(s)
        val name = action.optString("voice", voices.defaultVoice)
        val voiceId = runCatching { voices.resolve(name) }.getOrNull() ?: return fail("owner_voice_missing")
        val number = action.getString("number")
        val tel = s.getSystemService(TelecomManager::class.java) ?: return fail("no_telecom")
        val sim = tel.getDefaultOutgoingPhoneAccount("tel") ?: return fail("choose_default_sim")
        // Pin roaming and network checks to the outgoing SIM, not the default data SIM.
        val radio = s.getSystemService(TelephonyManager::class.java)?.createForPhoneAccountHandle(sim)
            ?: return fail("no_default_sim")
        if (radio.isEmergencyNumber(number) || radio.isNetworkRoaming ||
            !radio.networkCountryIso.equals("cn", true)) return fail("unsupported_number_or_network")
        // Telecom itself arbitrates SIM calls. The separate outgoing permission probe
        // is restricted to the ConnectionService that owns the phone account.
        if (tel.isInCall) return fail("phone_busy")
        if (!runCatching { DuplexProtocol.validKey(VoiceKey(s).read()) }.getOrDefault(false))
            return fail("missing_voice_key")
        val ledger = s.getSharedPreferences("outgoing_ids", Context.MODE_PRIVATE)
        val id = owner.clientId + ":" + owner.taskKey
        val wall = System.currentTimeMillis()
        val recent = ledger.all.filterValues { it is Long && wall - it < 86400000L }
        if (id in recent) return fail("already_dialed")
        if (recent.size >= 100 || recent.values.any { wall - (it as Long) < 15000 }) return fail("dial_rate_limit")
        val job = Job(s, owner, number, action.getString("goal"), action.getString("firstSentence").trim(),
            sim, authorized, wall, name, voiceId, voices.speech.overrideWith(action))
        val extras = Bundle().apply {
            putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, sim)
            putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, Bundle().apply { putString(TAG, job.token) })
        }
        val edit = ledger.edit()
        (ledger.all.keys - recent.keys).forEach { edit.remove(it) }
        if (now() > deadline || !authorized() || !edit.putLong(id, wall).commit()) return fail("call_not_authorized")
        current = job
        try {
            tel.placeCall(Uri.fromParts("tel", number, null), extras)
        } catch (_: Exception) {
            finish(job, "dial_uncertain", false)
            return fail("dial_uncertain")
        }
        main.postDelayed({ watch(job) }, 250)
        return job.view()
    }

    private fun matches(j: Job, c: Call): Boolean {
        val d = c.details ?: return false
        val extras = d.intentExtras
        val token = extras?.getString(TAG) ?: extras?.getBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS)?.getString(TAG)
        return d.handle?.scheme == "tel" &&
            !d.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL) &&
            !d.hasProperty(Call.Details.PROPERTY_CONFERENCE) && c.parent == null &&
            CallPolicy.correlated(j.token, token, d.accountHandle == j.sim, j.number, d.handle?.schemeSpecificPart,
                d.callDirection == Call.Details.DIRECTION_OUTGOING, d.gatewayInfo != null)
    }

    fun observe(service: AgentInCallService, call: Call) {
        val j = current ?: return
        runCatching {
            if (j.call === call && terminal(j, call)) return
            if (j.finalState != null) return
            if (!matches(j, call)) {
                if (j.call === call) finish(j, "call_changed", false)
                return
            }
            if (j.call != null && j.call !== call) return
            j.call = call
            j.companion = service
            advance(j, call, service)
        }.onFailure { finish(j, "telecom_error", true) }
    }

    private fun advance(j: Job, call: Call, service: AgentInCallService) {
        if (terminal(j, call) || j.handingOff || j.voiceFailure != null) return
        val state = call.details.state
        val active = state == Call.STATE_ACTIVE
        if (active && j.connected == 0L) j.connected = now()
        val muted = service.getSystemService(AudioManager::class.java)?.isMicrophoneMute == true
        val single = service.calls.filter { it.details.state != Call.STATE_DISCONNECTED }.singleOrNull() === call
        val allowed = !j.ending && j.authorized() && AgentAccess.ready(j.service)
        when (CallPolicy.decide(allowed, single, active, j.connected != 0L, muted, j.voice != null,
            j.requestedMute, now() - j.connected)) {
            CallPolicy.Decision.END -> return finish(j, when {
                j.endCommand -> "ended_by_agent"
                !allowed -> "cancelled"
                !single -> "multiple_calls"
                !active -> "call_interrupted"
                else -> "mute_failed"
            }, true)
            CallPolicy.Decision.RELEASE -> return handOff(j)
            CallPolicy.Decision.MUTE -> {
                j.requestedMute = true
                j.state = "muting"
                service.setMuted(true)
                return
            }
            CallPolicy.Decision.RUN, CallPolicy.Decision.WAIT -> return
            CallPolicy.Decision.CONNECT -> Unit
        }
        val helper = BackgroundHelperHub.get(service).shellOrNull() ?: return finish(j, "helper_lost", true)
        val key = VoiceKey(service).read()
        j.state = "connecting_voice"
        val session = VoiceSession(LocalCallRoute(helper), j.goal, {
            main.post { if (current === j && j.finalState == null && !j.handingOff) j.state = "talking" }
        }, { reason ->
            main.post {
                if (current !== j || j.finalState != null || j.handingOff) return@post
                // Audio shutdown can precede Telecom's disconnect callback. Stop streaming
                // immediately, then let the final call state win before requesting a hangup.
                j.voiceFailure = reason
                j.state = "voice_stopping"
                main.postDelayed({
                    if (current !== j || j.finalState != null || j.handingOff || terminal(j, call)) return@postDelayed
                    val stillMuted = runCatching { service.getSystemService(AudioManager::class.java)?.isMicrophoneMute }.getOrNull()
                    if (stillMuted == false || j.voice?.audioIssue == AudioIssue.UNMUTED) handOff(j)
                    else finish(j, "voice_stopped", true, reason)
                }, 500)
            }
        }, captions = { caller, answer ->
            main.post { if (current === j) { j.speech = caller; j.assistant = answer } }
        }, remote = true, firstSentence = j.firstSentence,
            voice = j.voiceId, speech = j.settings, transcript = j.transcript, retain = j.retain, tape = j.tape, recognized = { line ->
            main.post {
                if (current === j) {
                    if (j.answers.size == 12) j.answers.removeFirst()
                    j.answers.addLast(line)
                }
            }
        })
        j.voice = session
        session.start(key)
    }

    private fun watch(j: Job) {
        if (current !== j || j.finalState != null) return
        runCatching {
            val c = j.call
            val elapsed = now() - j.started
            when {
                c == null && elapsed > 12000 -> finish(j, "unverified_call_check_system_dialer", false)
                c == null -> if (!j.authorized()) j.ending = true
                terminal(j, c) -> return
                !matches(j, c) -> finish(j, "call_changed", false)
                j.connected == 0L && elapsed > 45000 -> finish(j, "no_answer", true)
                j.connected > 0 && now() - j.connected >= 300000 -> finish(j, "time_limit", true)
                else -> advance(j, c, checkNotNull(j.companion))
            }
        }.onFailure { finish(j, "telecom_error", true) }
        if (current === j) main.postDelayed({ watch(j) }, 250)
    }

    private fun naturalState(j: Job) = if (j.connected > 0) "ended" else "not_connected"

    private fun handOff(j: Job) {
        if (j.handingOff || j.finalState != null) return
        j.handingOff = true
        j.voice?.stop()
        j.state = "user_takeover"
        // Mute may also clear as a call ends. Never disconnect once control is released.
        main.postDelayed({
            if (current === j && j.finalState == null && j.call?.let { terminal(j, it) } != true)
                complete(j, "user_takeover", "")
        }, 600)
    }

    private fun terminal(j: Job, call: Call): Boolean {
        when (call.details.state) {
            Call.STATE_DISCONNECTED -> complete(j, j.finalState ?: naturalState(j), j.finalReason)
            Call.STATE_DISCONNECTING -> if (j.finalState == null) waitForDisconnect(j, naturalState(j), "")
            else -> return false
        }
        return true
    }

    private fun waitForDisconnect(j: Job, state: String, reason: String) {
        j.state = "disconnecting"
        j.finalState = state
        j.finalReason = reason
        j.voice?.stop()
        main.postDelayed({
            if (current === j) {
                if (j.call?.details?.state == Call.STATE_DISCONNECTED) complete(j, state, reason)
                else complete(j, "disconnect_unconfirmed_check_system_dialer", reason)
            }
        }, 4000)
    }

    fun removed(c: Call) {
        current?.takeIf { it.call === c }?.let { complete(it, it.finalState ?: naturalState(it), it.finalReason) }
    }
    fun detached(s: AgentInCallService) { current?.takeIf { it.companion === s }?.let { complete(it, "service_lost_check_system_dialer", "") } }
    fun cancel(s: MobileUseForegroundService? = null) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { cancel(s) }; return }
        val j = current ?: return
        if (s == null || j.service === s) {
            j.ending = true
            if (j.call != null) finish(j, "cancelled", true)
        }
    }

    private fun finish(j: Job, state: String, disconnect: Boolean, reason: String = "") {
        if (current !== j || j.finalState != null) return
        val call = j.call
        if (call != null && terminal(j, call)) return
        if (j.handingOff) return
        if (disconnect && call != null) {
            waitForDisconnect(j, state, reason)
            runCatching {
                if (matches(j, call)) {
                    call.disconnect()
                    j.requestedBy = if (state == "ended_by_agent") "agent" else "app"
                }
            }
        } else complete(j, state, reason)
    }

    private fun complete(j: Job, state: String, reason: String) {
        if (current !== j) return
        current = null
        j.state = state
        j.voice?.stop()
        // Telecom restores mute on disconnect. Never unmute a replacement or ambiguous call.
        val text = j.transcript.takeIf { j.retain && CallHistory.keepText(j.service) }
        val seconds = if (j.connected == 0L) 0L else (now() - j.connected) / 1000
        val code = j.call?.details?.let { CallEnding.confirmedCode(it.state, it.disconnectCause?.code) }
        val ending = CallEnding(j.connected > 0, code, j.requestedBy)
        val detail = reason.ifBlank { j.voiceFailure ?: j.voice?.audioIssue?.label.orEmpty() }
        val outcome = ending.summary(state, detail)
        CallHistory.add(j.service, CallRecord(j.time, j.number.takeLast(4), text != null,
            seconds, outcome.substringBefore(" · "), text?.snapshot().orEmpty(),
            answeredTime = if (j.connected > 0) j.time + (j.connected - j.started) else 0L), j.tape)
        val report = ending.report(j.view()).put("reason", detail).put("outcome", outcome)
            .put("connectedSeconds", seconds).put("audioIssue", j.voice?.audioIssue?.name)
        results[j.owner] = report
        main.postDelayed({ if (results[j.owner] === report) results.remove(j.owner) }, 600000)
    }
}
