package se.tvhome.launcher;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.VideoView;

import java.io.File;
import java.util.Locale;

/**
 * A video sent from a phone (see PhoneVideo), full screen.
 *
 * OK (or play/pause) pauses and plays, left and right jump 10 seconds, up or down shows where
 * it is, Back closes it. The phone's page does the same. The bar at the bottom shows for a few
 * seconds after each press and stays while paused, in TV Home's colours and type.
 */
public class PhoneVideoActivity extends Activity implements PhoneVideo.Player {

    static final String EXTRA_PATH = "path";
    static final String EXTRA_TITLE = "title";

    private static final int CREAM = 0xFFEFE7DA;
    private static final int MUTED = 0x99EFE7DA;
    private static final int ACCENT = 0xFFD3A55A;
    private static final long JUMP_MS = 10 * 1000;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private VideoView video;
    private View overlay;
    private TextView title;
    private TextView status;
    private TextView time;
    private TextView centre;
    private Bar bar;
    private float unit;

    private volatile long position;
    private volatile long duration;
    private volatile boolean playing;
    private volatile boolean ended;
    private boolean prepared;
    private boolean failed;
    private long lastJumpKey;
    private String note;
    private long noteUntil;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            ui.postDelayed(this, 500);
        }
    };

    private final Runnable hide = () -> {
        if (playing && !failed) {
            overlay.animate().alpha(0f).setDuration(400).start();
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        unit = getResources().getDisplayMetrics().widthPixels / 1920f;
        setContentView(build());
        load(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        load(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        PhoneVideo.get(this).attach(this);
        ui.post(tick);
    }

    @Override
    protected void onStop() {
        ui.removeCallbacks(tick);
        ui.removeCallbacks(hide);
        PhoneVideo.get(this).detach(this);
        video.stopPlayback();
        super.onStop();
        // Out of sight means done: a video never plays on behind another app.
        finish();
    }

    private void load(Intent intent) {
        String path = intent == null ? null : intent.getStringExtra(EXTRA_PATH);
        if (path == null || !new File(path).exists()) {
            finish();
            return;
        }
        String name = intent.getStringExtra(EXTRA_TITLE);
        title.setText(niceName(name));
        prepared = false;
        failed = false;
        ended = false;
        playing = false;
        position = 0;
        duration = 0;
        centre.setText("Starting…");
        centre.setVisibility(View.VISIBLE);
        video.setVideoPath(path);
        video.start();
        show();
    }

    /* ---------- Layout ---------- */

    private int px(float cssPixels) {
        return Math.round(cssPixels * unit);
    }

    private Typeface face(int weight) {
        try {
            return new Typeface.Builder(getAssets(), "fonts/inter.ttf")
                    .setFontVariationSettings("'wght' " + weight)
                    .build();
        } catch (RuntimeException e) {
            return weight >= 600 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT;
        }
    }

    private TextView text(float size, int weight, int colour) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(size));
        t.setTypeface(face(weight));
        t.setTextColor(colour);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setIncludeFontPadding(false);
        return t;
    }

    private View build() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        video = new VideoView(this);
        video.setOnPreparedListener(this::onPrepared);
        video.setOnCompletionListener(mp -> {
            ended = true;
            playing = false;
            refresh();
            show();
        });
        video.setOnErrorListener((mp, what, extra) -> {
            failed = true;
            playing = false;
            centre.setText("The TV can't play this video.");
            centre.setVisibility(View.VISIBLE);
            status.setText("Press Back to close");
            PhoneVideo.get(this).failed("The TV could not play this video. Videos from a phone's camera usually work; try another one.");
            show();
            return true;
        });
        root.addView(video, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        centre = text(30, 550, CREAM);
        centre.setGravity(Gravity.CENTER);
        root.addView(centre, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.BOTTOM);
        panel.setPadding(px(96), px(120), px(96), px(64));
        panel.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xE6100D0B, 0x99100D0B, 0x00100D0B}));

        TextView eyebrow = text(17, 650, ACCENT);
        eyebrow.setText("FROM YOUR PHONE");
        eyebrow.setLetterSpacing(0.12f);
        panel.addView(eyebrow);

        title = text(44, 650, CREAM);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = px(12);
        panel.addView(title, titleLp);

        bar = new Bar(this);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(6));
        barLp.topMargin = px(30);
        panel.addView(bar, barLp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        status = text(20, 500, MUTED);
        time = text(20, 500, MUTED);
        time.setFontFeatureSettings("'tnum'");
        row.addView(status, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(time, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = px(18);
        panel.addView(row, rowLp);

        overlay = panel;
        root.addView(panel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        return root;
    }

    /** The thin progress line, in the accent colour on a faint track. */
    private static final class Bar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float fraction;

        Bar(Context context) {
            super(context);
        }

        void set(float f) {
            if (Math.abs(f - fraction) > 0.0005f) {
                fraction = f;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float r = getHeight() / 2f;
            rect.set(0, 0, getWidth(), getHeight());
            paint.setColor(0x2EEFE7DA);
            canvas.drawRoundRect(rect, r, r, paint);
            rect.right = getWidth() * Math.max(0f, Math.min(1f, fraction));
            paint.setColor(ACCENT);
            canvas.drawRoundRect(rect, r, r, paint);
        }
    }

    /* ---------- Playing ---------- */

    private void onPrepared(MediaPlayer mp) {
        prepared = true;
        duration = Math.max(0, mp.getDuration());
        centre.setVisibility(View.GONE);
        refresh();
        show();
    }

    private void refresh() {
        if (prepared && !failed) {
            position = Math.max(0, video.getCurrentPosition());
            duration = Math.max(duration, video.getDuration());
            playing = video.isPlaying();
        }
        bar.set(duration > 0 ? position / (float) duration : 0f);
        time.setText(duration > 0 ? clock(position) + " / " + clock(duration) : "");
        if (failed) {
            return;
        }
        if (note != null && SystemClock.uptimeMillis() < noteUntil) {
            status.setText(note);
        } else if (!prepared) {
            status.setText("");
        } else if (ended) {
            status.setText("Finished · OK to watch again · Back to close");
        } else if (!playing) {
            status.setText("Paused · OK to play · ◀ ▶ 10 seconds");
        } else {
            status.setText("OK to pause · ◀ ▶ 10 seconds · Back to close");
        }
    }

    /** Shows the bar, and hides it again a few seconds later while playing. */
    private void show() {
        overlay.animate().cancel();
        overlay.animate().alpha(1f).setDuration(200).start();
        ui.removeCallbacks(hide);
        ui.postDelayed(hide, 3500);
    }

    private void toggle() {
        if (!prepared || failed) {
            return;
        }
        if (ended) {
            ended = false;
            video.seekTo(0);
            video.start();
        } else if (video.isPlaying()) {
            video.pause();
        } else {
            video.start();
        }
        playing = video.isPlaying();
        refresh();
        show();
    }

    private void jump(long by) {
        if (!prepared || failed) {
            return;
        }
        long target = Math.max(0, Math.min(Math.max(0, duration - 500), video.getCurrentPosition() + by));
        seek(target);
        flash(by < 0 ? "Back 10 seconds" : "Forward 10 seconds");
    }

    private void seek(long to) {
        if (!prepared || failed) {
            return;
        }
        ended = false;
        video.seekTo((int) to);
        position = to;
        refresh();
        show();
    }

    private void flash(String text) {
        note = text;
        noteUntil = SystemClock.uptimeMillis() + 1200;
        refresh();
        ui.postDelayed(this::refresh, 1300);
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent event) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                if (event.getRepeatCount() == 0) {
                    toggle();
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                if (prepared && !video.isPlaying()) {
                    toggle();
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (prepared && video.isPlaying()) {
                    toggle();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: {
                // Held down, it keeps jumping, a few times a second.
                long now = SystemClock.uptimeMillis();
                if (event.getRepeatCount() == 0 || now - lastJumpKey > 220) {
                    lastJumpKey = now;
                    boolean back = code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_MEDIA_REWIND;
                    jump(back ? -JUMP_MS : JUMP_MS);
                }
                return true;
            }
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_INFO:
                show();
                return true;
            case KeyEvent.KEYCODE_MEDIA_STOP:
                finish();
                return true;
            default:
                return super.onKeyDown(code, event);
        }
    }

    /* ---------- PhoneVideo.Player: the phone's remote ---------- */

    @Override
    public void command(String what, long value) {
        switch (what) {
            case "toggle":
                toggle();
                break;
            case "play":
                if (prepared && (!video.isPlaying() || ended)) {
                    toggle();
                }
                break;
            case "pause":
                if (prepared && video.isPlaying()) {
                    toggle();
                }
                break;
            case "back":
                jump(-JUMP_MS);
                break;
            case "fwd":
                jump(JUMP_MS);
                break;
            case "seek":
                seek(Math.max(0, Math.min(Math.max(0, duration - 500), value)));
                break;
            case "stop":
                finish();
                break;
            default:
                break;
        }
    }

    @Override
    public long position() {
        return position;
    }

    @Override
    public long duration() {
        return duration;
    }

    @Override
    public boolean playing() {
        return playing;
    }

    @Override
    public boolean ended() {
        return ended;
    }

    /* ---------- Words ---------- */

    private static String clock(long ms) {
        long s = ms / 1000;
        long h = s / 3600;
        long m = (s % 3600) / 60;
        long sec = s % 60;
        return h > 0 ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec) : String.format(Locale.ROOT, "%d:%02d", m, sec);
    }

    /** "IMG_4412.MOV" reads as "IMG_4412"; a missing name as "Video". */
    static String niceName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "Video";
        }
        String n = name.trim();
        int dot = n.lastIndexOf('.');
        if (dot > 0 && n.length() - dot <= 6) {
            n = n.substring(0, dot);
        }
        return n;
    }
}
