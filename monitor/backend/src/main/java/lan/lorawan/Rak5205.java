package lan.lorawan;

import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

final class Rak5205 {
    private Rak5205() {}

    static Sample decodeSample(byte[] payload) {
        if (payload.length != 40 || payload[0] != 1) throw new IllegalArgumentException("Bad RAK5205 sample");
        var data = ByteBuffer.wrap(payload);
        data.get();
        int flags = Byte.toUnsignedInt(data.get());
        long sequence = Integer.toUnsignedLong(data.getInt());
        long time = Integer.toUnsignedLong(data.getInt());
        if (sequence == 0) throw new IllegalArgumentException("Invalid sample sequence");
        Map<String, Number> metrics = new LinkedHashMap<>();
        short temperature = data.getShort();
        int humidity = Byte.toUnsignedInt(data.get());
        int pressure = Short.toUnsignedInt(data.getShort());
        int gas = Short.toUnsignedInt(data.getShort());
        short externalTemperature = data.getShort();
        int externalHumidity = Short.toUnsignedInt(data.getShort());
        int battery = Short.toUnsignedInt(data.getShort());
        short ax = data.getShort(), ay = data.getShort(), az = data.getShort();
        int lightStatus = Byte.toUnsignedInt(data.get());
        int light = Short.toUnsignedInt(data.getShort());
        int type = Short.toUnsignedInt(data.getShort());
        long runtime = Integer.toUnsignedLong(data.getInt());
        int boots = Short.toUnsignedInt(data.getShort());
        metrics.put("temperature", temperature == Short.MIN_VALUE ? null : temperature / 10.0);
        metrics.put("humidity", humidity == 255 ? null : humidity / 2.0);
        metrics.put("pressure", pressure == 65535 ? null : pressure / 10.0);
        metrics.put("gasResistance", gas == 65535 ? null : gas / 100.0);
        metrics.put("externalTemperature", externalTemperature == Short.MIN_VALUE ? null : externalTemperature / 100.0);
        metrics.put("externalHumidity", externalHumidity == 65535 ? null : externalHumidity / 100.0);
        metrics.put("battery", battery == 65535 ? null : battery / 100.0);
        metrics.put("accelerationX", ax / 1000.0);
        metrics.put("accelerationY", ay / 1000.0);
        metrics.put("accelerationZ", az / 1000.0);
        metrics.put("lightStatus", lightStatus);
        metrics.put("lightLux", (lightStatus & 6) == 0 ? light * ((lightStatus & 1) != 0 ? 2.0 : 0.5) : null);
        if (type != 65535 || runtime != 0xffffffffL || boots != 65535) {
            metrics.put("deviceType", type);
            metrics.put("runtimeSeconds", runtime);
            metrics.put("powerOnCount", boots);
        }
        if ((flags & 1) != 0) metrics.put("cacheOverflow", 1);
        return new Sample(sequence, time, (flags & 2) != 0, metrics);
    }

    record Sample(long sequence, long time, boolean live, Map<String, Number> metrics) {}

