package com.omni.bridge.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Shared API 26+ [AudioFocusRequest] coordinator for Bridge audio engines
 * (Media playback, Mic-to-BT PA mode, Walkie-Talkie, System Audio, and Lecture Capture).
 *
 * Ensures incoming phone calls or transient interruptions automatically pause or duck
 * active audio pipelines and cleanly resume them when audio focus is regained.
 */
class BridgeAudioFocusCoordinator(context: Context) {

    enum class FocusClient(
        val usage: Int,
        val contentType: Int,
        val focusGain: Int,
        val willPauseWhenDucked: Boolean
    ) {
        MEDIA(
            usage = AudioAttributes.USAGE_MEDIA,
            contentType = AudioAttributes.CONTENT_TYPE_MUSIC,
            focusGain = AudioManager.AUDIOFOCUS_GAIN,
            willPauseWhenDucked = false
        ),
        SYSTEM_AUDIO(
            usage = AudioAttributes.USAGE_MEDIA,
            contentType = AudioAttributes.CONTENT_TYPE_MUSIC,
            focusGain = AudioManager.AUDIOFOCUS_GAIN,
            willPauseWhenDucked = false
        ),
        MIC_PA(
            usage = AudioAttributes.USAGE_MEDIA,
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
            focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
            willPauseWhenDucked = true
        ),
        WALKIE_TALKIE(
            usage = AudioAttributes.USAGE_VOICE_COMMUNICATION,
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
            focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            willPauseWhenDucked = true
        ),
        LECTURE_CAPTURE(
            usage = AudioAttributes.USAGE_MEDIA,
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH,
            focusGain = AudioManager.AUDIOFOCUS_GAIN,
            willPauseWhenDucked = true
        )
    }

    interface FocusCallbacks {
        fun onPauseForFocusLoss(isPermanent: Boolean)
        fun onResumeFromFocusGain()
        fun onDuckChanged(isDucked: Boolean) {}
    }

    data class AudioFocusState(
        val hasFocus: Boolean = false,
        val isDucked: Boolean = false,
        val isPausedByFocusLoss: Boolean = false,
        val activeClients: Set<FocusClient> = emptySet()
    )

    private val audioManager: AudioManager? =
        context.applicationContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private val registeredClients = LinkedHashMap<FocusClient, FocusCallbacks>()
    private var currentFocusRequest: AudioFocusRequest? = null
    private var currentFocusGainMode: Int = AudioManager.AUDIOFOCUS_GAIN
    private var pausedByTransientLoss: Boolean = false
    private var isDucked: Boolean = false

    private val _state = MutableStateFlow(AudioFocusState())
    val state: StateFlow<AudioFocusState> = _state.asStateFlow()

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        val snapshot: List<FocusCallbacks>
        var pausePermanent = false
        var shouldPause = false
        var shouldResume = false
        var duckUpdate: Boolean? = null

