package lan.lorawan;

import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

final class Rak5205 {
    private Rak5205() {}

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
                case 0x0902 -> result.put("gasResistance", Short.toUnsignedInt(input.getShort()) / 100.0);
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
            case 2 -> tag == 0x0188;
            case 3 -> tag == 0x0702 || tag == 0x0802;
            case 4 -> tag == 0x0371;
            case 5 -> switch (tag) {
                case 0x0188, 0x0267, 0x0568, 0x0673, 0x0702, 0x0371, 0x0902, 0xF001, 0xF002,
                        0xF003, 0xF004, 0xF005 -> true;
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
