package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.datetime.LocalDate

internal val LocalStatementPicker = staticCompositionLocalOf { false }

internal class AnalysisHistory(
    val book: HistoryBook, val scope: LedgerAccount, val supported: Boolean, val working: Boolean,
    val feedback: HistoryResult?, val refresh: (String?, HistoryRange) -> Unit,
    val preview: suspend (String, AnalysisSnapshot) -> StatementPreview,
    val confirm: suspend (String, StatementPreview, AnalysisSnapshot) -> HistoryResult,
)

@Composable
internal fun rememberAnalysisHistory(
    store: AnalyticsHistoryStore, provider: AnalyticsHistoryProvider?, scope: LedgerAccount,
    rows: List<ClosedTrade>, fills: List<Execution>,
): AnalysisHistory = key(store, scope.broker.id, scope.accountId) {
    val books by store.books.collectAsState()
    val latestRows by rememberUpdatedState(rows)
    val latestFills by rememberUpdatedState(fills)
    val book = books[scope.broker.id]?.get(scope.accountId) ?: HistoryBook()
    val jobs = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var result by remember { mutableStateOf<HistoryResult?>(null) }
    LaunchedEffect(store) {
        try { store.load() } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { result = HistoryResult.FAILED }
        finally { loading = false }
    }
    AnalysisHistory(book, scope, provider != null, loading, result, refresh = { symbol, range ->
        if (!loading) {
            loading = true
            result = null
            jobs.launch {
                try { result = store.check(scope, symbol, range, provider) { latestRows } }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { result = HistoryResult.FAILED }
                finally { loading = false }
            }
        }
    }, preview = { text, data ->
        withContext(Dispatchers.Default) {
            previewStatement(text, scope, data.currency, data.prices, mergeHistory(latestRows, book.trades).rows,
                latestFills + book.executions)
        }
    }, confirm = { text, checked, data ->
        store.confirm(scope, checked, text, data.currency, data.prices, { latestRows }, { latestFills })
    })
}

@Composable
internal fun dateBasisName(basis: DateBasis) = when (basis) {
    DateBasis.BROKER -> reviewText("券商交易日", "Broker trade date")
    DateBasis.EXCHANGE -> reviewText("交易所时段", "Exchange session")
    DateBasis.TEMPLATE -> reviewText("本地交易时段", "Local session template")
    DateBasis.CALENDAR -> reviewText("自然日", "Calendar day")
    DateBasis.FALLBACK -> reviewText("交易日待核对 · 暂按芝加哥自然日", "Unresolved session · Chicago calendar")
}

@Composable
internal fun coverageExplanation(status: DateCoverage?) = when (status) {
    DateCoverage.CLOSED -> reviewText("交易所休市 · 无法据此判断账户成交", "Market closed · Account history is separate")
    DateCoverage.FUTURE -> reviewText("时段尚未开始", "Session has not started")
    DateCoverage.FILLS -> reviewText("有成交，未见已配对平仓。请在交易明细核对。", "Fills found without a loaded close. Review the ledger.")
    DateCoverage.VERIFIED -> reviewText("已核实成交覆盖 · 净额以已确认费用为准", "Fill coverage verified · Net results require confirmed fees")
    DateCoverage.EMPTY -> reviewText("无交易 · 已覆盖完整时段且成交为零", "No trades · Full interval verified with zero fills")
    DateCoverage.PARTIAL -> reviewText("覆盖不完整 · 仅汇总已知净额", "Partial coverage · Known net results only")
    else -> reviewText("历史未覆盖 · 不能确定当天是否有交易", "History missing · Activity is unknown")
}

