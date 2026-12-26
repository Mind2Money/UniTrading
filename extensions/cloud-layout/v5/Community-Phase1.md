# UniTrading 社区第一阶段

这批改动基于 2.0.0。先升级服务端，再让新客户端连接。2.0.0 客户端继续按每页 30 条读取盈亏和脚本。新客户端请求 `phase=1` 和 `limit=20`，旧服务未返回 `phase` 时保留原有界面。图文发布、通知和社区管理需要新服务。程序升级不会替用户公开任何交易记录。

## 上线前检查

使用 Ubuntu 上已有的 `utauth` 服务、Caddy 和本地磁盘 SQLite。示例假设工作目录是本仓库的 `extensions/cloud-layout/v5`，服务目录为 `/opt/utauth`，数据目录为 `/var/lib/utauth`。若路径、虚拟环境或反向代理规则不同，请先核对安装脚本。服务端需 Python 3.9 及以上、Flask、argon2-cffi、时区数据、原有 Pine 依赖和 Pillow。以下命令仅供部署时由管理员执行。

```bash
sudo apt-get update
sudo apt-get install -y python3-pil gnupg rclone
python3 tests/social.py
python3 tests/social_load.py
python3 tests/community_phase1.py
python3 tests/pine.py
python3 tests/pine_phase2.py
bash tests/backup.sh
sudo systemctl cat utauth
sudo df -h /var/lib/utauth
```

- 核对现有数据库、Pine 密钥路径、程序文件、自定义配置和可用空间。保留一份独立的可恢复备份。不要把数据库、用户密码、令牌、备份口令或密钥上传到仓库。
- 反向代理需允许原有的 `/ut/v1/pine-social` 以及新接口 `POST /ut/v1/pine-media`，转发 Authorization，覆盖客户端传入的 X-UT-IP。使用 HTTPS，允许请求体达到 8 MiB。禁止公开映射媒体目录。缓存只用于受控的静态图片，不能缓存鉴权响应或动态 JSON。
- 升级当前版本时，请按 [新版社区联调说明](Community-Studio.md) 将三个社区模块和 service.py 一起部署。只复制 service.py 将导致导入失败。升级会短暂停服，脚本自动进行 SQLite 在线备份、模块安装、建表和健康检查。数据库启用 WAL，需要本地文件系统，服务账户需要在数据库目录创建文件的权限。
- 只有 `UT_SOCIAL_ADMINS` 显式列出的社区用户名可以查看举报和执行处置。按英文逗号分隔，小写，不含空格。留空时所有普通账号均无管理权。停用社区仅限制社区访问，不会停用交易软件授权或券商登录。

```bash
sudo bash upgrade.sh
sudo systemctl is-active utauth
sudo journalctl -u utauth --since "10 min ago" --no-pager
```

升级脚本打印备份路径，失败时尝试恢复旧模块和数据库。需要人工回滚时先停止服务，另存当前数据，撤回新增的社区模块或复制备份中对应版本的模块，使用 sqlite3 的 backup 接口将备份恢复到数据库，再启动原服务。不要在进程运行时直接覆盖主库文件，也不要把旧的 WAL 文件与恢复的数据库混用。回滚前应评估升级后新增的数据。

## 图片存储和分发

默认把图片存放在数据库旁边的 `accounts.db.media`，也可设置 `UT_MEDIA_DIR`。每个账号每天最多上传 40 次。新动态仅允许附一张由交易历史生成的复盘图，原图和缩略图一并上传，详见 [交易历史配图](Community-Studio.md)。头像、个人封面和指标封面仍可上传单帧 JPEG、PNG 或 WebP，限单张 8 MiB、1600 万像素。服务解码后去掉元数据，生成最长边为 640 和 2048 像素的两个 JPEG 版本。列表按可见区域加载缩略图，查看大图才请求高清版。缩略图只缓存在当前账号的内存中，最长 60 秒、最多 120 张或 8 MiB。

使用私有对象存储时在服务的 Python 环境中安装 boto3，在服务的 systemd 环境文件中配置下表所列变量。凭据使用实例角色或受限凭据提供链，只允许访问对应桶的 `community/` 前缀。所有工作进程使用同一套配置。开启对象存储之前应迁移该目录内的已有文件，切换存储不会自动搬迁数据。

| 变量 | 用途 |
| --- | --- |
| UT_MEDIA_BUCKET | S3 兼容的私有桶名，空值使用本地磁盘 |
| UT_MEDIA_ENDPOINT | HTTPS S3 API 地址，可用于兼容此协议的服务商 |
| UT_MEDIA_REGION | 存储区域 |
| UT_MEDIA_CDN | 可选的受限 CloudFront HTTPS 域名，配置后需同时设置下两项 |
| UT_CDN_KEY_ID | 分发使用的公钥 ID |
| UT_CDN_PRIVATE_KEY | 对应 RSA 签名私钥的本机文件路径，不能复用 Pine 密钥 |

对象存储模式下服务端在图片请求时检查可见性，签发 60 秒有效的地址。客户端另发 HTTPS 请求下载图片，不向存储服务转发社区令牌。已签发的地址可能在撤回后继续有效至到期。授权变化不能回收用户已保存的图片。没有配置 CDN 时直接使用 S3 签名地址。部署后要用两个账号验证公开、仅关注者、仅自己、屏蔽和撤回场景。不要假定任意云厂商的 CDN 签名协议互通。

