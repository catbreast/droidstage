package io.github.catbreast.droidstage;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * vscreen 元素表（P1-4，agent-vscreen 借鉴）：把虚拟屏上的无障碍节点合并成
 * 带稳定编号的元素，供 vscreen.elements 列出、vscreen.tap 按 #N 或文字点。
 *
 * 规则（对照 review §2.5 的简化版——容器侧 OCR 不在 App 内，暂只合 a11y）：
 * - 有文字/描述的节点即元素；无字可点容器吸收其内纯文本作标签；
 *   无字大布局壳丢弃；同文近距（20px）去重；阅读序排序；上限 160。
 * - 稳定编号：新表与上次 ≥60% 匹配（同标签、中心距 ≤24px）则保留旧编号，
 *   新元素续号；否则从 1 重编。
 * - 找不到时给 nearMiss：共享字分数 ≥0.5 的前 3 候选。
 *
 * 注意：a11y 服务看到的是全显示器的窗口，这里只取 displayId == 虚拟屏
 * 的窗口；节点 bounds 即虚拟屏像素坐标，可直接喂 core tap。
 * a11y 未开启时抛 a11y_not_enabled，调用方回落到 x/y 点按。
 */
public class VScreenElements {

    public static class El {
        int n;
        String label;
        int x, y, w, h;
        boolean clickable;
        boolean editable;
        String cls;

