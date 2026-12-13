package com.omni.bridge.ui.viewmodel

import android.media.projection.MediaProjection
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.AudioEngineState
import com.omni.bridge.ControlPacket
import com.omni.bridge.MediaSyncAction
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.StudioStreamType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/**
 * Domain controller (<300 lines) isolating MultiSpeaker Studio audio/video sharing,
 * synchronized ExoPlayer playback, group speaker mute commands, and live capture.
 */
class StudioController(
    private val scope: CoroutineScope,
    private val audioEngineProvider: () -> MultiSpeakerAudioEngine
) {
    val state: StateFlow<AudioEngineState>
        get() = audioEngineProvider().state

    fun createBroadcastGroup(streamType: StudioStreamType, mediaTitle: String? = null): String {
        return audioEngineProvider().createBroadcastGroup(streamType, mediaTitle)
    }

    fun respondToStudioGroupInvite(accept: Boolean) {
        audioEngineProvider().respondToStudioGroupInvite(accept)
    }

    fun setGroupMemberActive(peerId: String, active: Boolean) {
        audioEngineProvider().setGroupMemberActive(peerId, active)
    }

    fun setGroupMemberMuted(peerId: String, isMuted: Boolean) {
        audioEngineProvider().setGroupMemberMuted(peerId, isMuted)
    }

    fun setLocalMonitorMuted(muted: Boolean) {
        audioEngineProvider().setLocalMonitorMuted(muted)
    }

    fun setPlayerVolume(volume: Float) {
        audioEngineProvider().setPlayerVolume(volume)
    }

    fun startSystemAudioCapture(mediaProjection: MediaProjection): Boolean {
        return audioEngineProvider().startSystemAudioCapture(mediaProjection)
    }

    fun stopSystemAudioCapture() {
        audioEngineProvider().stopSystemAudioCapture()
    }

    fun startLiveMicCapture(enableLocalMonitor: Boolean = true): Boolean {
        return audioEngineProvider().startLiveMicCapture(enableLocalMonitor)
    }

    fun stopLiveMicCapture() {
        audioEngineProvider().stopLiveMicCapture()
    }

    fun getOrCreateExoPlayer(): ExoPlayer {
        return audioEngineProvider().getOrCreateExoPlayer()
    }

    fun getExoPlayerOrNull(): ExoPlayer? {
        return audioEngineProvider().getExoPlayerOrNull()
    }

    fun playRemoteHttpStream(streamUrl: String, title: String? = null) {
        audioEngineProvider().playRemoteHttpStream(streamUrl, title)
    }

    fun stopRemoteHttpStream() {
        audioEngineProvider().stopRemoteHttpStream()
    }

    fun seekToExactPositionMs(positionMs: Long): ControlPacket.MediaSyncCommand {
        return audioEngineProvider().seekToExactPositionMs(positionMs)
    }

    fun skipForward10s(): ControlPacket.MediaSyncCommand {
        return audioEngineProvider().skipForward10s()
    }

    fun skipBackward10s(): ControlPacket.MediaSyncCommand {
        return audioEngineProvider().skipBackward10s()
    }

    fun dispatchMediaSyncCommand(action: MediaSyncAction, mediaPositionMs: Long = 0L) {
        audioEngineProvider().dispatchMediaSyncCommand(action, mediaPositionMs)
    }

    fun setMasterSpeakerDelayMs(delayMs: Long) {
        audioEngineProvider().setMasterSpeakerDelayMs(delayMs)
    }

    fun setActionDelayMs(delayMs: Long) {
        audioEngineProvider().setActionDelayMs(delayMs)
    }

    fun setPerDeviceAcousticOffsetMs(deviceId: String, offsetMs: Long) {
        audioEngineProvider().setPerDeviceAcousticOffsetMs(deviceId, offsetMs)
    }
}
