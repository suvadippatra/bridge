package com.omni.bridge.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional Voice Announcement & Text-to-Speech (TTS) Engine for Bridge:
 *
 * 1. **Caller ID Announcement**:
 *    - Speaks incoming caller identity ("Incoming call from <Caller>" or "Spam warning: Incoming call from <Caller>")
 *      on connected Receiver companion devices when enabled (`announceCallerIdOnReceiver = true`).
 *    - Speaks incoming caller identity on the Host ONLY when a Bluetooth audio accessory (headset/earbuds/neckband)
 *      or wired headset is actively connected (`announceCallerIdOnHostAccessories = true`), so the Host phone's
 *      loudspeaker never blurts out names in a backpack unless an audio accessory is attached.
 *
 * 2. **SMS & Texting Voice Read-Aloud**:
 *    - Auto-speaks newly received SMS messages when `autoReadIncomingSmsAloud = true`.
 *    - Supports manual one-tap "Read message aloud" / "Read conversation aloud" from the SMS chat screen
 *      with instant Stop support.
 */
class VoiceAnnouncementEngine(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var isTtsInitialized = false

    private val pendingUtteranceQueue = ArrayDeque<QueuedUtterance>()
    private val announcedCallIds = ConcurrentHashMap<String, Long>()
    private val announcedCallHasResolvedName = ConcurrentHashMap<String, Boolean>()
    private val announcedSmsKeys = ConcurrentHashMap<String, Long>()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _activeSpeakingMessageId = MutableStateFlow<Long?>(null)
    val activeSpeakingMessageId: StateFlow<Long?> = _activeSpeakingMessageId.asStateFlow()

    private var activeFocusRequest: AudioFocusRequest? = null

    @Volatile
    var testSpeakInterceptor: ((text: String, utteranceId: String) -> Unit)? = null

    @Volatile
    var hostAccessoryConnectedOverrideForTest: Boolean? = null

    private data class QueuedUtterance(
        val text: String,
        val utteranceId: String,
        val flush: Boolean,
        val messageId: Long? = null
    )

    private fun ensureTtsReady() {
        if (tts != null || testSpeakInterceptor != null) return
        synchronized(this) {
            if (tts != null) return
            runCatching {
                tts = TextToSpeech(appContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val engine = tts ?: return@TextToSpeech
                        runCatching {
                            val localeResult = engine.setLanguage(Locale.getDefault())
                            if (localeResult == TextToSpeech.LANG_MISSING_DATA ||
                                localeResult == TextToSpeech.LANG_NOT_SUPPORTED
                            ) {
                                engine.setLanguage(Locale.US)
                            }
                            engine.setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build()
                            )
                            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {
                                    _isSpeaking.value = true
                                }

                                override fun onDone(utteranceId: String?) {
                                    _isSpeaking.value = false
                                    _activeSpeakingMessageId.value = null
                                    abandonTransientAudioFocus()
                                }

                                @Deprecated("Deprecated in Java")
                                override fun onError(utteranceId: String?) {
                                    _isSpeaking.value = false
                                    _activeSpeakingMessageId.value = null
                                    abandonTransientAudioFocus()
                                }

                                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                                    _isSpeaking.value = false
                                    _activeSpeakingMessageId.value = null
                                    abandonTransientAudioFocus()
                                }
                            })
                        }
                        isTtsInitialized = true
                        flushPendingQueue()
                    }
                }
            }
        }
    }

    /**
     * Checks whether the Host device currently has an active Bluetooth audio accessory
     * (A2DP, SCO, BLE Audio, Hearing Aid) or wired headset connected.
     */
    fun isHostAudioAccessoryConnected(extraBondedConnectedCheck: Boolean = false): Boolean {
        hostAccessoryConnectedOverrideForTest?.let { return it }
        if (extraBondedConnectedCheck) return true
        val am = audioManager ?: return false
        return runCatching {
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outputs.any { dev ->
                when (dev.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_HEARING_AID -> true
                    else -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                                dev.type == AudioDeviceInfo.TYPE_BLE_BROADCAST
                        } else {
                            false
                        }
                    }
                }
            } || am.isBluetoothA2dpOn || am.isBluetoothScoOn
        }.getOrDefault(false)
    }

    /**
     * Announces an incoming call on a Receiver device (when [enabledOnReceiver] is true,
     * routing directly to the Receiver's connected earphones/headset when attached)
     * or on the Host's connected audio accessories (when [enabledOnHostAccessories] is true
     * and an audio accessory is actively connected to the Host).
     */
    fun announceIncomingCallIfEligible(
        callId: String,
        callerDisplayName: String,
        phoneNumber: String,
        isSpam: Boolean,
        isReceiverDevice: Boolean,
        enabledOnReceiver: Boolean,
        enabledOnHostAccessories: Boolean,
        isHostAccessoryConnected: Boolean = isHostAudioAccessoryConnected()
    ): Boolean {
        val localAccessoryAttached = isHostAudioAccessoryConnected()
        val shouldAnnounce = if (isReceiverDevice) {
            enabledOnReceiver || localAccessoryAttached
        } else {
            enabledOnHostAccessories && (isHostAccessoryConnected || localAccessoryAttached)
        }
        if (!shouldAnnounce) return false

        val cleanKey = callId.ifBlank { phoneNumber.ifBlank { callerDisplayName } }
        val cleanDisplay = callerDisplayName.trim()
        val hasResolvedName = cleanDisplay.isNotEmpty() &&
            !cleanDisplay.equals("Unknown", ignoreCase = true) &&
            !cleanDisplay.equals("Unknown Caller", ignoreCase = true) &&
            !cleanDisplay.equals(phoneNumber.trim(), ignoreCase = true) &&
            cleanDisplay.any { it.isLetter() }
        val now = System.currentTimeMillis()
        pruneDedupeMaps(now)
        val previousTs = announcedCallIds[cleanKey]
        val previouslyHadName = announcedCallHasResolvedName[cleanKey] == true
        if (previousTs != null && (now - previousTs) < CALL_DEDUPE_WINDOW_MS) {
            if (previouslyHadName || !hasResolvedName) {
                return false
            }
        }
        announcedCallIds[cleanKey] = now
        announcedCallHasResolvedName[cleanKey] = hasResolvedName

        val spokenText = buildCallerAnnouncementSpeech(
            callerDisplayName = callerDisplayName,
            phoneNumber = phoneNumber,
            isSpam = isSpam
        )
        speakNow(
            text = spokenText,
            utteranceId = "caller_id_$cleanKey",
            flush = true
        )
        return true
    }

    /**
     * Auto-reads an incoming SMS or text message aloud when [autoReadEnabled] is true.
     */
    fun announceIncomingSmsIfEligible(
        senderDisplayName: String,
        body: String,
        timestampMs: Long,
        autoReadEnabled: Boolean
    ): Boolean {
        if (!autoReadEnabled) return false
        val cleanBody = body.trim()
        if (cleanBody.isEmpty()) return false

        val now = System.currentTimeMillis()
        pruneDedupeMaps(now)
        val dedupeKey = "${senderDisplayName.trim()}_${timestampMs}_${cleanBody.hashCode()}"
        if (announcedSmsKeys.putIfAbsent(dedupeKey, now) != null) {
            return false
        }

        val spokenText = buildSmsSpeechText(senderDisplayName, cleanBody)
        speakNow(
            text = spokenText,
            utteranceId = "sms_auto_$timestampMs",
            flush = false
        )
        return true
    }

    /**
     * Converts a specific SMS or text message to voice on user tap.
     * If the same [messageId] is already speaking, stops playback cleanly (toggle behavior).
     */
    fun toggleSpeakSmsMessage(
        messageId: Long,
        senderDisplayName: String,
        body: String
    ): Boolean {
        if (_isSpeaking.value && _activeSpeakingMessageId.value == messageId) {
            stopSpeaking()
            return false
        }
        val cleanBody = body.trim()
        if (cleanBody.isEmpty()) return false
        val spokenText = buildSmsSpeechText(senderDisplayName, cleanBody)
        _activeSpeakingMessageId.value = messageId
        speakNow(
            text = spokenText,
            utteranceId = "sms_msg_$messageId",
            flush = true,
            messageId = messageId
        )
        return true
    }

    fun speakCustomText(text: String, utteranceId: String = "custom_${System.currentTimeMillis()}") {
        val clean = text.trim()
        if (clean.isEmpty()) return
        speakNow(text = clean, utteranceId = utteranceId, flush = true)
    }

    fun stopSpeaking() {
        synchronized(pendingUtteranceQueue) {
            pendingUtteranceQueue.clear()
        }
        runCatching { tts?.stop() }
        _isSpeaking.value = false
        _activeSpeakingMessageId.value = null
        abandonTransientAudioFocus()
    }

    fun clearCallAnnouncementHistory(callId: String?) {
        if (!callId.isNullOrBlank()) {
            announcedCallIds.remove(callId)
        }
    }

    fun destroy() {
        stopSpeaking()
        runCatching { tts?.shutdown() }
        tts = null
        isTtsInitialized = false
    }

    private fun speakNow(
        text: String,
        utteranceId: String,
        flush: Boolean,
        messageId: Long? = null
    ) {
        val interceptor = testSpeakInterceptor
        if (interceptor != null) {
            _isSpeaking.value = true
            _activeSpeakingMessageId.value = messageId
            interceptor(text, utteranceId)
            return
        }

        ensureTtsReady()
        val engine = tts
        if (!isTtsInitialized || engine == null) {
            synchronized(pendingUtteranceQueue) {
                if (flush) pendingUtteranceQueue.clear()
                pendingUtteranceQueue.addLast(QueuedUtterance(text, utteranceId, flush, messageId))
            }
            return
        }

        requestTransientMayDuckAudioFocus()
        _isSpeaking.value = true
        _activeSpeakingMessageId.value = messageId
        val queueMode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        runCatching {
            engine.speak(text, queueMode, params, utteranceId)
        }
    }

    private fun flushPendingQueue() {
        val engine = tts ?: return
        val items = synchronized(pendingUtteranceQueue) {
            val copy = pendingUtteranceQueue.toList()
            pendingUtteranceQueue.clear()
            copy
        }
        if (items.isEmpty()) return
        requestTransientMayDuckAudioFocus()
        items.forEachIndexed { idx, item ->
            val mode = if (idx == 0 && item.flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val params = Bundle().apply {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            }
            _activeSpeakingMessageId.value = item.messageId
            runCatching {
                engine.speak(item.text, mode, params, item.utteranceId)
            }
        }
    }

    private fun requestTransientMayDuckAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setOnAudioFocusChangeListener { }
                    .build()
                activeFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    null,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
            }
        }
    }

    private fun abandonTransientAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                activeFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                activeFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        }
    }

    private fun pruneDedupeMaps(now: Long) {
        if (announcedCallIds.size > 64) {
            announcedCallIds.entries.removeIf { (key, ts) ->
                val expired = (now - ts) > CALL_DEDUPE_WINDOW_MS
                if (expired) announcedCallHasResolvedName.remove(key)
                expired
            }
        }
        if (announcedSmsKeys.size > 128) {
            announcedSmsKeys.entries.removeIf { (now - it.value) > SMS_DEDUPE_WINDOW_MS }
        }
    }

    companion object {
        private const val CALL_DEDUPE_WINDOW_MS = 25_000L
        private const val SMS_DEDUPE_WINDOW_MS = 60_000L

        fun formatPhoneForSpeech(raw: String): String {
            val trimmed = raw.trim()
            val isPhoneDigitsOnly = trimmed.isNotEmpty() &&
                trimmed.all { it.isDigit() || it == '+' || it == '-' || it == ' ' || it == '(' || it == ')' }
            if (!isPhoneDigitsOnly) return trimmed
            return trimmed.filter { it.isDigit() || it == '+' }
                .map { if (it == '+') "plus" else it.toString() }
                .joinToString(" ")
        }

        fun buildCallerAnnouncementSpeech(
            callerDisplayName: String,
            phoneNumber: String,
            isSpam: Boolean
        ): String {
            val cleanName = callerDisplayName.trim()
            val targetSpoken = if (cleanName.isNotEmpty() && !cleanName.equals("Unknown", ignoreCase = true)) {
                formatPhoneForSpeech(cleanName)
            } else if (phoneNumber.isNotBlank() && !phoneNumber.equals("Unknown", ignoreCase = true)) {
                formatPhoneForSpeech(phoneNumber)
            } else {
                "an unknown number"
            }

            return if (isSpam) {
                "Spam warning. Incoming call from $targetSpoken."
            } else {
                "Incoming call from $targetSpoken."
            }
        }

        fun buildSmsSpeechText(senderDisplayName: String, body: String): String {
            val cleanSender = senderDisplayName.trim().ifEmpty { "Unknown sender" }
            val spokenSender = formatPhoneForSpeech(cleanSender)
            val cleanBody = body.trim()
            return "Message from $spokenSender: $cleanBody"
        }
    }
}
