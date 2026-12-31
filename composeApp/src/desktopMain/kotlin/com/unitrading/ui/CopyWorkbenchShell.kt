package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.unitrading.app.*
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay

@Composable
internal fun CopyWorkspace(
    view: CopyView, selected: CopyGroup?, flagged: Set<String>, choose: (String) -> Unit,
    create: () -> Unit, logs: () -> Unit, switch: (() -> Unit)?, content: @Composable ColumnScope.() -> Unit,
) {
    val p = LocalWorkbenchPalette.current
    val t = copyWords()
    val navigation = LocalCopyDock.current?.navigation
    var query by remember(navigation) { navigation?.search ?: mutableStateOf("") }
    var hidden by remember { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }
    ChartFullscreenEffect(fullscreen)
    BoxWithConstraints(Modifier.fillMaxSize().testTag("copy-workspace").background(p.bg)) {
        val dpi = androidx.compose.ui.platform.LocalDensity.current
        val size = CopySizing(with(dpi) { constraints.maxWidth.toDp() }, with(dpi) { constraints.maxHeight.toDp() },
            LocalLanguage.current == UiLanguage.ENGLISH)
        var drawer by remember(size.drawer) { mutableStateOf(false) }
        @Composable fun groups() {
            WorkbenchGroups(view, selected, flagged, query, { query = it }, { drawer = false; choose(it) },
                { drawer = false; create() }, { drawer = false; logs() },
                switch?.let { action -> { drawer = false; action() } }, { drawer = false })
        }
        CompositionLocalProvider(LocalCopySizing provides size) {
            Row(Modifier.fillMaxSize().onPreviewKeyEvent {
                if (it.key != Key.Escape || !drawer && !fullscreen) return@onPreviewKeyEvent false
                if (it.type == KeyEventType.KeyDown) {
                    if (drawer) drawer = false else fullscreen = false
                }
                true
            }) {
                if (!size.drawer && !hidden) groups()
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    WorkbenchTop(view, selected, flagged.isNotEmpty(), logs, fullscreen, { fullscreen = !fullscreen }) {
                        if (size.drawer) drawer = true else hidden = !hidden
                    }
                    content()
                    if (selected == null) {
                        Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(AppIcons.CopyTrading, null, Modifier.size(42.dp), p.blue)
                            Spacer(Modifier.height(16.dp))
                            Text(t("让其他账户跟随主账户", "Follow a leader account"), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                            Text(t("连接 Tradovate 或 Rithmic 模拟账户，在启动时确认合约和额度。",
                                "Connect demo accounts on Tradovate or Rithmic. Review contracts and limits at start."),
                                Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = p.sub)
                            WorkbenchButton(t("新建复制组", "Create a group"), "plus", "copy-first-group", primary = true, onClick = create)
                        }
                    }
                }
            }
            if (drawer) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .24f)).clickable { drawer = false })
                Surface(Modifier.width(size.side).fillMaxHeight(), color = p.paper, shadowElevation = 8.dp) { groups() }
            }
        }
    }
}

