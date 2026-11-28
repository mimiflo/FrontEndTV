package io.freemytv;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import org.json.JSONObject;

import java.io.IOException;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Settings > Apps: the TV's apps, each turned on or off by the person, through the TV's own ADB (FrontEndTV mode), as
 * the switch does it (pm disable-user: still installed, its data kept, gone from the TV until turned on again here).
 * Listed: the apps the TV shows (its launcher's), and the ones off that FrontEndTV knows of (turned off by its mode, or
 * by the person). Never turned off here: what the TV needs (HomeMode.whyKeepOn: system, inputs, remote, an app that
 * saved the Wi-Fi), nor the pieces the switch handles (home screens, Google TV's setup app, the screensaver).
 * The choices hold (HomeMode.userChoice): one turned off stays off with Original, one turned on stays on with FrontEndTV.
 * State lives in the settings' process (:home), where it is shown.
 */
final class AppSwitches {
    private AppSwitches() {}

    static final class App {
        final String pkg;
        final String name;
        volatile boolean on;
        /** Why it can't be turned off here (null: it can); one that's off can always come back. */
        final String lock;
        /** Turned off by FrontEndTV mode (an ad app, the TV's own home screen…). */
        final boolean byMode;

        App(String pkg, String name, boolean on, String lock, boolean byMode) {
            this.pkg = pkg; this.name = name; this.on = on; this.lock = lock; this.byMode = byMode;
        }
    }

    static volatile List<App> apps = Collections.emptyList();
    static volatile boolean loading, working, read;
    /** The last thing worth saying (what was turned on or off, or why it couldn't be). */
    static volatile String message = "";

    private static volatile long readAt;

    /** On opening the Apps page: the list again if it's more than 30 s old (an app may have come or gone). */
    static void loadIfStale(Context c) {
        if (android.os.SystemClock.elapsedRealtime() - readAt > 30_000 || !read) load(c);
    }

    /** Reads the list again, in the background. */
    static synchronized void load(Context c) {
        if (loading || working) return;
        loading = true;
        Context app = c.getApplicationContext();
        new Thread(() -> {
            try {
                apps = list(app);
                read = true;
                readAt = android.os.SystemClock.elapsedRealtime();
            } catch (RuntimeException e) {
                message = Ui.trf("Couldn't read the apps: {error}", "error", String.valueOf(e.getMessage()));
            } finally {
                loading = false;
            }
        }, "apps").start();
    }

    private static List<App> list(Context c) {
        PackageManager pm = c.getPackageManager();
        JSONObject s = HomeMode.state(c);
        Set<String> byMode = new HashSet<>(HomeMode.stringList(s, "disabled"));
        Set<String> known = new HashSet<>(byMode);
        known.addAll(HomeMode.stringList(s, "keptOff"));
        // The home screens (any app that can be one) and the switch's pieces: only with Home Screen > Original/FrontEndTV
        Set<String> pieces = HomeMode.switchPieces(c);
        for (ResolveInfo ri : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                PackageManager.MATCH_DISABLED_COMPONENTS)) {
            pieces.add(ri.activityInfo.packageName);
        }
        // Off right now, as the TV's shell sees it (the app alone can't see every package)
        Set<String> off = null;
        if (Capabilities.adb(c)) {
            try (Adb adb = Adb.connect(c, 10_000, null)) {
                off = HomeMode.packages(adb, "-d");
            } catch (IOException e) {
                AppLog.w("apps: " + e.getMessage());
            }
        }
        Map<String, String[]> found = new LinkedHashMap<>();   // pkg → {name, on}
        Intent tv = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        Intent phone = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (Intent intent : new Intent[] {tv, phone}) {
            for (ResolveInfo ri : pm.queryIntentActivities(intent, PackageManager.MATCH_DISABLED_COMPONENTS)) {
                ApplicationInfo ai = ri.activityInfo.applicationInfo;
                // Phone launchers: only apps the person installed (the system's are the TV's insides), as HomeApps
                if (intent == phone && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) continue;
                if (found.containsKey(ai.packageName)) continue;
                found.put(ai.packageName, new String[] {String.valueOf(ri.loadLabel(pm)), ai.enabled ? "1" : ""});
            }
        }
        for (String pkg : known) {
            if (found.containsKey(pkg) || !pkg.matches("[\\w.]+")) continue;
            if (off != null && !off.contains(pkg)) continue;   // gone from the TV, or already back on
            found.put(pkg, new String[] {label(pm, pkg), ""});
        }
        List<App> out = new ArrayList<>();
        for (Map.Entry<String, String[]> e : found.entrySet()) {
            String pkg = e.getKey();
            boolean on = off != null ? !off.contains(pkg) : !e.getValue()[1].isEmpty();
            String lock = pkg.equals(HomeMode.PKG) ? Ui.tr("FrontEndTV itself")
                    : pieces.contains(pkg) ? Ui.tr("Handled by Home Screen (FrontEndTV or Original)")
                    : !HomeMode.mayTurnOff(pkg) ? Ui.tr("The TV needs it to work") : null;
            out.add(new App(pkg, e.getValue()[0], on, lock, byMode.contains(pkg)));
        }
        Collator order = Collator.getInstance(Ui.locale());
        order.setStrength(Collator.PRIMARY);
        Collections.sort(out, (a, b) -> order.compare(a.name, b.name));
        return out;
    }

    /** The app's name, else its package's last part ("com.tcl.messagebox" → "Messagebox"). */
    private static String label(PackageManager pm, String pkg) {
        try {
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS)));
        } catch (PackageManager.NameNotFoundException e) {
            String last = pkg.substring(pkg.lastIndexOf('.') + 1);
            return last.isEmpty() ? pkg : Character.toUpperCase(last.charAt(0)) + last.substring(1);
        }
    }

    /** Turns `a` on or off through the TV's ADB, after the switch's checks; `message` says how it went. */
    static synchronized void set(Context c, App a, boolean on) {
        if (working || loading || !a.pkg.matches("[\\w.]+")) return;
        working = true;
        message = on ? Ui.trf("Turning {app} on…", "app", a.name) : Ui.trf("Turning {app} off…", "app", a.name);
        Context app = c.getApplicationContext();
        new Thread(() -> {
            try (Adb adb = Adb.connect(app, 10_000, null)) {
                if (on) {
                    String out = adb.shell("pm enable " + a.pkg);
                    if (!out.contains("new state: enabled")) throw new IOException(out.trim());
                } else {
                    if (a.lock != null) throw new IOException(a.lock);
                    String why = HomeMode.whyKeepOn(adb, a.pkg);
                    if (why != null) throw new IOException(why);
                    String out = adb.shell("pm disable-user --user 0 " + a.pkg);
                    if (!out.contains("disabled-user")) throw new IOException(out.trim());
                }
                HomeMode.userChoice(app, adb, a.pkg, on);
                a.on = on;
                message = on ? Ui.trf("{app} is back on the TV.", "app", a.name)
                        : Ui.trf("{app} is off: it's no longer on the TV (nothing was deleted).", "app", a.name);
            } catch (IOException e) {
                message = on ? Ui.trf("Couldn't turn {app} on: {error}", "app", a.name, "error", String.valueOf(e.getMessage()))
                        : Ui.trf("Couldn't turn {app} off: {error}", "app", a.name, "error", String.valueOf(e.getMessage()));
            } finally {
                working = false;
            }
        }, "apps").start();
    }

    /** How many are off. */
    static int offCount() {
        int n = 0;
        for (App a : apps) if (!a.on) n++;
        return n;
    }
}
