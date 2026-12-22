package com.omni.bridge.ui.onboarding

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import com.omni.bridge.R
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PermissionOnboardingScreen(
    onPermissionsUpdated: () -> Unit,
    onCompleteOnboarding: () -> Unit
) {
    val context = LocalContext.current
    val steps = remember { PermissionRequirementChecker.buildOnboardingSteps() }
    val pagerState = rememberPagerState(pageCount = { steps.size })
    val scope = rememberCoroutineScope()
    var refreshTick by remember { mutableIntStateOf(0) }

    val pageSpringSpec = remember {
        spring<Float>(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow
        )
    }

    fun advanceOrFinish() {
        val next = pagerState.currentPage + 1
        if (next < steps.size) {
            scope.launch { pagerState.animateScrollToPage(next, animationSpec = pageSpringSpec) }
        } else {
            onCompleteOnboarding()
        }
    }

    fun goPrevious() {
        val prev = pagerState.currentPage - 1
        if (prev >= 0) {
            scope.launch { pagerState.animateScrollToPage(prev, animationSpec = pageSpringSpec) }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val denied = grants.filterValues { !it }.keys.map { it.substringAfterLast('.') }
        val grantedCount = grants.count { it.value }
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = if (denied.isEmpty()) com.omni.bridge.diagnostics.BugReportLevel.ACTIVITY else com.omni.bridge.diagnostics.BugReportLevel.WARNING,
            category = com.omni.bridge.diagnostics.BugReportCategory.SYSTEM,
            feature = "PermissionOnboarding",
            summary = if (denied.isEmpty()) "All $grantedCount requested permissions granted" else "Runtime permission prompt completed with denials",
            detail = if (denied.isEmpty()) "" else "granted=$grantedCount denied=${denied.joinToString(",")}"
        )
        refreshTick++
        onPermissionsUpdated()
        advanceOrFinish()
    }
    val settingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        refreshTick++
        onPermissionsUpdated()
    }

    val isLegacyAndroid8 = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .testTag("permission_onboarding_screen"),
        color = MaterialTheme.colorScheme.surface
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .then(if (isLegacyAndroid8) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing)),
            contentAlignment = Alignment.Center
        ) {
            val isWideTablet = maxWidth >= 680.dp

            Surface(
                shape = if (isWideTablet) RoundedCornerShape(32.dp) else RoundedCornerShape(0.dp),
                color = if (isWideTablet) {
                    MaterialTheme.colorScheme.surfaceContainerLow
                } else {
                    MaterialTheme.colorScheme.surface
                },
                tonalElevation = if (isWideTablet) 4.dp else 0.dp,
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
                    .padding(horizontal = if (isWideTablet) 24.dp else 0.dp, vertical = if (isWideTablet) 20.dp else 0.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (steps.size <= 1) "Bridge" else "Bridge Setup",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        if (steps.size > 1) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer
                            ) {
                                if (isLegacyAndroid8) {
                                    Text(
                                        text = "Step ${pagerState.currentPage + 1} of ${steps.size}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                                    )
                                } else {
                                    AnimatedContent(
                                        targetState = pagerState.currentPage + 1,
                                        transitionSpec = {
                                            val dir = if (targetState > initialState) 1 else -1
                                            slideInVertically(animationSpec = tween(220)) { dir * it } togetherWith
                                                slideOutVertically(animationSpec = tween(220)) { -dir * it }
                                        },
                                        label = "step_counter_slide"
                                    ) { stepNum ->
                                        Text(
                                            text = "Step $stepNum of ${steps.size}",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                                        )
                                    }
                                }
                            }
                        } else {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer
                            ) {
                                Text(
                                    text = "Quick Start",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }

                    if (steps.size > 1) {
                        // Smooth spring progress bar (pure layout-width animation, zero offscreen FBO flicker on Android 8)
                        val progressFraction by animateFloatAsState(
                            targetValue = (pagerState.currentPage + 1f) / steps.size.toFloat(),
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMediumLow
                            ),
                            label = "onboarding_progress_bar"
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(progressFraction.coerceIn(0.05f, 1f))
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary)
                            )
                        }
                    }

                    val pagerFlingBehavior = PagerDefaults.flingBehavior(
                        state = pagerState,
                        snapAnimationSpec = spring(
                            dampingRatio = Spring.DampingRatioLowBouncy,
                            stiffness = Spring.StiffnessMediumLow
                        )
                    )

                    HorizontalPager(
                        state = pagerState,
                        flingBehavior = pagerFlingBehavior,
                        contentPadding = PaddingValues(horizontal = 4.dp),
                        pageSpacing = 14.dp,
                        modifier = Modifier
                            .weight(1f, fill = !isWideTablet)
                            .fillMaxWidth()
                            .testTag("onboarding_horizontal_pager")
                    ) { pageIndex ->
                        val step = steps[pageIndex]
                        val alreadyGranted = remember(pageIndex, refreshTick) {
                            PermissionRequirementChecker.isOnboardingStepSatisfied(context, step)
                        }
                        // Pure 2D layout-offset parallax & gentle arc lift (no offscreen alpha/scale FBO -> 60fps on Android 8+)
                        val pageOffset = ((pagerState.currentPage - pageIndex) + pagerState.currentPageOffsetFraction)
                            .coerceIn(-1f, 1f)

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .offset {
                                    IntOffset(
                                        x = 0,
                                        y = (abs(pageOffset) * 18.dp.toPx()).roundToInt()
                                    )
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            OnboardingStepCard(
                                step = step,
                                alreadyGranted = alreadyGranted,
                                isActivePage = pagerState.currentPage == pageIndex,
                                pageOffset = pageOffset
                            )
                        }
                    }

                    // Bottom Navigation Controls
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (steps.size > 1) {
                            Row(
                                modifier = Modifier
                                    .widthIn(max = 380.dp)
                                    .fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FilledTonalIconButton(
                                    onClick = { goPrevious() },
                                    enabled = pagerState.currentPage > 0,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("onboarding_prev_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = "Previous Step"
                                    )
                                }

                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    repeat(steps.size) { idx ->
                                        val selected = pagerState.currentPage == idx
                                        val width by animateDpAsState(
                                            targetValue = if (selected) 28.dp else 8.dp,
                                            animationSpec = spring(
                                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                                stiffness = Spring.StiffnessLow
                                            ),
                                            label = "dot"
                                        )
                                        Box(
                                            modifier = Modifier
                                                .height(8.dp)
                                                .width(width)
                                                .clip(CircleShape)
                                                .background(
                                                    if (selected) MaterialTheme.colorScheme.primary
                                                    else MaterialTheme.colorScheme.outlineVariant
                                                )
                                                .clickable {
                                                    scope.launch {
                                                        pagerState.animateScrollToPage(idx, animationSpec = pageSpringSpec)
                                                    }
                                                }
                                        )
                                    }
                                }

                                FilledTonalIconButton(
                                    onClick = { advanceOrFinish() },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("onboarding_next_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                        contentDescription = if (pagerState.currentPage == steps.lastIndex) "Finish" else "Next Step"
                                    )
                                }
                            }
                        }

                        val activeStep = steps[pagerState.currentPage]
                        val missingRuntime = activeStep.runtimePermissions.filter {
                            !PermissionRequirementChecker.hasPerm(context, it)
                        }

                        Button(
                            onClick = {
                                val settingsIntent = PermissionRequirementChecker.resolveStepSettingsIntent(context, activeStep)
                                when {
                                    missingRuntime.isNotEmpty() -> permissionLauncher.launch(missingRuntime.toTypedArray())
                                    settingsIntent != null -> runCatching { settingsLauncher.launch(settingsIntent) }
                                        .onFailure { advanceOrFinish() }
                                    else -> advanceOrFinish()
                                }
                            },
                            modifier = Modifier
                                .widthIn(max = 380.dp)
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .clipToBounds()
                                .testTag("onboarding_grant_now_button"),
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            val isStepReady = PermissionRequirementChecker.isOnboardingStepSatisfied(context, activeStep)
                            val buttonLabel = when {
                                steps.size <= 1 && isStepReady -> "Get Started"
                                steps.size <= 1 -> "Enable & Continue"
                                pagerState.currentPage == steps.lastIndex && isStepReady -> "Finish Setup"
                                isStepReady -> "Continue"
                                else -> "Grant Now"
                            }
                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                                Text(buttonLabel, fontWeight = FontWeight.SemiBold)
                            } else {
                                AnimatedContent(
                                    targetState = buttonLabel,
                                    transitionSpec = {
                                        slideInVertically(animationSpec = tween(220)) { it } togetherWith
                                            slideOutVertically(animationSpec = tween(220)) { -it }
                                    },
                                    label = "grant_label_slide"
                                ) { label ->
                                    Text(label, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }

                        TextButton(
                            onClick = { advanceOrFinish() },
                            modifier = Modifier
                                .widthIn(max = 380.dp)
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("onboarding_skip_button"),
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Text(
                                text = "Skip — Ask Later When Needed",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OnboardingStepCard(
    step: OnboardingStepSpec,
    alreadyGranted: Boolean,
    isActivePage: Boolean,
    pageOffset: Float = 0f
) {
    Surface(
        shape = RoundedCornerShape(30.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .animateContentSize(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow
                )
            )
            .testTag("onboarding_step_${step.id}")
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
        ) {
            // Full-Card Ambient Motion Layer: spans the entire card edge-to-edge with counter-parallax
            OnboardingCardAmbientBackdrop(
                isActive = isActivePage,
                modifier = Modifier
                    .matchParentSize()
                    .offset {
                        IntOffset(
                            x = (pageOffset * 28.dp.toPx()).roundToInt(),
                            y = 0
                        )
                    }
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Circular Material 3 Icon Badge with leading parallax depth
                Surface(
                    shape = CircleShape,
                    color = if (alreadyGranted) MaterialTheme.colorScheme.tertiaryContainer
                    else MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(
                        width = 1.5.dp,
                        color = if (alreadyGranted) MaterialTheme.colorScheme.tertiary.copy(alpha = 0.35f)
                        else MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                    ),
                    modifier = Modifier
                        .size(64.dp)
                        .offset {
                            IntOffset(
                                x = (-pageOffset * 48.dp.toPx()).roundToInt(),
                                y = (abs(pageOffset) * 10.dp.toPx()).roundToInt()
                            )
                        }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = if (alreadyGranted) rememberVectorPainter(Icons.Default.CheckCircle) else iconForStep(step.id),
                            contentDescription = step.title,
                            tint = if (alreadyGranted) MaterialTheme.colorScheme.onTertiaryContainer
                            else MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                }

                // Single Crisp Title with mid-depth parallax
                Text(
                    text = step.title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .padding(horizontal = 22.dp)
                        .offset {
                            IntOffset(
                                x = (-pageOffset * 26.dp.toPx()).roundToInt(),
                                y = 0
                            )
                        }
                )

                Text(
                    text = step.explanation,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 24.dp)
                )

                // Full-width story animation directly on the card surface (no inner black card or border)
                OnboardingScene(
                    stepId = step.id,
                    isActive = isActivePage,
                    modifier = Modifier
                        .fillMaxWidth()
                        .offset {
                            IntOffset(
                                x = (pageOffset * 36.dp.toPx()).roundToInt(),
                                y = 0
                            )
                        }
                )

                // Always-Visible Inline Permission Pills with subtle trailing parallax
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp)
                        .offset {
                            IntOffset(
                                x = (-pageOffset * 18.dp.toPx()).roundToInt(),
                                y = (abs(pageOffset) * 6.dp.toPx()).roundToInt()
                            )
                        }
                        .testTag("onboarding_inline_badges_${step.id}")
                ) {
                    step.badgeLabels.forEach { badge ->
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            border = BorderStroke(
                                width = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant
                            )
                        ) {
                            Text(
                                text = badge,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                if (alreadyGranted) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        modifier = Modifier.padding(horizontal = 22.dp)
                    ) {
                        Text(
                            text = "Ready on this device",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PreConnectPermissionSheet(
    scopeTitle: String,
    missingItems: List<MissingRequirementItem>,
    onRecheckRequirements: () -> Unit,
    onContinueAnyway: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val runtimeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val denied = grants.filterValues { !it }.keys.map { it.substringAfterLast('.') }
        val grantedCount = grants.count { it.value }
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = if (denied.isEmpty()) com.omni.bridge.diagnostics.BugReportLevel.ACTIVITY else com.omni.bridge.diagnostics.BugReportLevel.WARNING,
            category = com.omni.bridge.diagnostics.BugReportCategory.SYSTEM,
            feature = "PreConnectPermissionSheet",
            summary = if (denied.isEmpty()) "Pre-connect permissions granted ($grantedCount)" else "Pre-connect permissions partially denied",
            detail = if (denied.isEmpty()) "" else "granted=$grantedCount denied=${denied.joinToString(",")}"
        )
        onRecheckRequirements()
    }
    val activityLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { onRecheckRequirements() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 540.dp)
                .fillMaxWidth()
                .align(Alignment.CenterHorizontally)
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .testTag("preconnect_permission_sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Enable Required Access for $scopeTitle",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            missingItems.forEach { item ->
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = item.explanation,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        FilledTonalButton(
                            onClick = {
                                when {
                                    item.runtimePermissions.isNotEmpty() ->
                                        runtimeLauncher.launch(item.runtimePermissions.toTypedArray())
                                    item.intentAction != null -> {
                                        val intent = Intent(item.intentAction).apply {
                                            if (item.usesPackageUri) data = Uri.parse("package:${context.packageName}")
                                        }
                                        runCatching { activityLauncher.launch(intent) }
                                    }
                                }
                            },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.testTag("enable_req_${item.id}")
                        ) { Text("Enable Now") }
                    }
                }
            }
            TextButton(
                onClick = onContinueAnyway,
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("preconnect_continue_anyway_button")
            ) { Text("Continue Anyway") }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun iconForStep(id: String): Painter = when (id) {
    "bluetooth_wifi" -> painterResource(R.drawable.ic_bluetooth_searching)
    "calls_contacts" -> rememberVectorPainter(Icons.Default.Call)
    "sms_otp" -> painterResource(R.drawable.ic_sms)
    "storage_files" -> painterResource(R.drawable.ic_folder_shared)
    else -> painterResource(R.drawable.ic_notifications_active)
}
