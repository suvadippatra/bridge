package com.omni.bridge.ui.modals

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.omni.bridge.clipboard.QuickShareUrlQrGenerator
import com.omni.bridge.security.PinnedPeerSecurityRecord
import com.omni.bridge.security.SafetyNumberEngine

/**
 * Zero-Trust Safety Number & Hardware Certificate Pinning Verification Dialog.
 * Displays the canonical 40-digit Safety Number (`8 × 5` monospace groups), scannable QR code,
 * hardware keystore status, and MITM key-change alert actions.
 */
@Composable
fun SecurityVerificationDialog(
    peerName: String,
    localCertFingerprint: String,
    peerRecord: PinnedPeerSecurityRecord?,
    isHardwareBacked: Boolean,
    mitmObservedFingerprint: String? = null,
    onToggleVerified: (Boolean) -> Unit,
    onAcceptNewKey: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val peerFp = peerRecord?.certFingerprintSha256.orEmpty()
    val hasPeerFp = peerFp.isNotBlank() && localCertFingerprint.isNotBlank()
    val safetyNumber = remember(localCertFingerprint, peerFp) {
        if (hasPeerFp) SafetyNumberEngine.computeFormatted40Digits(localCertFingerprint, peerFp) else ""
    }
    val qrBitmap = remember(localCertFingerprint, peerFp) {
        if (hasPeerFp) {
            QuickShareUrlQrGenerator.generateUrlQrBitmap(
                SafetyNumberEngine.buildQrVerificationPayload(localCertFingerprint, peerFp),
                320
            )
        } else null
    }
    var compareInput by remember { mutableStateOf("") }
    val normalizedExpected = remember(safetyNumber) { safetyNumber.filter(Char::isDigit) }
    val normalizedCompare = compareInput.filter(Char::isDigit)
    val compareState = when {
        normalizedCompare.isEmpty() -> null
        normalizedCompare == normalizedExpected -> true
        normalizedCompare.length >= normalizedExpected.length -> false
        else -> null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                painter = if (mitmObservedFingerprint != null) painterResource(R.drawable.ic_gpp_bad) else painterResource(R.drawable.ic_verified_user),
                contentDescription = "Security Verification",
                tint = if (mitmObservedFingerprint != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
        },
        title = { Text(peerName.ifBlank { "Device Identity" }) },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("security_verification_dialog")
            ) {
                if (mitmObservedFingerprint != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(10.dp)
                        ) {
                            Text(
                                text = "Certificate Key Changed",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = mitmObservedFingerprint.take(24) + "...",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }

                if (hasPeerFp) {
                    if (peerRecord?.isManuallyVerified == true) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = "Identity Verified",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = safetyNumber,
                            style = MaterialTheme.typography.titleMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp)
                                .testTag("safety_number_40_digits")
                        )
                    }

                    if (qrBitmap != null) {
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "Safety Number QR",
                            modifier = Modifier
                                .size(156.dp)
                                .clip(RoundedCornerShape(12.dp))
                        )
                    }

                    OutlinedTextField(
                        value = compareInput,
                        onValueChange = { compareInput = it.take(56) },
                        label = { Text("Compare Peer Digits") },
                        singleLine = true,
                        supportingText = compareState?.let { matched ->
                            {
                                Text(
                                    text = if (matched) "Safety Number matches" else "Digits do not match",
                                    color = if (matched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("security_compare_input")
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { clipboard.setText(AnnotatedString(safetyNumber)) },
                            modifier = Modifier.testTag("security_copy_safety_number")
                        ) {
                            Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("Copy")
                        }
                        Button(
                            onClick = { onToggleVerified(!(peerRecord?.isManuallyVerified ?: false)) },
                            modifier = Modifier.testTag("security_toggle_verified")
                        ) {
                            Text(if (peerRecord?.isManuallyVerified == true) "Verified" else "Mark Verified")
                        }
                    }
                } else {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(12.dp)
                        ) {
                            Text(
                                text = if (isHardwareBacked) "Hardware KeyStore Active" else "ECDSA P-256 Identity",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = localCertFingerprint.chunked(8).take(4).joinToString(" "),
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }

                if (mitmObservedFingerprint != null && onAcceptNewKey != null) {
                    OutlinedButton(
                        onClick = onAcceptNewKey,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("security_accept_new_key")
                    ) {
                        Text("Trust New Certificate")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
