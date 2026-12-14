package com.omni.bridge.audio

import com.omni.bridge.AudioEngineState
import com.omni.bridge.ControlPacket
import com.omni.bridge.MediaSyncAction
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.SpeakerConfig
import com.omni.bridge.SpeakerPosition
import com.omni.bridge.StudioGroupSummary
import com.omni.bridge.StudioStreamType
import com.omni.bridge.TransportRouter
import com.omni.bridge.security.PasswordStreamCrypto
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Coordinates Host & Receiver Studio Broadcast Groups:
 * - Default group names use 12-hour format (`Group 11:18 AM`) and can be renamed live.
 * - Tracks all ongoing/discovered groups in [ongoingGroups] so they appear one-by-one like
 *   search results below the 2x2 grid on the Studio tab.
 * - Enforces strict Password vs. Open rules:
 *   1. When a Password IS set: no secondary device plays any media until it joins with the password.
 *   2. When NO Password is set (Open group): audio streams (`LOCAL_AUDIO`, `LIVE_MIC`, `SYSTEM_AUDIO`)
 *      auto-join and play automatically in the background on connected secondary devices (whether the
 *      app UI is open or closed), while video (`LOCAL_VIDEO`) waits for the user to open the app.
 * - Manages per-device volume, channel assignment (`L / C / R / Surround`), and mute state.
 */
