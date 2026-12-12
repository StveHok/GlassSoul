package wtf.mahdi.glassesconnect.ui.companion;

/**
 * Continuous, time-based poses in the original 887-unit artboard.  No frame counter:
 * missed frames and different screen refresh rates do not change the gesture timing.
 */
final class WindowMotion {
    private static final double TAU = Math.PI * 2;
    float nod, lift, lean, curl, wave, footA, footB, tail, squeeze, blink, wink, gaze, smile, love;

    private static double ease(double x) {
        x = Math.max(0, Math.min(1, x));
        return x * x * (3 - 2 * x);
    }

    private static double beat(double t, double start, double rise, double hold, double fall) {
        return ease((t - start) / rise) * (1 - ease((t - start - rise - hold) / fall));
    }

    private static double shut(double t, double start, double hold) {
        return beat(t, start, .093, hold, .158);
    }

    // Independent rhythms keep the idle gestures from all repeating at the same instant.
    void sample(double t, boolean night, boolean sleepy, boolean cheerful, double touchAge, boolean feast) {
        double b = Math.sin(TAU * t / (night || sleepy ? 4.7 : 3.65));
        double r = t % 16.7;
        double look = beat(r, 3.1, .74, 1.12, .98) - beat(r, 10.4, .91, 1.44, .83);
        double pat = beat(touchAge, 0, .23, .46, .68);
        double hop = beat(touchAge, 0, .24, .03, .48);
        double greet = beat(t % 13.3, .05, .4, 1.43, .44);
        double hug = Math.max(beat(t % 10.7, .19, .74, .78, .97), pat);
        double kick = Math.max(beat(t % 11.3, 1.9, .8, 2.1, 1.2), pat);
        double lively = night || sleepy ? .62 : (cheerful ? 1.15 : 1);
        double swing = (.55 + .45 * kick) * lively;
        double blinkTime = t % 19.37;
        double close = shut(blinkTime, 1.17, .047) + shut(blinkTime, 4.52, .042)
                + shut(blinkTime, 4.91, .036) + shut(blinkTime, 8.62, night || sleepy ? .85 : .11)
                + shut(blinkTime, 12.13, .04) + shut(blinkTime, 16.5, .062);
        if (night) close = Math.max(close, beat(t % 10.7, .65, .24, .96, .36));
        double shutHappy = beat(touchAge, .12, .1, .49, .23);
        blink = (float) Math.max(close, (feast || night) ? shutHappy : 0);
        wink = (float) Math.max(close, shutHappy);
        smile = (float) Math.max(pat, .92 * greet);
        gaze = (float) (2.6 * look + .5 * Math.sin(t * 2.1));
        lift = (float) (-4.6 * b - 8 * hop + (night ? 3.3 * hug : 0));
        lean = (float) (2.4 * Math.sin(t * 1.47) - 3.2 * look);
        nod = (float) (2.18 * look + .66 * Math.sin(t * 1.8) + 2.5 * pat
                + (night ? -2.35 * hug : -1.45 * greet));
        curl = (float) (4 * Math.sin(t * 2.4 - .7) + 3.6 * Math.sin(t * 3.73) - 7 * hop);
        wave = (float) (1.5 * b + 13.8 * greet * Math.sin(8.9 * t)
                + 13.5 * (1 - greet) * pat * Math.sin(11 * touchAge));
        footA = (float) (swing * (5.15 * Math.sin(t * 3.68) - 1.6));
        footB = (float) (swing * (5.15 * Math.sin(t * 3.68 + .96) + 1.6));
        tail = (float) (lively * (3.6 * Math.sin(2.12 * t - .96) + 1.5 * Math.sin(3.73 * t)
                + 2.8 * pat * Math.sin(9 * touchAge)));
        squeeze = night ? (float) (8.8 * hug + b * 2.18) : 0f;
        love = (float) beat(touchAge, 0, .17, .7, .64);
    }
}
