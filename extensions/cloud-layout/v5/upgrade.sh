#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
test "$(id -u)" = 0
umask 077
test -f /var/lib/utauth/accounts.db
test -f /opt/utauth/service.py
if [[ -e /opt/utauth/community_hub.py ]]; then
  echo "Custom Hub service found. Use the Hub-aware upgrade package to preserve the installed extensions." >&2
  exit 1
fi
/usr/bin/python3 -c 'import service, time, community_extra, community_media, community_studio, private_calendar, PIL.Image; assert hasattr(service,"layouts") and hasattr(service,"pine") and hasattr(service,"drawing_templates") and hasattr(service,"account_labels") and hasattr(service,"community_social") and service.social_day(int(time.time()))'
backup=$(mktemp -d /root/ut-backup.XXXXXXXX)
echo "Backup: $backup"
cp /opt/utauth/service.py "$backup/"
for module in community_extra.py community_media.py community_studio.py private_calendar.py; do
  if [[ -f "/opt/utauth/$module" ]]; then cp "/opt/utauth/$module" "$backup/"; fi
done
rollback(){
  trap - ERR
  systemctl stop utauth
  if [[ -f "$backup/complete" ]]; then
    /usr/bin/python3 - "$backup" <<'PYRESTORE'
import sqlite3,sys
with sqlite3.connect(sys.argv[1]+'/accounts.db') as src,sqlite3.connect('/var/lib/utauth/accounts.db') as dst:
    src.backup(dst)
PYRESTORE
  fi
  cp "$backup/service.py" /opt/utauth/service.py
  for module in community_extra.py community_media.py community_studio.py private_calendar.py; do
    if [[ -f "$backup/$module" ]]; then cp "$backup/$module" /opt/utauth/
    else rm -f "/opt/utauth/$module"; fi
  done
  systemctl restart utauth
}
trap rollback ERR
systemctl stop utauth
/usr/bin/python3 - "$backup" <<'PY'
import sqlite3,sys
with sqlite3.connect('/var/lib/utauth/accounts.db') as src,sqlite3.connect(sys.argv[1]+'/accounts.db') as dst:
    src.backup(dst)
PY
touch "$backup/complete"
install -m644 community_extra.py community_media.py community_studio.py private_calendar.py service.py /opt/utauth/
/usr/local/bin/utauth init
systemctl start utauth
for i in {1..15}; do
  status=$(curl --noproxy '*' --resolve unitrading.online:443:127.0.0.1 -s --max-time 3 -X POST -o /dev/null -w '%{http_code}' https://unitrading.online/ut/v1/layout-index || true)
  if [[ "$status" = 401 ]]; then
    closed=$(curl --noproxy '*' --resolve unitrading.online:443:127.0.0.1 -s --max-time 3 -X POST -o /dev/null -w '%{http_code}' https://unitrading.online/ut/v1/register || true)
    catalog=$(curl --noproxy '*' --resolve unitrading.online:443:127.0.0.1 -s --max-time 3 -X POST -d '{}' -o /dev/null -w '%{http_code}' https://unitrading.online/ut/v1/pine-index || true)
    templates=$(curl --noproxy '*' --resolve unitrading.online:443:127.0.0.1 -s --max-time 3 -X POST -d '{}' -o /dev/null -w '%{http_code}' https://unitrading.online/ut/v1/drawing-templates || true)
    aliases=$(curl --noproxy '*' --resolve unitrading.online:443:127.0.0.1 -s --max-time 3 -X POST -d '{}' -o /dev/null -w '%{http_code}' https://unitrading.online/ut/v1/subaccount-aliases || true)
    immediate=$(curl --noproxy '*' --resolve unitrading.online:443:127.0.0.1 -s --max-time 3 -X POST -d '{}' -o /dev/null -w '%{http_code}' https://unitrading.online/ut/v1/layout-save-now || true)
    social=$(curl --noproxy '*' --resolve unitrading.online:443:127.0.0.1 -s --max-time 3 -X POST -d '{}' -o /dev/null -w '%{http_code}' https://unitrading.online/ut/v1/pine-social || true)
    if [[ "$closed" = 403 && "$catalog" = 401 && "$templates" = 401 && "$aliases" = 401 && "$immediate" = 401 && "$social" = 401 ]]; then echo "UniTrading community ready"; exit 0; fi
    break
  fi
  sleep 1
done
echo "HTTPS check failed: $status"
false
