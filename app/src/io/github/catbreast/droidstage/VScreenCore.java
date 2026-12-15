package io.github.catbreast.droidstage;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.UUID;

/**
 * Client for the privileged vscreen core (separate dex run via app_process as root).
 * The core does the actual VirtualDisplay work; this class only deploys its dex,
 * (re)starts it when its build fingerprint is stale, and forwards JSON calls.
 *
 * 移植自旧壳 VScreenCore，三处按新壳现状替换（行为等价）：
 * - Prefs（旧 prefs 文件）→ 本 App 的 "droidstage" prefs（LocalBridge.PREFS），
 *   键名仍为 "core_token"；因此新旧两 App 各自生成 core token，端口 8399 共用，
 *   先 probe 到对方 token 的 core 会 401 → ensure 按旧逻辑 pkill 后拉起自己的。
 * - HttpUtil（旧壳基于 OkHttp）→ 本类内置的 HttpURLConnection 回环实现：
 *   只调 127.0.0.1，无 DNS/中继问题，OkHttp 的超时取消机制在此不必要；
 *   请求头（X-Token）与 Resp{code, body} 语义与旧 HttpUtil.request 一致。
 * - ShellRunner.exec → SuExec（su 分支；Shizuku 通道未移植）。
 */
public class VScreenCore {
    static final String EXPECTED_BUILD = "droidstage-core-1";
    private static final int PORT = 8399;
    private static final String CORE_MAIN = "io.github.catbreast.droidstage.vscreen.CoreMain";

    private final Context ctx;

    public VScreenCore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    private String token() {
        String t = ctx.getSharedPreferences(LocalBridge.PREFS, Context.MODE_PRIVATE)
                .getString("core_token", null);
        if (t == null) {
            t = UUID.randomUUID().toString();
            ctx.getSharedPreferences(LocalBridge.PREFS, Context.MODE_PRIVATE)
                    .edit().putString("core_token", t).apply();
        }
        return t;
    }

    // 工作目录（2026-11-07 改）：/data/local/droidstage-work —— DE 区普通文件
    // 系统目录，不走 FUSE 模拟存储、不受 CE 解锁门控，容器绑定不会再
    // 绑到 BFU 时代的空视图。目录 755 + 文件 644，shell uid 也可读
    // （Shizuku 通道要读 dex）；App 本人写不进 /data/local，部署走 su。
    static final String WORK_DIR = "/data/local/droidstage-work";

    private File dexFile() {
        return new File(WORK_DIR, "core.dex");
    }

    private void deployDex() throws Exception {
        File stage = new File(ctx.getFilesDir(), "core.dex");
        InputStream in = ctx.getAssets().open("core.dex");
        FileOutputStream out = new FileOutputStream(stage, false);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        out.close();
        JSONObject r = SuExec.exec("mkdir -p " + WORK_DIR
                + " && cp '" + stage.getAbsolutePath() + "' '" + dexFile().getAbsolutePath() + "'"
                + " && chmod 755 " + WORK_DIR
                + " && chmod 644 '" + dexFile().getAbsolutePath() + "'", 15);
        if (r.optInt("exit", -1) != 0) {
            throw new Exception("deploy_dex_failed: " + r.optString("stderr", ""));
        }
    }

    // ---- loopback HTTP (旧 HttpUtil.request 的本机等价物) ----

    private static class Resp {
        int code;
        String body;
    }

    private static Resp post(String urlStr, String token, String body,
                             int connectMs, int readMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            c.setRequestMethod("POST");
            c.setRequestProperty("X-Token", token == null ? "" : token);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setDoOutput(true);
            OutputStream os = c.getOutputStream();
            os.write((body == null ? "" : body).getBytes("UTF-8"));
            os.close();
            Resp r = new Resp();
            r.code = c.getResponseCode();
            InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (in != null) {
                BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
                char[] buf = new char[8192];
                int n;
                while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
                br.close();
            }
            r.body = sb.toString();
            return r;
        } finally {
            c.disconnect();
        }
    }

    public JSONObject call(String path, JSONObject body) throws Exception {
        Resp r = post("http://127.0.0.1:" + PORT + path,
                token(), body == null ? "{}" : body.toString(), 3000, 20000);
        JSONObject o = new JSONObject(r.body);
        if (r.code != 200 || !o.optBoolean("ok", false)) {
            throw new Exception("core" + path + ": " + o.optString("error", "http_" + r.code));
        }
        return o;
    }

    /** Status without throwing; null when the core is not reachable. */
    public JSONObject probe() {
        try {
            Resp r = post("http://127.0.0.1:" + PORT + "/status",
                    token(), "{}", 1500, 3000);
            if (r.code != 200) return null;
            return new JSONObject(r.body);
        } catch (Exception e) {
            return null;
        }
    }

    /** Make sure a core with the expected build is running. */
    public synchronized JSONObject ensure() throws Exception {
        JSONObject st = probe();
        if (st != null && EXPECTED_BUILD.equals(st.optString("build"))) return st;
        deployDex();
        SuExec.exec("pkill -f " + CORE_MAIN + " 2>/dev/null; sleep 1", 10);
        String cmd = "setsid env CLASSPATH='" + dexFile().getAbsolutePath()
                + "' app_process /system/bin " + CORE_MAIN
                + " --port " + PORT + " --token " + token() + " --dir " + WORK_DIR
                + " >>" + WORK_DIR + "/vscreen-core.out 2>&1 </dev/null &";
        SuExec.exec(cmd, 10);
        long deadline = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(300);
            st = probe();
            if (st != null && EXPECTED_BUILD.equals(st.optString("build"))) return st;
        }
        throw new Exception("core_start_timeout: 见 " + WORK_DIR + "/vscreen-core.out");
    }
}
