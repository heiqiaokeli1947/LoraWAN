CREATE TABLE IF NOT EXISTS readings (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_key VARCHAR(160) NOT NULL UNIQUE,
    device VARCHAR(16) NOT NULL,
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL,
    frame INTEGER NOT NULL,
    metrics VARCHAR(4096) NOT NULL,
    gateways VARCHAR(4096) NOT NULL
);
CREATE INDEX IF NOT EXISTS readings_by_device ON readings(device, id DESC);
CREATE INDEX IF NOT EXISTS readings_by_device_time ON readings(device, recorded_at DESC);
CREATE INDEX IF NOT EXISTS readings_by_time ON readings(recorded_at, id);
ALTER TABLE readings ADD COLUMN IF NOT EXISTS gps_fix BOOLEAN DEFAULT FALSE NOT NULL;
ALTER TABLE readings ADD COLUMN IF NOT EXISTS fport SMALLINT;
ALTER TABLE readings ADD COLUMN IF NOT EXISTS sampled_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE readings ADD COLUMN IF NOT EXISTS sample_seq BIGINT;
CREATE INDEX IF NOT EXISTS readings_by_device_sampled ON readings(device, sampled_at);
UPDATE readings SET gps_fix = TRUE WHERE gps_fix = FALSE
    AND metrics LIKE '%"latitude":%' AND metrics LIKE '%"longitude":%';
CREATE INDEX IF NOT EXISTS readings_by_device_fix ON readings(device, gps_fix, id DESC);

CREATE TABLE IF NOT EXISTS operation_samples (
    source VARCHAR(20) NOT NULL,
    sample_at BIGINT NOT NULL,
    cpu DOUBLE PRECISION, memory_pct DOUBLE PRECISION, disk_pct DOUBLE PRECISION,
    rx_bps DOUBLE PRECISION, tx_bps DOUBLE PRECISION, wifi_rssi DOUBLE PRECISION,
    lora_rssi DOUBLE PRECISION, lora_snr DOUBLE PRECISION, database_bytes DOUBLE PRECISION,
    disk_free DOUBLE PRECISION, records_hour DOUBLE PRECISION, records_day DOUBLE PRECISION,
    PRIMARY KEY (source, sample_at)
);
CREATE INDEX IF NOT EXISTS operation_samples_by_time ON operation_samples(sample_at);

CREATE TABLE IF NOT EXISTS operation_alerts (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    rule_key VARCHAR(64) NOT NULL,
    source VARCHAR(100) NOT NULL,
    title VARCHAR(100) NOT NULL,
    severity VARCHAR(12) NOT NULL,
    started_at BIGINT NOT NULL,
    changed_at BIGINT NOT NULL,
    resolved_at BIGINT
);
CREATE INDEX IF NOT EXISTS operation_alerts_by_state ON operation_alerts(resolved_at, changed_at);

CREATE TABLE IF NOT EXISTS remote_node_config (
    device VARCHAR(16) PRIMARY KEY,
    request_id INTEGER NOT NULL,
    state VARCHAR(24) NOT NULL,
    requested_at BIGINT NOT NULL,
    interval_seconds INTEGER,
    gps_seconds INTEGER
);
ALTER TABLE remote_node_config ADD COLUMN IF NOT EXISTS gps_enabled BOOLEAN;
ALTER TABLE remote_node_config ADD COLUMN IF NOT EXISTS requested_gps_enabled BOOLEAN;

ALTER TABLE remote_node_config ADD COLUMN IF NOT EXISTS target_interval INTEGER;
ALTER TABLE remote_node_config ADD COLUMN IF NOT EXISTS target_gps INTEGER;
ALTER TABLE remote_node_config ADD COLUMN IF NOT EXISTS retry_count INTEGER DEFAULT 0 NOT NULL;
ALTER TABLE remote_node_config ADD COLUMN IF NOT EXISTS retry_at BIGINT;
ALTER TABLE remote_node_config ADD COLUMN IF NOT EXISTS last_join BIGINT;

CREATE TABLE IF NOT EXISTS devices (
    dev_eui VARCHAR(16) PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    port VARCHAR(100) NOT NULL
);
ALTER TABLE devices ADD COLUMN IF NOT EXISTS light_transmission DOUBLE PRECISION DEFAULT 1.0 NOT NULL;
INSERT INTO devices (dev_eui, name, port) SELECT '60c5a8fffe760008', '传感器 01', '原 COM3'
    WHERE NOT EXISTS (SELECT 1 FROM devices WHERE dev_eui = '60c5a8fffe760008');
INSERT INTO devices (dev_eui, name, port) SELECT '02f3421a2be96f46', '传感器 02', 'COM47'
    WHERE NOT EXISTS (SELECT 1 FROM devices WHERE dev_eui = '02f3421a2be96f46');
INSERT INTO devices (dev_eui, name, port) SELECT '026a9d827ce06b32', '传感器 03', 'COM3 · 新板'
    WHERE NOT EXISTS (SELECT 1 FROM devices WHERE dev_eui = '026a9d827ce06b32');

ALTER TABLE devices ADD COLUMN IF NOT EXISTS monitoring VARCHAR(16) DEFAULT 'ACTIVE' NOT NULL;
ALTER TABLE operation_alerts ADD COLUMN IF NOT EXISTS acknowledged_at BIGINT;
ALTER TABLE operation_alerts ADD COLUMN IF NOT EXISTS muted_until BIGINT;
ALTER TABLE operation_alerts ADD COLUMN IF NOT EXISTS closed_by_mode BOOLEAN DEFAULT FALSE NOT NULL;
