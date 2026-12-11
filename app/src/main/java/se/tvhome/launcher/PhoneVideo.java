package se.tvhome.launcher;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.Locale;

/**
 * "From phone": plays a video from a phone on the TV, with nothing to install on the phone.
 *
 * TV Home listens on the home network at a fixed address with a secret part, the link in the
 * QR code on the From phone screen. The phone opens it in its browser, picks a video and sends
 * it; once it has arrived, the TV plays it full screen (PhoneVideoActivity), even from inside
 * another app, and the page on the phone works as a remote. Only someone with the link can send
 * anything, and "New link" on the TV makes the old one stop working. Each video is kept only
 * until the next one comes.
 *
 * After the first use the listener starts with TV Home, so a link saved on the phone (Add to
 * Home Screen) keeps working.
 */
final class PhoneVideo implements PhoneServer.Host {

    static final int PORT = 8642;
    /** Room left free on the TV after a video, so the TV itself never runs out. */
    private static final long SPARE_BYTES = 500L * 1024 * 1024;

    /** The full-screen player, while it is open. Called on the main thread. */
    interface Player {
        void command(String what, long value);

        long position();

        long duration();

        boolean playing();

        boolean ended();
    }

    private static PhoneVideo instance;

    static synchronized PhoneVideo get(Context context) {
        if (instance == null) {
            instance = new PhoneVideo(context.getApplicationContext());
        }
        return instance;
    }

    private final Context app;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PhoneServer server;

    private volatile String state = "off";   // off, ready, receiving, playing
    private volatile String name = "";
    private volatile String message = "";
    private volatile long received;
    private volatile long size;
    private volatile File current;
    private volatile String currentName = "";
    private volatile File pending;           // arrived while TV Home could not come to the front
    private volatile Player player;
    private Runnable listener;
    private long lastProgressNotice;

    private PhoneVideo(Context app) {
        this.app = app;
        this.prefs = App.prefs(app);
        String token = prefs.getString("phone-token", null);
        if (token == null) {
            token = randomToken();
            prefs.edit().putString("phone-token", token).apply();
        }
        server = new PhoneServer(this, token);
    }

    void setListener(Runnable listener) {
        this.listener = listener;
    }

    private void changed() {
        final Runnable l = listener;
        if (l != null) {
            main.post(l);
        }
    }

    /** Starts listening (from the From phone screen); remembered, so it starts with TV Home from now on. */
    void start() {
        prefs.edit().putBoolean("phone-on", true).apply();
        new Thread(this::startNow, "phone-start").start();
    }

    /** Starts listening if From phone has been used before. */
    void startIfUsed() {
        if (prefs.getBoolean("phone-on", false) && !server.running()) {
            new Thread(this::startNow, "phone-start").start();
        }
    }

    private synchronized void startNow() {
        if (!server.running()) {
            try {
                server.start(PORT);
            } catch (IOException e) {
                message = "Could not start listening on the TV.";
                changed();
                return;
            }
        }
        if ("off".equals(state)) {
            state = player != null ? "playing" : "ready";
        }
        changed();
    }

    /** A new secret link; pages and shortcuts with the old one stop working. */
    synchronized void newLink() {
        String token = randomToken();
        prefs.edit().putString("phone-token", token).apply();
        server.setToken(token);
        changed();
    }

    String url() {
        if (!server.running()) {
            return "";
        }
        String ip = SpotifyLink.lanAddress();
        if (ip == null) {
            return "";
        }
        return "http://" + ip + ":" + server.port() + "/" + prefs.getString("phone-token", "") + "/";
    }