@Composable
private fun WorkbenchTop(view: CopyView, group: CopyGroup?, alert: Boolean, logs: () -> Unit,
                         full: Boolean, fullscreen: () -> Unit, sidebar: () -> Unit) {
    val p = LocalWorkbenchPalette.current
    val size = LocalCopySizing.current
    val t = copyWords()
    val members = group?.members().orEmpty()
    val known = view.accounts.filter { it.account in members }
    val live = known.any { it.live }
    val demo = members.isNotEmpty() && known.size == members.size && !live
    val gap = if (size.width <= 760.dp) 10.dp else 14.dp
    Column(Modifier.background(p.paper).fillMaxWidth().height(size.header)) {
        Row(Modifier.fillMaxWidth().weight(1f).padding(start = size.inset - 6.dp, end = size.inset - 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(gap)) {
            Tool("panel", t("收起或展开侧栏", "Toggle sidebar"), "copy-open-groups", click = sidebar)
            VerticalDivider(Modifier.height(16.dp), color = p.border)
            Text(t("复制交易", "Copy trading"), fontSize = 15.sp, fontWeight = FontWeight.Bold, color = p.ink)
            DesktopHint(t("测试阶段，仅限模拟账户测试。关闭标签页不会暂停跟单。", "Testing only. Use demo accounts. Closing the tab keeps copying.")) {
                val ink = if (live) p.red else p.sub
                Row(Modifier.background(if (live) p.redBg else p.bg, RoundedCornerShape(5.dp)).padding(7.dp, 3.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    WorkbenchIcon(if (live) "warn" else "flask", ink, 14.dp)
                    Text(when {
                        live -> t("含实盘账户", "LIVE account")
                        demo -> t("模拟账户", "Demo accounts")
                        else -> t("测试阶段", "In testing")
                    }, color = ink, fontSize = 12.sp, lineHeight = 17.sp)
                }
            }
            Spacer(Modifier.weight(1f))
            if (view.archiveError) Text(t("日志保存失败", "Log save failed"), color = p.red, fontSize = 12.sp)
            if (size.width > 760.dp) {
                WorkbenchClock()
                VerticalDivider(Modifier.height(16.dp), color = p.border)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(if (size.width <= 760.dp) 5.dp else 10.dp)) {
                Tool("bell", t("日志与提醒", "Logs & alerts"), "copy-log-toggle", alert || view.archiveError, logs)
                Tool(if (full) "shrink" else "expand", t("切换全屏", "Toggle fullscreen"), "copy-fullscreen", click = fullscreen)
            }
        }
        HorizontalDivider(color = p.border)
    }
}

@Composable
private fun WorkbenchClock() {
    val p = LocalWorkbenchPalette.current
    val format = remember { DateTimeFormatter.ofPattern("HH:mm:ss") }
    var now by remember { mutableStateOf(ZonedDateTime.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000 - System.currentTimeMillis().mod(1000L))
            now = ZonedDateTime.now()
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WorkbenchIcon("clock", p.sub, 15.dp)
        Text(now.format(format), color = p.sub, fontSize = 13.sp)
        val zone = now.offset.id.removeSuffix(":00").replace("+0", "+").replace("-0", "-")
        Text(if (zone == "Z") "UTC" else "UTC$zone", color = p.dim, fontSize = 12.sp)
    }
}

@Composable
private fun Tool(icon: String, hint: String, tag: String, alert: Boolean = false, click: () -> Unit) {
    val p = LocalWorkbenchPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hover by interaction.collectIsHoveredAsState()
    DesktopHint(hint) {
        Box(Modifier.size(30.dp).clip(RoundedCornerShape(6.dp)).testTag(tag).hoverable(interaction)
            .background(if (hover) p.hover else Color.Transparent)
            .semantics { contentDescription = hint }.clickable(role = Role.Button, onClick = click),
            contentAlignment = Alignment.Center) {
            WorkbenchIcon(icon, if (hover) p.blue else p.sub, 18.dp)
            if (alert) StatusDot(p.red, Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 5.dp), size = 6.dp)
        }
    }
}

@Composable
private fun Brand(close: () -> Unit) {
    val p = LocalWorkbenchPalette.current
    val size = LocalCopySizing.current
    Row(Modifier.fillMaxWidth().height(size.header - 1.dp).padding(start = 20.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Canvas(Modifier.size(29.dp).background(Brush.linearGradient(listOf(lerp(p.primary, p.onPrimary, .14f), p.primary)), RoundedCornerShape(8.dp))) {
            val unit = this.size.width / 32
            fun bar(x: Float, y: Float, to: Float) =
                drawLine(p.onPrimary, Offset(x * unit, y * unit), Offset(x * unit, to * unit), 3.4f * unit, StrokeCap.Round)
            bar(8f, 14f, 19f)
            bar(13.4f, 10f, 23f)
            bar(18.8f, 13f, 19f)
            bar(24f, 8f, 14f)
        }
        Text("UniTrading", color = p.ink, fontSize = 20.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.8).sp)
        if (size.drawer) {
            Spacer(Modifier.weight(1f))
            Tool("close", copyWords()("收起复制组", "Close groups"), "copy-close-groups", click = close)
        }
    }
    HorizontalDivider(color = p.border)
}

@Composable
private fun WorkbenchGroups(view: CopyView, selected: CopyGroup?, flagged: Set<String>, query: String,
                            search: (String) -> Unit, choose: (String) -> Unit, create: () -> Unit,
                            logs: () -> Unit, switch: (() -> Unit)?, close: () -> Unit) {
    val p = LocalWorkbenchPalette.current
    val t = copyWords()
    val size = LocalCopySizing.current
    val pad = if (size.tight) 11.dp else 14.dp
    val short = size.height < 660.dp
    Row(Modifier.width(size.side).fillMaxHeight().background(p.paper).testTag("copy-groups")) {
        Column(Modifier.weight(1f)) {
            Brand(close)
            Spacer(Modifier.height(if (size.tight) 19.dp else 22.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = pad + 3.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(t("复制组", "Groups"), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text(view.groups.size.toString(), Modifier.background(p.bg, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp),
                    color = p.sub, fontSize = 12.sp, lineHeight = 19.sp)
                Spacer(Modifier.weight(1f))
                val label = t("新建复制组", "New copy group")
                DesktopHint(label) {
                    Box(Modifier.size(26.dp).clip(RoundedCornerShape(6.dp)).background(p.primary)
                        .semantics { contentDescription = label }.testTag("copy-new")
                        .clickable(role = Role.Button, onClick = create), contentAlignment = Alignment.Center) {
                        WorkbenchIcon("plus", p.onPrimary, 17.dp)
                    }
                }
            }
            Spacer(Modifier.height(15.dp))
            val shape = RoundedCornerShape(7.dp)
            Row(Modifier.fillMaxWidth().padding(horizontal = pad).background(p.soft, shape).border(1.dp, p.rule, shape)
                .height(34.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                WorkbenchIcon("search", p.dim, 15.dp)
                BasicTextField(query, { search(it.take(96)) }, Modifier.weight(1f).testTag("copy-groups-search"),
                    singleLine = true, textStyle = MaterialTheme.typography.bodySmall.copy(color = p.ink, fontSize = 13.sp),
                    cursorBrush = SolidColor(p.blue), decorationBox = { input ->
                        Box {
                            if (query.isEmpty()) Text(t("搜索组名或合约", "Group or contract"), color = p.dim,
                                fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            input()
                        }
                    })
                if (query.isNotEmpty()) Icon(AppIcons.Close, t("清除搜索", "Clear search"),
                    Modifier.size(16.dp).clickable { search("") }, p.dim)
            }
            val groups = view.groups.filter { g ->
                val q = query.trim()
                g.name.contains(q, true) || view.trialSetups[g.id]?.scope.orEmpty().any { it.contains(q, true) } ||
                    view.bound[g.master].orEmpty().any { it.contains(q, true) }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = pad), contentPadding = PaddingValues(vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(groups, key = { it.id }) { g ->
                    GroupTile(g, view, g.id == selected?.id, g.id in flagged) { choose(g.id) }
                }
                if (groups.isEmpty() && query.isNotBlank()) item {
                    Text(t("未找到复制组", "No matching groups"), Modifier.padding(10.dp), color = p.sub, fontSize = 13.sp)
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 15.dp).padding(bottom = if (short) 5.dp else 15.dp)) {
                if (!short) Channels(view)
                if (switch != null) SideAction("swap", t("切换主账户", "Switch leader"), "copy-open-leaders", switch)
                ModalHelp("16-01") { _, show ->
                    SideAction("help", t("操作指南", "Guide"), "copy-guide", show)
                }
                SideAction("log", t("日志与提醒", "Logs & alerts"), "copy-side-logs", logs)
            }
        }
        VerticalDivider(color = p.border)
    }
}

@Composable
private fun SideAction(icon: String, text: String, tag: String, click: () -> Unit) {
    val p = LocalWorkbenchPalette.current
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    val ink = if (hover) p.blue else p.sub
    Row(Modifier.fillMaxWidth().height(39.dp).testTag(tag).clip(RoundedCornerShape(7.dp))
        .background(if (hover) p.hover else Color.Transparent)
        .clickable(interactionSource = source, indication = LocalIndication.current, role = Role.Button, onClick = click)
        .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        WorkbenchIcon(icon, ink, 16.dp)
        Text(text, color = ink, fontSize = 13.sp, lineHeight = 19.sp, letterSpacing = 0.sp, maxLines = 1)
    }
}

@Composable
private fun Channels(view: CopyView) {
    val p = LocalWorkbenchPalette.current
    val channels = view.accounts.groupBy { it.channel(it.account).substringBefore(" · ").let { name ->
        if (name.startsWith("TDV", true) || name.startsWith("Tradovate", true)) "Tradovate"
        else if (name.startsWith("Rithmic", true)) "Rithmic" else name
    } }
    if (channels.isEmpty()) return
    Column(Modifier.padding(horizontal = 3.dp).padding(bottom = 13.dp)) {
        Column(Modifier.padding(horizontal = 5.dp).padding(bottom = 12.dp)) {
            Text(copyWords()("交易通道", "Connections"), Modifier.padding(bottom = 9.dp), fontSize = 12.sp, color = p.dim)
            Column(Modifier.heightIn(max = 93.dp).verticalScroll(rememberScrollState())) {
                channels.forEach { (name, accounts) ->
                    val color = if (accounts.all { it.ready }) p.green else if (accounts.any { it.ready }) p.amber else p.dim
                    Row(Modifier.fillMaxWidth().height(31.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        StatusDot(color, size = 7.dp)
                        Text(name, Modifier.weight(1f), fontSize = 13.sp, color = p.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        WorkbenchIcon("signal", color, 15.dp)
                    }
                }
            }
        }
        HorizontalDivider(color = p.rule)
    }
}

@Composable
private fun GroupTile(g: CopyGroup, view: CopyView, selected: Boolean, flagged: Boolean, click: () -> Unit) {
    val p = LocalWorkbenchPalette.current
    val size = LocalCopySizing.current
    val t = copyWords()
    val symbol = view.trialSetups[g.id]?.symbol ?: view.bound[g.master]?.sorted()?.firstOrNull()
    val product = symbol?.let { (copyDelivery(it)?.dropLast(5) ?: it).take(4) }
    val (hue, bg) = when (product) {
        "ES", "MES" -> lerp(p.blue, p.red, .38f) to lerp(p.paper, lerp(p.blue, p.red, .38f), .12f)
        "GC", "MGC" -> p.amber to p.amberBg
        else -> p.blue to p.blueBg
    }
    val total = remember(g, view.pnl) { view.groupPnl(g).total }
    val shape = RoundedCornerShape(9.dp)
    val interaction = remember { MutableInteractionSource() }
    val hover by interaction.collectIsHoveredAsState()
    Row(Modifier.fillMaxWidth().height(when { size.tight -> 69; size.large -> 74; else -> 71 }.dp).clip(shape)
        .background(when { selected -> p.blueBg; hover -> p.soft; else -> p.paper })
        .border(1.dp, if (selected) p.blueLine else Color.Transparent, shape).hoverable(interaction)
        .clickable(role = Role.Button, onClick = click).testTag("copy-select-${g.id}")
        .padding(horizontal = when { size.tight -> 9; size.large -> 14; else -> 11 }.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (size.tight) 8.dp else 10.dp)) {
        val tint = if (selected) p.onPrimary else hue
        Box(Modifier.size(35.dp, 36.dp).clip(shape).then(if (selected)
            Modifier.background(Brush.linearGradient(listOf(lerp(p.primary, p.onPrimary, .14f), p.primary))) else Modifier.background(bg)),
            contentAlignment = Alignment.Center) {
            if (product == null) WorkbenchIcon("copy", tint, 17.dp)
            else Text(product, fontSize = if (product.length > 2) 12.sp else 14.sp, letterSpacing = (-.45).sp,
                color = tint, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(g.name, Modifier.weight(1f), fontSize = 14.sp, lineHeight = 20.sp, color = if (selected) p.blue else p.ink,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                StatusDot(when { flagged -> p.amber; g.id in view.active -> p.green; else -> p.dim }, size = 7.dp)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val n = g.followers.size
                val text = if (size.large) 13.sp else 12.sp
                Text(t("$n 个跟单", "$n linked"), Modifier.weight(1f), fontSize = text, lineHeight = 17.sp,
                    color = p.sub, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(workbenchMoney(total), color = p.tone(total), fontWeight = FontWeight.Medium, fontSize = text,
                    lineHeight = 17.sp, letterSpacing = (-.18).sp, maxLines = 1)
            }
        }
    }
}
