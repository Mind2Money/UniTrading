# UniTrading 私人交易日历｜Ubuntu 保库升级包

此包适用于已有的 PR55 v5 社区交易复盘服务器和兼容的 Hub v4 定制版。服务需为运行中的 `utauth.service`，工作目录为 `/opt/utauth`，完整账户库为 `/var/lib/utauth/accounts.db`。使用 Ubuntu 系统的 Python 3.9 或更高版本、SQLite、tzdata、systemd 和 curl。服务器需已有交易复盘模块和正常的本机 HTTPS 反代。此包不能用于空库新装。

## 数据与权限

- 复用已有 `pine-social` 会话，新增私有操作。服务端依据已认证的社区用户隔离子账户。私有交易明细、日历不会自动发帖或参加榜单。无需开放新端口。
- 仅在原 `service.py` 内增加建表和鉴权后调用两个挂接点，不覆盖 Hub 模块、CME 日历服务、社区图片、Pine 密钥或旧版功能。升级只增加私有数据表、索引和相应的清理触发器。不会重建、替换原库或执行通用账户初始化。
- 云端按 CME 平仓交易日保存上月和当月。每天芝加哥时间 00:00 清理过期明细和汇总，错过执行时通过持久定时器补跑。例如 1 月 1 日清除 11 月及更早记录，保留 12 月和 1 月。即使清理任务暂未运行，接口仍限制可读取及可上传日期。跨月平仓保留该笔的开仓依据。不会删除交易账户、用户、登录信息和防止旧记录回传的标记。
- 清理仅作用于在线数据库的私人日历。SQLite 删除后可重用空间，磁盘文件大小可能不变。升级快照和既有异地备份独立管理。请限制备份访问并按保留计划处置过期副本。恢复老库后先运行清理任务再恢复客户端访问。

## 1. 上传与预检

先升级服务端，再启动新客户端。将完整 ZIP 上传到服务器的 `/root`，保留原文件名，**无需解压**。进入 root 终端执行下列命令，核对下载文件的 SHA-256。请预先备份既有密钥、媒体目录或对象存储和原库。升级程序另存 SQLite 快照与程序文件，不复制媒体或密钥。

```bash
cd /root
ZIP=/root/UniTrading-PR55-PrivateCalendar-KeepDB.zip
chmod 600 "$ZIP"
sha256sum "$ZIP"
/usr/bin/python3 -I -B "$ZIP" list
/usr/bin/python3 -I -B "$ZIP" check
```

`check` 无需停服，检查服务、原库、时区、文件、空间和匿名请求的 HTTPS 401 状态，并在独立 SQLite 快照上演练两次迁移与私有查询。显示 `CHECK OK` 后核对原数据数量。若出现路径、版本、同名对象、权限或证书问题，请停止部署并核对本机配置。请勿新建空库或改用旧版覆盖式升级脚本。反代访问会按原程序更新限流计数和过期会话。

## 2. 安装与验证

在维护窗口执行，暂停其他部署及数据库管理操作，保持 SSH 连接。先预留至少一份完整原库快照和临时空间。以下命令沿用上一步定义的 ZIP 变量。

```bash
/usr/bin/python3 -I -B "$ZIP" deploy
/usr/bin/python3 -I -B "$ZIP" verify
systemctl is-active utauth.service utauth-private-calendar.timer
systemctl list-timers utauth-private-calendar.timer
```

`deploy` 再次预检，短暂停服，备份程序和数据库到 `/root/ut-keepdb-private-calendar-*`，确认快照通过一致性检查后，在原库事务内增加私有表及索引，核对原有记录数量，安装服务增量和定时器并重启。请保存首次升级的备份目录。看到 `VERIFY OK`、`DEPLOY OK` 且两项服务状态为 `active` 后，在同一社区账号的桌面和平板核对同一子账户和 CME 日期，检查重复登录不会增加交易笔数。另用不同社区账号核对隐私隔离。旧用户、云布局、帖子、复盘和 Hub 扩展可照常使用。

如需主动执行保留期清理，可在安装成功后执行以下命令。它只会处理超期的私有日历数据。

```bash
systemctl start utauth-private-calendar.service
journalctl -u utauth-private-calendar.service -n 30 --no-pager
```

## 3. 回退

可捕获的部署异常会尝试恢复原程序与定时器，数据库保留新增表，避免覆盖已经写入的内容。若部署进程意外中断，先核对服务状态、备份路径和日志。不要直接覆盖运行中的数据库，也不要删掉 WAL 或 SHM 文件。

手动回退要求当前服务仍可运行、库文件身份未变化且程序没有额外改动。请使用首次部署输出的完整备份目录。回退前再次保存快照，仅回退程序和定时器。回退后旧客户端无法访问新表，需由管理员继续按原计划管理保留期。

```bash
ZIP=/root/UniTrading-PR55-PrivateCalendar-KeepDB.zip
read -r -p '首次升级备份目录 ' BACKUP
/usr/bin/python3 -I -B "$ZIP" rollback-code "$BACKUP"
systemctl is-active utauth.service
```
