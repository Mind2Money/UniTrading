# UniTrading PR55 · CME 电子交易日历

适用基线为 PR55 的 37d3699，客户端保留 2.0.0 版本号。此包给现有 Ubuntu 服务器增加独立同步任务和一条公开 HTTPS 路由。安装程序会在现有 service.py 上插入路由并保留其余内容，包括本机的 Hub4 和交易复盘扩展。它不执行数据库初始化或迁移，不覆盖账户、社区、媒体文件或指标密钥。首次同步成功后会短暂重启一次 utauth，宜在使用量低时升级。

已部署首版 CME 日历的服务器继续使用原服务即可。R2 服务包仅更新这份说明。客户端 R2 可直接访问首版接口。

## 在 Ubuntu 上安装

适用于已运行 utauth.service 的 Ubuntu，系统 Python 3.10 以上，systemd 247 以上，时区库有 America/Chicago 和 Asia/Shanghai。本机 Caddy 应能通过 unitrading.online 的 HTTPS 证书转发 POST /ut/v1/cme-calendar。服务器需能出站访问 auth.cmegroup.com 和 refdata.api.cmegroup.com。同步进程只用 Python 标准库。

将 ZIP 上传到原服务器用户主目录。在交互式终端运行，当前账户为 root 时可省略 sudo。ZIP 无需解压。

~~~bash
cd ~
pkg=UniTrading-PR55-CME-R2-Server-KeepDB.zip
sudo python3 "$pkg" check
sudo python3 "$pkg" install
sudo python3 "$pkg" status --date 2026-11-27
~~~

1. check 只检查系统、正在运行的服务、程序路径、包内容和 SQLite 文件头。若报告路径不符，请保留原服务，先核对部署。
2. install 首次要求输入生产环境 OAuth API ID 和 API 专用密码，终端不会回显。不要写进命令行、发送给用户或填入客户端。已设置凭据后，再次 install 会复用它们。可用 install --rotate 更换。
3. 安装器先在服务器上用受限账户同步 CME 产品和时段，验证 24 个代码，再更新服务。检查本机 HTTPS 全量响应与磁盘一致、同版本返回 SAME 后，才打开定时器。首轮失败会尝试恢复原有文件。没有成功首次同步时，旧客户端和服务端继续采用原有方式。
4. status 展示每组的覆盖范围和版本号、最近成功检查时间，并从本机 HTTPS 回读。--date 按 CME 交易日打印所有时段的北京时间，精确到最后一秒。命令成功时会看到 PASS。
5. 若代理配置了路径白名单，请将这条 POST 路由转发到与 /ut/v1/layout-index 相同的应用，保持现有账户及社区路由的鉴权设置。没有增加新的公网监听端口。公开路由可按来源 IP 限速。

## Windows 端验收

解压新免安装包到独立文件夹，退出正在运行的旧客户端，启动 UniTrading/UniTrading.exe。软件完成激活或读取已保存的激活状态后自动同步。不需要登录社区、另填 CME 凭据或连接券商。本地模拟模式不启动同步。

在 TDV 与 Rithmic 各打开一张 MNQ 实时图表，单击左上角品种名称旁的开休市标签。下拉详情显示通道、品种、数据来源。CME 数据覆盖该时刻时，详情还显示日历版本、日期范围、最近完整交易日及本段收盘或下次开盘。日期使用 CME 的交易日标签，钟点使用图表时区。只需查看，不用下单。

- 显示「CME 日历 · 服务器已核对」时，客户端已取得并校验新日历或使用当前版本号收到 SAME。两通道应显示相同的服务器版本。上次核对为本次运行期间的成功检查时间。
- 显示「CME 日历 · 已验证缓存」时，使用通过完整性校验的服务器日历副本。首次联网核对期间、断网或同步失败时可能看到此状态。更新失败不会清除上一版。
- 没有适用品种或查询日期超出覆盖范围时，使用券商合约时段或本地时段规则。连接中断仍显示未连接。已知休市期间的最后一笔报价无法覆盖日历。计划开市但缺少新报价时仍显示等待行情或行情延迟。
- 北京时间 2026 年 12 月 26 日星期六的 MNQ 应显示最近完整交易日 2026-12-24、下次开盘 2026-12-28 07:00。12 月 25 日 02:10 开始的五分钟 K 线归入 24 日。可用 status --date 2026-12-24 对照服务器记录。
- TDV 仅在日历未覆盖时查询券商时段。CME 覆盖时，核对连续合约与各候选月份的同日收盘价和成交量。同一交易日的最后一段收盘后才将该交易日计为完整。日线无法核实时不凭日历指定月份。可点击行情面板顶部的更新连续合约按钮重试。Rithmic 的主力月份仍由对应行情通道确认。

也可在 Windows PowerShell 读取本地缓存前 12 位版本，与服务器 status 输出核对。自定义数据目录时请改为对应路径。

~~~powershell
$p = Join-Path $env:LOCALAPPDATA 'UniTrading\demo-v1\cme-calendar-v1.bin'
[Text.Encoding]::ASCII.GetString([IO.File]::ReadAllBytes($p),0,12)
~~~