        El(String label, int x, int y, int w, int h, boolean clickable, boolean editable, String cls) {
            this.label = label;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.clickable = clickable;
            this.editable = editable;
            this.cls = cls;
        }

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("n", n);
            o.put("label", label);
            o.put("x", x);
            o.put("y", y);
            o.put("w", w);
            o.put("h", h);
            o.put("clickable", clickable);
            o.put("editable", editable);
            o.put("cls", cls);
            return o;
        }
    }

    private static final int MAX_ELEMENTS = 160;
    private static final int DEDUP_PX = 20;
    private static final int MATCH_PX = 24;
    private static final int LABEL_MAX = 40;

    /** 上次的元素表（稳定编号用）。 */
    private static List<El> sLast = new ArrayList<El>();
    private static int sLastGen = 0;

    private static ShellA11yService needA11y() throws Exception {
        ShellA11yService s = ShellA11yService.instance;
        if (s == null) throw new Exception("a11y_not_enabled: 请在系统设置-无障碍里开启「DroidStage 屏幕助手」");
        return s;
    }

    /** 采集虚拟屏元素表（带稳定编号）。 */
    public static synchronized JSONObject collect(int displayId, int vw, int vh, int maxElements) throws Exception {
        ShellA11yService s = needA11y();
        List<El> fresh = new ArrayList<El>();
        String pkg = "";
        int windows = 0;
        List<AccessibilityWindowInfo> wins = s.getWindows();
        if (wins != null) {
            for (AccessibilityWindowInfo w : wins) {
                if (w == null) continue;
                if (w.getDisplayId() != displayId) continue;
                windows++;
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                if (pkg.length() == 0) {
                    CharSequence p = root.getPackageName();
                    if (p != null) pkg = p.toString();
                }
                collectNode(root, fresh, new int[]{0}, Math.min(maxElements, MAX_ELEMENTS));
                root.recycle();
            }
        }
        if (fresh.isEmpty()) {
            // 回退：getRootInActiveWindow() 当前指向的窗口。虚拟屏持 OWN_FOCUS，
            // 焦点常在它身上；用根节点 bounds 是否等于虚拟屏尺寸来验明正身
            //（主屏 1440x3168 不会撞上 1008x1792）。
            AccessibilityNodeInfo ar = s.getRootInActiveWindow();
            if (ar != null) {
                Rect rb = new Rect();
                ar.getBoundsInScreen(rb);
                if (rb.width() == vw && rb.height() == vh) {
                    CharSequence p = ar.getPackageName();
                    if (p != null) pkg = p.toString();
                    collectNode(ar, fresh, new int[]{0}, Math.min(maxElements, MAX_ELEMENTS));
                    windows = 1;
                }
                ar.recycle();
            }
        }
        if (fresh.isEmpty()) {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", "no_vscreen_elements: 虚拟屏上无可用节点（a11y 未看到该屏窗口）");
            o.put("displayId", displayId);
            o.put("windows", windows);
            // 诊断：getWindows() 实际看到的窗口（displayId/类型/标题）
            JSONArray seen = new JSONArray();
            List<AccessibilityWindowInfo> all = s.getWindows();
            if (all != null) {
                for (AccessibilityWindowInfo w : all) {
                    if (w == null) continue;
                    JSONObject wi = new JSONObject();
                    wi.put("displayId", w.getDisplayId());
                    wi.put("type", w.getType());
                    wi.put("title", String.valueOf(w.getTitle()));
                    AccessibilityNodeInfo r = w.getRoot();
                    wi.put("rootPkg", r == null ? "" : String.valueOf(r.getPackageName()));
                    if (r != null) r.recycle();
                    seen.put(wi);
                }
            }
            o.put("windowsSeen", seen);
            AccessibilityNodeInfo ar2 = s.getRootInActiveWindow();
            o.put("activeRootPkg", ar2 == null ? "" : String.valueOf(ar2.getPackageName()));
            if (ar2 != null) ar2.recycle();
            return o;
        }
        // 阅读序：先 y 后 x
        Collections.sort(fresh, new Comparator<El>() {
            @Override public int compare(El a, El b) {
                if (a.y != b.y) return a.y - b.y;
                return a.x - b.x;
            }
        });
        if (fresh.size() > MAX_ELEMENTS) fresh = fresh.subList(0, MAX_ELEMENTS);

        // 稳定编号
        int matched = 0;
        int maxN = 0;
        for (El e : sLast) if (e.n > maxN) maxN = e.n;
        boolean[] used = new boolean[fresh.size()];
        for (El e : fresh) {
            El old = findMatch(e, sLast);
            if (old != null) {
                e.n = old.n;
                matched++;
            }
        }
        double ratio = Math.max(sLast.size(), fresh.size()) == 0 ? 0
                : (double) matched / Math.max(sLast.size(), fresh.size());
        int added = 0, unchanged = 0;
        if (ratio >= 0.6 && matched > 0) {
            int next = maxN + 1;
            for (El e : fresh) {
                if (e.n == 0) { e.n = next++; added++; }
                else unchanged++;
            }
        } else {
            int n = 1;
            for (El e : fresh) e.n = n++;
            added = fresh.size();
            unchanged = 0;
        }
        int disappeared = sLast.size() - unchanged;
        if (disappeared < 0) disappeared = 0;
        sLast = fresh;
        sLastGen++;

        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("displayId", displayId);
        o.put("package", pkg);
        o.put("count", fresh.size());
        o.put("unchanged", unchanged);
        o.put("added", added);
        o.put("disappeared", disappeared);
        o.put("generation", sLastGen);
        JSONArray arr = new JSONArray();
        for (El e : fresh) arr.put(e.toJson());
        o.put("elements", arr);
        return o;
    }

    private static El findMatch(El e, List<El> olds) {
        for (El o : olds) {
            if (!o.label.equals(e.label)) continue;
            if (Math.abs(o.x - e.x) <= MATCH_PX && Math.abs(o.y - e.y) <= MATCH_PX) return o;
        }
        return null;
    }

    private static String labelOf(AccessibilityNodeInfo n) {
        CharSequence t = n.getText();
        if (t != null && t.toString().trim().length() > 0) return trimLabel(t.toString().trim());
        CharSequence d = n.getContentDescription();
        if (d != null && d.toString().trim().length() > 0) return trimLabel(d.toString().trim());
        return "";
    }

    private static String trimLabel(String s) {
        if (s.length() > LABEL_MAX) return s.substring(0, LABEL_MAX);
        return s;
    }

    /** 收集一棵子树里的纯文本（可点容器吸收标签用，限一层深度优先）。 */
    private static String absorbText(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 3) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo ch = n.getChild(i);
            if (ch == null) continue;
            String l = labelOf(ch);
            if (l.length() > 0) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(l);
            } else {
                String sub = absorbText(ch, depth + 1);
                if (sub.length() > 0) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(sub);
                }
            }
            ch.recycle();
            if (sb.length() > LABEL_MAX) break;
        }
        return trimLabel(sb.toString().trim());
    }

    private static void collectNode(AccessibilityNodeInfo n, List<El> out, int[] budget, int max) {
        if (n == null || budget[0] >= max * 4) return;
        budget[0]++;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        // 屏幕外的节点不要（虚拟屏坐标系内才有效）
        if (b.width() <= 0 || b.height() <= 0) {
            recurseChildren(n, out, budget, max);
            return;
        }
        String label = labelOf(n);
        if (label.length() == 0 && n.isClickable()) {
            label = absorbText(n, 0);
        }
        if (label.length() > 0) {
            El e = new El(label, b.centerX(), b.centerY(), b.width(), b.height(),
                    n.isClickable(), n.isEditable(), shortClass(n.getClassName()));
            if (!isDup(e, out)) out.add(e);
            // 有标签的可点容器不再往下钻（内文已吸收，避免重复列）
            if (n.isClickable()) return;
        }
        recurseChildren(n, out, budget, max);
    }

    private static void recurseChildren(AccessibilityNodeInfo n, List<El> out, int[] budget, int max) {
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo ch = n.getChild(i);
            if (ch != null) {
                collectNode(ch, out, budget, max);
                ch.recycle();
            }
        }
    }

    private static boolean isDup(El e, List<El> out) {
        for (El o : out) {
            if (o.label.equals(e.label)
                    && Math.abs(o.x - e.x) <= DEDUP_PX && Math.abs(o.y - e.y) <= DEDUP_PX) return true;
        }
        return false;
    }

    private static String shortClass(CharSequence cs) {
        if (cs == null) return "?";
        String s = cs.toString();
        int dot = s.lastIndexOf('.');
        return dot >= 0 ? s.substring(dot + 1) : s;
    }

    // ---------- 解析 tap 目标 ----------

    /** 按 #N / 数字 / 文字解析一个元素；找不到时 out 含 nearMiss。 */
    public static synchronized JSONObject resolve(String ref) throws Exception {
        JSONObject o = new JSONObject();
        if (ref == null || ref.trim().length() == 0) {
            o.put("ok", false);
            o.put("error", "empty_ref");
            return o;
        }
        String r = ref.trim();
        // #N 或纯数字
        String num = r.startsWith("#") ? r.substring(1) : r;
        boolean isNum = num.length() > 0;
        for (int i = 0; i < num.length(); i++) if (!Character.isDigit(num.charAt(i))) isNum = false;
        if (isNum) {
            int n = Integer.parseInt(num);
            for (El e : sLast) {
                if (e.n == n) {
                    o.put("ok", true);
                    o.put("element", e.toJson());
                    return o;
                }
            }
            o.put("ok", false);
            o.put("error", "ref_not_found: #" + n);
            o.put("validRange", sLast.isEmpty() ? "empty" : ("1.." + maxN()));
            return o;
        }
        // 文字：精确 → 包含 → 去空格包含（中文界面标签常带空格，如“蓝牙 未连接”）→ 模糊
        for (El e : sLast) if (e.label.equals(r)) { o.put("ok", true); o.put("element", e.toJson()); return o; }
        for (El e : sLast) if (e.label.contains(r)) { o.put("ok", true); o.put("element", e.toJson()); return o; }
        String nospace = r.replaceAll("\\s+", "");
        if (nospace.length() > 0) {
            for (El e : sLast) {
                if (e.label.replaceAll("\\s+", "").contains(nospace)) {
                    o.put("ok", true);
                    o.put("element", e.toJson());
                    return o;
                }
            }
        }
        o.put("ok", false);
        o.put("error", "text_not_found: " + r);
        o.put("nearMiss", nearMiss(r));
        return o;
    }

    private static int maxN() {
        int m = 0;
        for (El e : sLast) if (e.n > m) m = e.n;
        return m;
    }

    /** 共享字分数 ≥0.5 的前 3 候选（label 字符交集 / 目标字符数）。 */
    private static JSONArray nearMiss(String target) throws Exception {
        JSONArray arr = new JSONArray();
        java.util.ArrayList<double[]> scored = new java.util.ArrayList<double[]>();
        for (int i = 0; i < sLast.size(); i++) {
            El e = sLast.get(i);
            double s = sharedScore(target, e.label);
            if (s >= 0.5) scored.add(new double[]{s, i});
        }
        Collections.sort(scored, new Comparator<double[]>() {
            @Override public int compare(double[] a, double[] b) { return Double.compare(b[0], a[0]); }
        });
        for (int i = 0; i < scored.size() && i < 3; i++) {
            El e = sLast.get((int) scored.get(i)[1]);
            JSONObject c = e.toJson();
            c.put("score", Math.round(scored.get(i)[0] * 100.0) / 100.0);
            arr.put(c);
        }
        return arr;
    }

    private static double sharedScore(String a, String b) {
        if (a == null || b == null || a.length() == 0) return 0;
        java.util.Set<Character> sa = new java.util.HashSet<Character>();
        for (int i = 0; i < a.length(); i++) sa.add(a.charAt(i));
        int hit = 0;
        for (int i = 0; i < b.length(); i++) if (sa.contains(b.charAt(i))) hit++;
        return (double) hit / a.length();
    }

    /** 当前表里可编辑且已聚焦（或第一个可编辑）的输入框，供 P1-5 打字验效用。 */
    public static synchronized El focusedEditable() {
        for (El e : sLast) if (e.editable) return e;
        return null;
    }
}
