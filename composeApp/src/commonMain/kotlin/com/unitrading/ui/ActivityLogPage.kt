package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.runtime.*
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.clickable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import com.unitrading.broker.ActivityEvent
import com.unitrading.chart.dateTime

internal data class ReviewActivity(val time: Long, val text: String, val phase: CloseNoticePhase?)

@Composable
internal fun ActivityLogPage(
    accountName: String,
    events: List<ActivityEvent>,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    checks: List<ReviewActivity> = emptyList(),
) {
    Column(modifier.background(TradingColors.Surface).testTag("activity-page")) {
        PageTopBar("活动记录", accountName, onBack = onBack, backTag = "activity-back")
        if (desktopReview) {
            var query by remember(accountName) { mutableStateOf("") }
            var filter by remember(accountName) { mutableIntStateOf(0) }
            Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                PanelSearch(query, reviewText("合约或关键字", "Contract or keyword"), "activity-search") { query = it }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(reviewText("全部","All"), reviewText("待核对","Check"), reviewText("已完成","Verified")).forEachIndexed { i,label ->
                        FilterChip(filter == i, { filter = i }, label = { Text(label) })
                    }
                }
            }
            // Broker events only carry free text. Never infer a successful order from a substring.
            val rows = (events.map { ReviewActivity(it.timeMs, it.message, null) } + checks)
                .filter { it.text.contains(query.trim(), true) && (filter == 0 ||
                    it.phase != null && (it.phase == CloseNoticePhase.CLEAR) == (filter == 2)) }
                .sortedByDescending { it.time }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("activity-list")) {
                if (rows.isEmpty()) item { Text(reviewText("暂无匹配记录", "No matching records"), Modifier.padding(16.dp)) }
                items(rows) { row ->
                    var expanded by remember(row) { mutableStateOf(false) }
                    Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${dateTime(row.time)} UTC", color = TradingColors.Muted, style = MaterialTheme.typography.labelMedium)
                        row.phase?.let {
                            if (it == CloseNoticePhase.CLEAR) ReviewLabel(reviewText("已核对","Verified"), TradingColors.Profit)
                            else ReviewLabel(reviewText("待核对","Needs review"), TradingColors.Caution)
                        }
                        Text(row.text, maxLines = if (expanded) Int.MAX_VALUE else 3,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                    DividerLine()
                }
            }
        } else LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("activity-list")) {
            if (events.isEmpty()) item { EmptyState("暂无活动", "这里记录交易指令、触发情况和拒绝原因。", icon = AppIcons.History) }
            items(events.asReversed()) { event ->
                ListItem(headlineContent = { Text(event.message) }, overlineContent = { Text("${dateTime(event.timeMs)} UTC") },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent))
                DividerLine()
            }
        }
    }
}
