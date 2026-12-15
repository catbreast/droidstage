package io.github.catbreast.droidstage;

import android.content.Context;

import org.json.JSONObject;

/**
 * vscreen.* tools, slimmed (0.11.0): only the tools that must stay in
 * the app remain — create/status/elements/wait/close. tap/swipe/key/
 * launch/see moved to commd (direct core HTTP, 0.3.2); meanwhile and
 * preview were cut (zero callers). The frame cache + slicing lived in
 * see() and went with it — commd slices its own frames now.
 */
public class VScreen {

    public static JSONObject create(Context ctx, JSONObject a) throws Exception {
        return VScreenManager.get(ctx).create(a);
    }

    public static JSONObject status(Context ctx) throws Exception {
        return VScreenManager.get(ctx).status();
    }

    /** P1-4：虚拟屏元素表。 */
    public static JSONObject elements(Context ctx, JSONObject a) throws Exception {
        return VScreenManager.get(ctx).elements(a);
    }

    public static JSONObject waitCond(Context ctx, JSONObject a) throws Exception {
        return VScreenManager.get(ctx).waitCond(a);
    }

    public static JSONObject close(Context ctx) throws Exception {
        return VScreenManager.get(ctx).closeDisplay();
    }
}