如果文件还没有出现，请先确认已升级服务端并可从客户端访问。网络失败会在约 10 分钟后重试，退出并重启会立即检查。Windows 默认缓存路径位于用户数据目录，解压新程序不清除数据。以下命令可单独检查外网反向代理是否支持同版本响应，预期打印 SAME。

~~~powershell
$hash = [Text.Encoding]::ASCII.GetString([IO.File]::ReadAllBytes($p),0,64)
curl.exe -fsS -H "Content-Type: application/octet-stream" --data-binary $hash https://unitrading.online/ut/v1/cme-calendar
~~~

## 用实际样本核对感恩节

下表来自 2026-11-27 交易日的生产事件样本。日期和时刻均为北京时间，右端展示最后一秒。程序内部按毫秒储存，包含开盘瞬间，排除下一状态的起点。例如 03:45:00 不再属于对应的开盘时段。

| 品种 | 第一段 | 第二段 |
|---|---|---|
| ES MES NQ MNQ RTY M2K YM MYM ZN | 11-26 07:00:00 至 11-27 01:59:59 | 11-27 07:00:00 至 11-28 02:14:59 |
| GC MGC SI SIL CL QM MCL | 11-26 07:00:00 至 11-27 03:29:59 | 11-27 07:00:00 至 11-28 03:44:59 |
| 6A 6B 6C 6E 6J 6N 6S | 11-26 07:00:00 至 11-27 05:59:59 | 11-27 07:00:00 至 11-28 03:44:59 |
| ZC | 11-27 22:30:00 至 11-28 02:04:59 | 无 |

同一个 tradingDate 允许多个开盘区间。只有 open 启动连续撮合，转入 preopen、paused、pcp、closed 或 noCancelPeriod 时结束，下一次 open 单独起算。服务器按每次查到的交易所、期货产品代码及 Globex 组代码匹配，不使用报告页码或序号。时间由 UTC 事件换算，按芝加哥当地日期检查时段与交易日的关系。不会把北京时间的午夜作为新的交易日。表里的假日数据只用于测试。

## 更新、检查和回退

~~~bash
sudo systemctl list-timers unitrading-cme.timer
sudo journalctl -u unitrading-cme.service -n 30 --no-pager
sudo python3 "$pkg" status
sudo python3 "$pkg" sync
~~~

sync 手动强制拉取一次，适用于交易所发布临时调度变更后。定时器按 UTC 每 6 小时唤醒一次并随机错开最多 10 分钟。通常约每天同步一次，未来 8 个自然日内有特殊时段或缺少工作日时约每 6 小时同步一次。有可用版本时，自动任务避开芝加哥时间周五 22 点到周六 19 点。首次安装和手动同步可立即执行。客户端启动时先读缓存，联网成功后每小时检查版本。仅在内容变动时下载新包。

回退最近一次安装时运行以下命令。只恢复本次安装涉及的文件和定时器状态。若服务文件后来又被其他升级修改，自动回退会停止以保护后续改动。

~~~bash
sudo python3 "$pkg" rollback
~~~

服务器回退不会删除各台电脑的本地缓存。若要停止使用此次试用版本，退出新程序并启动原免安装版。只想重建缓存时，可在关闭新程序后移走 cme-calendar-v1.bin，再启动新程序。

## 数据范围与文件

- /opt/utauth/service.py 增加固定的 POST 路由。客户端只发送空请求或当前版本的 SHA-256 摘要。仅下发 24 个代码、CME 交易日标签和 UTC 毫秒区间，重复时段共用。返回值为 64 位十六进制摘要、换行和 gzip 压缩的 JSON，或四字节 SAME。摘要用于完整性检查，来源认证依赖 HTTPS。
- /opt/unitrading-cme/cme_sync.py 独立处理分页和版本校验。CME 凭据存于 /etc/unitrading-cme/oauth，权限 0600，目录 0700，通过 systemd LoadCredential 交给专用用户。备份目录 /root/ut-cme-backups 也可能包含旧凭据，请仅允许 root 访问。
- /var/lib/unitrading-cme 下的 active.bin、previous.bin 和 checked 分别记录当前版本、前一版本和成功检查时间。同步失败保留上一版。不会为每个客户端请求调用 CME。不会从报告摘要恢复不存在的交易时间。
- 初次覆盖以本次 CME 实际返回为准。随着上游时间窗滚动，保留本机已取得的过去数据，最长约十年。该包没有补齐十年的历史时段。遇到未覆盖日期或未支持品种，软件继续采用原判断规则。
- TDV 与 Rithmic 优先使用 UniTrading 下发的 CME 电子时段。自定义时段与常规时段继续采用原模板。交易订单、持仓、风控和资金逻辑保持原状。不要用预定日历推断临时停牌或订单是否会被交易所接受。
- 代码基线为 37d36996dcc4dce83f8b2d163f0628d85c17acf4。在该提交的干净工作树用 git apply --check 校验，再用 git apply 应用补丁。在 extensions/cloud-layout/v5/calendar 下用 python3 -m unittest -v test_calendar test_install 运行离线测试，需要原项目的 Flask 和 argon2-cffi。用 python3 build.py UniTrading-PR55-CME-Server-KeepDB.zip 重建升级包。
