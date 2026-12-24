package com.unitrading.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState

/** The handle owns vertical drags. Scrolling long rules or history never dismisses the sheet. */
@Composable
internal fun PhoneAlertSheet(onClose: () -> Unit, content: @Composable () -> Unit) {
    val c = TradingColors
    val density = LocalDensity.current
    val keyboard = WindowInsets.ime.getBottom(density) > 0
    var expanded by rememberSaveable { mutableStateOf(false) }
    var drag by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    fun lower() { if (expanded) expanded = false else onClose() }
    NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = !keyboard, onBackCompleted = { lower() })
    BoxWithConstraints(Modifier.fillMaxSize().imePadding().navigationBarsPadding(),
        contentAlignment = Alignment.BottomCenter) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .06f)).clickable(
            interactionSource = remember { MutableInteractionSource() }, indication = null,
            onClickLabel = LocalLanguage.current.render("关闭"), onClick = onClose))
        val partial = maxHeight * (if (maxHeight < 530.dp) .85f else .63f)
        val full = if (keyboard) maxHeight else maxHeight * .94f
        val target = if (keyboard || expanded) full else partial
        val requested = (target - with(density) { drag.toDp() }).coerceIn(minOf(160.dp, full), full)
        val height by animateDpAsState(if (entered) requested else 0.dp,
            if (dragging) snap() else tween(175), label = "phone-alert-height")
        val handleLabel = if (expanded) reviewText("收起警报面板", "Collapse alerts")
            else reviewText("展开警报面板", "Expand alerts")
        Surface(Modifier.fillMaxWidth().height(height).testTag("phone-alert-sheet"),
            color = c.Surface, contentColor = c.Ink, shadowElevation = 10.dp,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
            Column {
                if (!keyboard) Box(Modifier.fillMaxWidth().height(30.dp).testTag("phone-alert-handle")
                    .semantics { contentDescription = handleLabel }
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .draggable(rememberDraggableState { dy -> drag += dy }, Orientation.Vertical,
                        onDragStarted = { dragging = true; drag = 0f },
                        onDragStopped = {
                            val threshold = with(density) { 32.dp.toPx() }
                            when {
                                drag < -threshold -> expanded = true
                                drag > threshold -> lower()
                            }
                            dragging = false
                            drag = 0f
                        }), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(40.dp, 4.dp).background(c.Muted.copy(alpha = .38f), RoundedCornerShape(2.dp)))
                }
                Box(Modifier.weight(1f).fillMaxWidth()) { content() }
            }
        }
    }
}