        synchronized(lock) {
            snapshot = registeredClients.values.toList()
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    pausedByTransientLoss = false
                    isDucked = false
                    shouldPause = true
                    pausePermanent = true
                    _state.update {
                        it.copy(
                            hasFocus = false,
                            isDucked = false,
                            isPausedByFocusLoss = true
                        )
                    }
                }

                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    pausedByTransientLoss = true
                    isDucked = false
                    shouldPause = true
                    pausePermanent = false
                    _state.update {
                        it.copy(
                            hasFocus = false,
                            isDucked = false,
                            isPausedByFocusLoss = true
                        )
                    }
                }

                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    val mustPause = registeredClients.keys.any { it.willPauseWhenDucked }
                    if (mustPause) {
                        pausedByTransientLoss = true
                        isDucked = false
                        shouldPause = true
                        pausePermanent = false
                        _state.update {
                            it.copy(
                                hasFocus = false,
                                isDucked = false,
                                isPausedByFocusLoss = true
                            )
                        }
                    } else {
                        isDucked = true
                        duckUpdate = true
                        _state.update { it.copy(isDucked = true) }
                    }
                }

                AudioManager.AUDIOFOCUS_GAIN -> {
                    val wasDucked = isDucked
                    val wasPaused = pausedByTransientLoss
                    isDucked = false
                    pausedByTransientLoss = false
                    if (wasDucked) {
                        duckUpdate = false
                    }
                    if (wasPaused) {
                        shouldResume = true
                    }
                    _state.update {
                        it.copy(
                            hasFocus = true,
                            isDucked = false,
                            isPausedByFocusLoss = false
                        )
                    }
                }
            }
        }

        for (cb in snapshot) {
            if (shouldPause) cb.onPauseForFocusLoss(pausePermanent)
            if (duckUpdate != null) cb.onDuckChanged(duckUpdate)
            if (shouldResume) cb.onResumeFromFocusGain()
        }
    }

    /**
     * Requests shared audio focus for [client] and registers [callbacks] to handle
     * incoming call pauses, ducking, and clean resumption.
     *
     * @return `true` if focus was granted immediately (or delayed grant is pending), `false` if denied.
     */
    fun requestFocus(client: FocusClient, callbacks: FocusCallbacks): Boolean {
        val am = audioManager ?: return true
        synchronized(lock) {
            registeredClients[client] = callbacks
            val needsNewRequest = currentFocusRequest == null ||
                !_state.value.hasFocus ||
                client.focusGain != currentFocusGainMode

            if (!needsNewRequest) {
                _state.update {
                    it.copy(activeClients = registeredClients.keys.toSet())
                }
                return true
            }

            currentFocusRequest?.let { oldReq ->
                runCatching { am.abandonAudioFocusRequest(oldReq) }
            }

            val attrs = AudioAttributes.Builder()
                .setUsage(client.usage)
                .setContentType(client.contentType)
                .build()

            val request = AudioFocusRequest.Builder(client.focusGain)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(registeredClients.keys.any { it.willPauseWhenDucked })
                .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
                .build()

            currentFocusRequest = request
            currentFocusGainMode = client.focusGain
            pausedByTransientLoss = false
            isDucked = false

            val result = am.requestAudioFocus(request)
            val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            val delayed = result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
            _state.update {
                it.copy(
                    hasFocus = granted,
                    isDucked = false,
                    isPausedByFocusLoss = delayed,
                    activeClients = registeredClients.keys.toSet()
                )
            }
            return granted || delayed
        }
    }

    /**
     * Abandons audio focus for [client]. Releases the underlying OS [AudioFocusRequest]
     * only when no other Bridge audio clients remain active.
     */
    fun abandonFocus(client: FocusClient) {
        val am = audioManager
        synchronized(lock) {
            registeredClients.remove(client)
            if (registeredClients.isEmpty()) {
                currentFocusRequest?.let { req ->
                    runCatching { am?.abandonAudioFocusRequest(req) }
                }
                currentFocusRequest = null
                pausedByTransientLoss = false
                isDucked = false
                _state.update {
                    AudioFocusState(
                        hasFocus = false,
                        isDucked = false,
                        isPausedByFocusLoss = false,
                        activeClients = emptySet()
                    )
                }
            } else {
                _state.update {
                    it.copy(activeClients = registeredClients.keys.toSet())
                }
            }
        }
    }

    fun abandonAll() {
        val am = audioManager
        synchronized(lock) {
            registeredClients.clear()
            currentFocusRequest?.let { req ->
                runCatching { am?.abandonAudioFocusRequest(req) }
            }
            currentFocusRequest = null
            pausedByTransientLoss = false
            isDucked = false
            _state.value = AudioFocusState()
        }
    }

    companion object {
        @Volatile
        private var sharedInstance: BridgeAudioFocusCoordinator? = null

        fun getShared(context: Context): BridgeAudioFocusCoordinator {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: BridgeAudioFocusCoordinator(context.applicationContext).also {
                    sharedInstance = it
                }
            }
        }
    }
}
