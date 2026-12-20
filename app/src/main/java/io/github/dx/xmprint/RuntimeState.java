package io.github.dx.xmprint;

import android.util.Log;
import io.github.libxposed.api.XposedModule;
import java.util.HashSet;
import java.util.Set;

final class RuntimeState {
    static final String TAG = "XmPrintTablet";
    private final XposedModule module;
    private final Set<String> reported = new HashSet<>();
    RuntimeState(XposedModule module) { this.module = module; }

    void guard(String feature, Runnable action) {
        try { action.run(); }
        catch (Exception | LinkageError e) { failure(feature, e); }
    }

    synchronized void once(String feature, String message) {
        if (reported.add(feature)) info(feature, message);
    }

    void info(String feature, String message) {
        String text = "[" + feature + "] " + message;
        Log.i(TAG, text);
        module.log(Log.INFO, TAG, text);
    }

    private synchronized void failure(String feature, Throwable error) {
        if (!reported.add("error:" + feature)) return;
        // Exception messages can contain host file names; report type only.
        info(feature, "disabled/pass-through error=" + error.getClass().getSimpleName());
    }
}
