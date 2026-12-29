package me.magnum.melonds.legend;

import java.util.Locale;

/**
 * The player's own places and sizes for the touch controls of one screen layout. Places are kept as a part of the
 * usable area and sizes as a factor of the standard size, so they survive another resolution or cutout.
 */
final class ControlLayout {
    /** Direction pad, A B X Y together, L, R, SELECT, START, fast forward, menu. */
    static final int FACE_BUTTONS = 16;
    static final int[] ELEMENTS = {13, FACE_BUTTONS, 9, 8, 2, 3, 14, 15};
    static final float MIN_SCALE = 0.6f;
    static final float MAX_SCALE = 2f;
    private static final int COUNT = FACE_BUTTONS + 1;

    private final float[][] places = new float[COUNT][];

    /** {x, y, scale}, or null when the control keeps its standard place. */
    float[] get(int element) { return places[element]; }

    void set(int element, float x, float y, float scale) {
        places[element] = new float[]{x, y, scale};
    }

    static ControlLayout parse(String stored) {
        ControlLayout layout = new ControlLayout();
        if (stored == null) return layout;
        for (String entry : stored.split(";")) {
            try {
                String[] parts = entry.split("[:,]");
                int element = Integer.parseInt(parts[0]);
                float x = Float.parseFloat(parts[1]);
                float y = Float.parseFloat(parts[2]);
                float scale = Float.parseFloat(parts[3]);
                // NaN fails these comparisons.
                if (known(element) && x >= 0 && x <= 1 && y >= 0 && y <= 1 && scale > 0) {
                    layout.set(element, x, y, Math.max(MIN_SCALE, Math.min(MAX_SCALE, scale)));
                }
            } catch (RuntimeException damaged) {
                // A damaged entry only loses its own control, which then keeps the standard place.
            }
        }
        return layout;
    }

    String store() {
        StringBuilder text = new StringBuilder();
        for (int element : ELEMENTS) {
            float[] place = places[element];
            if (place == null) continue;
            if (text.length() > 0) text.append(';');
            text.append(String.format(Locale.ROOT, "%d:%.5f,%.5f,%.3f", element, place[0], place[1], place[2]));
        }
        return text.toString();
    }

    private static boolean known(int element) {
        for (int id : ELEMENTS) if (id == element) return true;
        return false;
    }

    /**
     * The center closest to (x, y) where a control of this half size lies inside the area and off every obstacle.
     * Rectangles are {left, top, right, bottom}. Null when there is no room for this size.
     */
    static float[] settle(float x, float y, float halfWidth, float halfHeight, float[] area, float[][] obstacles) {
        float minX = area[0] + halfWidth;
        float maxX = area[2] - halfWidth;
        float minY = area[1] + halfHeight;
        float maxY = area[3] - halfHeight;
        if (minX > maxX || minY > maxY) return null;
        x = Math.max(minX, Math.min(maxX, x));
        y = Math.max(minY, Math.min(maxY, y));
        // The closest free place touches the wanted column or row, or the edge of an obstacle.
        float[] xs = new float[1 + 2 * obstacles.length];
        float[] ys = new float[xs.length];
        xs[0] = x;
        ys[0] = y;
        for (int i = 0; i < obstacles.length; i++) {
            xs[2 * i + 1] = obstacles[i][0] - halfWidth;
            xs[2 * i + 2] = obstacles[i][2] + halfWidth;
            ys[2 * i + 1] = obstacles[i][1] - halfHeight;
            ys[2 * i + 2] = obstacles[i][3] + halfHeight;
        }
        float[] best = null;
        float bestDistance = Float.POSITIVE_INFINITY;
        for (float cx : xs) {
            if (cx < minX || cx > maxX) continue;
            for (float cy : ys) {
                if (cy < minY || cy > maxY) continue;
                float distance = (cx - x) * (cx - x) + (cy - y) * (cy - y);
                if (distance >= bestDistance || blocked(cx, cy, halfWidth, halfHeight, obstacles)) continue;
                bestDistance = distance;
                best = new float[]{cx, cy};
            }
        }
        return best;
    }

    private static boolean blocked(float x, float y, float halfWidth, float halfHeight, float[][] obstacles) {
        float slack = 0.01f;
        for (float[] other : obstacles) {
            if (x + halfWidth > other[0] + slack && x - halfWidth < other[2] - slack
                    && y + halfHeight > other[1] + slack && y - halfHeight < other[3] - slack) return true;
        }
        return false;
    }
}
