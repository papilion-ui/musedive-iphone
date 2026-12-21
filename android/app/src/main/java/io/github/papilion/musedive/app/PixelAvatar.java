package io.github.papilion.musedive.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;

/**
 * A 64 x 64 pixel avatar, drawn for this port: a diving helmet with a black
 * visor for a face, a signal lamp on top and bubbles at the sides. MuseDive
 * dives; the helmet says so without a word.
 *
 * <p>Why not the standard avatar upstream shows: upstream does not keep it in
 * its repository either. ThirdParty/MusePixel/README.md fetches
 * {@code esp32/avatar/muse_pixel.c} from the Muse Gadget SDK at build time,
 * SHA-256 checked, and upstream's THIRD_PARTY_NOTICES.md lists that file under
 * "the SDK README's conditions" rather than Apache-2.0, and says plainly that
 * the SDK's Jollybot avatar is outside Apache-2.0. Porting that C drawing to
 * Java would copy an asset whose licence is not the code's licence, and
 * fetching it would put a network step and an attribution question into every
 * build. So this is an original drawing in the same instrument palette
 * (docs/DESIGN.md: grey body, one black display, orange for the primary
 * signal, red for stop, green lamps), following the same display rules:
 * 64 x 64, scaled without interpolation, animated at 25 frames a second only
 * while on screen, still per state when motion is reduced. The upstream
 * drawing code was not read for this.
 *
 * <p>The picture is a pure function of mood and time
 * ({@link #frameAt(Mood, long, boolean)} then {@link #renderPixels}), so frame
 * choice is unit-testable without a device. The view only blits the result.
 */
public final class PixelAvatar extends View {

    public enum Mood { IDLE, LISTENING, THINKING, SPEAKING, WORKING, ERROR }

    static final int GRID = 64;
    private static final long FRAME_MS = 40;   // 25 fps, as the style sheet asks

    private Mood mood = Mood.IDLE;
    private long moodSince = SystemClock.uptimeMillis();
    private Boolean reducedOverride;
    private final Bitmap bitmap = Bitmap.createBitmap(GRID, GRID, Bitmap.Config.ARGB_8888);
    private final Paint paint = new Paint();
    private final Rect dst = new Rect();

    public PixelAvatar(Context context) {
        super(context);
        paint.setFilterBitmap(false);   // pixels stay square
        paint.setAntiAlias(false);
        setContentDescription(label(mood));
    }

    public void setMood(Mood m) {
        if (m == null || m == mood) return;
        mood = m;
        moodSince = SystemClock.uptimeMillis();
        setContentDescription(label(m));
        invalidate();
    }

    public Mood mood() {
        return mood;
    }

    /** Force still frames (or animation); null goes back to the system setting. */
    public void setReducedMotion(Boolean reduced) {
        reducedOverride = reduced;
        invalidate();
    }

