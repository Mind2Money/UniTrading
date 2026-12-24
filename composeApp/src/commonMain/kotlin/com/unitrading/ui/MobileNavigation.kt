package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

private class Destination(val id: Int, val label: String, val icon: () -> ImageVector, val selectedIcon: () -> ImageVector)

private val destinations = listOf(
    Destination(4, "账户", { AppIcons.AccountCircle }, { AppIcons.AccountCircle }),
    Destination(0, "行情", { AppIcons.TrendingUp }, { AppIcons.TrendingUp }),
    Destination(1, "图表", { AppIcons.Candlestick }, { AppIcons.CandlestickFilled }),
    Destination(3, "设置", { AppIcons.Settings }, { AppIcons.SettingsFilled }),
)

internal val MobileNavigationHeight = 64.dp

/** Bottom bar of compact windows: the 64dp bar leaves the chart more height than the 80dp default. */
@Composable
internal fun MobileNavigation(selected: Int, onSelect: (Int) -> Unit) {
    NavigationBar(Modifier.height(MobileNavigationHeight).testTag("mobile-navigation"), tonalElevation = 0.dp, windowInsets = WindowInsets(0, 0, 0, 0)) {
        destinations.forEach { destination ->
            val index = destination.id
            NavigationBarItem(selected == index, { onSelect(index) }, {
                Icon(if (selected == index) destination.selectedIcon() else destination.icon(), contentDescription = null)
            }, Modifier.testTag("nav-$index").then(if (index == 0) Modifier.guideAnchor(GuideTarget.PANELS) else Modifier),
                label = { Text(destination.label) }, alwaysShowLabel = true)
        }
    }
}

/** Side navigation once a compact window is at least 600dp wide (landscape phones, portrait tablets). */
@Composable
internal fun MobileNavigationRail(selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, dense: Boolean = false) {
    if (dense && LocalChartPlatform.current != ChartPlatform.DESKTOP) {
        val colors = MaterialTheme.colorScheme
        Column(modifier.width(52.dp).fillMaxHeight().background(colors.surfaceContainer).testTag("mobile-navigation"),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            destinations.forEach { destination ->
                val current = selected == destination.id
                Box(Modifier.weight(1f, fill = false).size(48.dp).clip(RoundedCornerShape(14.dp))
                    .selectable(current, role = Role.Tab) { onSelect(destination.id) }
                    .testTag("nav-${destination.id}")
                    .then(if (destination.id == 0) Modifier.guideAnchor(GuideTarget.PANELS) else Modifier),
                    contentAlignment = Alignment.Center) {
                    Box(Modifier.size(40.dp).background(if (current) colors.primaryContainer else colors.surfaceContainer,
                        RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                        Icon(if (current) destination.selectedIcon() else destination.icon(), destination.label,
                            Modifier.size(22.dp), tint = if (current) colors.onPrimaryContainer else colors.onSurfaceVariant)
                    }
                }
            }
        }
        return
    }
    NavigationRail(modifier.width(if (dense) 56.dp else 80.dp).testTag("mobile-navigation"), windowInsets = WindowInsets(0, 0, 0, 0)) {
        Spacer(Modifier.weight(1f))
        destinations.forEach { destination ->
            val index = destination.id
            NavigationRailItem(selected == index, { onSelect(index) }, {
                Icon(if (selected == index) destination.selectedIcon() else destination.icon(), contentDescription = destination.label)
            }, Modifier.testTag("nav-$index").then(if (index == 0) Modifier.guideAnchor(GuideTarget.PANELS) else Modifier),
                label = if (dense) null else { { Text(destination.label) } }, alwaysShowLabel = !dense)
        }
        Spacer(Modifier.weight(1f))
    }
}

@Composable
internal fun WideNavigation(selected:Int, onSelect:(Int)->Unit, left:Boolean, onHand:()->Unit) {
    val c=TradingColors
    if (!left) VerticalDivider(color=c.Border)
    Column(Modifier.width(55.dp).fillMaxHeight().background(c.Surface).padding(4.dp).testTag("mobile-navigation"),
        verticalArrangement=Arrangement.SpaceEvenly,horizontalAlignment=Alignment.CenterHorizontally) {
        destinations.forEach { item ->
            val chosen = selected==item.id
            val tone = if(chosen)c.Accent else c.Ink
            Column(Modifier.weight(1f,fill=false).fillMaxWidth().heightIn(max=57.dp)
                .clip(RoundedCornerShape(12.dp)).background(if(chosen)c.Selection else c.Surface)
                .testTag("nav-${item.id}").selectable(chosen,role=Role.Tab){ onSelect(item.id) },
                verticalArrangement=Arrangement.Center,horizontalAlignment=Alignment.CenterHorizontally) {
                Icon(if(chosen)item.selectedIcon() else item.icon(),null,Modifier.size(21.dp),tint=tone)
                WideLabel(LocalLanguage.current.render(item.label),size=11,color=tone,bold=chosen)
            }
        }
        IconButton(onHand,Modifier.size(45.dp).testTag("wide-switch-hand")) {
            Column(horizontalAlignment=Alignment.CenterHorizontally) {
                Icon(AppIcons.Sync, if(left)"切换右手模式" else "切换左手模式",Modifier.size(18.dp),tint=c.Muted)
                WideLabel(if(left) reviewText("左手","Left") else reviewText("右手","Right"),size=11,color=c.Muted)
            }
        }
    }
    if(left) VerticalDivider(color=c.Border)
}
