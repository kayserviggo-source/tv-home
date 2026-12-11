package se.tvhome.launcher;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The small web server behind "From phone" (see PhoneVideo). Plain Java, so it can be tried out
 * away from the TV.
 *
 * Everything lives under one secret path, /&lt;token&gt;/:
 *   GET  /&lt;token&gt;/          the page for the phone (from the app's assets)
 *   GET  /&lt;token&gt;/state     what the TV is doing, as JSON
 *   POST /&lt;token&gt;/send      the video itself, as the request body
 *   POST /&lt;token&gt;/do?c=…    remote buttons: toggle, play, pause, back, fwd, seek (v=ms), stop, replay
 * Any other address gets a plain "not here". One video comes in at a time: a new one replaces
 * a transfer still under way.
 */
final class PhoneServer {

    interface Host {
        /** A file of the phone page (index.html, icon.png), or null. */
        byte[] asset(String name);

        /** Where an incoming video is written. Old ones are cleared out by the host. */
        File folder(long size) throws HostRefusal;

        void receiving(String name, long received, long size);

        void arrived(File file, String name);

        /** A transfer stopped before the end (the phone gave up, the network went). */
        void broken(String name);

        void command(String what, long value);

        /** What the TV is doing, as a JSON object. */
        String status();
    }

    /** The host turned a video down, with the reason for the phone. */
    static final class HostRefusal extends Exception {
        final int code;

        HostRefusal(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    static final long MAX_BYTES = 8L * 1024 * 1024 * 1024;

    private final Host host;
    private volatile String token;
    private volatile ServerSocket server;
    private Socket upload;

    PhoneServer(Host host, String token) {
        this.host = host;
        this.token = token;
    }

    void setToken(String token) {
        this.token = token;
    }

    boolean running() {
        ServerSocket s = server;
        return s != null && !s.isClosed();
    }

    int port() {
        ServerSocket s = server;
        return s == null ? -1 : s.getLocalPort();
    }

    /** Starts listening, on the given port if it is free (otherwise any). Returns the port. */
    synchronized int start(int preferred) throws IOException {
        if (running()) {
            return server.getLocalPort();
        }
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        try {
            s.bind(new InetSocketAddress(preferred));
        } catch (IOException taken) {
            s.close();
            s = new ServerSocket(0);
        }
        server = s;
        final ServerSocket listening = s;
        Thread loop = new Thread(() -> accept(listening), "phone-server");
        loop.setDaemon(true);
        loop.start();
        return s.getLocalPort();
    }

    synchronized void stop() {
        if (server != null) {
            closeQuietly(server);
            server = null;
        }
    }

    private void accept(ServerSocket listening) {
        while (!listening.isClosed()) {
            final Socket client;
            try {
                client = listening.accept();
            } catch (IOException e) {
                continue; // closed (loop ends) or a hiccup
            }
            Thread t = new Thread(() -> handle(client), "phone-request");
            t.setDaemon(true);
            t.start();
        }
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(20 * 1000);
            InputStream in = new BufferedInputStream(s.getInputStream(), 64 * 1024);
            String head = readHead(in);
            if (head == null) {
                return;
            }
            String[] lines = head.split("\r\n");
            String[] first = lines[0].split(" ");
            if (first.length < 2) {
                return;
            }
            String method = first[0];
            String target = first[1];
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).trim());
                }
            }
            String path = target;
            String query = "";
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            }
            String prefix = "/" + token;
            if (path.length() < prefix.length() || !same(path.substring(0, prefix.length()), prefix)
                    || (path.length() > prefix.length() && path.charAt(prefix.length()) != '/')) {
                page(s, 404, "This is TV Home on a TV. Open the link from the TV's <b>From phone</b> screen.");
                return;
            }
            if (path.length() == prefix.length()) {
                send(s, 301, "text/plain", new byte[0], "Location: " + prefix + "/\r\n");
                return;
            }
            String what = path.substring(prefix.length() + 1);
            switch (what) {
                case "":
                case "index.html":
                    asset(s, "index.html", "text/html; charset=utf-8");
                    break;
                case "icon.png":
                    asset(s, "icon.png", "image/png");
                    break;
                case "state":
                    json(s, 200, host.status());
                    break;
                case "do": {
                    Map<String, String> params = params(query);
                    String c = params.get("c");
                    long v = 0;
                    try {
                        v = Long.parseLong(params.containsKey("v") ? params.get("v") : "0");
                    } catch (NumberFormatException ignored) {
                        // No value.
                    }
                    if (c != null && c.matches("[a-z]{2,10}")) {
                        host.command(c, v);
                    }
                    json(s, 200, host.status());
                    break;
                }
                case "send":
                    if (!"POST".equals(method) && !"PUT".equals(method)) {
                        json(s, 405, error("Send the video with POST."));
                    } else {
                        receive(s, in, headers);
                    }
                    break;
                default:
                    page(s, 404, "Not here.");
            }
        } catch (IOException | RuntimeException ignored) {
            // The phone went away mid-request; nothing to answer.
        }
    }

    private void receive(Socket s, InputStream in, Map<String, String> headers) throws IOException {
        long length;
        try {
            length = Long.parseLong(headers.containsKey("content-length") ? headers.get("content-length") : "-1");
        } catch (NumberFormatException e) {
            length = -1;
        }
        String name = decode(headers.get("x-name"));
        if (name == null || name.trim().isEmpty()) {
            name = "Video";
        }
        name = name.trim();
        if (name.length() > 120) {
            name = name.substring(0, 120);
        }
        if (length <= 0) {
            json(s, 411, error("The phone did not say how big the video is. Try again."));
            return;
        }
        if (length > MAX_BYTES) {
            json(s, 413, error("That video is too big for the TV (over 8 GB)."));
            return;
        }
        File folder;
        try {
            folder = host.folder(length);
        } catch (HostRefusal refusal) {
            json(s, refusal.code, error(refusal.getMessage()));
            return;
        }
        if ("100-continue".equalsIgnoreCase(headers.get("expect"))) {
            OutputStream out = s.getOutputStream();
            out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
        Socket previous;
        synchronized (this) {
            previous = upload;
            upload = s;
        }
        if (previous != null) {
            closeQuietly(previous); // the newer video wins
        }
        File file = new File(folder, "video-" + System.currentTimeMillis() + "." + extension(name));
        s.setSoTimeout(30 * 1000);
        long received = 0;
        host.receiving(name, 0, length);
        try (FileOutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[256 * 1024];
            long left = length;
            while (left > 0) {
                int n = in.read(buffer, 0, (int) Math.min(buffer.length, left));
                if (n < 0) {
                    throw new EOFException();
                }
                out.write(buffer, 0, n);
                left -= n;
                received += n;
                host.receiving(name, received, length);
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            boolean mine;
            synchronized (this) {
                mine = upload == s;
                if (mine) {
                    upload = null;
                }
            }
            if (mine) {
                host.broken(name);
            }
            return;
        }
        synchronized (this) {
            if (upload == s) {
                upload = null;
            }
        }
        json(s, 200, "{\"ok\":true}");
        host.arrived(file, name);
    }

    /* ---------- HTTP bits ---------- */

    /** The request line and headers, up to the empty line. Null if the request is not HTTP. */
    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream(512);
        int last = 0;
        while (head.size() < 16 * 1024) {
            int b = in.read();
            if (b < 0) {
                return null;
            }
            head.write(b);
            last = (last << 8) | b;
            if (last == 0x0D0A0D0A) {
                String text = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
                return text.substring(0, text.length() - 4);
            }
        }
        return null;
    }

    private void asset(Socket s, String name, String type) throws IOException {
        byte[] body = host.asset(name);
        if (body == null) {
            page(s, 404, "Not here.");
        } else {
            send(s, 200, type, body, "");
        }
    }

    private static void json(Socket s, int code, String body) throws IOException {
        send(s, code, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8), "");
    }

    private static void page(Socket s, int code, String text) throws IOException {
        String html = "<!doctype html><meta charset=utf-8><meta name=viewport content=\"width=device-width\">"
                + "<title>TV Home</title><body style=\"margin:0;min-height:100vh;display:flex;align-items:center;"
                + "justify-content:center;background:#1A1613;color:#EFE7DA;font:18px/1.5 system-ui,sans-serif;"
                + "text-align:center;padding:0 28px\"><p>" + text + "</p>";
        send(s, code, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8), "");
    }

    private static void send(Socket s, int code, String type, byte[] body, String extra) throws IOException {
        String head = "HTTP/1.1 " + code + " " + reason(code) + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + extra
                + "Connection: close\r\n\r\n";
        OutputStream out = s.getOutputStream();
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 301: return "Moved Permanently";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 411: return "Length Required";
            case 413: return "Payload Too Large";
            case 507: return "Insufficient Storage";
            default: return "Error";
        }
    }

    static String error(String message) {
        return "{\"error\":\"" + escape(message) + "\"}";
    }

    static String escape(String text) {
        StringBuilder out = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 0x20) {
                out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static Map<String, String> params(String query) {
        Map<String, String> out = new HashMap<>();
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                out.put(part.substring(0, eq), decode(part.substring(eq + 1)));
            } else if (!part.isEmpty()) {
                out.put(part, "");
            }
        }
        return out;
    }

    private static String decode(String text) {
        if (text == null) {
            return null;
        }
        try {
            return URLDecoder.decode(text, "UTF-8");
        } catch (UnsupportedEncodingException | IllegalArgumentException e) {
            return text;
        }
    }

    /** The video's own file ending (mov, mp4, mkv…), which helps the TV's player. */
    static String extension(String name) {
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (ext.matches("[a-z0-9]{2,5}")) {
                return ext;
            }
        }
        return "mp4";
    }

    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static void closeQuietly(java.io.Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
            // Closed either way.
        }
    }
}