@Composable
private fun gapText(issue: HistoryGap?) = when (issue) {
    HistoryGap.UNAVAILABLE -> reviewText("当前连接不支持补查", "History unavailable on this connection")
    HistoryGap.FAILED -> reviewText("查询失败，保留原记录", "Request failed. Existing records retained")
    HistoryGap.RATE_LIMIT -> reviewText("通道限流，稍后重试", "Rate limited. Try later")
    HistoryGap.NO_PERMISSION -> reviewText("没有该账户历史权限", "History access denied")
    HistoryGap.WINDOW -> reviewText("超出可查时间或当前时段未完成", "Outside the accessible or completed interval")
    HistoryGap.PARTIAL -> reviewText("仅返回部分记录", "Partial response")
    HistoryGap.MISSING_LEG -> reviewText("开平成交资料不完整", "Incomplete execution pair")
    HistoryGap.POSITION -> reviewText("期初持仓或重放净持仓无法核实", "Starting or replayed position not verified")
    HistoryGap.UNKNOWN_COVERAGE -> reviewText("通道未证明历史完整，保留缺口", "Provider did not certify full coverage")
    HistoryGap.CONFLICT -> reviewText("编号、数量或金额冲突，保留原记录", "Conflicting evidence. Existing records retained")
    null -> reviewText("返回时段已核实", "Returned interval verified")
}

@Composable
internal fun analysisCoverageCaption(data: AnalysisSnapshot): String {
    val checked = data.coverage.values.count { it == DateCoverage.EMPTY || it == DateCoverage.VERIFIED }
    val open = data.coverage.values.count { it == DateCoverage.MISSING || it == DateCoverage.PARTIAL || it == DateCoverage.FILLS }
    return reviewText("本月已核实 $checked 天 · 待核对 $open 天", "Month · $checked verified · $open to check")
}

@Composable
internal fun HistoryActions(data: AnalysisSnapshot, select: (LocalDate?) -> Unit) {
    val history = data.history ?: return
    val c = TradingColors
    val range = remember(data.dates, data.symbol, data.month, data.day) { data.dates.range(data.month, data.day, data.symbol) }
    val last = range?.let { history.book.last(data.symbol, it) }
    val title = data.day?.toString() ?: data.month.toString().take(7)
    var showStatement by remember { mutableStateOf(false) }
    AnalysisPanel(Modifier.testTag("history-panel")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AnalysisTitle(reviewText("历史补查", "History") + " · $title", Modifier.weight(1f))
            if (data.day != null) AnalysisLabel(reviewText("切回整月", "Whole month"),
                Modifier.testTag("history-month").clickable { select(null) }.padding(6.dp), c.Accent)
        }
        AnalysisLabel((data.symbol ?: reviewText("全部合约", "All contracts")) + " · " + data.name + " · " + data.zone.id,
            Modifier.padding(vertical = 5.dp))
        val hint = when {
            !history.supported -> gapText(HistoryGap.UNAVAILABLE)
            history.scope.broker.environment in listOf(BrokerEnvironment.RITHMIC_LIVE, BrokerEnvironment.RITHMIC_PAPER, BrokerEnvironment.RITHMIC_TEST) ->
                reviewText("Rithmic 仅补查最近 7 天。回放持仓核对通过后才补入平仓。", "Rithmic checks the last seven days. Closes require a matching position.")
            else -> reviewText("TDV 仅返回可见配对，不能据空列表判定无交易。", "TDV returns visible pairs. An empty list cannot certify no trades.")
        }
        AnalysisLabel(hint)
        if (last != null) {
            val span = timestamp(last.fromMs, data.zone) + " – " + timestamp(last.untilMs - 1, data.zone)
            val page = if (last.pagesComplete) reviewText("翻页完成", "Pages complete") else reviewText("完整性未证实", "Not verified")
            AnalysisLabel(span, Modifier.padding(top = 6.dp), c.Ink)
            AnalysisLabel(reviewText("${last.pages} 页 · $page · ${last.fills} 笔成交", "${last.pages} pages · $page · ${last.fills} fills"))
            AnalysisLabel(gapText(last.gap), Modifier.testTag("history-gap"), if (last.complete) c.UpText else c.Caution)
        }
        if (data.conflicts > 0) AnalysisLabel(reviewText("${data.conflicts} 笔与已加载记录冲突，未重复计入。", "${data.conflicts} conflicts excluded."), color = c.Caution)
        val message = when (history.feedback) {
            HistoryResult.COOLDOWN -> reviewText("刚刚查询过，请稍后再试。", "Recent request. Please retry later.")
            HistoryResult.COVERED -> reviewText("所选时段在缓存保留期内的部分已完整覆盖。", "The part of this interval within retention is already covered.")
            HistoryResult.EXPIRED -> reviewText("所选时段已超出缓存保留期，未发起补查。", "This interval has expired. No request was sent.")
            HistoryResult.EMPTY -> reviewText("所选时段尚未开始。", "Interval has not started.")
            HistoryResult.BUSY -> reviewText("此登录正在补查。", "This login has a request in progress.")
            HistoryResult.FAILED -> reviewText("读取或保存历史失败，请检查本地存储。", "Unable to read or save local history.")
            HistoryResult.STALE -> reviewText("账户已变化，请重新查询。", "Account changed. Check again.")
            else -> null
        }
        if (message != null) AnalysisLabel(message, Modifier.padding(top = 4.dp), c.Caution)
        Row(Modifier.fillMaxWidth().padding(top = 9.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HistoryButton(if (history.working) reviewText("读取中…", "Reading…") else reviewText("补查缺口", "Check gaps"),
                "history-check", !history.working && history.supported && range != null) {
                if (range != null) history.refresh(data.symbol, range)
            }
            HistoryButton(reviewText("导入对账单", "Import CSV"), "statement-open", !history.working, false) { showStatement = true }
        }
        AnalysisLabel(reviewText("本机分析缓存保留 6 个月，仅补查保留期内的记录。清除已保存的登录时一并清除。",
            "Local analysis keeps six months of records. Checks cover this period only. Forgetting saved logins clears these records."),
            Modifier.padding(top = 7.dp))
    }
    if (showStatement) StatementDialog(history, data) { showStatement = false }
}

