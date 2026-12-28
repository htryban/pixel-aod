package com.trydent.pixelaod;

/**
 * Dims the picture below what the panel can do. Auto-brightness keeps the always-on display at 15-20 nits in a dark
 * room and the panel stops at about 3, so in the dark the white itself is made grayer.
 */
final class Dimmer {
    /** Display brightness (0..1) and the nits it gives on the Razr, from its display config. */
    private static final float[] LEVEL = {0f, 0.0623f, 0.0825f, 0.1512f, 0.2684f, 0.3452f, 0.4544f};
    private static final float[] NITS = {3.1f, 7f, 10f, 24f, 64f, 105f, 192f};
    /** Up to DARK nits the room counts as dark; from LIT on nothing is dimmed. */
    private static final float DARK = 24, LIT = 105;

    private Dimmer() {}

    /** Opacity for the picture (over black) at this display brightness; 1 = untouched. */
    static float opacity(String night, float brightness) {
        float target;
        switch (night) {
            case "dim": target = 5f; break;
            case "darker": target = 2f; break;
            case "darkest": target = 0.8f; break;
            default: return 1;
        }
        if (!(brightness >= 0)) return 1; // unknown (NaN)
        float nits = nits(brightness);
        if (nits >= LIT) return 1;
        if (nits > DARK) {
            double t = Math.log(nits / DARK) / Math.log(LIT / DARK);
            target = (float) (target * Math.pow(LIT / target, t));
        }
        return (float) Math.min(1, Math.pow(target / nits, 1 / 2.2));
    }

    private static float nits(float b) {
        for (int i = 1; i < LEVEL.length; i++) {
            if (b <= LEVEL[i]) return NITS[i - 1] + (NITS[i] - NITS[i - 1]) * (b - LEVEL[i - 1]) / (LEVEL[i] - LEVEL[i - 1]);
        }
        return NITS[NITS.length - 1];
    }
}
