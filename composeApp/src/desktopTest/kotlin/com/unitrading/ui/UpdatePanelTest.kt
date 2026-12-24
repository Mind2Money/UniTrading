package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class UpdatePanelTest {
    private val notes = """
        ## 简体中文
        - 桌面端优先复用本地文件，减少更新下载量。
        - 图表可以分别设置顶部、底部和右侧留白。
        - 社区支持搜索用户、关注作者和查看公开脚本。
        ## English
        - Reuse unchanged files to reduce desktop downloads.
        - Customize the top, bottom and right chart margins.
        ## Commits
        - private details
    """.trimIndent()

    @Test fun highlightsAreLocalizedAndNeverIncludeTheCommitLog() {
        assertEquals(3, releaseHighlights(notes, false).size)
        assertEquals(2, releaseHighlights(notes, true).size)
        assertTrue(releaseHighlights(notes, true).all { it.endsWith(".") })
    }

    @Test fun availableDownloadingAndVerified() = runDesktopComposeUiTest(width = 534, height = 452) {
        val idx = ReleasePackage("v1.9.8", "index", emptyList(), 54978, "")
        val pkg = idx.copy(name = "Windows.zip", bytes = 187262073, index = idx)
        val release = AppRelease(pkg.version, "https://github.com/Mind2Money/UniTrading/releases", pkg, notes)
        var state by mutableStateOf<UpdateProgress>(UpdateProgress.Idle)
        var dark by mutableStateOf(false)
        val output = System.getenv("UT_UPDATE_PREVIEW")?.let(::File)
        val total = 15594871L
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalLanguage provides UiLanguage.CHINESE) {
                TradingTheme(ThemeSettings(preset = if (dark) ThemePreset.DARK else ThemePreset.LIGHT)) {
                    Box(Modifier.fillMaxSize().background(TradingColors.Shell), contentAlignment = Alignment.Center) {
                        UpdatePanel(release, "1.9.7", UpdateInstall.RESTART, state, null, state != UpdateProgress.Idle,
                            {}, {}, {}, { state = UpdateProgress.Downloading(pkg.version, total * 64 / 100, total, TransferMode.INCREMENTAL) })
                    }
                }
            }
        }
        fun capture(key: String) {
            if (output != null) ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(output, "$key.png"))
        }
        onNodeWithText("发现新版本 v1.9.8").assertIsDisplayed()
        capture("available")
        runOnIdle { dark = true }
        capture("dark")
        runOnIdle { dark = false }
        onNodeWithTag("startup-update-install").performClick()
        onNodeWithText("正在下载增量更新").assertIsDisplayed()
        capture("transfer")
        runOnIdle { state = UpdateProgress.Ready(pkg.version, total) }
        onNodeWithText("重启并更新").assertIsDisplayed()
        onNodeWithText("节省流量").assertIsDisplayed()
        capture("ready")
    }
}
