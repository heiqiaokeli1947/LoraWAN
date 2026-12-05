package lan.lorawan;

record GpsCoordinates(double latitude, double longitude) {
    private static final double A = 6378245.0;
    private static final double ECCENTRICITY = 0.00669342162296594323;

    boolean isValid() {
        return Double.isFinite(latitude) && Double.isFinite(longitude)
                && Math.abs(latitude) <= 90 && Math.abs(longitude) <= 180
                && (latitude != 0 || longitude != 0);
    }

    GpsCoordinates fromLegacyGcj02() {
        if (longitude < 72.004 || longitude > 137.8347 || latitude < 0.8293 || latitude > 55.8271) {
            return this;
        }
        double lat = latitude;
        double lon = longitude;
        for (int iteration = 0; iteration < 3; iteration++) {
            var offset = legacyOffset(lat, lon);
            lat = latitude - offset.latitude;
            lon = longitude - offset.longitude;
        }
        return new GpsCoordinates(round(lat), round(lon));
    }

    private static GpsCoordinates legacyOffset(double lat, double lon) {
        double x = lon - 105;
        double y = lat - 35;
        double common = wave(x, 6, 20) + wave(x, 2, 20);
        double north = -100 + 2*x + 3*y + .2*y*y + .1*x*y + .2*Math.sqrt(Math.abs(x))
                + common + wave(y, 1, 20) + wave(y, 1.0/3, 40)
                + wave(y, 1.0/12, 160) + wave(y, 1.0/30, 320);
        double east = 300 + x + 2*y + .1*x*x + .1*x*y + .1*Math.sqrt(Math.abs(x))
                + common + wave(x, 1, 20) + wave(x, 1.0/3, 40)
                + wave(x, 1.0/12, 150) + wave(x, 1.0/30, 300);
        double radians = Math.toRadians(lat);
        double sine = Math.sin(radians);
        double magic = 1 - ECCENTRICITY*sine*sine;
        double root = Math.sqrt(magic);
        return new GpsCoordinates(Math.toDegrees(north*magic*root/(A*(1-ECCENTRICITY))),
                Math.toDegrees(east*root/(A*Math.cos(radians))));
    }

    private static double wave(double value, double frequency, double amplitude) {
        return Math.sin(value * frequency * Math.PI) * amplitude * 2 / 3;
    }

    private static double round(double value) {
        return Math.round(value * 1_000_000) / 1_000_000.0;
    }
}