    private boolean reducedMotion() {
        if (reducedOverride != null) return reducedOverride;
        // Android has no single "reduce motion" switch; animator duration 0 is
        // what the accessibility "remove animations" setting sets.
        return Settings.Global.getFloat(getContext().getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f;
    }

    static String label(Mood m) {
        switch (m) {
            case LISTENING: return Ui.s("듣는 중", "Listening");
            case THINKING: return Ui.s("생각 중", "Thinking");
            case SPEAKING: return Ui.s("말하는 중", "Speaking");
            case WORKING: return Ui.s("작업 중", "Working");
            case ERROR: return Ui.s("오류", "Error");
            default: return Ui.s("대기 중", "Idle");
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        boolean reduced = reducedMotion();
        long elapsed = SystemClock.uptimeMillis() - moodSince;
        int[] pixels = renderPixels(mood, frameAt(mood, elapsed, reduced));
        bitmap.setPixels(pixels, 0, GRID, 0, 0, GRID, GRID);
        int side = Math.min(getWidth() - getPaddingLeft() - getPaddingRight(),
                getHeight() - getPaddingTop() - getPaddingBottom());
        if (side <= 0) return;
        int left = getPaddingLeft() + (getWidth() - getPaddingLeft() - getPaddingRight() - side) / 2;
        int top = getPaddingTop() + (getHeight() - getPaddingTop() - getPaddingBottom() - side) / 2;
        dst.set(left, top, left + side, top + side);
        canvas.drawBitmap(bitmap, null, dst, paint);
        // Animate only while attached and visible; onDraw is not called
        // otherwise, so a hidden avatar costs nothing and needs no timer.
        if (!reduced && isAttachedToWindow() && getVisibility() == VISIBLE
                && getWindowVisibility() == VISIBLE) {
            postInvalidateDelayed(FRAME_MS);
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        invalidate();
    }

    @Override protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        if (visibility == VISIBLE) invalidate();
    }

    // ------------------------------------------------------------ frame choice

    /** Everything that moves, resolved for one instant. Pure data. */
    static final class Frame {
        int bob;            // whole helmet, -1..1 px
        int eyeX, eyeY;     // gaze offset
        boolean blink;
        int mouth;          // 0 closed .. 3 wide open
        int dots;           // thinking dots lit, 0..3
        int phase;          // free-running counter for bubbles / bars / rim
        boolean lampOn;
    }

    /**
     * The frame for a mood at an elapsed time. Deterministic, no clock of its
     * own. Reduced motion returns one still, readable frame per mood: eyes
     * open, lamp lit, thinking dots all on, speaking mouth half open.
     */
    static Frame frameAt(Mood mood, long elapsedMs, boolean reduced) {
        Frame f = new Frame();
        long t = Math.max(0, elapsedMs);
        if (reduced) {
            f.lampOn = true;
            f.dots = 3;
            f.mouth = mood == Mood.SPEAKING ? 2 : 0;
            f.eyeY = mood == Mood.WORKING ? 2 : mood == Mood.THINKING ? -2 : 0;
            f.eyeX = mood == Mood.THINKING ? 2 : 0;
            f.phase = 6;
            return f;
        }
        f.phase = (int) (t / FRAME_MS);
        // Breathing bob: slow when idle, quicker when busy, none on error.
        long bobPeriod = mood == Mood.IDLE ? 3200 : 1600;
        if (mood != Mood.ERROR) {
            double a = (t % bobPeriod) * 2 * Math.PI / bobPeriod;
            f.bob = (int) Math.round(Math.sin(a));
        }
        // Blink about every 3.7 s for 140 ms, except when the eyes are the
        // message (error crosses, listening wide eyes blink half as often).
        long blinkPeriod = mood == Mood.LISTENING ? 7400 : 3700;
        f.blink = mood != Mood.ERROR && (t % blinkPeriod) < 140 && t > 200;
        f.lampOn = true;
        switch (mood) {
            case LISTENING:
                f.lampOn = (t % 1000) < 700;            // soft pulse
                break;
            case THINKING:
                f.eyeY = -2;
                f.eyeX = (int) ((t / 900) % 3) - 1;     // gaze drifts -1,0,1
                f.eyeX *= 2;
                f.dots = (int) ((t / 380) % 4);         // 0..3, then rest
                f.mouth = 1;
                break;
            case SPEAKING: {
                // Irregular on purpose: two incommensurate steps read as speech,
                // a metronome does not. Never fully shut for long.
                int a = (int) ((t / 130) % 4);
                int b = (int) ((t / 310) % 3);
                f.mouth = Math.min(3, Math.abs(a - b) + (a == 0 ? 0 : 1));
                break;
            }
            case WORKING:
                f.eyeY = 2;
                f.eyeX = (int) ((t / 500) % 3) - 1;
                f.lampOn = (t % 600) < 400;
                break;
            case ERROR:
                f.lampOn = (t % 800) < 500;
                f.bob = (t < 600) ? (int) ((t / 75) % 2) * 2 - 1 : 0;  // short shudder
                break;
            default:
                break;
        }
        return f;
    }

    // ---------------------------------------------------------------- drawing

    // Instrument palette (docs/DESIGN.md) plus the visor's own LED green.
    private static final int SHELL = 0xFFD9D9D4;
    private static final int SHELL_SHADE = 0xFFB9B9B2;
    private static final int OUTLINE = 0xFF6E6E68;
    private static final int RIM = 0xFF3C3C3A;
    private static final int VISOR = 0xFF060A0E;
    private static final int GLASS = 0xFF1D2E38;
    private static final int LED = 0xFF5CE8A0;
    private static final int LED_DIM = 0xFF1E6B45;
    private static final int ORANGE = 0xFFFF5B14;
    private static final int RED = 0xFFF03A2E;
    private static final int GREEN = 0xFF31C66B;
    private static final int LAMP_OFF = 0xFF757575;
    private static final int BUBBLE = 0xFF8FB6C4;
    private static final int SUIT = 0xFF2E2E2C;

    static int lampColour(Mood mood) {
        switch (mood) {
            case ERROR: return RED;
            case THINKING: case SPEAKING: case WORKING: return ORANGE;
            default: return GREEN;
        }
    }

    /** The 64 x 64 ARGB picture, transparent outside the helmet. */
    static int[] renderPixels(Mood mood, Frame f) {
        int[] p = new int[GRID * GRID];
        bubbles(p, mood, f);
        int cy = 31 + f.bob;
        // Lamp on a short stem.
        rect(p, 31, cy - 27, 2, 5, OUTLINE);
        disc(p, 32, cy - 28, 4, OUTLINE);
        disc(p, 32, cy - 28, 3, f.lampOn ? lampColour(mood) : LAMP_OFF);
        if (f.lampOn) px(p, 31, cy - 29, 0xFFFFFFFF);
        // Side valves, behind the shell.
        rect(p, 5, cy - 3, 5, 9, RIM);
        rect(p, 54, cy - 3, 5, 9, RIM);
        rect(p, 6, cy - 1, 3, 5, ORANGE);
        rect(p, 55, cy - 1, 3, 5, ORANGE);
        // Shell: outline, body, shade low on the right.
        disc(p, 32, cy, 23, OUTLINE);
        disc(p, 32, cy, 22, SHELL);
        for (int y = cy + 8; y <= cy + 22; y++) {
            for (int x = 32; x < GRID; x++) {
                if (p[y * GRID + x] == SHELL && (x - 32) * (x - 32) + (y - cy) * (y - cy) > 17 * 17) {
                    p[y * GRID + x] = SHELL_SHADE;
                }
            }
        }
        // Rivets round the rim.
        for (int i = 0; i < 8; i++) {
            double a = i * Math.PI / 4 + Math.PI / 8;
            disc(p, 32 + (int) Math.round(20 * Math.cos(a)),
                    cy + (int) Math.round(20 * Math.sin(a)), 1, OUTLINE);
        }
        // Visor.
        disc(p, 32, cy, 17, RIM);
        disc(p, 32, cy, 16, VISOR);
        for (int i = 0; i < 6; i++) px(p, 21 + i, cy - 11 + i / 2, GLASS);
        for (int i = 0; i < 3; i++) px(p, 20 + i, cy - 8 + i / 2, GLASS);
        face(p, mood, f, cy);
        // Collar and suit shoulders.
        rect(p, 21, cy + 21, 22, 3, RIM);
        rect(p, 21, cy + 22, 22, 1, ORANGE);
        for (int y = cy + 24; y < GRID; y++) {
            int half = 12 + (y - (cy + 24));
            rect(p, 32 - half, y, half * 2, 1, SUIT);
        }
        return p;
    }

    private static void face(int[] p, Mood mood, Frame f, int cy) {
        int eyeY = cy - 2 + f.eyeY;
        int left = 25 + f.eyeX, right = 39 + f.eyeX;
        if (mood == Mood.ERROR) {
            cross(p, left, eyeY, RED);
            cross(p, right, eyeY, RED);
            for (int x = 27; x <= 37; x++) px(p, x, cy + 8 + ((x % 4 < 2) ? 0 : 1), RED);
            return;
        }
        if (f.blink) {
            rect(p, left - 2, eyeY, 5, 1, LED);
            rect(p, right - 2, eyeY, 5, 1, LED);
        } else {
            int h = mood == Mood.LISTENING ? 4 : 3;     // half-height
            eye(p, left, eyeY, h);
            eye(p, right, eyeY, h);
        }
        switch (mood) {
            case LISTENING: {
                // Five level bars where the mouth would be.
                for (int i = 0; i < 5; i++) {
                    int level = 1 + (int) Math.round(3.5
                            * (1 + Math.sin(f.phase * 0.9 + i * 1.3)) / 2
                            * (i == 0 || i == 4 ? 0.55 : 1.0));
                    rect(p, 24 + i * 4, cy + 9 - level + 1, 2, level * 2 - 1,
                            i == 2 ? LED : LED_DIM);
                }
                break;
            }
            case THINKING:
                for (int i = 0; i < 3; i++) {
                    disc(p, 26 + i * 6, cy - 12, 1, i < f.dots ? ORANGE : RIM);
                }
                disc(p, 32, cy + 8, 1, LED);            // small "o"
                break;
            case SPEAKING:
                if (f.mouth == 0) {
                    rect(p, 28, cy + 8, 8, 1, LED);
                } else {
                    int h = f.mouth * 2;                // 2, 4, 6
                    int w = 4 + f.mouth;                // 5, 6, 7
                    rect(p, 32 - w / 2, cy + 8 - h / 2, w, h, LED);
                    if (f.mouth > 1) {
                        rect(p, 32 - w / 2 + 1, cy + 8 - h / 2 + 1, w - 2, h - 2, VISOR);
                        rect(p, 30, cy + 8 + h / 2 - 2, 4, 1, LED_DIM);
                    }
                }
                break;
            case WORKING: {
                rect(p, 29, cy + 8, 6, 1, LED);         // set mouth
                // A lit segment running round the inside of the rim.
                for (int i = 0; i < 12; i++) {
                    double a = i * Math.PI / 6 - Math.PI / 2;
                    int x = 32 + (int) Math.round(14.5 * Math.cos(a));
                    int y = cy + (int) Math.round(14.5 * Math.sin(a));
                    int lit = (f.phase / 3) % 12;
                    if (i == lit || i == (lit + 11) % 12) disc(p, x, y, 1, ORANGE);
                }
                break;
            }
            default:
                // Small smile.
                px(p, 27, cy + 7, LED);
                px(p, 37, cy + 7, LED);
                rect(p, 28, cy + 8, 8, 1, LED);
                break;
        }
    }

    private static void bubbles(int[] p, Mood mood, Frame f) {
        if (mood == Mood.ERROR) return;
        int speed = mood == Mood.WORKING ? 2 : 1;
        int count = mood == Mood.IDLE ? 3 : 5;
        for (int i = 0; i < count; i++) {
            int lane = (i % 2 == 0) ? 3 + (i * 2) % 4 : 57 + (i * 3) % 4;
            int y = 60 - (int) ((f.phase * speed + i * 13) % 56);
            int r = 1 + (i % 2);
            ring(p, lane, y, r, BUBBLE);
        }
    }

    // ------------------------------------------------------------- primitives

    private static void px(int[] p, int x, int y, int colour) {
        if (x >= 0 && x < GRID && y >= 0 && y < GRID) p[y * GRID + x] = colour;
    }

    private static void rect(int[] p, int x, int y, int w, int h, int colour) {
        for (int j = y; j < y + h; j++) for (int i = x; i < x + w; i++) px(p, i, j, colour);
    }

    private static void disc(int[] p, int cx, int cy, int r, int colour) {
        for (int y = cy - r; y <= cy + r; y++) {
            for (int x = cx - r; x <= cx + r; x++) {
                if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r + r / 2) px(p, x, y, colour);
            }
        }
    }

    private static void ring(int[] p, int cx, int cy, int r, int colour) {
        for (int y = cy - r; y <= cy + r; y++) {
            for (int x = cx - r; x <= cx + r; x++) {
                int d = (x - cx) * (x - cx) + (y - cy) * (y - cy);
                if (d <= r * r + 1 && d > r * r / 2) px(p, x, y, colour);
            }
        }
    }

    private static void eye(int[] p, int cx, int cy, int halfHeight) {
        rect(p, cx - 2, cy - halfHeight + 1, 5, halfHeight * 2 - 1, LED);
        rect(p, cx - 1, cy - halfHeight, 3, 1, LED);
        rect(p, cx - 1, cy + halfHeight, 3, 1, LED);
        px(p, cx - 1, cy - halfHeight + 1, 0xFFFFFFFF);
    }

    private static void cross(int[] p, int cx, int cy, int colour) {
        for (int i = -3; i <= 3; i++) {
            px(p, cx + i, cy + i, colour);
            px(p, cx + i, cy - i, colour);
            px(p, cx + i + 1, cy + i, colour);
            px(p, cx + i + 1, cy - i, colour);
        }
    }
}
