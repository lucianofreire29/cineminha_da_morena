package br.com.cineminhadamorena;

final class VideoStability {
    private static final double[] LOWER_RESOLUTION_SCALES = {4.0 / 3.0, 5.0 / 3.0};
    private static final int PRESSURE_THRESHOLD = 5;
    private final int targetFps;
    private int pressure;
    private int reductions;

    VideoStability(int targetFps) {
        this.targetFps = targetFps;
    }

    boolean canReduce() {
        return reductions < LOWER_RESOLUTION_SCALES.length;
    }

    // A zero result leaves the current resolution in place.
    double observe(double sentFps, double sourceFps, Object limitation) {
        if (!canReduce() || !Double.isFinite(sentFps)) return 0;

        boolean senderLimited = "cpu".equals(limitation) || "bandwidth".equals(limitation);
        boolean sourceSupplyingFrames = sourceFps >= targetFps * 0.8;
        double expectedFps = sourceFps > 0 ? Math.min(targetFps, sourceFps) : targetFps;
        boolean fallingBehind = sentFps < expectedFps * 0.8 && (senderLimited || sourceSupplyingFrames);
        pressure = Math.max(0, pressure + (fallingBehind ? 2 : -1));
        if (pressure < PRESSURE_THRESHOLD) return 0;

        // Stay at the lower resolution until a new session to avoid repeated reinitialization.
        pressure = 0;
        return LOWER_RESOLUTION_SCALES[reductions++];
    }
}
