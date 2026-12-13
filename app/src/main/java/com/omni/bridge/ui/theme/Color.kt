package com.omni.bridge.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

@Immutable
data class BridgeSemanticColors(
    val statusOnline: Color,
    val statusBluetooth: Color,
    val statusWarning: Color,
    val statusError: Color,
    val callAnswerContainer: Color = Color(0xFF16A34A),
    val callDeclineContainer: Color = Color(0xFFDC2626),
    val onCallAction: Color = Color(0xFFFFFFFF),
    val overlayScrim: Color = Color(0xFF000000),
    val overlaySurface: Color = Color(0xFF0F172A),
    val overlaySurfaceHigh: Color = Color(0xFF1E293B),
    val overlayOnSurface: Color = Color(0xFFFFFFFF),
    val overlayOnSurfaceMuted: Color = Color(0xFF94A3B8),
    val overlayAccent: Color = Color(0xFF38BDF8),
    val overlayHighlight: Color = Color(0xFF2563EB),
    val overlayDndBadge: Color = Color(0xFF7C3AED),
    val overlaySpamBadge: Color = Color(0xFFB91C1C),
    val overlayTruecallerTint: Color = Color(0xFFA7F3D0),
    val qrLightCanvas: Color = Color(0xFFFFFFFF)
)

val LightBridgeSemanticColors = BridgeSemanticColors(
    statusOnline = Color(0xFF1E8E3E),
    statusBluetooth = Color(0xFF0B57D0),
    statusWarning = Color(0xFFB06000),
    statusError = Color(0xFFB3261E)
)

val DarkBridgeSemanticColors = BridgeSemanticColors(
    statusOnline = Color(0xFF81C995),
    statusBluetooth = Color(0xFFA8C7FA),
    statusWarning = Color(0xFFFDD663),
    statusError = Color(0xFFF2B8B5)
)

// 1. Cobalt Bridge (Default Signature Material 3 Palette)
val CyanPrimaryLight = Color(0xFF006493)
val OnCyanPrimaryLight = Color(0xFFFFFFFF)
val CyanContainerLight = Color(0xFFCAE6FF)
val OnCyanContainerLight = Color(0xFF001E30)

val SlateSecondaryLight = Color(0xFF4F606E)
val OnSlateSecondaryLight = Color(0xFFFFFFFF)
val SlateContainerLight = Color(0xFFD2E5F5)
val OnSlateContainerLight = Color(0xFF0B1D29)

val MintTertiaryLight = Color(0xFF006A60)
val OnMintTertiaryLight = Color(0xFFFFFFFF)
val MintContainerLight = Color(0xFF9EF2E4)
val OnMintContainerLight = Color(0xFF00201C)

val SurfaceLight = Color(0xFFF7F9FC)
val SurfaceContainerLowLight = Color(0xFFF1F4F9)
val SurfaceContainerLight = Color(0xFFEBEFF5)
val SurfaceContainerHighLight = Color(0xFFE5E9F0)
val SurfaceContainerHighestLight = Color(0xFFDFE3EA)
val OnSurfaceLight = Color(0xFF181C20)
val OnSurfaceVariantLight = Color(0xFF41474D)
val OutlineLight = Color(0xFF72787E)
val OutlineVariantLight = Color(0xFFC1C7CE)

val CyanPrimaryDark = Color(0xFF8BCEFF)
val OnCyanPrimaryDark = Color(0xFF00344F)
val CyanContainerDark = Color(0xFF004B70)
val OnCyanContainerDark = Color(0xFFCAE6FF)

val SlateSecondaryDark = Color(0xFFB6C9D8)
val OnSlateSecondaryDark = Color(0xFF21323E)
val SlateContainerDark = Color(0xFF384956)
val OnSlateContainerDark = Color(0xFFD2E5F5)

val MintTertiaryDark = Color(0xFF82D5C8)
val OnMintTertiaryDark = Color(0xFF003731)
val MintContainerDark = Color(0xFF005048)
val OnMintContainerDark = Color(0xFF9EF2E4)

val SurfaceDark = Color(0xFF0E1419)
val SurfaceContainerLowDark = Color(0xFF161D23)
val SurfaceContainerDark = Color(0xFF1A2128)
val SurfaceContainerHighDark = Color(0xFF242C34)
val SurfaceContainerHighestDark = Color(0xFF2F3740)
val OnSurfaceDark = Color(0xFFE0E3E8)
val OnSurfaceVariantDark = Color(0xFFC1C7CE)
val OutlineDark = Color(0xFF8B9198)
val OutlineVariantDark = Color(0xFF41474D)

// 2. Emerald Material 3 Palette
val EmeraldPrimaryLight = Color(0xFF006B5E)
val OnEmeraldPrimaryLight = Color(0xFFFFFFFF)
val EmeraldContainerLight = Color(0xFF9EF2E1)
val OnEmeraldContainerLight = Color(0xFF00201B)
val EmeraldSecondaryLight = Color(0xFF4A635D)
val EmeraldSecondaryContainerLight = Color(0xFFCCE8E0)
val OnEmeraldSecondaryContainerLight = Color(0xFF06201B)
val EmeraldTertiaryLight = Color(0xFF436278)
val EmeraldTertiaryContainerLight = Color(0xFFC9E6FF)
val OnEmeraldTertiaryContainerLight = Color(0xFF001E2E)

