package io.chartroom.adxpatch;

import org.json.JSONException;
import org.json.JSONObject;

final class OriginalTelemetry {
    private static final String[] SCORE_KEYS = {
        "dxScore", "maxDxScore", "combo", "maxCombo", "critical", "perfect",
        "great", "good", "miss", "fast", "late"
    };

    final long generation;
    final boolean finished;
    final boolean valid;
    final boolean paused;
    final double elapsedSeconds;
    final double achievement;
    private final double[] values;

    private OriginalTelemetry(double[] values) {
        this.values = values;
        generation = (long) values[0];
        finished = values[1] == 1;
        valid = values[2] == 1;
        paused = values[3] == 1;
        elapsedSeconds = values[4];
        achievement = values[5];
    }

    static synchronized OriginalTelemetry read() {
        double[] values;
        try {
            System.loadLibrary("adxselection");
            values = readNative();
        } catch (LinkageError unsupported) {
            return null;
        }
        return values == null || values.length != 19 ? null : new OriginalTelemetry(values);
    }

    JSONObject score() throws JSONException {
        JSONObject score = new JSONObject().put("achievement", Math.max(0, achievement));
        for (int i = 0; i < SCORE_KEYS.length; i++) {
            double value = values[6 + i];
            if (Double.isFinite(value) && value >= 0) score.put(SCORE_KEYS[i], (int) value);
        }
        if (Double.isFinite(values[17])) score.put("offsetAverage", values[17]);
        if (Double.isFinite(values[18])) score.put("noteCount", (int) values[18]);
        boolean fc = finished && score.optInt("miss", -1) == 0;
        score.put("fc", fc);
        score.put("ap", fc && score.optInt("great", -1) == 0 && score.optInt("good", -1) == 0);
        return score;
    }

    JSONObject cloudScore() throws JSONException {
        JSONObject score = score();
        score.put("achievement", Math.min(101.001, score.optDouble("achievement", 0)));
        for (String field : SCORE_KEYS) {
            score.put(field, Math.max(0, Math.min(1_000_000, score.optInt(field))));
        }
        score.put("maxCombo", Math.max(score.optInt("combo"), score.optInt("maxCombo")));
        score.put("maxDxScore", Math.max(score.optInt("dxScore"), score.optInt("maxDxScore")));
        score.put("progressMs", Math.max(0, Math.min(900_000, Math.round(elapsedSeconds * 1000))));
        return score;
    }

    private static native double[] readNative();
}
