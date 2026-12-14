package net.christianbeier.droidvnc_ng.root;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.hardware.display.DisplayManager;
import android.os.Looper;
import android.os.PowerManager;
import android.system.Os;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;

import net.christianbeier.droidvnc_ng.InputService;
import net.christianbeier.droidvnc_ng.MainService;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * A headless droidvnc-ng server that runs inside the app's own process tree, without the app UI
 * and without any consent dialog:
 *
 * <ul>
 *     <li>server: the app's own native libvncserver, through {@link MainService}'s JNI methods</li>
 *     <li>capture: {@link RootCapture} - VirtualDisplay + ImageReader instead of MediaProjection</li>
 *     <li>input: {@link RootInput} - Instrumentation injection instead of Accessibility</li>
 * </ul>
 *
 * <p>It is started by {@code app_process} from a Magisk {@code service.d} script as the
 * {@code system} user (uid 1000), because that uid holds {@code INJECT_EVENTS} and is the only one
 * DisplayManagerService accepts a mirroring virtual display for. The native lib and the noVNC
 * web client are read out of the installed APK by the {@code prepare} step, because
 * {@code /data/app/*}{@code /lib} is not traversable for uid 1000 and a process started via
 * {@code app_process} has no {@code Context}/{@code AssetManager} for this package.</p>
 *
 * <p>The APK is multidexed and the class loader of {@code app_process} only exposes
 * {@code classes.dex} of an APK, so the {@code classes*.dex} files are unzipped next to each other
 * and all of them go into {@code CLASSPATH}. See {@code tools/root-daemon/service.sh}.</p>
 *
 * <pre>
 * # root-only phase, extracts lib + noVNC out of the APK
 * CLASSPATH=$DEXES app_process /system/bin net.christianbeier.droidvnc_ng.root.RootDaemon prepare
 *
 * # server, as uid 1000 with AID_INET so that bind()/socket() are allowed
 * su -g 1000 -G 3003 -G 3004 1000 -c \
 *     'CLASSPATH=$DEXES exec app_process -Djava.library.path=$BASE/lib \
 *      /system/bin net.christianbeier.droidvnc_ng.root.RootDaemon'
 * </pre>
 *
 * <p>See {@code doc/root-daemon.md} for the full install procedure and the platform quirks.</p>
 */
public final class RootDaemon {

    private static final String TAG = "RootVnc";

    private static final String PKG = "net.christianbeier.droidvnc_ng";
    /** World traversable: /data/adb itself is 0700 and not traversable for uid 1000. */
    private static final String BASE_DIR = "/data/local/tmp/droidvnc-root";
    private static final String LIB_DIR = BASE_DIR + "/lib";
    private static final String NOVNC_DIR = BASE_DIR + "/novnc";
    private static final String CONFIG_FILE = BASE_DIR + "/vnc.conf";

    /** AID_INET: without this group the kernel refuses AF_INET socket creation on EMUI. */
    private static final int[] EXTRA_GIDS = {3003, 3004};
    private static final int SYSTEM_UID = 1000;

    private RootDaemon() {
    }

    public static void main(String[] args) {
        boolean prepareOnly = args.length > 0 && "prepare".equals(args[0]);
        String configPath = CONFIG_FILE;
        for (String arg : args) {
            if (arg.startsWith("--config=")) {
                configPath = arg.substring("--config=".length());
            }
        }

        Looper.prepareMainLooper();
        Config config = Config.load(configPath);
        Log.i(TAG, "boot: uid=" + Os.getuid() + " gid=" + Os.getgid()
                + " selinux=" + selinuxContext() + " " + config
                + " mode=" + (prepareOnly ? "prepare" : "serve"));

        Context context = systemContext();
        if (context == null) {
            System.exit(2);
            return;
        }

        if (prepareOnly) {
            prepareRuntime(context);
            Log.i(TAG, "prepare done");
            return;
        }

        if (Os.getuid() == 0) {
            // Convenience for a plain "start as root" launch. A service.d script normally
            // starts the server through su with the right gid/groups already, because this
            // drop needs CAP_SETGID, which some su implementations drop.
            prepareRuntime(context);
            trySetGroups(EXTRA_GIDS);
            try {
                Os.setgid(SYSTEM_UID);
                Os.setuid(SYSTEM_UID);
                Log.i(TAG, "dropped to uid=" + Os.getuid() + " gid=" + Os.getgid()
                        + " selinux=" + selinuxContext());
            } catch (Throwable t) {
                Log.e(TAG, "setuid(" + SYSTEM_UID + ") failed: " + t);
            }
        } else {
            Log.i(TAG, "already uid=" + Os.getuid() + " gid=" + Os.getgid()
                    + ", runtime assumed prepared");
        }

        acquireWakeLock(context);

        DisplayManager displayManager =
                (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        Display display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        DisplayMetrics metrics = new DisplayMetrics();
        display.getRealMetrics(metrics);
        int framebufferWidth = (int) (metrics.widthPixels * config.scaling);
        int framebufferHeight = (int) (metrics.heightPixels * config.scaling);
        Log.i(TAG, "display " + metrics.widthPixels + "x" + metrics.heightPixels
                + " density=" + metrics.densityDpi
                + " framebuffer=" + framebufferWidth + "x" + framebufferHeight);

        if (!socketPreflight()) {
            Log.e(TAG, "cannot create sockets as uid " + Os.getuid() + ", exiting");
            System.exit(3);
            return;
        }

        String httpRootDir = new File(NOVNC_DIR).isDirectory() ? NOVNC_DIR : null;
        boolean started;
        try {
            started = MainService.vncStartServer(framebufferWidth, framebufferHeight, null,
                    config.port, config.desktopName, config.password, httpRootDir);
        } catch (Throwable t) {
            Log.e(TAG, "vncStartServer threw", t);
            started = false;
        }
        Log.i(TAG, "vncStartServer(" + config.port + ") -> " + started);
        if (!started) {
            Log.e(TAG, "VNC server did not start (port in use?), exiting");
            System.exit(4);
            return;
        }

        InputService.setRootInputSink(new RootInput(metrics.widthPixels, metrics.heightPixels,
                framebufferWidth, framebufferHeight));

        RootCapture capture = new RootCapture(displayManager, framebufferWidth, framebufferHeight,
                metrics.densityDpi);
        if (!capture.start()) {
            MainService.vncStopServer();
            System.exit(5);
            return;
        }

        // LibVNCServer binds the HTTP (noVNC) server to port - 100 when httpPort is 0, see
        // rfbHttpInitSockets(). Ports <= 100 therefore come without a web client.
        try {
            // lets the app that started us find and stop this process
            java.io.File pidFile = new java.io.File(BASE_DIR, "daemon.pid");
            java.io.FileOutputStream pidOut = new java.io.FileOutputStream(pidFile);
            pidOut.write((android.os.Process.myPid() + "\n").getBytes());
            pidOut.close();
            pidFile.setReadable(true, false);
        } catch (Throwable t) {
            Log.w(TAG, "cannot write daemon.pid: " + t);
        }

        Log.i(TAG, "ready: rfb on port " + config.port + ", " + framebufferWidth + "x"
                + framebufferHeight + ", http on port "
                + (config.port > 100 ? String.valueOf(config.port - 100) : "disabled"));
        if (config.port > 100) {
            // The web client connects its WebSocket to the RFB port, not to the HTTP port:
            // LibVNCServer performs the upgrade in rfbNewClient(), not in the file server.
            Log.i(TAG, "web client: http://<host>:" + (config.port - 100)
                    + "/vnc.html?port=" + config.port);
        }
        Looper.loop();
    }

    private static void acquireWakeLock(Context context) {
        try {
            PowerManager powerManager =
                    (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            PowerManager.WakeLock wakeLock = powerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE, TAG);
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
            Log.i(TAG, "screen wakelock acquired");
        } catch (Throwable t) {
            Log.w(TAG, "wakelock: " + t);
        }
    }

    /**
     * An ephemeral bind that proves bind()/socket() are permitted. Without it the failure would
     * only show up inside libvncserver as "failed starting (Permission denied)".
     */
    private static boolean socketPreflight() {
        try {
            java.net.ServerSocket probe = new java.net.ServerSocket(0);
            Log.i(TAG, "socket preflight ok, bound ephemeral port " + probe.getLocalPort());
            probe.close();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "socket preflight failed: " + t);
            return false;
        }
    }

    /** {@code android.app.ActivityThread} is hidden: reach it through reflection. */
    private static Context systemContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object appThread = activityThread.getMethod("systemMain").invoke(null);
            return (Context) activityThread.getMethod("getSystemContext").invoke(appThread);
        } catch (Throwable t) {
            Log.e(TAG, "ActivityThread.systemMain failed", t);
            return null;
        }
    }

    /**
     * {@code android.system.Os} has no {@code setgroups(int[])} but libcore's implementation does.
     * Only a best effort: the normal path gets the groups from {@code su -G}.
     */
    private static void trySetGroups(int[] gids) {
        try {
            Class<?> libcore = Class.forName("libcore.io.Libcore");
            Object os = libcore.getField("os").get(null);
            os.getClass().getMethod("setgroups", int[].class).invoke(os, (Object) gids);
            StringBuilder sb = new StringBuilder();
            for (int gid : gids) {
                sb.append(sb.length() == 0 ? "" : ",").append(gid);
            }
            Log.i(TAG, "supplementary groups set: " + sb);
        } catch (Throwable t) {
            Log.w(TAG, "setgroups failed (socket creation may be denied): " + t);
        }
    }

    private static String selinuxContext() {
        try {
            FileInputStream in = new FileInputStream("/proc/self/attr/current");
            try {
                byte[] buffer = new byte[128];
                int n = in.read(buffer);
                return n <= 0 ? "?" : new String(buffer, 0, n).trim();
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return "unreadable(" + t + ")";
        }
    }

    /**
     * Root-only: pull the native lib and the noVNC web client out of the installed APK into a
     * world readable directory tree, so the uid 1000 server can load/serve them.
     */
    private static void prepareRuntime(Context context) {
        try {
            mkdirs(BASE_DIR);
            mkdirs(LIB_DIR);
            mkdirs(NOVNC_DIR);

            String apk = null;
            try {
                ApplicationInfo appInfo = context.getPackageManager()
                        .getApplicationInfo(PKG, 0);
                apk = appInfo.sourceDir;
            } catch (Throwable t) {
                Log.w(TAG, "getApplicationInfo(" + PKG + ") failed: " + t);
            }
            if (apk == null) {
                Log.e(TAG, "app APK not found, cannot extract native lib");
                return;
            }
            Log.i(TAG, "app apk: " + apk);

            ZipFile zip = new ZipFile(apk);
            try {
                extractEntry(zip, "lib/arm64-v8a/libdroidvnc-ng.so",
                        LIB_DIR + "/libdroidvnc-ng.so");
                extractDir(zip, "assets/novnc/", NOVNC_DIR);
            } finally {
                zip.close();
            }
            normalizePermissions(new File(NOVNC_DIR));
            normalizePermissions(new File(LIB_DIR));
            Log.i(TAG, "runtime prepared under " + BASE_DIR);
        } catch (Throwable t) {
            Log.e(TAG, "prepareRuntime failed", t);
        }
    }

    private static void extractEntry(ZipFile zip, String entryName, String destination)
            throws Exception {
        ZipEntry entry = zip.getEntry(entryName);
        if (entry == null) {
            Log.w(TAG, "missing zip entry " + entryName);
            return;
        }
        File file = new File(destination);
        mkdirs(file.getParentFile().getAbsolutePath());
        InputStream in = zip.getInputStream(entry);
        try {
            FileOutputStream out = new FileOutputStream(file);
            try {
                copy(in, out);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
        //noinspection ResultOfMethodCallIgnored
        file.setReadable(true, false);
        Log.i(TAG, "extracted " + entryName + " -> " + destination + " (" + file.length() + " B)");
    }

    private static void extractDir(ZipFile zip, String prefix, String destinationDir)
            throws Exception {
        Enumeration<? extends ZipEntry> entries = zip.entries();
        int count = 0;
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (!entry.getName().startsWith(prefix) || entry.isDirectory()) {
                continue;
            }
            File file = new File(destinationDir, entry.getName().substring(prefix.length()));
            mkdirs(file.getParentFile().getAbsolutePath());
            InputStream in = zip.getInputStream(entry);
            try {
                FileOutputStream out = new FileOutputStream(file);
                try {
                    copy(in, out);
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
            //noinspection ResultOfMethodCallIgnored
            file.setReadable(true, false);
            count++;
        }
        Log.i(TAG, "extracted " + count + " noVNC assets into " + destinationDir);
    }

    /**
     * Every directory under {@code dir} must be traversable by the server process,
     * otherwise LibVNCServer's httpd answers 404 for everything below it.
     */
    private static void normalizePermissions(File dir) {
        //noinspection ResultOfMethodCallIgnored
        dir.setReadable(true, false);
        //noinspection ResultOfMethodCallIgnored
        dir.setExecutable(true, false);
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                normalizePermissions(child);
            } else {
                //noinspection ResultOfMethodCallIgnored
                child.setReadable(true, false);
            }
        }
    }

    private static void copy(InputStream in, FileOutputStream out) throws Exception {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
    }

    private static void mkdirs(String path) {
        File dir = new File(path);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        dir.setReadable(true, false);
        //noinspection ResultOfMethodCallIgnored
        dir.setExecutable(true, false);
    }

    /**
     * Minimal {@code key=value} configuration, so that the daemon needs neither
     * SharedPreferences nor a Context to be configured. A missing file means defaults.
     */
    static final class Config {

        int port = 5900;
        String desktopName = "droidvnc-ng";
        String password = "droidvnc";
        float scaling = 0.33333334f;

        static Config load(String path) {
            Config config = new Config();
            try {
                BufferedReader reader = new BufferedReader(new FileReader(path));
                try {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        line = line.trim();
                        if (line.length() == 0 || line.startsWith("#")) {
                            continue;
                        }
                        int separator = line.indexOf('=');
                        if (separator <= 0) {
                            continue;
                        }
                        String key = line.substring(0, separator).trim();
                        String value = line.substring(separator + 1).trim();
                        if ("port".equals(key)) {
                            config.port = Integer.parseInt(value);
                        } else if ("name".equals(key)) {
                            config.desktopName = value;
                        } else if ("password".equals(key)) {
                            config.password = value;
                        } else if ("scaling".equals(key)) {
                            config.scaling = Float.parseFloat(value);
                        }
                    }
                } finally {
                    reader.close();
                }
            } catch (Throwable t) {
                Log.w(TAG, "config " + path + " unreadable (" + t + "), using defaults");
            }
            if (config.scaling <= 0.05f || config.scaling > 1.0f) {
                config.scaling = 0.33333334f;
            }
            return config;
        }

        @Override
        public String toString() {
            return "Config{port=" + port + ", name=" + desktopName + ", scaling=" + scaling + "}";
        }
    }
}
