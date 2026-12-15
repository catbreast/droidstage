package io.github.catbreast.droidstage;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;

/**
 * su 通道执行，旧壳 ShellRunner.exec 的 su 分支（VScreenCore 拉起特权
 * core 进程用；实现与 Lock.execSu/execRaw 同一套路）。新壳未引入
 * Shizuku：先探测 `su -c id` 是否 uid=0，不可用则报
 * no_privilege_channel。在已授予本 App root 的设备上行为与旧壳一致。
 */
public class SuExec {

    private static final int MAX_OUT = 64 * 1024;
    private static volatile boolean sRootVerified = false;

    private static void ensureRoot() throws Exception {
        if (sRootVerified) return;
        Exception lastErr = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                JSONObject probe = execRaw("id", 8);
                if (probe.optInt("exit", -1) == 0 && probe.optString("stdout", "").contains("uid=0")) {
                    sRootVerified = true;
                    return;
                }
            } catch (Exception e) {
                lastErr = e;
            }
            try { Thread.sleep(300); } catch (InterruptedException ie) { break; }
        }
        if (lastErr != null) throw lastErr;
        throw new Exception("no_privilege_channel: root(su) 不可用（Shizuku 通道未移植）");
    }

    public static JSONObject exec(String cmd, int timeoutSec) throws Exception {
        ensureRoot();
        try {
            JSONObject o = execRaw(cmd, timeoutSec);
            int exit = o.optInt("exit", -1);
            if (exit == 126 || exit == 127 || exit == 255) {
                // 可能是刚唤醒瞬间 su 守护进程未响应，重验后补试一次
                sRootVerified = false;
                ensureRoot();
                o = execRaw(cmd, timeoutSec);
            }
            o.put("via", "su");
            return o;
        } catch (Exception e) {
            sRootVerified = false;
            ensureRoot();
            JSONObject o = execRaw(cmd, timeoutSec);
            o.put("via", "su");
            return o;
        }
    }

    private static JSONObject execRaw(String cmd, int timeoutSec) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
        pb.environment().remove("LD_LIBRARY_PATH");
        pb.environment().remove("LD_PRELOAD");
        pb.environment().remove("LD_DEBUG");
        final Process p = pb.start();
        final StringBuilder outBuf = new StringBuilder();
        final StringBuilder errBuf = new StringBuilder();
        Thread tOut = gobble(p.getInputStream(), outBuf);
        Thread tErr = gobble(p.getErrorStream(), errBuf);
        boolean done = p.waitFor(timeoutSec, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            throw new Exception("shell_timeout_" + timeoutSec + "s");
        }
        tOut.join(1000);
        tErr.join(1000);
        JSONObject o = new JSONObject();
        o.put("exit", p.exitValue());
        o.put("stdout", cap(outBuf));
        o.put("stderr", cap(errBuf));
        return o;
    }

    private static String cap(StringBuilder sb) {
        synchronized (sb) {
            String s = sb.toString();
            if (s.length() > MAX_OUT) return s.substring(0, MAX_OUT) + "\n...(truncated)";
            return s;
        }
    }

    private static Thread gobble(final InputStream is, final StringBuilder sb) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    BufferedReader r = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                    char[] buf = new char[4096];
                    int n;
                    while ((n = r.read(buf)) > 0) {
                        synchronized (sb) {
                            if (sb.length() < MAX_OUT * 2) sb.append(buf, 0, n);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }
}
