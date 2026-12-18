# UniTrading PR49 云布局 v5 测试版

## 直接从 v3 升级
腾讯云文件管理上传服务端压缩包到 /root。以 root 身份执行

    cd /root
    unzip -o UniTrading-PR49-CloudLayout-v5-Server.zip
    bash v5/upgrade.sh

服务会短暂停止。脚本先在 /root/ut-backup.随机字符 备份服务代码和 SQLite 数据库，随后在原数据库中增加布局元数据表，重启 utauth 并在本机通过 HTTPS 检查接口。请保管备份。出现 UniTrading layouts v5 ready 后再启用新版客户端。不需中间版本、不改 Caddy、无需新端口。原数据库路径为 /var/lib/utauth/accounts.db。脚本失败时尝试恢复原服务代码，查看 journalctl -u utauth -n 40 获取错误。手动退回 v3 时可用备份目录中的 service.py 覆盖 /opt/utauth/service.py，再执行 systemctl restart utauth，切勿直接覆盖原数据库。

## Windows
完全退出旧版本，将新包解压到独立目录运行 UniTrading.exe。不同版本共享本地工作区，勿同时开启。先在模拟环境验证，加载前保存重要修改。保留旧版作为备用。

「布局」选择分屏。「布局设置」中可以保存、复制、重命名、分享和管理布局。自动保存默认关闭，启用后每 30 分钟尝试同步。勾选指标库会保存自编 Pine 源码。分享码只给可信用户，任何持码且登录的社区账号可以获取完整布局副本；关闭分享或重新保存后旧码失效。社区自动登录使用 Windows DPAPI 加密本地会话。

「打开布局」支持按名称、品种搜索和最近更新、最早更新、名称、收藏优先排序。点击左侧星标收藏，点击名称后确认即加载到当前标签页，点击右侧垃圾桶二次确认后删除。Esc 关闭。旧记录仅有时间时需重新保存一次以生成摘要。加载会改变共享设置及图表，已移除手动撤销加载，重要布局请先另存。应用失败时仍尝试回滚本次写入。

本版本不含 v4 的行情导出模块及其数据采集代码。布局文件仅保存图表配置、绘图和选中的附加设置。升级服务端无法修改已经分发的旧客户端。

## 验证
附 Java 插件、Python 服务端及测试。在独立 Linux JDK 21 工作目录放入原始 PR49 Replay v3 Windows ZIP 并解压，复制 v5/env 至 ./env 后运行 bash v5/build.sh。测试需 Python、Flask、argon2-cffi、Gunicorn、zip、unzip。运行 python v5/tests/migrate.py /原版v3目录/service.py，python v5/tests/share.py，python v5/tests/server.py，bash v5/tests/live.sh，bash v5/tests/smoke.sh，bash v5/tests/preview.sh。迁移测试使用临时数据库。UI 预览为示例数据。
