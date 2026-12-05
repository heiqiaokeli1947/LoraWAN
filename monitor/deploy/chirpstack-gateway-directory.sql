-- Run in chirpstack_as as the database owner or deployment administrator.
CREATE OR REPLACE VIEW public.monitor_gateway_locations AS
SELECT encode(mac, 'hex') AS id, name, latitude, longitude
FROM public.gateway;

GRANT CONNECT ON DATABASE chirpstack_as TO lorawan_monitor;
GRANT SELECT ON public.monitor_gateway_locations TO lorawan_monitor;
