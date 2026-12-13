package me.magnum.melonds.legend;

final class DisplayCadence {
    private DisplayCadence() {}

    static float select(int targetFps, float[] supportedRates) {
        float divisor = 0f;
        float multiple = Float.POSITIVE_INFINITY;
        float closest = 0f;
        for (float rate : supportedRates) {
            if (rate <= 0f || !Float.isFinite(rate)) continue;
            if (Math.abs(rate - targetFps) < 0.5f) return rate;
            if (rate < targetFps && Math.abs(targetFps - Math.round(targetFps / rate) * rate) < 0.5f) {
                divisor = Math.max(divisor, rate);
            }
            if (rate > targetFps && Math.abs(rate - Math.round(rate / targetFps) * targetFps) < 0.5f) {
                multiple = Math.min(multiple, rate);
            }
            float difference = Math.abs(rate - targetFps);
            float bestDifference = Math.abs(closest - targetFps);
            if (closest == 0f || difference < bestDifference || (difference == bestDifference && rate < closest)) {
                closest = rate;
            }
        }
        if (divisor > 0f) return divisor;
        return Float.isFinite(multiple) ? multiple : closest;
    }
}
