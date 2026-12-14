#!/bin/bash
# Run as root on the production ChirpStack v3 primary. No session keys leave this host.
set -euo pipefail
umask 077
cd /etc/default
if ! test -e lorawan-collector; then
    test "$(runuser -u postgres -- psql -XAtc "SELECT count(*) FROM pg_roles WHERE rolname='orchard_history'")" = 0
    python3 - <<'PY'
import secrets
ids = ["dca632fffe1ab580", "b827ebfffe36d2db", "b827ebfffe821a70"]
with open("lorawan-collector", "x") as f:
    print("ARCHIVE_DB_PASSWORD=" + secrets.token_hex(24), file=f)
    print("ARCHIVE_GATEWAYS=" + ",".join(i+"="+secrets.token_hex(32) for i in ids), file=f)
PY
fi
chmod 600 lorawan-collector
source ./lorawan-collector
[[ "$ARCHIVE_DB_PASSWORD" =~ ^[0-9a-f]{48}$ ]]
runuser -u postgres -- psql -Xq -v ON_ERROR_STOP=1 <<SQL
SELECT 'CREATE ROLE orchard_history LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='orchard_history') \gexec
ALTER ROLE orchard_history PASSWORD '$ARCHIVE_DB_PASSWORD';
GRANT CONNECT ON DATABASE chirpstack_as,chirpstack_ns TO orchard_history;
\c chirpstack_as
CREATE OR REPLACE VIEW public.orchard_sessions WITH (security_barrier=true) AS
SELECT encode(dev_eui,'hex') AS eui,encode(dev_addr,'hex') AS addr,app_s_key AS app_key
FROM public.device WHERE application_id=2 AND octet_length(dev_addr)=4 AND octet_length(app_s_key)=16;
REVOKE ALL ON public.orchard_sessions FROM PUBLIC;
GRANT SELECT ON public.orchard_sessions TO orchard_history;
\c chirpstack_ns
CREATE OR REPLACE VIEW public.orchard_sessions WITH (security_barrier=true) AS
SELECT DISTINCT ON (a.dev_eui) encode(a.dev_eui,'hex') AS eui, encode(a.dev_addr,'hex') AS addr,
       a.f_nwk_s_int_key AS integrity_key
FROM public.device_activation a JOIN public.device d ON a.dev_eui=d.dev_eui
WHERE NOT d.is_disabled ORDER BY a.dev_eui, a.id DESC;
REVOKE ALL ON public.orchard_sessions FROM PUBLIC;
GRANT SELECT ON public.orchard_sessions TO orchard_history;
-- A retired address can identify a duplicate, but grants no old session keys.
CREATE OR REPLACE VIEW public.orchard_activation_times WITH (security_barrier=true) AS
SELECT encode(dev_eui,'hex') AS eui, encode(dev_addr,'hex') AS addr, created_at AS started,
       lead(created_at) OVER (PARTITION BY dev_eui ORDER BY id) AS ended
FROM public.device_activation;
REVOKE ALL ON public.orchard_activation_times FROM PUBLIC;
GRANT SELECT ON public.orchard_activation_times TO orchard_history;
SQL
echo "Read-only history views ready"
