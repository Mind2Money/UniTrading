package com.unitrading.chart

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.graphics.vector.ImageVector
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.launch
import kotlin.math.abs

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun <T : Any> PhoneChartWheel(current: T, frames: List<T>, tag: String, label: (T) -> String,
    dismiss: () -> Unit, more: (() -> Unit)? = null, icon: ((T) -> ImageVector)? = null, choose: (T) -> Unit) {
    Dialog(onDismissRequest = dismiss) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface) {
            BoxWithConstraints(Modifier.widthIn(max = 320.dp).padding(12.dp)) {
                val rows = if (maxHeight < 348.dp) 3 else 5
                val row = minOf(48.dp, (maxHeight - 60.dp).coerceAtLeast(90.dp) / rows.toFloat())
                val initial = frames.indexOf(current).coerceAtLeast(0)
                val state = rememberLazyListState(initial)
                val scope = rememberCoroutineScope()
                val center by remember(state, initial, frames) {
                    derivedStateOf {
                        val info = state.layoutInfo
                        val mid = (info.viewportStartOffset + info.viewportEndOffset) / 2
                        info.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2 - mid) }?.index ?: initial
                    }
                }
                Column {
                    Box(Modifier.fillMaxWidth().height(row * rows.toFloat()), contentAlignment = Alignment.Center) {
                        Box(Modifier.fillMaxWidth().height(row).background(
                            MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.medium))
                        LazyColumn(state = state, flingBehavior = rememberSnapFlingBehavior(state),
                            contentPadding = PaddingValues(vertical = row * (rows / 2).toFloat()),
                            modifier = Modifier.fillMaxSize().testTag(tag)) {
                            itemsIndexed(frames) { index, frame ->
                                val distance = abs(index - center)
                                Box(Modifier.fillMaxWidth().height(row).semantics { selected = distance == 0 }
                                    .testTag(tag + "-" + index).clickable {
                                        if (distance == 0 && !state.isScrollInProgress) choose(frame)
                                        else scope.launch { state.animateScrollToItem(index) }
                                    }, contentAlignment = Alignment.Center) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (icon != null) Icon(icon(frame), null, Modifier.size(18.dp))
                                        Text(label(frame), maxLines = 1,
                                        style = if (distance == 0) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = when (distance) {
                                            0 -> 1f
                                            1 -> .52f
                                            else -> .24f
                                        }))
                                    }
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = dismiss) { Text("取消") }
                        if (more != null) TextButton(onClick = more) { Text("更多") }
                        TextButton(enabled = !state.isScrollInProgress, onClick = { choose(frames[center]) }) { Text("确定") }
                    }
                }
            }
        }
    }
}
