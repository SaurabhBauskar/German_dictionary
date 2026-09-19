#!/usr/bin/env bash
#
# Package dictionary.db as an Android APK asset.
#
#   ./package_db.sh [OUTPUT_DIR]        # default: dist/
#
# NOT build/ -- that is Gradle's own output directory and `gradlew clean`
# would delete the packaged asset.
#
# WHY THIS IS A SCRIPT AND NOT A CHECKLIST. Four of these steps are silent
# when skipped:
#
#   * WAL      the -wal sidecar holds committed pages. Copying the .db alone
#              drops them, and the loss is invisible until a query misses.
#   * VACUUM   reclaims 248 free pages; without it the asset is 2.52 MiB larger
#              for no reason.
#   * user_version  is 0 on the working database. Room's @Database(version = 1)
#              is expected to demand a 0->1 migration against it and fail, at
#              install time, on a device with no logcat attached.
#   * views/meta    ADR-003 and ADR-001. An asset missing them is queryable but
#              wrong: the app's filters vanish and a rebuild silently orphans
#              user data.
#
# Nothing here is destructive: the source database is copied first and every
# mutation happens on the copy.

set -euo pipefail

cd "$(dirname "$0")"

SRC="dictionary.db"
OUT_DIR="${1:-dist}"
OUT="$OUT_DIR/dictionary.db"
PY=".venv/bin/python"

[ -f "$SRC" ] || { echo "FAIL: $SRC not found"; exit 1; }
[ -x "$PY" ] || { echo "FAIL: $PY not found — create the venv first"; exit 1; }

echo "==> 1/5  validating source"
"$PY" validate_db.py "$SRC" >/dev/null || {
    echo "FAIL: validate_db.py does not pass on $SRC. Fix that before packaging."
    "$PY" validate_db.py "$SRC" | grep '^FAIL' || true
    exit 1
}
echo "    ok"

echo "==> 2/5  copying to $OUT"
mkdir -p "$OUT_DIR"
rm -f "$OUT" "$OUT-wal" "$OUT-shm"
# Checkpoint the SOURCE first so the copy cannot miss committed pages.
sqlite3 "$SRC" "PRAGMA wal_checkpoint(TRUNCATE);" >/dev/null
cp "$SRC" "$OUT"

echo "==> 3/5  packaging (journal_mode, vacuum, user_version)"
sqlite3 "$OUT" "PRAGMA wal_checkpoint(TRUNCATE); PRAGMA journal_mode=DELETE;" >/dev/null
sqlite3 "$OUT" "VACUUM;"
# After VACUUM: it is preserved across one, but setting it last removes the
# question entirely.
sqlite3 "$OUT" "PRAGMA user_version=1;"
rm -f "$OUT-wal" "$OUT-shm"

echo "==> 4/5  verifying the packaged copy"
"$PY" validate_db.py --shipping "$OUT" >/dev/null || {
    echo "FAIL: packaged database does not pass --shipping"
    "$PY" validate_db.py --shipping "$OUT" | grep '^FAIL' || true
    exit 1
}
# Assertions validate_db.py does not make, because they are about THIS file
# rather than about the data.
check() {  # check <label> <sql> <expected>
    got=$(sqlite3 "$OUT" "$2")
    if [ "$got" != "$3" ]; then
        echo "FAIL: $1 — got '$got', expected '$3'"; exit 1
    fi
    printf '    %-16s %s\n' "$1" "$got"
}
check integrity     "PRAGMA integrity_check;"                            "ok"
check journal_mode  "PRAGMA journal_mode;"                               "delete"
check user_version  "PRAGMA user_version;"                               "1"
check freelist      "PRAGMA freelist_count;"                             "0"
check entries       "SELECT COUNT(*) FROM entries;"                      "58793"
check searchable    "SELECT COUNT(*) FROM searchable_entries;"           "58359"
check fts_indexed   "SELECT COUNT(*) FROM entries_fts;"                  "58359"
check fts_query     "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'Haus';" "420"
check views         "SELECT COUNT(*) FROM sqlite_master WHERE type='view';" "3"
check build_id      "SELECT COUNT(*) FROM meta WHERE key='build_id' AND value<>'';" "1"

echo "==> 5/5  sizes"
raw=$(stat -f '%z' "$OUT")
zip -9 -q -j "$OUT.zip" "$OUT"
deflated=$(stat -f '%z' "$OUT.zip")
rm -f "$OUT.zip"
# LC_ALL=C: %'d would otherwise group by the shell's locale, which prints
# 6,78,42,048 on an en_IN machine.
LC_ALL=C printf '    raw        %12d bytes  (%.2f MiB)\n' "$raw" "$(echo "$raw/1048576" | bc -l)"
LC_ALL=C printf '    deflated   %12d bytes  (%.2f MiB)  <- APK asset cost\n' "$deflated" "$(echo "$deflated/1048576" | bc -l)"
printf '    build_id   %s\n' "$(sqlite3 "$OUT" "SELECT value FROM meta WHERE key='build_id';")"

echo
echo "done — copy $OUT to app/src/main/assets/ when the Gradle project exists."
echo "do NOT mark it noCompress: measured, that costs 41.23 MiB of APK to save"
echo "one decompression on first launch."