@Composable
private fun HistoryButton(label: String, tag: String, enabled: Boolean, primary: Boolean = true, click: () -> Unit) {
    val c = TradingColors
    val tint = if (enabled) c.Accent else c.Muted
    Text(label, Modifier.clip(RoundedCornerShape(6.dp)).background(if (primary) tint.copy(alpha = .15f) else c.Shell)
        .testTag(tag).clickable(enabled = enabled, onClick = click).padding(horizontal = 12.dp, vertical = 10.dp),
        color = tint, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun StatementDialog(history: AnalysisHistory, data: AnalysisSnapshot, dismiss: () -> Unit) {
    val c = TradingColors
    var input by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<StatementPreview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var sample by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    val jobs = rememberCoroutineScope()
    val failed = reviewText("无法读取或保存，请检查文件和本地存储。", "Could not read or save. Check the file and local storage.")
    val invalid = reviewText("数据已变化，请重新预览。", "Data changed. Preview again.")
    val saved = reviewText("新增记录已导入。当前日期筛选可能隐藏部分记录。", "Added locally. Date filters may hide records.")
    fun edit(text: String) {
        preview = null
        feedback = null
        input = text.take(2_000_001)
    }
    Dialog(onDismissRequest = { if (!busy) dismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.safeDrawingPadding().padding(12.dp).widthIn(max = 820.dp).heightIn(max = 800.dp).fillMaxSize()
            .testTag("statement-dialog"), color = c.Shell, shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AnalysisTitle(reviewText("导入对账单", "Import statement"), Modifier.weight(1f))
                    HistoryButton(reviewText("关闭", "Close"), "statement-close", !busy, false, dismiss)
                }
                val checked = preview
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    item {
                        SelectionContainer {
                            AnalysisLabel("${history.scope.broker.id}  ·  ${history.scope.accountId}  ·  ${data.currency}", color = c.Ink)
                        }
                        AnalysisLabel(reviewText("仅支持下方标准 UTF-8 CSV 格式，每行一笔平仓。仅新增项会写入，无法证明整日覆盖。",
                            "Use the UTF-8 CSV schema below, one close per row. Only additions are saved. Statements do not certify day coverage."))
                    }
                    if (checked == null) {
                        item {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CompositionLocalProvider(LocalStatementPicker provides true) {
                                    val files = rememberTemplateFiles({ result ->
                                        val text = runCatching { result.getOrThrow().decodeToString(throwOnInvalidSequence = true) }.getOrNull()
                                        if (text == null) feedback = failed else edit(text)
                                    }, {})
                                    HistoryButton(reviewText("选择 CSV", "Choose CSV"), "statement-file", !busy, false, files.read)
                                }
                                HistoryButton(reviewText("格式示例", "Schema"), "statement-example", !busy, false) { sample = !sample }
                            }
                        }
                        if (sample) item {
                            SelectionContainer { AnalysisLabel(STATEMENT_SAMPLE, Modifier.horizontalScroll(rememberScrollState()), c.Ink) }
                            AnalysisLabel(reviewText("按实际登录、子账户和完整合约填写。时间须含时区，数量以手计。可分批导入，每批最多 5,000 笔。",
                                "Use the exact login, account and contract. Include time offsets. Sizes in lots. Up to 5,000 rows."))
                        }
                        item {
                            OutlinedTextField(input, { edit(it) }, enabled = !busy, maxLines = 8,
                                modifier = Modifier.fillMaxWidth().testTag("statement-input"),
                                placeholder = { Text(reviewText("粘贴含表头的 CSV …", "Paste CSV including header…"), color = c.Muted) },
                                textStyle = LocalTextStyle.current.copy(color = c.Ink, fontSize = 12.sp))
                        }
                    } else {
                        item {
                            val labels = listOf(reviewText("新增", "Add"), reviewText("更正", "Correction"),
                                reviewText("重复", "Duplicate"), reviewText("冲突", "Conflict"))
                            AnalysisTitle(StatementStatus.entries.mapIndexed { i, s -> "${labels[i]} ${checked.count(s)}" }.joinToString("   "),
                                Modifier.testTag("statement-counts"))
                        }
                        items(checked.rows) { record ->
                            val row = record.trade
                            AnalysisPanel {
                                AnalysisLabel("#${record.line}   " + record.reason, color = when (record.status) {
                                    StatementStatus.ADD -> c.UpText
                                    StatementStatus.DUPLICATE -> c.Muted
                                    else -> c.Caution
                                })
                                if (row != null) AnalysisLabel("${row.symbol}  ·  ${row.id}  ·  ${timestamp(row.closedAtMs, data.zone)}  ·  " +
                                    (row.netPnlMicros?.let { money(it, true) } ?: "—"), color = c.Ink)
                            }
                        }
                    }
                }
                feedback?.let { AnalysisLabel(it, Modifier.testTag("statement-feedback"), c.Ink) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (checked == null) HistoryButton(reviewText("预览核对", "Preview"), "statement-preview", !busy && input.isNotBlank()) {
                        busy = true
                        jobs.launch {
                            try { preview = history.preview(input, data); feedback = null }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { feedback = failed }
                            finally { busy = false }
                        }
                    } else {
                        HistoryButton(reviewText("返回修改", "Edit"), "statement-edit", !busy, false) { preview = null; feedback = null }
                        HistoryButton(reviewText("确认新增 ${checked.additions.size} 笔", "Add ${checked.additions.size}"), "statement-confirm",
                            !busy && checked.additions.isNotEmpty()) {
                            busy = true
                            jobs.launch {
                                try {
                                    if (history.confirm(input, checked, data) == HistoryResult.SAVED) {
                                        edit("")
                                        feedback = saved
                                    } else { preview = null; feedback = invalid }
                                } catch (cancel: CancellationException) { throw cancel }
                                catch (_: Exception) { feedback = failed }
                                finally { busy = false }
                            }
                        }
                    }
                }
            }
        }
    }
}
