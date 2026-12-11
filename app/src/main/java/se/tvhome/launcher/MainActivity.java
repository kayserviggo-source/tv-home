package se.tvhome.launcher;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.WebSettings;
import android.webkit.WebView;

/** The home screen: one full-screen page that draws the interface, plus the bridge to the TV. */
public class MainActivity extends Activity {

    static final String EXTRA_VIEW = "view";
    static final int REQUEST_TV_LISTINGS = 7;

    /** How long OK must be held to count as holding it. */
    private static final long HOLD_MS = 550;

    private WebView web;
    private boolean okHeld;
    /** Longest an arrow may repeat before the home screen stops following it (see dispatchKeyEvent). */
    private static final long ARROW_REPEAT_MAX_MS = 2500;
    private boolean arrowRunaway;
    private Bridge bridge;
    private MediaWatcher media;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        App.setReopen(this, false);
        media = MediaWatcher.get(this);
        bridge = new Bridge(this, media);
        bridge.setPendingView(getIntent() == null ? null : getIntent().getStringExtra(EXTRA_VIEW));

        web = new WebView(this);
        web.setBackgroundColor(0xFF1A1613);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);
        setContentView(web);

        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        // The page is laid out 1920 wide and scaled to the screen, whatever the TV reports.
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);

        // Only this app's own page is ever loaded here, so only it can reach the bridge.
        web.addJavascriptInterface(bridge, "Native");
        web.setWebViewClient(new AssetClient(this));
        web.loadUrl(App.ORIGIN + "/index.html");
        bridge.refreshContent(true);
        web.requestFocus();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String view = intent == null ? null : intent.getStringExtra(EXTRA_VIEW);
        emit("show", view == null ? "home" : view);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Foreground.homeVisible = true;
        Foreground.spotifyOpenedFromTile = false;
        media.setListener(() -> emit("media", ""));
        media.start();
        SonosWatcher.get(this).resume();
        Updater.get(this).check(false);
        SpotifyLink spotify = SpotifyLink.get(this);
        spotify.setListener(() -> emit("spotify", ""));
        spotify.refreshLibrary(false);
        PhoneVideo phone = PhoneVideo.get(this);
        phone.setListener(() -> emit("phone", ""));
        phone.startIfUsed();
        phone.openPending(this);
        // If Android has dropped the Home button service, switch it back on (when allowed to).
        web.removeCallbacks(mendHomeButton);
        web.postDelayed(mendHomeButton, 3000);
        web.resumeTimers();
        web.onResume();
        web.requestFocus();
        emit("resume", "");
    }

    private final Runnable mendHomeButton = () -> HomeButton.fixIfNeeded(this, false);

    @Override
    protected void onPause() {
        web.removeCallbacks(mendHomeButton);
        Foreground.homeVisible = false;
        SonosWatcher.get(this).pause();
        emit("pause", "");
        web.onPause();
        // Stop the page's clocks too while another app has the screen: TV Home should cost
        // the TV nothing then. (Media, Sonos and the sleep timer live on the Android side.)
        web.pauseTimers();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        media.setListener(null);
        SpotifyLink.get(this).setListener(null);
        PhoneVideo.get(this).setListener(null);
        web.destroy();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_TV_LISTINGS) {
            bridge.refreshContent(true);
            emit("permissions", "");
        }
    }

    @Override
    public void onBackPressed() {
        // Back never leaves the home screen; the interface decides what it closes.
        emit("back", "");
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (HomeKeyService.isArrow(code)) {
            // Sometimes the TV never hears an arrow being let go, and Android then repeats it on
            // its own until another button is pressed. Nobody holds an arrow this long on the home
            // screen, so past that point the repeats are ignored. Presses and releases go in the
            // key diary, to find out where the release gets lost.
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                arrowRunaway = false;
                KeyJournal.note(this, "keys-on-home", event, null);
            } else if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getEventTime() - event.getDownTime() > ARROW_REPEAT_MAX_MS) {
                    if (!arrowRunaway) {
                        arrowRunaway = true;
                        KeyJournal.note(this, "keys-on-home", event, "still repeating: ignored from here");
                    }
                    return true;
                }
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                KeyJournal.note(this, "keys-on-home", event, arrowRunaway ? "released after a runaway" : null);
                arrowRunaway = false;
            }
        }
        // The remote's OK button reaches the page as a plain Enter key, whatever the TV calls it.
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
                || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_BUTTON_A || code == KeyEvent.KEYCODE_BUTTON_SELECT) {
            // Holding OK: Android repeats the key while it is held. The page gets one "hold" for
            // it instead of a stream of presses, which used to cancel moving an app at once.
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() > 0) {
                if (!okHeld && (event.getRepeatCount() >= 1
                        && event.getEventTime() - event.getDownTime() >= HOLD_MS)) {
                    okHeld = true;
                    emit("hold", "");
                }
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                okHeld = false;
            }
            return super.dispatchKeyEvent(new KeyEvent(event.getDownTime(), event.getEventTime(),
                    event.getAction(), KeyEvent.KEYCODE_ENTER, 0, event.getMetaState(),
                    event.getDeviceId(), event.getScanCode(), event.getFlags() & ~KeyEvent.FLAG_LONG_PRESS,
                    event.getSource()));
        }
        if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_SETTINGS) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                emit("menu", "");
            }
            return true;
        }
        String command = null;
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                command = "toggle";
                break;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                command = "play";
                break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                command = "pause";
                break;
            case KeyEvent.KEYCODE_MEDIA_STOP:
                command = "pause";
                break;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                command = "next";
                break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                command = "prev";
                break;
            default:
                break;
        }
        if (command != null) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                bridge.media(command, ""); // goes to the TV app or the Sonos speaker on screen
                emit("input", "");
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    /** Tells the interface that something happened. */
    void emit(final String name, final String detail) {
        if (web == null) {
            return;
        }
        final String script = "window.TVHome&&window.TVHome.emit(" + quote(name) + "," + quote(detail) + ")";
        web.post(() -> web.evaluateJavascript(script, null));
    }

    private static String quote(String value) {
        return org.json.JSONObject.quote(value == null ? "" : value);
    }
}