val EmeraldPrimaryDark = Color(0xFF82D5C5)
val OnEmeraldPrimaryDark = Color(0xFF003730)
val EmeraldContainerDark = Color(0xFF005046)
val OnEmeraldContainerDark = Color(0xFF9EF2E1)
val EmeraldSecondaryDark = Color(0xFFB1CCC4)
val OnEmeraldSecondaryDark = Color(0xFF1C352F)
val EmeraldSecondaryContainerDark = Color(0xFF334B45)
val OnEmeraldSecondaryContainerDark = Color(0xFFCCE8E0)
val EmeraldTertiaryDark = Color(0xFFACC9E4)
val OnEmeraldTertiaryDark = Color(0xFF123348)
val EmeraldTertiaryContainerDark = Color(0xFF2B4A60)
val OnEmeraldTertiaryContainerDark = Color(0xFFC9E6FF)

// 3. Indigo Material 3 Palette
val IndigoPrimaryLight = Color(0xFF4355B9)
val OnIndigoPrimaryLight = Color(0xFFFFFFFF)
val IndigoContainerLight = Color(0xFFDEE0FF)
val OnIndigoContainerLight = Color(0xFF00105C)
val IndigoSecondaryLight = Color(0xFF5B5D72)
val IndigoSecondaryContainerLight = Color(0xFFE0E0F9)
val OnIndigoSecondaryContainerLight = Color(0xFF181A2C)
val IndigoTertiaryLight = Color(0xFF77536D)
val IndigoTertiaryContainerLight = Color(0xFFFFD7F1)
val OnIndigoTertiaryContainerLight = Color(0xFF2D1227)

val IndigoPrimaryDark = Color(0xFFBAC3FF)
val OnIndigoPrimaryDark = Color(0xFF0B2189)
val IndigoContainerDark = Color(0xFF293CA0)
val OnIndigoContainerDark = Color(0xFFDEE0FF)
val IndigoSecondaryDark = Color(0xFFC4C5DD)
val OnIndigoSecondaryDark = Color(0xFF2D2F42)
val IndigoSecondaryContainerDark = Color(0xFF434559)
val OnIndigoSecondaryContainerDark = Color(0xFFE0E0F9)
val IndigoTertiaryDark = Color(0xFFE6BAD7)
val OnIndigoTertiaryDark = Color(0xFF45263D)
val IndigoTertiaryContainerDark = Color(0xFF5D3C54)
val OnIndigoTertiaryContainerDark = Color(0xFFFFD7F1)

// 4. Warm Copper Material 3 Palette
val CopperPrimaryLight = Color(0xFF8B4A2B)
val OnCopperPrimaryLight = Color(0xFFFFFFFF)
val CopperContainerLight = Color(0xFFFFDBCC)
val OnCopperContainerLight = Color(0xFF351000)
val CopperSecondaryLight = Color(0xFF765749)
val CopperSecondaryContainerLight = Color(0xFFFFDBCC)
val OnCopperSecondaryContainerLight = Color(0xFF2C160B)
val CopperTertiaryLight = Color(0xFF665F31)
val CopperTertiaryContainerLight = Color(0xFFEEE3A9)
val OnCopperTertiaryContainerLight = Color(0xFF201C00)

val CopperPrimaryDark = Color(0xFFFFB596)
val OnCopperPrimaryDark = Color(0xFF532104)
val CopperContainerDark = Color(0xFF6F3416)
val OnCopperContainerDark = Color(0xFFFFDBCC)
val CopperSecondaryDark = Color(0xFFE6BEAC)
val OnCopperSecondaryDark = Color(0xFF432A1E)
val CopperSecondaryContainerDark = Color(0xFF5C4033)
val OnCopperSecondaryContainerDark = Color(0xFFFFDBCC)
val CopperTertiaryDark = Color(0xFFD2C78F)
val OnCopperTertiaryDark = Color(0xFF373107)
val CopperTertiaryContainerDark = Color(0xFF4E471C)
val OnCopperTertiaryContainerDark = Color(0xFFEEE3A9)

// 5. Monochrome Slate Material 3 Palette
val MonoPrimaryLight = Color(0xFF2F353B)
val OnMonoPrimaryLight = Color(0xFFFFFFFF)
val MonoContainerLight = Color(0xFFDDE2E8)
val OnMonoContainerLight = Color(0xFF14181C)
val MonoSecondaryLight = Color(0xFF596068)
val MonoSecondaryContainerLight = Color(0xFFE5E9EE)
val OnMonoSecondaryContainerLight = Color(0xFF1A1F24)
val MonoTertiaryLight = Color(0xFF4B5C68)
val MonoTertiaryContainerLight = Color(0xFFD7E4EE)
val OnMonoTertiaryContainerLight = Color(0xFF0E1D27)

val MonoPrimaryDark = Color(0xFFD5DCE3)
val OnMonoPrimaryDark = Color(0xFF191E23)
val MonoContainerDark = Color(0xFF383F46)
val OnMonoContainerDark = Color(0xFFEBF0F5)
val MonoSecondaryDark = Color(0xFFBDC4CC)
val OnMonoSecondaryDark = Color(0xFF272C32)
val MonoSecondaryContainerDark = Color(0xFF3D434A)
val OnMonoSecondaryContainerDark = Color(0xFFE2E7EC)
val MonoTertiaryDark = Color(0xFFB5C7D4)
val OnMonoTertiaryDark = Color(0xFF20303B)
val MonoTertiaryContainerDark = Color(0xFF364753)
val OnMonoTertiaryContainerDark = Color(0xFFD7E4EE)
