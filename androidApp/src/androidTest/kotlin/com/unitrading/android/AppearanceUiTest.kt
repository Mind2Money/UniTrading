package com.unitrading.android

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.DesktopPanel
import com.unitrading.app.OrderPanelLayout
import com.unitrading.app.ProductionLicenseKeys
import com.unitrading.app.TradingRuntime
import com.unitrading.app.ThemePreset
import com.unitrading.app.ThemeSettings
import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.Clock
import com.unitrading.ui.TradingScreen
import com.unitrading.ui.LicenseGate
import com.unitrading.app.LicenseController
import com.unitrading.app.OfflineLicenseVerifier
import com.unitrading.app.LicenseKey
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Only runs in the isolated credentialtest package with synthetic chart/account data. */
class AppearanceUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation
    // CI emulators render with SwiftShader, where the first Compose frame alone can take several seconds, and the
    // system accessibility service stays contended for ~15 s after the test APKs are installed.
    private val uiTimeoutMs = 60_000L
    private fun idle() { instrumentation.waitForIdleSync(); automation.waitForIdle(300, 5000) }

    private fun awaitActivationButton(scenario: ActivityScenario<MainActivity>) {
        // Some emulator keyboards cover most of the display. Dismiss the IME
        // if needed, then require the visible button and use its actual tap target.
        if (node("验证并进入") == null) {
            scenario.onActivity { activity ->
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    activity.window.insetsController?.hide(android.view.WindowInsets.Type.ime())
                }
            }
            idle()
        }
        awaitText("验证并进入")
    }

    @Test fun firstLaunchStaysOnActivationScreen() {
        check(instrumentation.targetContext.packageName.endsWith(".credentialtest"))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitText("输入授权码")
            SystemClock.sleep(5000)
            idle()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            awaitActivationButton(scenario)
        }
    }

    // Exercise the real gate and verifier with a test-only entitlement in the instrumentation APK.
    @Test fun freshActivationEntersLoginAndRestoresOnRelaunch() {
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".credentialtest"))
        val store = AndroidCredentialStore(context, "ui-test-license.enc", "unitrading.test.fresh")
        val key = LicenseKey("instrumentation-only", "000102030405060708090a0b0c0d0e0f", 10000,
            "d22ac207283edd68861ce3ea84ac832dea0b1eeec0a786c90c1fa6e1996298ac")
        runBlocking { store.clear() }
        try {
            repeat(2) { attempt ->
                val controller = LicenseController(store, OfflineLicenseVerifier(listOf(key)))
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { activity ->
                        val model = ViewModelProvider(activity)[TradingRuntimeModel::class.java]
                        activity.setContent {
                            LicenseGate(controller, model.runtime.theme, model.runtime.tradingPreferences) {
                                com.unitrading.cloud.AndroidLayoutHost(model.runtime, model.layouts) {
                                    TradingScreen(model.runtime)
                                }
                            }
                        }
                    }
                    if (attempt == 0) {
                        awaitText("输入授权码")
                        idle()
                        assertNull(node("登录交易账户"))
                        setTestQuantity("android-ui-fixture")
                        SystemClock.sleep(1500)
                        assertEquals(Lifecycle.State.RESUMED, scenario.state)
                        awaitActivationButton(scenario)
                        tap("验证并进入")
                    }
                    awaitText("登录交易账户")
                    SystemClock.sleep(5000)
                    idle()
                    assertNull(node("输入授权码"))
                    assertEquals(Lifecycle.State.RESUMED, scenario.state)
                }
            }
        } finally { runBlocking { store.clear() } }
    }

    @Test fun restoredActivationOpensBrokerLogin() {
        check(instrumentation.targetContext.packageName.endsWith(".credentialtest"))
        prepareSyntheticLicense()
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitNode("登录交易账户")
        }
    }

    @Test fun tabletUnifiedToolbarScreenshot() {
        check(instrumentation.targetContext.packageName.endsWith(".credentialtest"))
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        runtime.desktopLayout.setOpen(DesktopPanel.ORDER, false)
        runtime.desktopLayout.setOpen(DesktopPanel.MARKET, false)
        runtime.desktopLayout.setOpen(DesktopPanel.TERMINAL, false)
        runBlocking { runtime.theme.apply(ThemeSettings(ThemePreset.DARK)) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { TradingScreen(runtime) } }
            awaitNode("拖动图表平移", description = true)
            tap("布局")
            tap("双图 · 左右")
            idle()
            // Gradle uninstalls the test app after the test, so preserve the real emulator frame outside its app folder.
            automation.executeShellCommand("screencap -p /sdcard/Download/tablet-unified-toolbar.png").use { descriptor ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
            }
        }
    }

    /** Runs on a landscape tablet emulator with synthetic data and the system IME enabled. */
    @Test fun landscapeTabletKeepsDesktopEditorWhenKeyboardOpens() {
        check(instrumentation.targetContext.packageName.endsWith(".credentialtest"))
        prepareSyntheticLicense()
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        runtime.desktopLayout.setOpen(DesktopPanel.ORDER, true)
        runtime.desktopLayout.setOpen(DesktopPanel.MARKET, false)
        runtime.desktopLayout.setOpen(DesktopPanel.TERMINAL, false)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                activity.setContent { TradingScreen(runtime) }
            }
            awaitNode("选择品种", description = true)
            awaitNode("增加数量", description = true)
            automation.executeShellCommand("screencap -p /sdcard/Download/tablet-desktop.png").use { descriptor ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
            }
            tapNode(firstEditableNode())
            awaitKeyboard(true)
            assertNotNull("The chart and desktop workspace remain mounted while the IME is visible", node("选择品种", description = true))
            setTestQuantity("0.20")
            screenshot("android-landscape-tablet-keyboard")
            automation.executeShellCommand("screencap -p /sdcard/Download/tablet-desktop-keyboard.png").use { descriptor ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
            }
            check(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
            awaitKeyboard(false)
            assertTrue("The entered quantity remains after the keyboard is dismissed", firstEditableNode().text.toString().contains("0.20"))
        }
    }

    /** The phone order sheet must remain editable when the landscape IME changes the available height. */
    @Test fun landscapePhoneKeepsOrderSheetWhenKeyboardOpens() {
        check(instrumentation.targetContext.packageName.endsWith(".credentialtest"))
        prepareSyntheticLicense()
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                activity.setContent { TradingScreen(runtime) }
            }
            awaitNode("拖动图表平移", description = true)
            tap("下单")
            awaitNode("最小化下单面板", description = true)
            tapNode(firstEditableNode())
            awaitKeyboard(true)
            setTestQuantity("0.20")
            check(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
            awaitKeyboard(false)
            assertNotNull("Dismissing the keyboard must not minimize the order editor", node("最小化下单面板", description = true))
            assertTrue(firstEditableNode().text.toString().contains("0.20"))
        }
    }

    /** A narrower landscape tablet uses the desktop order dialog rather than a docked ticket. */
    @Test fun landscapeNarrowTabletKeepsOrderDialogWhenKeyboardOpens() {
        check(instrumentation.targetContext.packageName.endsWith(".credentialtest"))
        prepareSyntheticLicense()
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        runtime.desktopLayout.setOpen(DesktopPanel.MARKET, false)
        runtime.desktopLayout.setOpen(DesktopPanel.TERMINAL, false)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                activity.setContent { TradingScreen(runtime) }
            }
            awaitNode("选择品种", description = true)
            tap("下单")
            awaitNode("返回图表", description = true)
            tapNode(firstEditableNode())
            awaitKeyboard(true)
            setTestQuantity("0.20")
            check(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
            awaitKeyboard(false)
            assertNotNull("The order dialog remains after closing the keyboard", node("返回图表", description = true))
            assertTrue(firstEditableNode().text.toString().contains("0.20"))
        }
    }

    private fun prepareSyntheticLicense() {
        val license = AndroidCredentialStore(instrumentation.targetContext, AndroidCredentialStore.LICENSE_FILE, AndroidCredentialStore.LICENSE_KEY_ALIAS)
        runBlocking { license.write("""{"activation":{"keyId":"${ProductionLicenseKeys.first().id}","activatedAtMs":0}}""") }
    }
    private fun setTestQuantity(value: String) {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        assertTrue("The focused quantity field accepts input", firstEditableNode().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
        idle()
    }
    private fun awaitNode(text: String, description: Boolean = false, last: Boolean = false): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + uiTimeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            node(text, description, last)?.let { return it }
            SystemClock.sleep(50)
        }
        error("UI did not render: $text; on screen: ${visibleTexts()}")
    }
    private fun awaitText(text: String) { awaitNode(text) }
    private fun awaitPhoneTabs() {
        for (label in listOf("账户", "行情", "图表", "设置")) awaitText(label)
    }
    private fun firstEditableNode(): AccessibilityNodeInfo {
        if (android.os.Build.VERSION.SDK_INT >= 35) automation.clearCache()
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        automation.rootInActiveWindow?.let(queue::add)
        while (queue.isNotEmpty()) {
            val item = queue.removeFirst()
            if (item.isEditable && item.isVisibleToUser) return item
            for (i in 0 until item.childCount) item.getChild(i)?.let(queue::add)
        }
        error("No editable order quantity on screen")
    }
    private fun awaitKeyboard(visible: Boolean) {
        val deadline = SystemClock.uptimeMillis() + uiTimeoutMs
        var stableSince = 0L
        var previous: Boolean? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val shown = automation.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            if (shown != previous) { Log.i("LandscapeImeTest", "IME visible=$shown"); previous = shown }
            if (shown != visible) stableSince = 0L
            else if (stableSince == 0L) stableSince = SystemClock.uptimeMillis()
            else if (SystemClock.uptimeMillis() - stableSince >= 500) { idle(); return }
            SystemClock.sleep(50)
        }
        automation.executeShellCommand("screencap -p /sdcard/Download/landscape-ime-failure.png").use { descriptor ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
        }
        error("Keyboard visibility did not become $visible; on screen: ${visibleTexts()}")
    }
    /** Diagnostics for a failed wait: which window answers and what it shows. */
    private fun visibleTexts(): String {
        val root = automation.rootInActiveWindow ?: return "<no active window>"
        val texts = mutableListOf<String>()
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty() && texts.size < 40) {
            val item = queue.removeFirst()
            (item.text ?: item.contentDescription)?.toString()?.takeIf { it.isNotBlank() }?.let(texts::add)
            for (i in 0 until item.childCount) item.getChild(i)?.let(queue::add)
        }
        return "${root.packageName}: $texts"
    }
    private fun awaitChartChange(previous: String?): String? {
        val deadline = SystemClock.uptimeMillis() + uiTimeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val current = node("拖动图表平移", true)?.stateDescription?.toString()
            if (current != null && current != previous) return current
            SystemClock.sleep(50)
        }
        screenshot("android-gesture-failure")
        error("Chart gesture did not change viewport")
    }
    private fun node(text: String, description: Boolean = false, last: Boolean = false): AccessibilityNodeInfo? {
        if (android.os.Build.VERSION.SDK_INT >= 35) automation.clearCache()
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        var match: AccessibilityNodeInfo? = null
        automation.rootInActiveWindow?.let(queue::add)
        while (queue.isNotEmpty()) {
            val item = queue.removeFirst()
            if (item.isVisibleToUser && (if (description) item.contentDescription?.toString()?.contains(text) == true else item.text?.toString() == text)) {
                if (!last) return item
                match = item
            }
            for (i in 0 until item.childCount) item.getChild(i)?.let(queue::add)
        }
        return match
    }
    private fun scrollTicketTo(text: String) {
        repeat(6) {
            if (node(text) != null) return
            val screen = Rect().also { automation.rootInActiveWindow.getBoundsInScreen(it) }
            swipe(screen.exactCenterX(), screen.height() * .76f, screen.exactCenterX(), screen.height() * .56f)
        }
        awaitText(text)
    }
    private fun tap(text: String, last: Boolean = false, description: Boolean = false) {
        val item = awaitNode(text, last = last, description = description)
        tapNode(item)
    }
    private fun tapAt(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            check(automation.injectInputEvent(event, true)); event.recycle()
            SystemClock.sleep(40)
        }
        SystemClock.sleep(350)
        idle()
    }
    private fun tapNode(item: AccessibilityNodeInfo) {
        val bounds = Rect().also(item::getBoundsInScreen)
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            check(automation.injectInputEvent(event, true)); event.recycle()
            SystemClock.sleep(40)
        }
        SystemClock.sleep(350)
        idle()
    }
    private fun screenshot(name: String) {
        // Diagnostics only: app-specific external storage can be briefly unwritable right after a reinstall.
        runCatching {
            val file = File(instrumentation.targetContext.getExternalFilesDir(null), "$name.png")
            file.outputStream().use { check(automation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }.onFailure { Log.w("AppearanceUiTest", "Screenshot $name was not saved", it) }
    }
    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        val down = SystemClock.uptimeMillis()
        for (step in 0..20) {
            val action = when (step) { 0 -> MotionEvent.ACTION_DOWN; 20 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x1 + (x2 - x1) * step / 20, y1 + (y2 - y1) * step / 20, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            check(automation.injectInputEvent(event, true)); event.recycle()
            SystemClock.sleep(16)
        }
        idle()
    }

    @Test fun releaseChartSurvivesLoginReturnAndRecreation() {
        check(instrumentation.targetContext.packageName.endsWith(".credentialtest"))
        prepareSyntheticLicense()
        val source = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
        val fixture = object : BrokerPlugin by source {
            override val descriptor = source.descriptor.copy(id = "tradovate-demo-42", name = "Tradovate",
                environment = BrokerEnvironment.REMOTE_DEMO)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitText("登录交易账户")
            lateinit var runtime: TradingRuntime
            scenario.onActivity { runtime = ViewModelProvider(it)[TradingRuntimeModel::class.java].runtime }
            scenario.moveToState(Lifecycle.State.CREATED)
            instrumentation.runOnMainSync { runtime.registry.register(fixture) }
            scenario.moveToState(Lifecycle.State.RESUMED)
            awaitNode("拖动图表平移", description = true)
            SystemClock.sleep(5000)
            scenario.recreate()
            awaitNode("拖动图表平移", description = true)
            tap("下单")
            awaitText("手数")
            awaitText("风险")
            SystemClock.sleep(5000)
            idle()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            awaitText("手数")
        }
    }

    @Test fun returningFromTradovateLoginOpensTheChart() {
        check(instrumentation.targetContext.packageName.endsWith(".credentialtest"))
        prepareSyntheticLicense()
        val runtime = TradingRuntime(MemorySnapshotStore())
        assertTrue(runBlocking { runtime.tradingPreferences.setOrderPanelLayout(OrderPanelLayout.SHEET) })
        val source = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
        val contract = source.instruments.first()
        // A continuous quote can already have candles while its orderable month is still being resolved.
        val continuous = contract.copy(symbol = "@MES", isContinuous = true, tradeSymbol = null, quoteSymbol = null)
        val fixture = object : BrokerPlugin by source {
            override val descriptor = source.descriptor.copy(id = "tradovate-demo-42", name = "Tradovate",
                environment = BrokerEnvironment.REMOTE_DEMO)
            override val instruments = listOf(continuous)
            override val catalog = MutableStateFlow(BrokerCatalog(instruments, source.accounts))
            override fun history(symbol: String, timeframe: Timeframe) = source.history(contract.symbol, timeframe)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { TradingScreen(runtime) } }
            awaitText("登录交易账户")
            // The browser covers MainActivity while the session is delivered to the account registry.
            scenario.moveToState(Lifecycle.State.CREATED)
            instrumentation.runOnMainSync { runtime.registry.register(fixture) }
            scenario.moveToState(Lifecycle.State.RESUMED)
            awaitNode("拖动图表平移", description = true)
            awaitNode("连接状态：已连接，点击查看详情", description = true)
            tap("下单")
            val review = generateSequence(awaitNode("检查并买入")) { it.parent }
            assertTrue("Orders are disabled until the contract is resolved", review.any { !it.isEnabled })
        }
    }

    @Test fun accountRiskScreensOnAndroid() {
        check(instrumentation.targetContext.packageName.endsWith(".credentialtest"))
        val source = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
        val raw = source.openSession(source.accounts.first().id)
        val info = raw.account.copy(name = "25K 风控示例")
        val tradingDay = java.time.LocalDate.now(java.time.ZoneId.of("America/Chicago")).toString()
        val snapshot = MutableStateFlow(AccountSnapshot(info.id, balanceMicros = 24_990_500_000,
            equityMicros = 24_990_500_000, marginMicros = 0,
            dailyPnl = DailyPnl(-97_520_000, tradingDay = tradingDay, updatedAtMs = Clock.System.now().toEpochMilliseconds()),
            drawdown = AccountDrawdown(DrawdownRule(levelMicros = 24_288_650_000, amountMicros = 1_000_000_000,
                peakMicros = 25_288_650_000, mode = DrawdownMode.END_OF_DAY, reported = true),
                roomMicros = 701_850_000, danger = .30, source = DrawdownValueSource.CASH)))
        val fixture = object : BrokerPlugin by source {
            override val descriptor = source.descriptor.copy(name = "离线模拟", environment = BrokerEnvironment.REMOTE_DEMO)
            // The P&L lock is only offered where the broker reports its trading day, as this fixture's snapshots do.
            override val capabilities = source.capabilities.copy(tradingDayPnl = true)
            override val accounts = listOf(info)
            override val catalog = MutableStateFlow(BrokerCatalog(source.instruments, accounts))
            override fun openSession(accountId: String) = object : AccountSession by raw {
                override val account = info
                override val state = snapshot
            }
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(fixture)).apply { paused.value = true }
        runBlocking { runtime.theme.apply(ThemeSettings(ThemePreset.LIGHT)) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.enableEdgeToEdge(statusBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
                    navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT))
                activity.setContent { TradingScreen(runtime) }
            }
            tap("账户", last = true)
            awaitText("回撤与风险")
            screenshot("01-account-overview")
            tap("交易")
            awaitText("持仓与订单")
            assertNull(node("回撤与风险"))
            screenshot("02-trading")
            tap("设置", last = true)
            scrollTicketTo("交易锁定")
            screenshot("03-risk-settings")
            tap("交易锁定")
            // The editor is a full-screen form titled like its row; a group heading only it has says it is open.
            awaitText("触发后")
            val amount = firstEditableNode()
            check(amount.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "200")
            }))
            idle()
            screenshot("04-risk-rules")
            tap("冻结到下一交易日")
            awaitText("冻结交易锁定规则？")
            tap("冻结")
            // node() only searches the active window: the settings page is back once both dialogs have closed.
            awaitText("设置")
            snapshot.value = snapshot.value.copy(dailyPnl = DailyPnl(-205_000_000, tradingDay = tradingDay,
                updatedAtMs = Clock.System.now().toEpochMilliseconds()))
            tap("账户", last = true)
            awaitText("$tradingDay 交易日已锁定 · 达到亏损额度")
            screenshot("05-risk-triggered")
        }
    }

    @Test fun loginThemeAndMaterialNavigationWithChartGestures() {
        check(instrumentation.targetContext.packageName.endsWith(".credentialtest"))
        val license = AndroidCredentialStore(instrumentation.targetContext, AndroidCredentialStore.LICENSE_FILE, AndroidCredentialStore.LICENSE_KEY_ALIAS)
        runBlocking { license.clear() }
        // Without an activation the app opens on the license gate, with no login page or account behind it.
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitText("输入授权码"); idle()
            assertNull(node("登录交易账户"))
            screenshot("android-license-gate")
        }
        // The test holds no production key; it installs the device-bound record a verified key leaves behind.
        runBlocking { license.write("""{"activation":{"keyId":"${ProductionLicenseKeys.first().id}","activatedAtMs":0}}""") }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // The title reads "正在恢复已保存的登录" until saved-login restoration settles.
            awaitText("登录交易账户"); idle()
            assertNull(node("Atlas Demo"))
            screenshot("android-login-v114")
            tap("外观与主题")
            awaitText("浅色")
            screenshot("android-theme-v114")
            tap("浅色")
            tap("保存")
            // node() only searches the active window, so this also waits for the dialog to close.
            awaitText("登录交易账户")
            screenshot("android-login-light-v114")
            val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
            scenario.onActivity { activity ->
                activity.enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
                activity.setContent { TradingScreen(runtime) }
            }
            awaitText("图表")
            idle()
            awaitPhoneTabs()
            screenshot("android-navigation-v114")
            val chart = awaitNode("拖动图表平移", description = true)
            val bounds = Rect().also(chart::getBoundsInScreen)
            val density = instrumentation.targetContext.resources.displayMetrics.density
            val previous = chart.stateDescription?.toString()
            swipe(bounds.right - 42f * density, bounds.top + bounds.height() * .7f, bounds.right - 42f * density, bounds.top + bounds.height() * .3f)
            val zoomed = awaitChartChange(previous)
            assertNotEquals(previous, zoomed)
            swipe(bounds.left + bounds.width() * .25f, bounds.bottom - 15f * density, bounds.left + bounds.width() * .6f, bounds.bottom - 15f * density)
            assertNotEquals(zoomed, awaitChartChange(zoomed))
            screenshot("android-chart-zoom-v114")
            // The drawing toolbar and its settings are large composables, the kind ART's verifier has rejected before.
            tap("画图工具", description = true)
            tap("趋势线 选项", description = true)
            tap("趋势线")
            val plot = Rect().also(awaitNode("拖动图表平移", description = true)::getBoundsInScreen)
            tapAt(plot.left + plot.width() * .25f, plot.top + plot.height() * .65f)
            tapAt(plot.left + plot.width() * .6f, plot.top + plot.height() * .35f)
            awaitNode("线条颜色", description = true)
            screenshot("android-drawing-selected")
            // The chart's own description also mentions 设置 and comes first; the quick bar is the last match.
            tap("设置", description = true, last = true)
            awaitText("趋势线 设置")
            screenshot("android-drawing-settings")
            tap("确定")
            awaitNode("移除", description = true)
            tap("移除", description = true, last = true)
            tap("画图工具", description = true)
            // Standard sheet shares the chart window; IME must not dismiss the editor.
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            tap("下单")
            awaitNode("最小化下单面板", description = true)
            awaitPhoneTabs()
            awaitText("检查并模拟买入")
            tapNode(firstEditableNode())
            awaitKeyboard(true)
            awaitText("检查并模拟买入")
            screenshot("android-order-keyboard")
            check(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
            awaitKeyboard(false)
            idle()
            assertNotNull("Back dismisses the keyboard before minimizing the ticket", node("最小化下单面板", description = true))
            tap("增加数量", description = true)
            screenshot("android-order-panel")
            val updatedQuantity = firstEditableNode().text.toString()
            assertTrue("Quantity after increment: $updatedQuantity; UI: ${visibleTexts()}", updatedQuantity.contains("0.11"))
            val slider = awaitNode("下单数量滑动条", description = true)
            val sliderBounds = Rect().also(slider::getBoundsInScreen)
            swipe(sliderBounds.left + sliderBounds.width() * .1f, sliderBounds.exactCenterY(),
                sliderBounds.left + sliderBounds.width() * .6f, sliderBounds.exactCenterY())
            val slidQuantity = firstEditableNode().text.toString()
            assertNotEquals("A touch drag must update quantity", updatedQuantity, slidQuantity)
            val quantityArgs = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "0.10") }
            check(firstEditableNode().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, quantityArgs))
            idle()
            scrollTicketTo("止损 SL")
            tap("止损 SL")
            tap("止盈 TP")
            awaitText("价格")
            screenshot("android-order-protection-controls")
            tap("止损 SL")
            tap("止盈 TP")
            assertNull("Unchecked protections hide their price inputs", node("价格"))
            check(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
            awaitNode("展开下单面板", description = true)
            assertNull(node("检查并模拟买入"))
            assertNotNull(node("SL")); assertNotNull(node("TP"))
            assertNotNull(node("市价"))
            assertNotNull(node("拖动图表平移", description = true))
            awaitPhoneTabs()
            screenshot("android-order-minimized")
            tap("行情", last = true)
            awaitNode("添加交易品种", description = true)
            tap("图表", last = true)
            awaitNode("展开下单面板", description = true)
            tap("检查并下单", description = true)
            awaitText("确认模拟下单")
            tap("取消")
            awaitNode("展开下单面板", description = true)
            assertNull(node("检查并模拟买入"))
            tap("关闭并放弃本次下单", description = true)
            val beforeNotice = Rect().also(awaitNode("拖动图表平移", description = true)::getBoundsInScreen)
            tap("下单")
            tap("检查并模拟买入")
            awaitText("确认模拟下单")
            tap("买入")
            awaitText("操作提示")
            awaitText("图表")
            val withNotice = Rect().also(awaitNode("拖动图表平移", description = true)::getBoundsInScreen)
            assertEquals("Floating notices must not resize the chart", beforeNotice, withNotice)
            screenshot("android-floating-notice")
            tap("关闭操作提示", description = true)
            assertNull(node("操作提示"))
            // Phone account card: the local demo has no broker rule, so both figures stay a dash and say why.
            tap("账户", last = true)
            awaitText("可回撤额度")
            awaitText("未取得券商的回撤规则")
            screenshot("android-account-drawdown")
            tap("设置", last = true)
            awaitText("账户与连接")
            if (node("外观与主题") == null) {
                val screen = Rect().also { automation.rootInActiveWindow.getBoundsInScreen(it) }
                swipe(screen.exactCenterX(), screen.height() * .7f, screen.exactCenterX(), screen.height() * .35f)
            }
            awaitText("外观与主题")
            screenshot("android-account-v114")
            tap("跳过交易确认")
            assertTrue(runtime.tradingPreferences.preferences.value.skipConfirmation)
            screenshot("android-skip-confirmation")
            val directSession = runtime.registry.plugins.first().openSession(runtime.registry.plugins.first().accounts.first().id)
            val beforeDirectOrder = directSession.state.value.positions.size
            tap("图表", last = true)
            tap("下单")
            awaitText("模拟买入")
            tap("最小化下单面板", description = true)
            tap("立即下单", description = true)
            awaitText("下单")
            assertNull(node("确认模拟下单"))
            assertEquals(beforeDirectOrder + 1, directSession.state.value.positions.size)
            tap("设置", last = true)
            tap("跳过交易确认")
            assertFalse(runtime.tradingPreferences.preferences.value.skipConfirmation)
        }
        // Reopen the actual Activity to verify the persisted theme can be loaded after teardown.
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitText("登录交易账户"); idle()
            scenario.onActivity { activity ->
                val model = androidx.lifecycle.ViewModelProvider(activity)[TradingRuntimeModel::class.java]
                assertEquals(com.unitrading.app.ThemePreset.LIGHT, model.runtime.theme.settings.value.preset)
            }
            screenshot("android-theme-restored-v114")
        }
    }
}
