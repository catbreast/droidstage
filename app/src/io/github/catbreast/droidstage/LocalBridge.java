package io.github.catbreast.droidstage;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Loopback client to commd (127.0.0.1:18711). Registers with an app_hello
 * frame, then serves tool commands forwarded by commd, one response line
 * per command. Runs on its own thread; sequential dispatch (skeleton).
 * Auto-reconnects with backoff 1s doubling to 30s.
 */
public class LocalBridge implements Runnable {

    public static final String PREFS = "droidstage";
    public static final String KEY_TOKEN = "local_token";
    public static final String DEFAULT_TOKEN = ""  /* no default: set local_token in the app UI to match commd.json */;
    private static final String HOST = "127.0.0.1";
    private static final int PORT = 18711;

    /** UI-visible state: DISCONNECTED / CONNECTING / CONNECTED. */
    public static volatile String state = "DISCONNECTED";
    public static volatile String lastError = "";

    private final Context ctx;
    private volatile boolean running = false;
    private volatile Socket socket;
    private Thread thread;
    private final ExecutorService fastPool = Executors.newFixedThreadPool(2);
    private final ExecutorService workPool = Executors.newFixedThreadPool(3);
    // B-4：backoff 与连接建立时间放字段，供 run() 的
    // “活过 10s 则重置 backoff”共用。
    private volatile long backoff = 1000L;
    private volatile long connectedAt = 0L;

    public LocalBridge(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public synchronized void start() {
        if (thread != null && thread.isAlive()) return;
        running = true;
        thread = new Thread(this, "droidstage-bridge");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        closeSocket();
        if (thread != null) thread.interrupt();
        fastPool.shutdownNow();
        workPool.shutdownNow();
    }

    private ExecutorService pickPool(String tool) {
        if ("notify".equals(tool) || tool.endsWith(".status")) {
            return fastPool;
        }
        return workPool;
    }

    private void closeSocket() {
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        socket = null;
    }

    private String token() {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_TOKEN, DEFAULT_TOKEN);
    }

    @Override
    public void run() {
        while (running) {
            try {
                state = "CONNECTING";
                serveOnce();
            } catch (Exception e) {
                lastError = String.valueOf(e.getMessage());
            }
            closeSocket();
            if (!running) break;
            // B-4：这次连接活过 10s，就认为链路是好的，下次从 1s 起重试。
            if (connectedAt > 0 && System.currentTimeMillis() - connectedAt > 10000L) {
                backoff = 1000L;
            }
            connectedAt = 0L;
            state = "DISCONNECTED";
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException ie) {
                break;
            }
            backoff = Math.min(backoff * 2, 30000L);
        }
        state = "DISCONNECTED";
    }

    private void serveOnce() throws Exception {
        Socket s = new Socket();
        socket = s;
        s.connect(new InetSocketAddress(HOST, PORT), 5000);
        s.setTcpNoDelay(true);
        s.setKeepAlive(true);
        s.setSoTimeout(120000); // B-4：120s 无任何入站数据 -> 认为半开，重连
        BufferedReader in = new BufferedReader(
                new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        BufferedWriter out = new BufferedWriter(
                new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));

        JSONObject hello = new JSONObject();
        hello.put("type", "app_hello");
        hello.put("token", token());
        writeLine(out, hello.toString());

        final BufferedWriter outWriter = out;
        final Socket activeSock = s;
        String line;
        while (running && (line = in.readLine()) != null) {
            if (line.isEmpty()) continue;
            final JSONObject msg;
            try {
                msg = new JSONObject(line);
            } catch (Exception e) {
                continue; // not JSON: ignore
            }
            String type = msg.optString("type", "");
            if (type.equals("app_hello_ack")) {
                state = "CONNECTED";
                lastError = "";
                connectedAt = System.currentTimeMillis();
                backoff = 1000L;
                continue;
            }
            if (!msg.has("tool")) continue; // not a command frame
            final String tool = msg.optString("tool", "");
            pickPool(tool).execute(new Runnable() {
                @Override public void run() {
                    JSONObject resp = dispatch(msg);
                    if (resp == null || activeSock.isClosed()) return;
                    try {
                        writeLine(outWriter, resp.toString());
                    } catch (Exception ignored) {
                        // 当前连接已关闭时丢弃写回，避免干扰重连后的新 socket
                    }
                }
            });
        }
        if (running) throw new Exception("connection closed by commd");
    }

    private void writeLine(BufferedWriter out, String line) throws Exception {
        synchronized (out) {
            out.write(line);
            out.write("\n");
            out.flush();
        }
    }

    // ---------------- dispatch (shared with local job execution) ----------------

    private JSONObject dispatch(JSONObject cmd) {
        return LocalDispatcher.dispatch(ctx, cmd);
    }
}
