// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;

/** Local account UI component shared with fwprep's launchd job selection. */
final class AppCryptex {
    private AppCryptex() {}

    static boolean present(File app) {
        File agent = new File(app, "usr/libexec/AuthenticationServicesAgent");
        return agent.isFile() && agent.length() > 0;
    }

    // A previous shutdown may have landed between the two directory moves.
    // Never activate App.new on startup: extraction may have been interrupted.
    static boolean recover(File app, File old) {
        return app.exists() || !old.exists() || old.renameTo(app);
    }

    static boolean replace(File app, File staging, File old) {
        if (!present(staging) || old.exists()) return false;
        if (app.exists() && !app.renameTo(old)) return false;
        if (staging.renameTo(app)) return true;
        recover(app, old);  // leave a failed rollback available for the next boot
        return false;
    }
}
