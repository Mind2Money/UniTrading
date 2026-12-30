# 应用内更新

在设置的“关于与更新”中可检查正式版、关闭启动时检查或查看发布页。自动检查只读公开发布信息。启动检查和手动检查发现新版本时会展示相同的更新窗口，按当前语言提取发布说明中的前三条。点击“下载更新”才会开始传输。收起窗口后可在设置中查看进度或取消下载。

| 运行方式 | 更新方式 |
| --- | --- |
| Windows x64 打包版 | 优先增量下载，校验通过后等待用户确认重启 |
| macOS Apple 芯片和 Intel 打包版 | 应用和父目录可写且不在 App Translocation 中时支持应用内更新，其余情况打开发布页 |
| Android | 下载完整 APK，交给系统安装器确认 |
| 源码运行、`--local-demo` | 只检查并提供发布页链接。源码运行时的版本号不能代表代码新旧 |
| iOS | 不显示 |

## 桌面下载

1. 匿名请求 `Mind2Money/UniTrading` 的最新正式版。只认匹配版本、平台、仓库地址和发布状态的唯一 ZIP，要求 GitHub 返回长度和 SHA-256。旧客户端仍按原来的包名下载完整 ZIP，旧版 macOS 用户需先从发布页安装一次支持新机制的版本。
2. 用户确认后，读取同名后缀为 `.index.json` 的清单，核对它的 GitHub 摘要、长度、格式、ZIP 名和 ZIP 摘要。缺少唯一有效清单时直接下载完整包。清单上限为 4 MiB，最多 20,000 个文件，解压总量上限为 4 GiB。
3. 仅扫描应用管理的目录。按长度寻找候选文件，复制到临时目录时计算 SHA-256。即使名称改变，内容一致也能复用。不会读交易账户目录或将本机清单发到服务器。
4. 对缺失或变化的文件，只向已核实的同版本 ZIP 请求相应字节范围。合并连续的缺失项，要求 HTTP 206、正确的 Content-Range 及响应长度。支持 ZIP 的 stored 和 deflate，每个生成文件都要通过长度和摘要检查。进度和节省量统计清单与所请求的压缩区间，包含区间内的 ZIP 头部，不含 HTTP 协议开销。
5. 如果增量传输没有节省、代理不支持分段、清单有误或重建失败，清理暂存数据并尝试完整包。完整包按发布记录校验长度和 SHA-256。用户取消不会触发完整包重试。增量更新节省网络流量，磁盘仍需容纳两份展开的程序。
6. 启动 helper 副本的 `--version` 预检，返回值须为目标版本。下载成功不会直接退出程序。用户选择“重启并更新”后，helper 等待旧版退出，替换程序并重新启动。下次运行报告结果并清理暂存目录。

### 平台差异

- Windows 保留 `UniTrading-<版本>-windows-x64.zip` 和根目录 `UniTrading/`。更新只管理启动器、`app`、`runtime` 和 `replay-data`。旧版通过 `explorer.exe` 打开 helper，避免 jpackage 的 kill-on-close job 同时结束子进程。保留无参数启动规则以及 `update-staging/helper/update-job.json` 的位置和字段。文件替换失败时按相反顺序还原。
- macOS 按应用运行架构选择 `UniTrading-<版本>-macos-arm64.zip` 或 `UniTrading-<版本>-macos-x64.zip`，根目录为 `UniTrading.app/`。在原应用旁创建权限为 0700 的临时目录，恢复可执行位，完整包用系统 `ditto` 解压。对新应用和 helper 运行 `codesign --verify --deep --strict`。通过同一卷上的目录改名替换整个应用，移入失败或 `open` 命令失败时尝试恢复旧应用。不移除隔离属性，不重新签名。现有 CI 采用临时签名，不代表已通过 Apple 公证或开发者身份认证。
- Android 保留 `UniTrading-<版本>-<提交>.apk` 及内置浏览器版 `UniTrading-<版本>-<提交>-webview.apk` 的匹配规则。包名和 versionName 必须匹配，versionCode 必须升高，签名证书必须与已安装应用相同。首次安装需按系统提示授权。下次启动时清除 APK 缓存。

## 保护与限制

- 下载前和实际交接前检查远程账户。存在持仓、挂单、待核对指令、未连接或未同步完成时禁止更新。本地模拟账户不计入。下载后新增持仓时保留已校验的版本，待账户恢复可更新状态后由用户确认。
- 只接受 GitHub 和其资源域名的 HTTPS 跳转。完整包和清单的摘要来自相同仓库，检测传输或本地文件损坏，不能证明发布者身份。Windows 包没有代码签名。网络设置见[网络与系统代理](system-proxy.md)。
- Windows 程序目录不可写或磁盘空间不足时需手动处理。关闭占用程序文件的进程后再重试。两端都不能保证在断电或新程序启动后崩溃时自动回滚。

## 发布与验证

常规 v 版本标签的工作流在上传前对两份最终 ZIP 执行 `scripts/desktop-update-index.py`，发布原有附件和两个 `.zip.index.json`。重打包后必须重建清单。旧版本的恢复任务保留原附件规则。生成清单无需部署额外服务。

`AppUpdates.kt` 解析元数据，`ReleaseUpdater.kt` 管理网络和状态，`DesktopDelta.kt` 重建文件，`SelfUpdate.kt` 和 `MacBundle.kt` 负责交接。`StartupUpdatePrompt.kt` 和 `UpdateControls.kt` 展示进度及安装操作。

可选离线回归使用同一目录下 1.9.6 与 1.9.7 的两平台正式 ZIP。不要在生产安装目录中运行替换测试。

```bash
python3 scripts/desktop-update-index.py "$PWD/fixtures"/UniTrading-1.9.7-*.zip
UT_DELTA_FIXTURES="$PWD/fixtures" ./gradlew :composeApp:desktopTest \
  --tests '*DesktopDeltaTest' --tests '*SelfUpdateTest' --tests '*ReleaseUpdaterTest' \
  --tests '*AppUpdatesTest' --tests '*UpdatePanelTest' --tests '*UpdateControlsTest'
```

离线测试从真实 ZIP 按区间提供字节，逐文件比对重建结果。发版前仍需在 Windows 与 Apple 芯片 Mac 上分别验证受限目录、手动重启、程序替换、失败回滚和再次启动。另需在不支持区间的代理后验证完整包回退。

## 既有验证记录

- Windows 曾用打包版 1.3.0 和本地模拟的新包验证完整下载后的 helper 交接、替换和清理。
- Android 曾在 API 36 模拟器验证调试包升级、系统安装确认、APK 清理和证书不符时拒绝安装。`ApkUpdateTargetTest` 覆盖 FileProvider 和路径表。
