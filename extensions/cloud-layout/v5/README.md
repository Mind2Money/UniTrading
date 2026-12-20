# UniTrading Windows 社区与云布局 v5

## 直接从 v3 升级
腾讯云文件管理上传服务端压缩包到 /root。以 root 身份执行

    cd /root
    unzip -o UniTrading-PR49-CloudLayout-v5-Server.zip
    bash v5/upgrade.sh

服务会短暂停止。脚本先在 /root/ut-backup.随机字符 备份服务代码和 SQLite 数据库，随后在原数据库中增加布局元数据表，重启 utauth 并在本机通过 HTTPS 检查接口。请保管备份。出现 UniTrading layouts v5 ready 后再启用新版客户端。不需中间版本、不改 Caddy、无需新端口。原数据库路径为 /var/lib/utauth/accounts.db。脚本失败时尝试恢复原服务代码，查看 journalctl -u utauth -n 40 获取错误。手动退回 v3 时可用备份目录中的 service.py 覆盖 /opt/utauth/service.py，再执行 systemctl restart utauth，切勿直接覆盖原数据库。

## Windows

正常启动 Windows 桌面版并进入交易界面，在右侧功能栏的「设置」下方打开「社区」，注册、登录或查看社区授权状态。社区账户与交易商账户分开。应用原有授权检查继续生效。选择图表工具栏「布局」旁的「布局设置」管理云端记录。离线演示模式、手机和 macOS 不显示此入口。

完全退出旧版本，将新包解压到独立目录运行 UniTrading.exe。不同版本共享本地工作区，勿同时开启。先在模拟环境验证，加载前保存重要修改。保留旧版作为备用。

「布局」选择分屏。「布局设置」中可以保存、复制、重命名、分享和管理布局。自动保存默认关闭，启用后每 30 分钟尝试同步。勾选指标库会保存自编 Pine 源码。分享码只给可信用户，任何持码且登录的社区账号可以获取完整布局副本；关闭分享或重新保存后旧码失效。社区自动登录使用 Windows DPAPI 加密本地会话。

「打开布局」支持按名称、品种搜索和最近更新、最早更新、名称、收藏优先排序。点击左侧星标收藏，点击名称后确认即加载到当前标签页，点击右侧垃圾桶二次确认后删除。Esc 关闭。旧记录仅有时间时需重新保存一次以生成摘要。加载会改变共享设置及图表，已移除手动撤销加载，重要布局请先另存。应用失败时仍尝试回滚本次写入。

本版本不含 v4 的行情导出模块及其数据采集代码。布局文件仅保存图表配置、绘图和选中的附加设置。升级服务端无法修改已经分发的旧客户端。

## 构建及验证

项目根目录执行以下命令。Windows 使用 `gradlew.bat`。

```sh
./gradlew :community-desktop:test :composeApp:desktopTest --tests '*Community*'
./gradlew :composeApp:createDistributable
```

客户端由 `:community-desktop` 编译并随桌面运行时分发。Windows 打包会检查启动器 classpath 中的客户端类。无需旧版 ZIP、字节码注入或手工复制 JAR。服务端 Python 文件不会加入客户端，构建过程中不部署服务、不登录券商。

工作区加载只替换允许的图表 JSON。当前标签页变化、交易操作待确认、退出处理中或目标文件已修改时应先核对后再加载。加载失败会尝试恢复本机原文件。云端另存时可取消勾选脚本库和自选项。分享前请确认同步内容，分享码持有人可能获得完整副本。

独立协议验证在 `extensions/cloud-layout` 目录进行。使用 Python、Flask、argon2-cffi 的临时数据库运行 `python v5/tests/server.py` 和 `python v5/tests/share.py`。将新打包程序解压至当前目录的 `UniTrading` 后，可执行 `bash v5/tests/live.sh` 和 `bash v5/tests/preview.sh`。本机回环测试 `bash v5/tests/smoke.sh` 另需 Gunicorn。
