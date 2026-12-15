package io.github.catbreast.droidstage;

import org.json.JSONObject;

/**
 * a11y.* tools, slimmed (0.11.0): only a11y.status remains. The gesture
 * and tree tools (tree/nodes/tap/type/scroll/back/home/see) were cut —
 * zero live callers, and the runbook bans a11y gestures outright. The
 * a11y tree itself is still reachable through vscreen.elements, which
 * talks to ShellA11yService directly, not through this class.
 */
public class A11y {

    public static JSONObject status(JSONObject a) throws Exception {
        JSONObject o = new JSONObject();
        o.put("enabled", ShellA11yService.enabled());
        return o;
    }
}
