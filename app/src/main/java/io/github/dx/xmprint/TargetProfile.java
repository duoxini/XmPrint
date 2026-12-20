package io.github.dx.xmprint;

import android.app.Activity;

final class TargetProfile {
    static final String PACKAGE = "com.mi.print";
    static boolean hasHomeResources(android.content.res.Resources resources) {
        for (String name : new String[] {"homepage_header_bar_layout", "function_doc_print",
                "function_image_print", "function_shoot", "function_scan"}) {
            if (resources.getIdentifier(name, "id", PACKAGE) == 0) return false;
        }
        return true;
    }
    static final String MAIN = "com.mi.print.MainActivity";

    static boolean followsRotation(Activity activity) {
        // Include bundled SDK screens, but never another application's activity.
        return PACKAGE.equals(activity.getPackageName());
    }

    private TargetProfile() {}
}
