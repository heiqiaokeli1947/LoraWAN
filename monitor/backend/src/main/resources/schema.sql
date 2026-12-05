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
UPDATE readings SET gps_fix = TRUE WHERE gps_fix = FALSE
    AND metrics LIKE '%"latitude":%' AND metrics LIKE '%"longitude":%';
CREATE INDEX IF NOT EXISTS readings_by_device_fix ON readings(device, gps_fix, id DESC);

CREATE TABLE IF NOT EXISTS devices (
    dev_eui VARCHAR(16) PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    port VARCHAR(100) NOT NULL
);
INSERT INTO devices SELECT '60c5a8fffe760008', '传感器 01', '原 COM3'
    WHERE NOT EXISTS (SELECT 1 FROM devices WHERE dev_eui = '60c5a8fffe760008');
INSERT INTO devices SELECT '02f3421a2be96f46', '传感器 02', 'COM47'
    WHERE NOT EXISTS (SELECT 1 FROM devices WHERE dev_eui = '02f3421a2be96f46');
INSERT INTO devices SELECT '026a9d827ce06b32', '传感器 03', 'COM3 · 新板'
    WHERE NOT EXISTS (SELECT 1 FROM devices WHERE dev_eui = '026a9d827ce06b32');
