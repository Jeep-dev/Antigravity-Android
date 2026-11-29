package com.jeep.antigravity;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * The agy bridge (assets/bridge.py), run by {@link BridgeService} inside this app's
 * userland and reached over HTTP on a Unix socket in this app's own files: no other app can
 * reach it, so nothing is signed. Results and events arrive on the main thread.
 */
final class Bridge {
    /** The bridge's socket in the userland (SOCKET_FILE in bridge.py). */
    static final String SOCKET = Userland.HOME + "/.agyapp/bridge.sock";

    interface Reply { void done(int status, JSONObject data); }
    interface Events { void events(List<JSONObject> batch); void link(boolean up); }

    private final Context context;
    private final Userland userland;
    /** {@link #SOCKET} as a path of this app's files. */
    private final String socket;
    private final Events listener;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Handler ui = new Handler(Looper.getMainLooper());
    /** The event stream is being read: set once, so two connects never start two readers. */
    private final java.util.concurrent.atomic.AtomicBoolean reading = new java.util.concurrent.atomic.AtomicBoolean();
    /** Last event seen; -1 asks only for events from now on (nothing from before this launch). */
    private volatile long lastSeq = -1;
    /** The start of the bridge lastSeq counts in (its hello): a count of another bridge starts over. */
    private volatile String lastBridge;
    private final List<JSONObject> pending = new ArrayList<>();
    private boolean flushQueued;
    private long lastFlushAt = -33;
    /** When this app last asked for the bridge to start: a start still under way is not repeated. */
    private volatile long startedAt;
    private volatile boolean closed;
    private volatile Answer activeEvent;
    /** Elapsed time of the last SSE line (event, ping or hello): detects a half-open stream on resume. */
    private volatile long lastEventAt;

    Bridge(Context context, Events listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        userland = new Userland(this.context);
        socket = userland.file(SOCKET).getPath();
    }

    /** VERSION in the bridge.py this app carries: a running bridge of another version is replaced. */
    private int version;

    /** Read once, on the first check (off the main thread). */
    private int version() {
        if (version == 0) version = bundledVersion(context);
        return version;
    }

