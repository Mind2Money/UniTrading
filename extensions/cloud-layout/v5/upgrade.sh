#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
test "$(id -u)" = 0
test -f /var/lib/utauth/accounts.db
test -f /opt/utauth/service.py
/usr/bin/python3 -c 'import service; assert hasattr(service,"layouts")'
backup=$(mktemp -d /root/ut-backup.XXXXXXXX)
echo "Backup: $backup"
cp /opt/utauth/service.py "$backup/"
rollback(){
  cp "$backup/service.py" /opt/utauth/service.py
  systemctl restart utauth
}
trap rollback ERR
systemctl stop utauth
/usr/bin/python3 - "$backup" <<'PY'
import sqlite3,sys
with sqlite3.connect('/var/lib/utauth/accounts.db') as src,sqlite3.connect(sys.argv[1]+'/accounts.db') as dst:
    src.backup(dst)
PY
install -m644 service.py /opt/utauth/service.py
/usr/local/bin/utauth init
systemctl start utauth
for i in {1..15}; do
  status=$(curl --noproxy '*' --resolve unitrading.online:443:127.0.0.1 -s --max-time 3 -X POST -o /dev/null -w '%{http_code}' https://unitrading.online/ut/v1/layout-index || true)
  if [[ "$status" = 401 ]]; then echo "UniTrading layouts v5 ready"; exit 0; fi
  sleep 1
done
echo "HTTPS check failed: $status"
false
