package app.chasovoy.neodiag;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import org.json.JSONObject;

final class NeoHostInfo {
    static final String STANDALONE = "app.chasovoy.neodiag";
    static final String MAIN = "app.gtdial.lab";

    private NeoHostInfo() {}

    static boolean known(String id) {
        return STANDALONE.equals(id) || MAIN.equals(id);
    }

    static JSONObject app(Context context) {
        JSONObject app = new JSONObject();
        DiagnosticReport.put(app, "id", context.getPackageName());
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            DiagnosticReport.put(app, "version", info.versionName);
            DiagnosticReport.put(app, "version_code", info.versionCode);
        } catch (PackageManager.NameNotFoundException e) {
            throw new IllegalStateException("Host package unavailable", e);
        }
        return app;
    }
}