class StudioGroupCoordinator(
    private val localDeviceId: String,
    private val routerProvider: () -> TransportRouter?,
    private val getSyncedTimeMs: () -> Long,
    private val stateReader: () -> AudioEngineState,
    private val stateUpdater: (AudioEngineState.() -> AudioEngineState) -> Unit,
    private val onLocalSpeakerConfigChanged: (SpeakerConfig) -> Unit,
    private val onStartSecondaryReceiverRequested: () -> Unit,
    private val onPushLoadUrlToPeer: (peerId: String, proxyUrl: String) -> Unit,
    private val onAllPeersReady: (ControlPacket.MediaSyncCommand) -> Unit,
    private val onPasswordStreamKeyChanged: (sessionId: String, key32: ByteArray?) -> Unit = { _, _ -> }
) {
    private val groupSequence = AtomicInteger(0)
    private val secureRandom = SecureRandom()

    val expectedReadyPeers = ConcurrentHashMap.newKeySet<String>()
    val readyPeers = ConcurrentHashMap.newKeySet<String>()
    val invitedGroupPeers = ConcurrentHashMap.newKeySet<String>()
    val joinedGroupMembers = ConcurrentHashMap.newKeySet<String>()
    val mutedGroupMembers = ConcurrentHashMap.newKeySet<String>()
    val speakerConfigs = ConcurrentHashMap<String, SpeakerConfig>()
    val ongoingGroups = ConcurrentHashMap<String, StudioGroupSummary>()

    @Volatile
    private var activeGroupSecretPassword: String = ""

    @Volatile
    private var activeGroupSalt: String = ""

    @Volatile
    private var activeGroupNonce: String = ""

    fun isLocalMuted(): Boolean =
        mutedGroupMembers.contains(localDeviceId) ||
            mutedGroupMembers.contains("local") ||
            speakerConfigs[localDeviceId]?.isMuted == true ||
            speakerConfigs["local"]?.isMuted == true

    fun getLocalSpeakerConfig(): SpeakerConfig =
        speakerConfigs[localDeviceId] ?: speakerConfigs["local"] ?: SpeakerConfig(deviceId = localDeviceId)

    fun getSpeakerConfig(peerId: String): SpeakerConfig =
        speakerConfigs[peerId] ?: SpeakerConfig(deviceId = peerId)

    fun generateDefaultGroupName12Hr(nowMs: Long = System.currentTimeMillis()): String {
        val formatter = SimpleDateFormat("hh:mm a", Locale.US)
        val base = "Group ${formatter.format(Date(nowMs))}"
        val existingNames = ongoingGroups.values.map { it.groupName }.toSet()
        if (base !in existingNames) return base
        var suffix = 2
        while ("$base ($suffix)" in existingNames) suffix++
        return "$base ($suffix)"
    }

    fun createBroadcastGroup(
        streamType: StudioStreamType,
        mediaTitle: String? = stateReader().currentMediaTitle,
        targetPeerIds: Set<String>? = null,
        isPasswordProtected: Boolean = false,
        groupPassword: String = "",
        customGroupName: String? = null
    ): String {
        val router = routerProvider()
        val connectedPeers = router?.peers?.value.orEmpty()
            .map { it.deviceId }
            .filter { it.isNotBlank() && it != localDeviceId }
            .toSet()

        val recipients = targetPeerIds
            ?.intersect(connectedPeers)
            ?.takeIf { it.isNotEmpty() }
            ?: connectedPeers

        val seq = groupSequence.incrementAndGet()
        val groupId = "grp-${System.currentTimeMillis()}-$seq"
        val resolvedGroupName = customGroupName?.trim()?.takeIf { it.isNotEmpty() }
            ?: stateReader().groupName.takeIf { it.isNotBlank() && stateReader().activeGroupId != null }
            ?: generateDefaultGroupName12Hr()

        val cleanPassword = if (isPasswordProtected) groupPassword.trim() else ""
        val locked = isPasswordProtected && cleanPassword.isNotEmpty()

        activeGroupSecretPassword = cleanPassword
        activeGroupSalt = randomBase64(12)
        activeGroupNonce = randomBase64(12)
        if (locked) {
            val key32 = PasswordStreamCrypto.deriveStreamKey(
                passcode = cleanPassword,
                saltHex = activeGroupSalt,
                sessionId = groupId
            )
            onPasswordStreamKeyChanged(groupId, key32)
        } else {
            onPasswordStreamKeyChanged("", null)
        }

        invitedGroupPeers.clear()
        joinedGroupMembers.clear()
        mutedGroupMembers.clear()
        expectedReadyPeers.clear()
        readyPeers.clear()
        invitedGroupPeers.addAll(recipients)

        speakerConfigs.putIfAbsent("local", SpeakerConfig(deviceId = "local"))
        speakerConfigs.putIfAbsent(localDeviceId, SpeakerConfig(deviceId = localDeviceId))
        connectedPeers.forEach { peerId ->
            speakerConfigs.putIfAbsent(peerId, SpeakerConfig(deviceId = peerId))
        }

        val isVideo = streamType == StudioStreamType.LOCAL_VIDEO
        if (!locked && !isVideo) {
            joinedGroupMembers.addAll(recipients)
        }

        val hostName = router?.localDeviceName ?: "Bridge Host"
        val summary = StudioGroupSummary(
            groupId = groupId,
            groupName = resolvedGroupName,
            hostDeviceId = localDeviceId,
            hostName = hostName,
            streamType = streamType,
            mediaTitle = mediaTitle,
            isPasswordProtected = locked,
            activeMemberCount = joinedGroupMembers.size + 1,
            isJoinedOrHostedByMe = true,
            saltBase64 = activeGroupSalt,
            nonceBase64 = activeGroupNonce
        )
        ongoingGroups.clear()
        ongoingGroups[groupId] = summary

        val invite = ControlPacket.StudioGroupInvitePacket(
            groupId = groupId,
            groupName = resolvedGroupName,
            hostDeviceId = localDeviceId,
            hostName = hostName,
            streamType = streamType,
            mediaTitle = mediaTitle,
            isPasswordProtected = locked,
            groupPassword = "",
            saltBase64 = activeGroupSalt,
            nonceBase64 = activeGroupNonce,
            activeMemberCount = joinedGroupMembers.size + 1
        )
        val announceTargets = connectedPeers.ifEmpty { recipients }
        announceTargets.forEach { peerId ->
            router?.sendPacket(invite, targetDeviceId = peerId)
        }

        stateUpdater {
            copy(
                activeGroupId = groupId,
                groupName = resolvedGroupName,
                activeStreamType = streamType,
                isLocalVideoStream = isVideo,
                isGroupPasswordProtected = locked,
                groupPassword = "",
                invitedGroupPeerIds = invitedGroupPeers.toSet(),
                joinedGroupMemberIds = joinedGroupMembers.toSet(),
                mutedGroupMemberIds = emptySet(),
                speakerConfigs = this@StudioGroupCoordinator.speakerConfigs.toMap(),
                ongoingGroups = this@StudioGroupCoordinator.ongoingGroups.values.toList(),
                expectedReadyPeerIds = emptySet(),
                readyPeerIds = emptySet(),
                statusMessage = if (announceTargets.isEmpty()) {
                    "Created ${if (locked) "Password" else "Open"} group '$resolvedGroupName'"
                } else {
                    "Active group '$resolvedGroupName' (${if (locked) "Password Protected" else "Open Auto-Broadcast"})"
                }
            )
        }
        return groupId
    }

    fun renameBroadcastGroup(newName: String) {
        val clean = newName.trim().ifEmpty { return }
        val currentId = stateReader().activeGroupId ?: return
        ongoingGroups[currentId]?.let { existing ->
            ongoingGroups[currentId] = existing.copy(groupName = clean)
        }
        stateUpdater {
            copy(
                groupName = clean,
                ongoingGroups = this@StudioGroupCoordinator.ongoingGroups.values.toList(),
                statusMessage = "Group renamed to '$clean'"
            )
        }
        val updatePkt = ControlPacket.StudioGroupUpdatePacket(
            groupId = currentId,
            groupName = clean,
            activeMemberCount = joinedGroupMembers.size + 1,
            isClosed = false
        )
        routerProvider()?.sendPacket(updatePkt)
    }

    fun handleIncomingStudioGroupUpdate(packet: ControlPacket.StudioGroupUpdatePacket) {
        if (packet.isClosed) {
            ongoingGroups.remove(packet.groupId)
            if (stateReader().activeGroupId == packet.groupId) {
                leaveOrCloseBroadcastGroup()
                return
            }
        } else {
            ongoingGroups[packet.groupId]?.let { existing ->
                ongoingGroups[packet.groupId] = existing.copy(
                    groupName = packet.groupName.ifBlank { existing.groupName },
                    activeMemberCount = packet.activeMemberCount.coerceAtLeast(1)
                )
            }
        }
        stateUpdater {
            copy(
                groupName = if (activeGroupId == packet.groupId && packet.groupName.isNotBlank()) packet.groupName else groupName,
                ongoingGroups = this@StudioGroupCoordinator.ongoingGroups.values.toList()
            )
        }
    }

    fun leaveOrCloseBroadcastGroup() {
        val prevGroupId = stateReader().activeGroupId
        if (prevGroupId != null) {
            ongoingGroups.remove(prevGroupId)
            routerProvider()?.sendPacket(
                ControlPacket.StudioGroupUpdatePacket(
                    groupId = prevGroupId,
                    groupName = stateReader().groupName,
                    activeMemberCount = 0,
                    isClosed = true
                )
            )
        }
        invitedGroupPeers.clear()
        joinedGroupMembers.clear()
        mutedGroupMembers.clear()
        expectedReadyPeers.clear()
        readyPeers.clear()
        activeGroupSecretPassword = ""
        onPasswordStreamKeyChanged("", null)
        stateUpdater {
            copy(
                activeGroupId = null,
                groupName = "",
                isGroupPasswordProtected = false,
                groupPassword = "",
                invitedGroupPeerIds = emptySet(),
                joinedGroupMemberIds = emptySet(),
                mutedGroupMemberIds = emptySet(),
                ongoingGroups = this@StudioGroupCoordinator.ongoingGroups.values.toList(),
                expectedReadyPeerIds = emptySet(),
                readyPeerIds = emptySet(),
                incomingGroupInvite = null,
                statusMessage = "Broadcast group closed"
            )
        }
    }

    fun handleIncomingStudioGroupInvite(
        invite: ControlPacket.StudioGroupInvitePacket,
        engineEnabled: Boolean
    ) {
        if (!engineEnabled) return
        if (invite.isGroupClosed) {
            ongoingGroups.remove(invite.groupId)
            stateUpdater { copy(ongoingGroups = this@StudioGroupCoordinator.ongoingGroups.values.toList()) }
            return
        }

        val resolvedName = invite.groupName.ifBlank { generateDefaultGroupName12Hr() }
        val isVideo = invite.streamType == StudioStreamType.LOCAL_VIDEO
        val autoPlayAllowed = routerProvider()?.settingsStore?.autoPlayOpenGroupAudio?.value ?: true

        val summary = StudioGroupSummary(
            groupId = invite.groupId,
            groupName = resolvedName,
            hostDeviceId = invite.hostDeviceId,
            hostName = invite.hostName,
            streamType = invite.streamType,
            mediaTitle = invite.mediaTitle,
            isPasswordProtected = invite.isPasswordProtected,
            activeMemberCount = invite.activeMemberCount.coerceAtLeast(1),
            isJoinedOrHostedByMe = !invite.isPasswordProtected && !isVideo && autoPlayAllowed,
            saltBase64 = invite.saltBase64,
            nonceBase64 = invite.nonceBase64
        )
        ongoingGroups[invite.groupId] = summary

        if (!invite.isPasswordProtected && !isVideo && autoPlayAllowed) {
            stateUpdater {
                copy(
                    incomingGroupInvite = null,
                    activeGroupId = invite.groupId,
                    groupName = resolvedName,
                    activeStreamType = invite.streamType,
                    isGroupPasswordProtected = false,
                    isLocalVideoStream = false,
                    currentMediaTitle = invite.mediaTitle ?: currentMediaTitle,
                    ongoingGroups = this@StudioGroupCoordinator.ongoingGroups.values.toList(),
                    statusMessage = "Auto-playing Open Audio Group '$resolvedName' from ${invite.hostName}"
                )
            }
            val response = ControlPacket.StudioGroupJoinResponsePacket(
                groupId = invite.groupId,
                peerDeviceId = localDeviceId,
                peerName = routerProvider()?.localDeviceName ?: "Bridge Receiver",
                accepted = true
            )
            routerProvider()?.sendPacket(response, targetDeviceId = invite.hostDeviceId)
            if (invite.streamType == StudioStreamType.LIVE_MIC ||
                invite.streamType == StudioStreamType.SYSTEM_AUDIO
            ) {
                onStartSecondaryReceiverRequested()
            }
        } else {
            stateUpdater {
                copy(
                    incomingGroupInvite = invite.copy(groupName = resolvedName),
                    ongoingGroups = this@StudioGroupCoordinator.ongoingGroups.values.toList(),
                    statusMessage = when {
                        invite.isPasswordProtected ->
                            "Locked Group '$resolvedName' by ${invite.hostName} — tap Join & enter password"
                        isVideo ->
                            "Video Group '$resolvedName' by ${invite.hostName} — open Studio to watch"
                        else ->
                            "Open Group '$resolvedName' by ${invite.hostName} available below"
                    }
                )
            }
        }
    }

    fun respondToStudioGroupInvite(
        accept: Boolean,
        enteredPassword: String = "",
        targetGroupId: String? = null
    ): Boolean {
        val currentState = stateReader()
        val invite = currentState.incomingGroupInvite
            ?: targetGroupId?.let { gid ->
                ongoingGroups[gid]?.let { sum ->
                    ControlPacket.StudioGroupInvitePacket(
                        groupId = sum.groupId,
                        groupName = sum.groupName,
                        hostDeviceId = sum.hostDeviceId,
                        hostName = sum.hostName,
                        streamType = sum.streamType,
                        mediaTitle = sum.mediaTitle,
                        isPasswordProtected = sum.isPasswordProtected,
                        saltBase64 = sum.saltBase64,
                        nonceBase64 = sum.nonceBase64
                    )
                }
            }
            ?: return false

        val cleanPw = enteredPassword.trim()
        if (accept && invite.isPasswordProtected) {
            if (cleanPw.isEmpty()) {
                stateUpdater { copy(statusMessage = "Password required to join '${invite.groupName}'") }
                return false
            }
            if (invite.groupPassword.isNotBlank() && cleanPw != invite.groupPassword.trim()) {
                stateUpdater { copy(statusMessage = "Incorrect group password — please try again") }
                return false
            }
        }

        val proof = if (accept && invite.isPasswordProtected && cleanPw.isNotEmpty()) {
            computeHmacProof(
                password = cleanPw,
                salt = invite.saltBase64,
                nonce = invite.nonceBase64,
                peerId = localDeviceId
            )
        } else {
            ""
        }

        val router = routerProvider()
        val response = ControlPacket.StudioGroupJoinResponsePacket(
            groupId = invite.groupId,
            peerDeviceId = localDeviceId,
            peerName = router?.localDeviceName ?: "Bridge Receiver",
            accepted = accept,
            enteredPassword = if (invite.saltBase64.isBlank()) cleanPw else "",
            hmacProofBase64 = proof
        )
        router?.sendPacket(response, targetDeviceId = invite.hostDeviceId)

        if (accept) {
            if (invite.isPasswordProtected && cleanPw.isNotEmpty()) {
                val key32 = PasswordStreamCrypto.deriveStreamKey(
                    passcode = cleanPw,
                    saltHex = invite.saltBase64.ifBlank { invite.groupId },
                    sessionId = invite.groupId
                )
                onPasswordStreamKeyChanged(invite.groupId, key32)
            } else {
                onPasswordStreamKeyChanged("", null)
            }
            val isVideo = invite.streamType == StudioStreamType.LOCAL_VIDEO
            val resolvedName = invite.groupName.ifBlank { "Group" }
            ongoingGroups[invite.groupId]?.let { existing ->
                ongoingGroups[invite.groupId] = existing.copy(isJoinedOrHostedByMe = true)
            }
            stateUpdater {
                copy(
                    incomingGroupInvite = null,
                    activeGroupId = invite.groupId,
                    groupName = resolvedName,
                    activeStreamType = invite.streamType,
                    isGroupPasswordProtected = invite.isPasswordProtected,
                    isLocalVideoStream = isVideo,
                    currentMediaTitle = invite.mediaTitle ?: currentMediaTitle,
                    ongoingGroups = this@StudioGroupCoordinator.ongoingGroups.values.toList(),
                    statusMessage = "Joined '$resolvedName' (${invite.hostName})"
                )
            }
            if (invite.streamType == StudioStreamType.LIVE_MIC ||
                invite.streamType == StudioStreamType.SYSTEM_AUDIO
            ) {
                onStartSecondaryReceiverRequested()
            }
        } else {
            stateUpdater {
                copy(
                    incomingGroupInvite = null,
                    statusMessage = "Declined group '${invite.groupName}'"
                )
            }
        }
        return true
    }

    fun handleIncomingStudioGroupJoinResponse(response: ControlPacket.StudioGroupJoinResponsePacket) {
        val peerId = response.peerDeviceId
        if (peerId.isBlank()) return
        val currentState = stateReader()
        val currentGroupId = currentState.activeGroupId
        if (currentGroupId != null && response.groupId != currentGroupId) {
            return
        }
        if (response.accepted) {
            if (currentState.isGroupPasswordProtected && activeGroupSecretPassword.isNotEmpty()) {
                val expectedProof = computeHmacProof(
                    password = activeGroupSecretPassword,
                    salt = activeGroupSalt,
                    nonce = activeGroupNonce,
                    peerId = peerId
                )
                val proofValid = (response.hmacProofBase64.isNotBlank() && response.hmacProofBase64 == expectedProof) ||
                    (response.enteredPassword.isNotBlank() && response.enteredPassword.trim() == activeGroupSecretPassword)
                if (!proofValid) {
                    stateUpdater {
                        copy(statusMessage = "Rejected join from ${response.peerName}: invalid password")
                    }
                    return
                }
            }
            joinedGroupMembers.add(peerId)
            mutedGroupMembers.remove(peerId)
            speakerConfigs.putIfAbsent(peerId, SpeakerConfig(deviceId = peerId))
            currentGroupId?.let { gid ->
                ongoingGroups[gid]?.let { existing ->
                    ongoingGroups[gid] = existing.copy(activeMemberCount = joinedGroupMembers.size + 1)
                }
            }
            stateUpdater {
                copy(
                    joinedGroupMemberIds = joinedGroupMembers.toSet(),
                    mutedGroupMemberIds = mutedGroupMembers.toSet(),
                    speakerConfigs = this@StudioGroupCoordinator.speakerConfigs.toMap(),
                    ongoingGroups = this@StudioGroupCoordinator.ongoingGroups.values.toList(),
                    statusMessage = "${response.peerName} joined '${currentState.groupName}' (${joinedGroupMembers.size + 1} active)"
                )
            }
            val proxyUrl = currentState.currentProxyStreamUrl
            if (!proxyUrl.isNullOrBlank() &&
                (currentState.activeStreamType == StudioStreamType.LOCAL_AUDIO ||
                    currentState.activeStreamType == StudioStreamType.LOCAL_VIDEO)
            ) {
                expectedReadyPeers.add(peerId)
                onPushLoadUrlToPeer(peerId, proxyUrl)
            }
        } else {
            invitedGroupPeers.remove(peerId)
            joinedGroupMembers.remove(peerId)
            mutedGroupMembers.remove(peerId)
            stateUpdater {
                copy(
                    invitedGroupPeerIds = invitedGroupPeers.toSet(),
                    joinedGroupMemberIds = joinedGroupMembers.toSet(),
                    mutedGroupMemberIds = mutedGroupMembers.toSet(),
                    statusMessage = "${response.peerName} left or declined the group"
                )
            }
        }
    }

    fun onConnectedPeersUpdated(connectedPeerIds: Set<String>) {
        var changed = false
        changed = invitedGroupPeers.retainAll(connectedPeerIds) || changed
        changed = joinedGroupMembers.retainAll(connectedPeerIds) || changed
        changed = expectedReadyPeers.retainAll(connectedPeerIds) || changed
        changed = readyPeers.retainAll(connectedPeerIds) || changed
        val staleMutes = mutedGroupMembers.filter { id ->
            id != localDeviceId && id != "local" && !connectedPeerIds.contains(id)
        }
        if (staleMutes.isNotEmpty()) {
            mutedGroupMembers.removeAll(staleMutes.toSet())
            changed = true
        }
        if (changed) {
            stateUpdater {
                copy(
                    invitedGroupPeerIds = invitedGroupPeers.toSet(),
                    joinedGroupMemberIds = joinedGroupMembers.toSet(),
                    mutedGroupMemberIds = mutedGroupMembers.toSet(),
                    expectedReadyPeerIds = expectedReadyPeers.toSet(),
                    readyPeerIds = readyPeers.toSet()
                )
            }
        }
    }

    fun setGroupMemberVolume(peerId: String, volume: Float) {
        val resolvedId = if (peerId == "local") localDeviceId else peerId
        val clamped = volume.coerceIn(0f, 1f)
        val updated = (speakerConfigs[resolvedId] ?: SpeakerConfig(deviceId = resolvedId)).copy(
            volume = clamped,
            isMuted = clamped <= 0.001f
        )
        speakerConfigs[resolvedId] = updated
        if (resolvedId == localDeviceId) {
            speakerConfigs["local"] = updated.copy(deviceId = "local")
            onLocalSpeakerConfigChanged(updated)
        } else {
            routerProvider()?.sendPacket(
                ControlPacket.StudioSpeakerConfigCommand(
                    peerId = resolvedId,
                    volume = updated.volume,
                    position = updated.position,
                    isMuted = updated.isMuted
                ),
                targetDeviceId = resolvedId
            )
        }
        stateUpdater {
            copy(speakerConfigs = this@StudioGroupCoordinator.speakerConfigs.toMap())
        }
    }

    /**
     * Scales a remote peer's effective output gain by [stageGain] during 2D Spatial Stage dragging
     * or 8D Orbit without overwriting the user's manual per-device slider setting in [speakerConfigs].
     */
    fun applySpatialStageGainToPeer(peerId: String, stageGain: Float) {
        val resolvedId = if (peerId == "local") localDeviceId else peerId
        if (resolvedId == localDeviceId) return
        val baseCfg = speakerConfigs[resolvedId] ?: SpeakerConfig(deviceId = resolvedId)
        val effectiveVol = (baseCfg.volume * stageGain.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        routerProvider()?.sendPacket(
            ControlPacket.StudioSpeakerConfigCommand(
                peerId = resolvedId,
                volume = effectiveVol,
                position = baseCfg.position,
                isMuted = baseCfg.isMuted
            ),
            targetDeviceId = resolvedId
        )
    }

    fun setGroupMemberPosition(peerId: String, position: SpeakerPosition) {
        val resolvedId = if (peerId == "local") localDeviceId else peerId
        val updated = (speakerConfigs[resolvedId] ?: SpeakerConfig(deviceId = resolvedId)).copy(
            position = position
        )
        speakerConfigs[resolvedId] = updated
        if (resolvedId == localDeviceId) {
            speakerConfigs["local"] = updated.copy(deviceId = "local")
            onLocalSpeakerConfigChanged(updated)
        } else {
            routerProvider()?.sendPacket(
                ControlPacket.StudioSpeakerConfigCommand(
                    peerId = resolvedId,
                    volume = updated.volume,
                    position = updated.position,
                    isMuted = updated.isMuted
                ),
                targetDeviceId = resolvedId
            )
        }
        stateUpdater {
            copy(
                speakerConfigs = this@StudioGroupCoordinator.speakerConfigs.toMap(),
                statusMessage = "Set $resolvedId speaker channel to ${position.fullLabel}"
            )
        }
    }

    fun applyAutoSurroundLayout() {
        val peerIds = routerProvider()?.peers?.value.orEmpty().map { it.deviceId }
        val allIds = listOf(localDeviceId) + peerIds.filter { it != localDeviceId }
        val assigned = SpatialMixer.autoAssignPositions(allIds)
        assigned.forEach { (id, pos) ->
            setGroupMemberPosition(id, pos)
        }
        stateUpdater {
            copy(statusMessage = "Applied BeatSync / Dolby Auto-Surround across ${allIds.size} speaker(s)")
        }
    }

    fun handleIncomingSpeakerConfigCommand(command: ControlPacket.StudioSpeakerConfigCommand) {
        if (command.peerId.isNotBlank() &&
            command.peerId != localDeviceId &&
            command.peerId != "local"
        ) {
            return
        }
        val updated = SpeakerConfig(
            deviceId = localDeviceId,
            volume = command.volume.coerceIn(0f, 1f),
            position = command.position,
            isMuted = command.isMuted
        )
        speakerConfigs[localDeviceId] = updated
        speakerConfigs["local"] = updated.copy(deviceId = "local")
        if (command.isMuted) {
            mutedGroupMembers.add(localDeviceId)
        } else {
            mutedGroupMembers.remove(localDeviceId)
            mutedGroupMembers.remove("local")
        }
        onLocalSpeakerConfigChanged(updated)
        stateUpdater {
            copy(
                mutedGroupMemberIds = mutedGroupMembers.toSet(),
                speakerConfigs = this@StudioGroupCoordinator.speakerConfigs.toMap(),
                statusMessage = "Speaker set to ${command.position.shortLabel} · ${(command.volume * 100).toInt()}%"
            )
        }
    }

    fun setGroupMemberMuted(peerId: String, isMuted: Boolean) {
        val resolvedId = if (peerId == "local") localDeviceId else peerId
        if (isMuted) {
            mutedGroupMembers.add(resolvedId)
        } else {
            mutedGroupMembers.remove(resolvedId)
            if (resolvedId == localDeviceId) {
                mutedGroupMembers.remove("local")
            }
        }
        val currentCfg = speakerConfigs[resolvedId] ?: SpeakerConfig(deviceId = resolvedId)
        val updatedCfg = currentCfg.copy(isMuted = isMuted)
        speakerConfigs[resolvedId] = updatedCfg

        stateUpdater {
            copy(
                mutedGroupMemberIds = mutedGroupMembers.toSet(),
                speakerConfigs = this@StudioGroupCoordinator.speakerConfigs.toMap(),
                statusMessage = if (isMuted) "Speaker muted for $resolvedId" else "Speaker enabled for $resolvedId"
            )
        }

        if (resolvedId == localDeviceId) {
            speakerConfigs["local"] = updatedCfg.copy(deviceId = "local")
            onLocalSpeakerConfigChanged(updatedCfg)
        } else {
            val router = routerProvider() ?: return
            router.sendPacket(
                ControlPacket.StudioMemberMuteCommand(peerDeviceId = resolvedId, isMuted = isMuted),
                targetDeviceId = resolvedId
            )
            router.sendPacket(
                ControlPacket.StudioSpeakerConfigCommand(
                    peerId = resolvedId,
                    volume = updatedCfg.volume,
                    position = updatedCfg.position,
                    isMuted = isMuted
                ),
                targetDeviceId = resolvedId
            )
        }
    }

    fun handleIncomingMemberMuteCommand(command: ControlPacket.StudioMemberMuteCommand) {
        if (command.peerId.isNotBlank() &&
            command.peerId != localDeviceId &&
            command.peerId != "local"
        ) {
            return
        }
        if (command.isMuted) {
            mutedGroupMembers.add(localDeviceId)
        } else {
            mutedGroupMembers.remove(localDeviceId)
            mutedGroupMembers.remove("local")
        }
        val currentCfg = getLocalSpeakerConfig().copy(isMuted = command.isMuted)
        speakerConfigs[localDeviceId] = currentCfg
        speakerConfigs["local"] = currentCfg.copy(deviceId = "local")
        onLocalSpeakerConfigChanged(currentCfg)
        stateUpdater {
            copy(
                mutedGroupMemberIds = mutedGroupMembers.toSet(),
                speakerConfigs = this@StudioGroupCoordinator.speakerConfigs.toMap(),
                statusMessage = if (command.isMuted) {
                    "Speaker muted by Broadcast Host (sync active)"
                } else {
                    "Speaker unmuted by Broadcast Host"
                }
            )
        }
    }

    fun resolveActiveBroadcastTargetIds(): Set<String> {
        val router = routerProvider()
        val connectedIds = router?.peers?.value.orEmpty()
            .map { it.deviceId }
            .filter { it.isNotBlank() && it != localDeviceId }
            .toSet()
        val baseTargets = if (stateReader().isGroupPasswordProtected) {
            joinedGroupMembers.intersect(connectedIds)
        } else if (joinedGroupMembers.isNotEmpty()) {
            joinedGroupMembers.intersect(connectedIds)
        } else {
            connectedIds
        }
        return baseTargets - mutedGroupMembers
    }

    fun resolveMediaSyncTargetIds(): Set<String> {
        val router = routerProvider()
        val connectedIds = router?.peers?.value.orEmpty()
            .map { it.deviceId }
            .filter { it.isNotBlank() && it != localDeviceId }
            .toSet()
        return if (stateReader().isGroupPasswordProtected) {
            joinedGroupMembers.intersect(connectedIds)
        } else if (joinedGroupMembers.isNotEmpty()) {
            joinedGroupMembers.intersect(connectedIds)
        } else {
            connectedIds
        }
    }

    fun onPeerReportedReady(command: ControlPacket.MediaSyncCommand) {
        val peerId = command.senderDeviceId.ifBlank { "peer-ready" }
        readyPeers.add(peerId)
        val expected = if (expectedReadyPeers.isNotEmpty()) {
            expectedReadyPeers.toSet()
        } else {
            resolveMediaSyncTargetIds().ifEmpty { setOf(peerId) }
        }

        val allReady = expected.all { readyPeers.contains(it) }
        stateUpdater {
            copy(
                readyPeerIds = readyPeers.toSet(),
                statusMessage = if (allReady) {
                    "All ${readyPeers.size} Secondary device(s) READY — starting synchronized playback!"
                } else {
                    "Secondary READY (${readyPeers.size}/${expected.size}): $peerId"
                }
            )
        }
        if (allReady) {
            onAllPeersReady(command)
        }
    }

    fun resetReadyPeers(targetPeerIds: Set<String>) {
        expectedReadyPeers.clear()
        expectedReadyPeers.addAll(targetPeerIds)
        readyPeers.clear()
    }

    private fun randomBase64(numBytes: Int): String {
        val bytes = ByteArray(numBytes).also { secureRandom.nextBytes(it) }
        return Base64.getEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        fun computeHmacProof(
            password: String,
            salt: String,
            nonce: String,
            peerId: String
        ): String {
            return runCatching {
                val mac = Mac.getInstance("HmacSHA256")
                val keyBytes = "$password:$salt".toByteArray(Charsets.UTF_8)
                mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
                val msg = "$nonce:$peerId".toByteArray(Charsets.UTF_8)
                Base64.getEncoder().withoutPadding().encodeToString(mac.doFinal(msg))
            }.getOrDefault("")
        }
    }
}
