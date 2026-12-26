#!/bin/bash
# Local encrypted round trip. Use rclone's local backend, never the deployment.
set -euo pipefail
cd "$(dirname "$0")/.."
root=$(mktemp -d)
trap 'rm -rf -- "$root"' EXIT
export UT_DB="$root/accounts.db" UT_BACKUP_REMOTE="mock:$root/offsite" RCLONE_CONFIG_MOCK_TYPE=local RCLONE_CONFIG="$root/rclone.conf" UT_BACKUP_PASSPHRASE="$root/key"
export GNUPGHOME="$root/gpg"
unset UT_PINE_KEYS UT_MEDIA_BUCKET UT_MEDIA_DIR
mkdir -m700 "$GNUPGHOME" "$root/restore"
umask 077
head -c 32 /dev/urandom | base64 > "$UT_BACKUP_PASSPHRASE"
python3 service.py init
printf 'example key' > "$UT_DB.pine-keys"
mkdir "$UT_DB.media"
printf 'example photo' > "$UT_DB.media/test.jpg"
ops/community-backup
gpg --no-autostart --no-symkey-cache --batch --pinentry-mode loopback --passphrase-fd 3 --decrypt "$root"/offsite/*.tar.gz.gpg 3<"$UT_BACKUP_PASSPHRASE" | tar -C "$root/restore" -xzf -
cmp "$UT_DB.media/test.jpg" "$root/restore/media/test.jpg"
cmp "$UT_DB.pine-keys" "$root/restore/accounts.db.pine-keys"
python3 - "$root/restore/accounts.db" <<'PY'
import sqlite3,sys
with sqlite3.connect(sys.argv[1]) as db:
    assert db.execute('PRAGMA integrity_check').fetchall()==[('ok',)]
    db.execute('SELECT * FROM social_day')
PY
echo "Restore OK"