    /** For the TV's From phone screen. */
    String snapshot() {
        try {
            JSONObject o = new JSONObject();
            o.put("state", state);
            o.put("url", url());
            o.put("name", name);
            o.put("received", received);
            o.put("size", size);
            o.put("message", message);
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    /* ---------- The player ---------- */

    void attach(Player p) {
        player = p;
        pending = null;
        if (!"receiving".equals(state)) {
            state = "playing";
        }
        changed();
    }

    void detach(Player p) {
        if (player == p) {
            player = null;
            if ("playing".equals(state)) {
                state = server.running() ? "ready" : "off";
            }
            changed();
        }
    }

    void failed(String why) {
        message = why;
        changed();
    }

    /** When TV Home comes up: a video that arrived while it could not come forward plays now. */
    void openPending(Activity activity) {
        File waiting = pending;
        if (waiting != null && waiting.exists()) {
            pending = null;
            activity.startActivity(playIntent(waiting, name));
        }
    }

    private Intent playIntent(File file, String title) {
        return new Intent(app, PhoneVideoActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(PhoneVideoActivity.EXTRA_PATH, file.getPath())
                .putExtra(PhoneVideoActivity.EXTRA_TITLE, title);
    }

    private void play(final File file, final String title) {
        current = file;
        currentName = title;
        name = title;
        message = "";
        state = "playing";
        changed();
        main.post(() -> {
            if (Foreground.homeVisible || player != null) {
                try {
                    app.startActivity(playIntent(file, title));
                    return;
                } catch (RuntimeException ignored) {
                    // Fall through to asking the Home button's process.
                }
            }
            // Another app is in front: only the Home button's process may bring something
            // forward from the background, so the request goes through it.
            Intent open = new Intent(App.ACTION_OPEN).setPackage(app.getPackageName())
                    .putExtra(PhoneVideoActivity.EXTRA_PATH, file.getPath())
                    .putExtra(PhoneVideoActivity.EXTRA_TITLE, title);
            app.sendBroadcast(open, App.PERMISSION_INTERNAL);
            main.postDelayed(() -> {
                if (player == null && current == file && "playing".equals(state)) {
                    // Nothing opened (the Home button service is off): it waits for TV Home.
                    pending = file;
                    state = "ready";
                    message = "The video is on the TV. Press Home on the remote to watch it.";
                    changed();
                }
            }, 6000);
        });
    }

    /* ---------- PhoneServer.Host (called on the server's threads) ---------- */

    @Override
    public byte[] asset(String fileName) {
        try (InputStream in = app.getAssets().open("phone/" + fileName)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public File folder(long incoming) throws PhoneServer.HostRefusal {
        File dir = new File(app.getCacheDir(), "phone");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        // Only the newest video is kept: clear out the others (the one playing keeps playing
        // from the open file until the new one takes over).
        File[] old = dir.listFiles();
        if (old != null) {
            for (File f : old) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
        long free = dir.getUsableSpace();
        if (free - SPARE_BYTES < incoming) {
            long room = Math.max(0, free - SPARE_BYTES);
            throw new PhoneServer.HostRefusal(507, String.format(Locale.ROOT,
                    "Not enough room on the TV: this video is %s and there is room for %s.", megabytes(incoming), megabytes(room)));
        }
        return dir;
    }

    @Override
    public void receiving(String fileName, long got, long total) {
        boolean first = !"receiving".equals(state) || got == 0;
        state = "receiving";
        name = fileName;
        received = got;
        size = total;
        message = "";
        long now = SystemClock.uptimeMillis();
        if (first || got == total || now - lastProgressNotice > 400) {
            lastProgressNotice = now;
            changed();
        }
    }

    @Override
    public void arrived(File file, String fileName) {
        play(file, fileName);
    }

    @Override
    public void broken(String fileName) {
        state = player != null ? "playing" : "ready";
        name = currentName;
        message = "The video did not arrive completely. Try sending it again.";
        changed();
    }

    @Override
    public void command(final String what, final long value) {
        if ("replay".equals(what) && player == null) {
            File last = current;
            if (last != null && last.exists()) {
                play(last, currentName);
            }
            return;
        }
        main.post(() -> {
            Player p = player;
            if (p != null) {
                p.command(what, value);
            }
        });
    }

    @Override
    public String status() {
        try {
            JSONObject o = new JSONObject();
            o.put("state", state);
            o.put("name", name);
            o.put("received", received);
            o.put("size", size);
            o.put("message", message);
            Player p = player;
            o.put("open", p != null);
            if (p != null) {
                o.put("playing", p.playing());
                o.put("ended", p.ended());
                o.put("position", p.position());
                o.put("duration", p.duration());
            }
            File last = current;
            o.put("again", p == null && last != null && last.exists());
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    private static String megabytes(long bytes) {
        double mb = bytes / (1024.0 * 1024.0);
        return mb >= 1024 ? String.format(Locale.ROOT, "%.1f GB", mb / 1024) : String.format(Locale.ROOT, "%.0f MB", mb);
    }

    private static String randomToken() {
        String letters = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        SecureRandom random = new SecureRandom();
        StringBuilder out = new StringBuilder(10);
        for (int i = 0; i < 10; i++) {
            out.append(letters.charAt(random.nextInt(letters.length())));
        }
        return out.toString();
    }
}