建议每天以服务身份在与 utauth 相同的环境中运行 `/usr/local/bin/utauth media-cleanup`。每次最多回收 1000 个已移除或超过 24 小时仍未关联的上传，上传后长期未提交的草稿可能需要重选图片。不要对已关联的图片配置按创建时间自动删除的规则。

## 每日加密异地备份

备份独立于服务升级，默认不启用。准备只能由管理员读取的 rclone 配置，确认目标在独立存储上。下面首次初始化只在口令文件不存在时创建它，不要覆盖已有口令。将口令另存到受控的离线位置，丢失后无法恢复。

```bash
sudo install -d -m 700 /etc/utauth
sudo bash -c 'umask 077; set -C; if ! test -e /etc/utauth/backup.key; then head -c 48 /dev/urandom | base64 > /etc/utauth/backup.key; fi'
sudo install -m 700 ops/community-backup /opt/utauth/community-backup
sudo install -m 644 ops/utauth-backup.service ops/utauth-backup.timer /etc/systemd/system/
sudoedit /etc/utauth/backup.env
```

在 `backup.env` 中填写实际的 rclone 目标和配置路径。备份任务不会自动继承 utauth 的环境。若使用非默认数据库、密钥、本地媒体位置或对象桶，需在此文件中同时设置相同的 `UT_DB`、`UT_PINE_KEYS`、`UT_MEDIA_DIR` 或 `UT_MEDIA_BUCKET`。

```ini
UT_BACKUP_PASSPHRASE=/etc/utauth/backup.key
UT_BACKUP_REMOTE=offsite:unitrading/daily
RCLONE_CONFIG=/root/.config/rclone/rclone.conf
```

```bash
sudo chmod 600 /etc/utauth/backup.env
sudo systemctl daemon-reload
sudo systemctl start utauth-backup.service
sudo journalctl -u utauth-backup.service -n 15 --no-pager
sudo systemctl enable --now utauth-backup.timer
sudo systemctl list-timers utauth-backup.timer
```

首次任务成功后再启用定时器。每天按服务器本地时间 03:10 起错峰执行。脚本通过 SQLite 在线快照、quick_check、GnuPG 加密、本地解密检查、rclone 上传并回读比对，任一环节失败均返回非零状态。默认包含数据库、存在的 Pine 密钥和本地媒体。使用独立对象存储时须另行启用对象版本和异地复制。临时目录应能容纳快照、图片副本和加密文件。建议对远端设置保留策略并定期独立演练恢复。

在独立的空目录内检查已从异地取回的备份，先完整解密验证，再解压。不要直接写入线上数据库目录。

```bash
set -euo pipefail
umask 077
: "${ARCHIVE:?请将 ARCHIVE 设为取回的加密快照的绝对路径}"
RESTORE=$(mktemp -d)
gpg --no-autostart --no-symkey-cache --batch --pinentry-mode loopback --passphrase-fd 3 \
  --output "$RESTORE/snapshot.tar.gz" --decrypt "$ARCHIVE" 3</etc/utauth/backup.key
tar -xzf "$RESTORE/snapshot.tar.gz" -C "$RESTORE"
python3 - "$RESTORE/accounts.db" <<'PY'
import sqlite3,sys
with sqlite3.connect(sys.argv[1]) as db:
    assert db.execute('PRAGMA integrity_check').fetchall()==[('ok',)]
    db.execute('SELECT 1 FROM users LIMIT 1')
    db.execute('SELECT 1 FROM social_notes LIMIT 1')
print("可读取备份")
PY
```

## 验收

1. 桌面从右栏打开社区。在社区和图表标签间切换，检查搜索、草稿、滚动位置和关闭按钮。手机分别使用竖屏和左右手横屏。iOS 在应用使用期间保持社区会话。受保护 Pine 仍需原有授权支持。
2. 两个账号互测关注、点赞、评论、收藏、未读、已读和举报。输入“UT:”开头的分享码定位内容，不能借分享码访问私密内容。用非管理员账号确认后台入口和处置接口都不可用。
3. 对照 [原有分享规则](Community-Social.md)，手写动态不能进入日榜。撤回、转为私密、停用账户均须及时失效。查看旧客户端的 30 条分页和新客户端的 20 条分页。
4. 在测试环境模拟高峰期，关注登录、消息和日榜的响应分布、SQLite 锁等待、磁盘余量和带宽。不要把本地 Flask 测试请求数当作生产承载承诺。

## 本机复测

在 Linux 的 v5 目录执行。基线使用已核对的 2.0.0 服务文件。每组创建独立的临时 SQLite 库，包含 1,000 名用户、100 条日分享、50 个脚本、10,000 条关注、2,000 个赞和 500 条评论。不发送真实 HTTP 请求，不读取生产数据库。第一组为 4 个进程、400 次请求，第二组为 8 个线程、160 次请求，首页与日榜各占一半。生产环境还要单独评估 TLS、登录、图片流量和磁盘延迟。

```bash
BASELINE=$(mktemp -d)
git show 68a2975154d5ef4867c60b002a14872e79626317:extensions/cloud-layout/v5/service.py > "$BASELINE/service.py"
python3 tests/social_benchmark.py --baseline "$BASELINE/service.py"
python3 tests/social_benchmark.py --baseline "$BASELINE/service.py" --threads
```