    static Map<String, Number> decode(int port, byte[] payload) {
        var input = ByteBuffer.wrap(payload);
        Map<String, Number> result = new LinkedHashMap<>();
        while (input.hasRemaining()) {
            int tag = Short.toUnsignedInt(input.getShort());
            if (!supportsTag(port, tag)) throw new IllegalArgumentException("Unexpected RAK5205 field on port " + port);
            switch (tag) {
                case 0x0188 -> {
                    var position = new GpsCoordinates(signed24(input) / 10000.0, signed24(input) / 10000.0);
                    double altitude = signed24(input) / 100.0;
                    if (position.isValid()) {
                        if (port == 2 || port == 5) position = position.fromLegacyGcj02();
                        result.put("latitude", position.latitude());
                        result.put("longitude", position.longitude());
                        result.put("altitude", altitude);
                    }
                }
                case 0x0267 -> result.put("temperature", input.getShort() / 10.0);
                case 0x0673 -> result.put("pressure", input.getShort() / 10.0);
                case 0x0568, 0x0768 -> result.put("humidity", Byte.toUnsignedInt(input.get()) / 2.0);
                case 0xF001 -> {
                    short value = input.getShort();
                    result.put("externalTemperature", value == Short.MIN_VALUE ? null : value / 100.0);
                }
                case 0xF002 -> {
                    int value = Short.toUnsignedInt(input.getShort());
                    result.put("externalHumidity", value == 0xFFFF ? null : value / 100.0);
                }
                case 0xF003 -> {
                    int course = Short.toUnsignedInt(input.getShort());
                    if (course < 36000) result.put("gpsCourse", course / 100.0);
                }
                case 0xF004 -> {
                    int speed = Short.toUnsignedInt(input.getShort());
                    if (speed != 0xFFFF) result.put("gpsSpeed", speed / 100.0);
                }
                case 0xF005 -> {
                    long seconds = Integer.toUnsignedLong(input.getInt());
                    if (seconds != 0 && seconds != 0xFFFFFFFFL) result.put("gpsTime", seconds);
                }
                case 0xF006 -> {
                    int status = Byte.toUnsignedInt(input.get());
                    int value = Short.toUnsignedInt(input.getShort());
                    result.put("lightStatus", status);
                    result.put("lightLux", (status & 6) == 0 ? value * ((status & 1) != 0 ? 2.0 : 0.5) : null);
                }
                case 0xF007 -> {
                    result.put("deviceType", Short.toUnsignedInt(input.getShort()));
                    result.put("runtimeSeconds", Integer.toUnsignedLong(input.getInt()));
                    result.put("powerOnCount", Short.toUnsignedInt(input.getShort()));
                }
                case 0x0371 -> {
                    result.put("accelerationX", input.getShort() / 1000.0);
                    result.put("accelerationY", input.getShort() / 1000.0);
                    result.put("accelerationZ", input.getShort() / 1000.0);
                }
                case 0x0402 -> result.put("gasResistance", input.getShort() / 100.0);
                case 0x0702 -> result.put("battery", Short.toUnsignedInt(input.getShort()) / 100.0);
                case 0x0802 -> {
                    short value = input.getShort();
                    if (port == 3) result.put("gpsSpeed", Short.toUnsignedInt(value) / 100.0);
                    else result.put("battery", value / 100.0);
                }
                case 0x0902 -> {
                    int gas = Short.toUnsignedInt(input.getShort());
                    result.put("gasResistance", gas == 65535 ? null : gas / 100.0);
                }
                default -> throw new IllegalArgumentException("Unknown RAK5205 field");
            }
        }
        if (port == 5 && !result.containsKey("latitude")) {
            result.keySet().removeAll(java.util.List.of("gpsCourse", "gpsSpeed", "gpsTime"));
        }
        return result;
    }

    static boolean supportsPort(int port) {
        return port == 8 || (port >= 2 && port <= 6);
    }

    private static boolean supportsTag(int port, int tag) {
        return switch (port) {
            case 2 -> tag == 0x0188 || tag == 0xF003 || tag == 0xF004 || tag == 0xF005;
            case 3 -> tag == 0x0702 || tag == 0x0802;
            case 4 -> tag == 0x0371;
            case 5 -> switch (tag) {
                case 0x0188, 0x0267, 0x0568, 0x0673, 0x0702, 0x0371, 0x0902, 0xF001, 0xF002,
                        0xF003, 0xF004, 0xF005, 0xF006, 0xF007 -> true;
                default -> false;
            };
            case 6 -> tag == 0x0902;
            case 8 -> switch (tag) {
                case 0x0188, 0x0267, 0x0568, 0x0673, 0x0768, 0x0371, 0x0402, 0x0802 -> true;
                default -> false;
            };
            default -> false;
        };
    }

    private static int signed24(ByteBuffer input) {
        return (input.get() << 16) | (Byte.toUnsignedInt(input.get()) << 8)
                | Byte.toUnsignedInt(input.get());
    }
}