    private static int bundledVersion(Context context) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^VERSION = (\\d+)")
                    .matcher(Userland.read(context.getAssets().open("bridge.py")));
            return m.find() ? Integer.parseInt(m.group(1)) : -1;
        } catch (java.io.IOException e) {
            return -1;
        }
    }

    void get(String path, Reply reply) { request("GET", path, null, reply); }

    void post(String path, JSONObject body, Reply reply) { request("POST", path, body.toString(), reply); }

    private void postUi(Runnable r) {
        if (!closed) ui.post(() -> { if (!closed) r.run(); });
    }

    private void submit(Runnable r) {
        if (closed) return;
        try {
            pool.execute(r);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // closed meanwhile
        }
    }

    private void request(String method, String path, String body, Reply reply) {
        submit(() -> answer(exchange(method, path, body), reply));
    }

    private void answer(Object[] r, Reply reply) {
        JSONObject data;
        try {
            data = new JSONObject((String) r[1]);
        } catch (JSONException e) {
            data = new JSONObject();
        }
        JSONObject result = data;
        if (reply != null) postUi(() -> reply.done((int) r[0], result));
    }

    /**
     * Saves a file the user attached into the folder, its bytes streamed from where it is (never
     * held whole); the reply has the path it got.
     */
    void upload(String cwd, String name, android.net.Uri uri, Reply reply) {
        submit(() -> {
            android.content.ContentResolver resolver = context.getContentResolver();
            java.io.File spool = null;
            try {
                long length = -1;
                try (android.content.res.AssetFileDescriptor fd = resolver.openAssetFileDescriptor(uri, "r")) {
                    if (fd != null) length = fd.getLength();
                } catch (IOException | RuntimeException ignored) {
                    // not known: copied aside first
                }
                if (length < 0) {
                    // The bridge needs the length first: a stream of unknown length is copied aside.
                    spool = java.io.File.createTempFile("upload", null, context.getCacheDir());
                    try (InputStream in = resolver.openInputStream(uri); OutputStream out = new java.io.FileOutputStream(spool)) {
                        if (in == null) throw new IOException("unreadable");
                        Userland.copy(in, out);
                    }
                    length = spool.length();
                }
                java.io.File from = spool;
                String path = "/upload?cwd=" + android.net.Uri.encode(cwd) + "&name=" + android.net.Uri.encode(name);
                answer(exchange("POST", path, "application/octet-stream", length, out -> {
                    try (InputStream in = from != null ? new java.io.FileInputStream(from) : resolver.openInputStream(uri)) {
                        if (in == null) throw new IOException("unreadable");
                        Userland.copy(in, out);
                    }
                }), reply);
            } catch (IOException | RuntimeException e) {
                answer(new Object[]{400, String.valueOf(new JSONObject(java.util.Collections.singletonMap("error", "读不了这个文件")))}, reply);
            } finally {
                if (spool != null) spool.delete();
            }
        });
    }

    /** A picture of a saved conversation by its reference (ccimg:…), read from the bridge; null when it cannot be. */
    byte[] image(String ref) {
        String[] p = ref.split(":");
        if (p.length != 4) return null;
        Object[] r = exchange("GET", "/image?id=" + android.net.Uri.encode(p[1]) + "&at=" + p[2] + "&n=" + p[3], null);
        if ((int) r[0] != 200) return null;
        try {
            return android.util.Base64.decode(new JSONObject((String) r[1]).optString("data"), android.util.Base64.DEFAULT);
        } catch (JSONException | IllegalArgumentException e) {
            return null;
        }
    }

    /** Opens a streaming POST to the bridge (raw body, ended by shutdownOutput()). */
    LocalSocket openStream(String path, String contentType) throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(socket, LocalSocketAddress.Namespace.FILESYSTEM));
            s.setSoTimeout(30_000);
            String head = "POST " + target(path) + " HTTP/1.1\r\nHost: bridge\r\nConnection: close\r\nContent-Type: " + contentType + "\r\n\r\n";
            OutputStream out = s.getOutputStream();
            out.write(head.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return s;
        } catch (IOException | RuntimeException e) {
            try { s.close(); } catch (IOException ignored) { /* closed */ }
            throw e;
        }
    }

    /** Reads the HTTP JSON answer of a socket opened with {@link #openStream}, closing it. */
    Object[] finishStream(LocalSocket s) {
        try (Answer a = new Answer(s)) {
            String[] status = line(a.in).split(" ");
            try {
                a.status = Integer.parseInt(status.length > 1 ? status[1] : "");
                for (String h; !(h = line(a.in)).isEmpty(); ) {
                    int colon = h.indexOf(':');
                    if (colon > 0 && h.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                        a.length = Long.parseLong(h.substring(colon + 1).trim());
                    }
                }
            } catch (NumberFormatException e) {
                throw new IOException("not an HTTP answer", e);
            }
            return new Object[]{a.status, readBody(a)};
        } catch (IOException e) {
            return new Object[]{-1, ""};
        }
    }

    /** Status of an exchange when nothing listens on the bridge's socket. */
    static final int REFUSED = -3;

    interface Body { void write(OutputStream out) throws IOException; }

    private Object[] exchange(String method, String path, String body) {
        if (body == null) return exchange(method, path, null, 0, null);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return exchange(method, path, "application/json", bytes.length, out -> out.write(bytes));
    }

    /**
     * One HTTP exchange; status REFUSED when the bridge's socket could not be connected to (the
     * error's text as the body), -1 when the bridge cannot be reached
     * otherwise, -2 when it does not answer in time.
     */
    private Object[] exchange(String method, String path, String type, long length, Body body) {
        // Plugins and MCP servers are set up by agy itself, and a file is written whole
        // before the answer: these may take minutes.
        int timeout = path.startsWith("/health") ? 1500
                : path.startsWith("/upload") ? 310_000 : 30000;
        long start = android.os.SystemClock.elapsedRealtime();
        try (Answer a = send(method, path, type, length, body, timeout)) {
            return new Object[]{a.status, readBody(a)};
        } catch (Refused e) {
            return new Object[]{REFUSED, String.valueOf(e.getMessage())};
        } catch (IOException e) {
            // A read that timed out is only an error on a LocalSocket: told by the time it took.
            return new Object[]{android.os.SystemClock.elapsedRealtime() - start >= timeout - 50 ? -2 : -1, ""};
        }
    }

    /** Nothing listens on the bridge's socket (or there is none). */
    private static final class Refused extends IOException {
        Refused(IOException cause) { super(cause.getMessage(), cause); }
    }

    /** An answer whose head is read: its status and length; the body is read from in. */
    private static final class Answer implements java.io.Closeable {
        final LocalSocket socket;
        final InputStream in;
        int status;
        long length = -1;

        Answer(LocalSocket socket) throws IOException {
            this.socket = socket;
            in = new BufferedInputStream(socket.getInputStream(), 16384);
        }

        @Override public void close() {
            try { socket.close(); } catch (IOException ignored) { /* closed */ }
        }
    }

    /** Sends one request on a new connection (closed after the answer) and reads the answer's head. */
    private Answer send(String method, String path, String type, long length, Body body, int timeout) throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            try {
                s.connect(new LocalSocketAddress(socket, LocalSocketAddress.Namespace.FILESYSTEM));
            } catch (IOException e) {
                throw new Refused(e);
            }
            s.setSoTimeout(timeout);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 16384);
            StringBuilder head = new StringBuilder(method).append(' ').append(target(path))
                    .append(" HTTP/1.1\r\nHost: bridge\r\nConnection: close\r\n");
            if (body != null) head.append("Content-Type: ").append(type).append("\r\nContent-Length: ").append(length).append("\r\n");
            out.write(head.append("\r\n").toString().getBytes(StandardCharsets.UTF_8));
            if (body != null) body.write(out);
            out.flush();
            Answer a = new Answer(s);
            String[] status = line(a.in).split(" "); // HTTP/1.1 200 OK
            try {
                a.status = Integer.parseInt(status.length > 1 ? status[1] : "");
                for (String h; !(h = line(a.in)).isEmpty(); ) {
                    int colon = h.indexOf(':');
                    if (colon > 0 && h.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                        a.length = Long.parseLong(h.substring(colon + 1).trim());
                    }
                }
            } catch (NumberFormatException e) {
                throw new IOException("not an HTTP answer", e);
            }
            return a;
        } catch (IOException | RuntimeException | Error t) {
            try { s.close(); } catch (IOException ignored) { /* closed */ }
            throw t;
        }
    }

    /** The request target as sent: the path with what is not plain ASCII percent-encoded. */
    private static String target(String path) {
        StringBuilder out = new StringBuilder();
        for (byte b : path.getBytes(StandardCharsets.UTF_8)) {
            int ch = b & 0xff;
            if (ch > 0x20 && ch < 0x7f) out.append((char) ch);
            else out.append('%').append(Character.forDigit(ch >> 4, 16)).append(Character.forDigit(ch & 15, 16));
        }
        return out.toString();
    }

    /** A line of the answer's head, without its line end. */
    private static String line(InputStream in) throws IOException {
        StringBuilder out = new StringBuilder();
        for (int ch; (ch = in.read()) != '\n'; ) {
            if (ch < 0) throw new EOFException();
            if (ch != '\r') out.append((char) ch);
        }
        return out.toString();
    }

    /** The answer's body: its Content-Length, or all until the bridge closes the connection. */
    private static String readBody(Answer a) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        long left = a.length;
        for (int n; left != 0 && (n = a.in.read(buf, 0, left < 0 ? buf.length : (int) Math.min(buf.length, left))) > 0; ) {
            out.write(buf, 0, n);
            if (left > 0) left -= n;
        }
        if (left > 0) throw new EOFException();
        return out.toString("UTF-8");
    }

    /**
     * Makes sure a bridge of this app's version answers, starting one if needed.
     * Result: "ok", "install" (the userland is not unpacked yet) or "timeout".
     */
    void connect(boolean restart, java.util.function.Consumer<String> done) {
        submit(() -> {
            String result;
            if (!userland.ready()) {
                // Under root chroot, an older bridge running as uid=0 can survive an APK update;
                // stop it before unpacking the new userland so the next connect starts fresh.
                userland.stopBridge(true);
                result = "install";
            } else {
                String why = restart ? "restart asked in the app" : isUp();
                if (why == null) { startedAt = 0; result = "ok"; }
                else if (startedAt != 0 && android.os.SystemClock.elapsedRealtime() - startedAt < 30_000 && !restart) result = waitUntilUp(0);
                else {
                    double oldStarted = restart ? healthStarted(exchange("GET", "/health", null)) : 0;
                    run(why);
                    result = waitUntilUp(oldStarted);
                }
            }
            if ("ok".equals(result)) startedAt = 0;
            if ("ok".equals(result) && !closed && reading.compareAndSet(false, true)) submit(this::readEvents);
            String r = result;
            postUi(() -> done.accept(r));
        });
    }

    private double healthStarted(Object[] health) {
        if ((int) health[0] != 200) return 0;
        try {
            return new JSONObject((String) health[1]).optDouble("started", 0);
        } catch (JSONException e) {
            return 0;
        }
    }

    private boolean isCurrent(Object[] health) {
        return isCurrent(health, 0);
    }

    private boolean isCurrent(Object[] health, double notStarted) {
        if ((int) health[0] != 200) return false;
        try {
            JSONObject h = new JSONObject((String) health[1]);
            if (h.optInt("version") != version()) return false;
            return notStarted == 0 || h.optDouble("started", 0) != notStarted;
        } catch (JSONException e) {
            return false;
        }
    }

    /**
     * Null when the bridge answers, else why it is to be started (for its log). Nothing listening
     * and no bridge process (the app was killed with it, its socket left) means no bridge: started
     * at once; one that does not answer gets three tries, so a busy bridge is not taken for a dead one.
     */
    private String isUp() {
        int status = 0;
        String error = "";
        for (int i = 0; i < 3; i++) {
            Object[] health = exchange("GET", "/health", null);
            if (isCurrent(health)) return null;
            status = (int) health[0];
            if (status == 200) return "another version was running";
            // No socket, or no bridge process: no bridge. A socket that refused while its bridge runs
            // may be one too busy to take it: it gets the tries, as starting one would replace it.
            if (status == REFUSED && !new java.io.File(socket).exists()) return "no bridge was running";
            if (status == REFUSED && userland.bridgePid() == 0) return "no bridge was running, its socket left";
            if (status == REFUSED) error = (String) health[1];
            try { Thread.sleep(150); } catch (InterruptedException e) { return "interrupted"; }
        }
        return status == REFUSED ? "nothing took the connection on the socket, three times (" + error + ")"
                : status == -2 ? "the running bridge did not answer within 1.5 s, three times"
                : status == -1 ? "the running bridge could not be reached, three times" : "the running bridge answered " + status;
    }

    /** Waits at most 30 s for the bridge just started (proot and Python take a while on a phone). */
    private String waitUntilUp(double notStarted) {
        long start = android.os.SystemClock.elapsedRealtime();
        long end = start + 30_000;
        while (!closed && android.os.SystemClock.elapsedRealtime() < end) {
            try { Thread.sleep(android.os.SystemClock.elapsedRealtime() - start < 2000 ? 50 : 100); } catch (InterruptedException e) { return "timeout"; }
            if (isCurrent(exchange("GET", "/health", null), notStarted)) return "ok";
        }
        return "timeout";
    }

    /** Called on app resume: if the event stream missed a 5 s ping while frozen, drop it to reconnect at once. */
    void checkLink() {
        if (closed || !reading.get()) return;
        long last = lastEventAt;
        if (last == 0 || android.os.SystemClock.elapsedRealtime() - last < 6500) return;
        submit(() -> {
            if (closed || !reading.get()) return;
            if (android.os.SystemClock.elapsedRealtime() - lastEventAt < 6500) return;
            Answer a = activeEvent;
            if (a != null) a.close();
        });
    }

    /** Has the service start the bridge; it replaces one already running. */
    private void run(String why) {
        lastSeq = -1;
        lastBridge = null;
        startedAt = android.os.SystemClock.elapsedRealtime();
        postUi(() -> BridgeService.start(context, why));
    }

    /** Reads the event stream, reconnecting, and hands events over in batches. */
    private void readEvents() {
        boolean up = false;
        int fails = 0;
        while (reading.get() && !closed) {
            Answer a = null;
            try {
                String bridge = lastBridge;
                String path = "/events?since=" + lastSeq + (lastSeq >= 0 && bridge != null ? "&bridge=" + android.net.Uri.encode(bridge) : "");
                a = send("GET", path, null, 0, null, 15000); // three missed pings: the bridge is gone or frozen
                activeEvent = a;
                if (a.status != 200) throw new IOException("status " + a.status);
                fails = 0;
                lastEventAt = android.os.SystemClock.elapsedRealtime();
                if (!up) {
                    up = true;
                    postUi(() -> listener.link(true));
                }
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(a.in, StandardCharsets.UTF_8));
                for (String line; reading.get() && !closed && (line = reader.readLine()) != null; ) {
                    lastEventAt = android.os.SystemClock.elapsedRealtime();
                    if (line.startsWith(": hello ")) {
                        String id = line.substring(8).trim();
                        String prev = lastBridge;
                        lastBridge = id;
                        if (prev != null && !prev.equals(id)) {
                            postUi(() -> { listener.link(false); listener.link(true); });
                        }
                    }
                    if (!line.startsWith("data: ")) continue;
                    try {
                        JSONObject event = new JSONObject(line.substring(6));
                        lastSeq = event.optLong("seq", 0);
                        queue(event);
                    } catch (JSONException ignored) {
                        // not an event
                    }
                }
                if (reading.get() && !closed) throw new EOFException("event stream closed");
            } catch (IOException e) {
                if (up) {
                    up = false;
                    postUi(() -> listener.link(false));
                }
                if (!reading.get() || closed) return;
                long wait = fails == 0 ? 200 : fails == 1 ? 500 : 1500;
                fails++;
                try { Thread.sleep(wait); } catch (InterruptedException ignored) { return; }
            } finally {
                if (activeEvent == a) activeEvent = null;
                if (a != null) a.close();
            }
        }
    }

    private void queue(JSONObject event) {
        if (closed) return;
        long delay;
        synchronized (pending) {
            pending.add(event);
            if (flushQueued) return;
            flushQueued = true;
            long elapsed = android.os.SystemClock.uptimeMillis() - lastFlushAt;
            delay = elapsed >= 33 ? 0 : 33 - elapsed;
        }
        Runnable flush = () -> {
            if (closed) return;
            List<JSONObject> batch;
            synchronized (pending) {
                batch = new ArrayList<>(pending);
                pending.clear();
                flushQueued = false;
                lastFlushAt = android.os.SystemClock.uptimeMillis();
            }
            if (!batch.isEmpty()) listener.events(batch);
        };
        if (delay == 0) ui.post(flush);
        else ui.postDelayed(flush, delay);
    }

    void close() {
        closed = true;
        reading.set(false);
        Answer a = activeEvent;
        activeEvent = null;
        if (a != null) a.close();
        ui.removeCallbacksAndMessages(null);
        pool.shutdownNow();
    }
}
