#!/usr/bin/env bash
set -euo pipefail

# Run as root on the primary Pi. Pass the new jar and schema.sql.
jar=${1:?new jar required}
schema=${2:?schema.sql required}
app=/opt/lorawan-monitor
legacy=/var/lib/lorawan-monitor/monitor
settings=/etc/default/lorawan-monitor
service=lorawan-monitor
database=lorawan_monitor
if [[ -f $settings ]] && grep -q '^MONITOR_DATABASE_URL=' "$settings"; then
    echo "PostgreSQL settings already present; use the regular jar update procedure." >&2
    exit 1
fi
[[ -f "$legacy.mv.db" && -r "$jar" && -r "$schema" ]]

work=$(mktemp -d)
stopped=false
had_settings=false
if [[ -f $settings ]]; then
    cp -a "$settings" "$work/settings"
    had_settings=true
fi
cp -a "$app/monitor.jar" "$work/old.jar"

cleanup() {
    local result=$?
    if [[ $result -ne 0 && $stopped == true ]]; then
        cp -a "$work/old.jar" "$app/monitor.jar"
        if [[ $had_settings == true ]]; then
            cp -a "$work/settings" "$settings"
        else
            rm -f "$settings"
        fi
        systemctl restart "$service"
    fi
    rm -rf "$work"
}
trap cleanup EXIT

password=$(openssl rand -hex 32)
admin() { runuser -u postgres -- psql -X -v ON_ERROR_STOP=1 "$@"; }
if [[ $(admin -Atc "SELECT count(*) FROM pg_roles WHERE rolname='$database'") == 0 ]]; then
    printf "CREATE ROLE %s LOGIN PASSWORD '%s';\n" "$database" "$password" | admin -q
else
    # A failed pre-cutover attempt may have provisioned the dedicated role.
    printf "ALTER ROLE %s PASSWORD '%s';\n" "$database" "$password" | admin -q
fi
if [[ $(admin -Atc "SELECT count(*) FROM pg_database WHERE datname='$database'") == 0 ]]; then
    runuser -u postgres -- createdb -O "$database" "$database"
fi
target() {
    PGPASSWORD="$password" psql -X -v ON_ERROR_STOP=1 -h 127.0.0.1 -U "$database" -d "$database" "$@"
}
target -q -f "$schema"
python3 - "$app/monitor.jar" "$work/h2.jar" <<'PY'
import sys
import zipfile
with zipfile.ZipFile(sys.argv[1]) as archive:
    name, = (item for item in archive.namelist() if item.startswith("BOOT-INF/lib/h2-") and item.endswith(".jar"))
    with open(sys.argv[2], "wb") as out:
        out.write(archive.read(name))
PY

systemctl stop "$service"
stopped=true
backup="$legacy.pre-postgresql.mv.db"
cp -an "$legacy.mv.db" "$backup"
"$app/java/bin/java" -cp "$work/h2.jar" org.h2.tools.Shell \
    -url "jdbc:h2:file:$legacy;IFEXISTS=TRUE;ACCESS_MODE_DATA=r" -user '' -password '' \
    -sql "CALL CSVWRITE('$work/readings.csv', 'SELECT EVENT_KEY, DEVICE, RECORDED_AT, FRAME, METRICS, GATEWAYS FROM READINGS ORDER BY ID')" >/dev/null
source_count=$(python3 - "$work/readings.csv" <<'PY'
import csv
import sys
with open(sys.argv[1], encoding="utf-8", newline="") as source:
    records = csv.reader(source)
    next(records)
    print(sum(1 for _ in records))
PY
)
target -q <<SQL
BEGIN;
CREATE TEMP TABLE imported ON COMMIT DROP AS
SELECT event_key,device,recorded_at,frame,metrics,gateways FROM readings WITH NO DATA;
\copy imported(event_key,device,recorded_at,frame,metrics,gateways) FROM '$work/readings.csv' WITH (FORMAT csv, HEADER true)
INSERT INTO readings(event_key,device,recorded_at,frame,metrics,gateways)
SELECT event_key,device,recorded_at,frame,metrics,gateways FROM imported
ON CONFLICT (event_key) DO NOTHING;
COMMIT;
SQL
target_count=$(target -Atc 'SELECT count(*) FROM readings')
[[ $target_count -ge $source_count ]]
printf 'H2 rows: %s. PostgreSQL rows after import: %s.\n' "$source_count" "$target_count"

{
    if [[ $had_settings == true ]]; then cat "$work/settings"; printf '\n'; fi
    printf 'MONITOR_DATABASE_URL=jdbc:postgresql://127.0.0.1:5432/%s\n' "$database"
    printf 'MONITOR_DATABASE_USER=%s\n' "$database"
    printf 'MONITOR_DATABASE_PASSWORD=%s\n' "$password"
} > "$work/new-settings"
install -m 600 "$work/new-settings" "$settings"
install -m 644 "$jar" "$app/monitor.jar.next"
mv "$app/monitor.jar.next" "$app/monitor.jar"
systemctl start "$service"
for attempt in $(seq 1 45); do
    if curl --silent --fail http://127.0.0.1:8095/api/map/gateways >/dev/null; then
        printf 'Monitor is responding using PostgreSQL. H2 backup: %s\n' "$backup"
        exit 0
    fi
    sleep 1
done
exit 1
