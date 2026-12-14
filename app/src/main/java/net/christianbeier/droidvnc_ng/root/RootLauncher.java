/*
 * DroidVNC-NG launcher for the headless root server.
 *
 * The app itself cannot run the capture server without a MediaProjection consent dialog and
 * without the accessibility service. When the user opts in in the settings, the server is
 * instead started as a separate process: this class extracts the payload out of the APK, hands
 * it to a root shell and lets that shell supervise the server as uid 1000.
 *
 * Author: Christian Beier <info@christianbeier.net>
 *
 * Copyright (C) 2020, 2023 Kitchen Armor.
 *
 * You can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 2 as
 * published by the Free Software Foundation.
 *
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package net.christianbeier.droidvnc_ng.root;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.preference.PreferenceManager;

import net.christianbeier.droidvnc_ng.Constants;
import net.christianbeier.droidvnc_ng.Defaults;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Starts and stops the server through a root shell.
 *
 * The payload is the same one that a Magisk service.d script would use: the multidex APK is
 * unpacked into {@link #BASE_DIR}, because app_process only opens classes.dex of an APK and
 * every further dex has to be a classpath entry of its own. The server process itself runs as
 * uid 1000 with the network groups, which is the only uid that DisplayManagerService lets mirror
 * the display.
 */
public final class RootLauncher {

    private static final String TAG = "RootVncLauncher";

    private static final String BASE_DIR = "/data/local/tmp/droidvnc-root";
    private static final String DAEMON_CLASS = "net.christianbeier.droidvnc_ng.root.RootDaemon";
    private static final Pattern DEX_ENTRY_PATTERN = Pattern.compile("^classes[0-9]*\\.dex$");

    /** Millisecond timestamp of the last start request, to ignore duplicates. */
    private static long sLastStartAt;
    private static int sLastStartPort;

    private RootLauncher() {
    }

    /**
     * @return true if a superuser binary exists and a shell could be obtained, i.e. the user
     * granted the request. Blocks until the su prompt has been answered.
     */
    public static boolean isRootAvailable() {
        return runAndWait(new String[]{"su", "-c", "id"}, 30000).contains("uid=0");
    }

    /**
     * @return true if something accepts connections on the loopback VNC port, i.e. the server runs.
     */
    public static boolean isServerListening(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 400);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Extracts the payload, writes the supervisor script and starts it through su.
     *
     * @return true once the server accepts connections.
     */
    public static synchronized boolean start(Context context) {
        final SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        final Defaults defaults = new Defaults(context);
        final int port = prefs.getInt(Constants.PREFS_KEY_SETTINGS_PORT, defaults.getPort());

        // BOOT_COMPLETED and a user press can race, and a second supervisor would fight the
        // first one for the port - ignore a duplicate request for a server that is up.
        if (port == sLastStartPort && System.currentTimeMillis() - sLastStartAt < 30000
                && isServerListening(port)) {
            Log.i(TAG, "server already running on " + port + ", ignoring start request");
            return true;
        }
        sLastStartPort = port;
        sLastStartAt = System.currentTimeMillis();

        final String password = prefs.getString(Constants.PREFS_KEY_SETTINGS_PASSWORD, defaults.getPassword());
        final float scaling = prefs.getFloat(Constants.PREFS_KEY_SETTINGS_SCALING, defaults.getScaling());

        final File filesDir = context.getFilesDir();
        final File dexDir = new File(filesDir, "dex");

        try {
            if (!dexDir.isDirectory() && !dexDir.mkdirs()) {
                throw new IOException("cannot create " + dexDir);
            }
            extractDexFiles(context.getPackageCodePath(), dexDir);
            writeScript(filesDir, "root-launch.sh",
                    buildLaunchScript(filesDir, port, escapeForSed(password), scaling));
            writeScript(filesDir, "root-stop.sh", buildStopScript());
        } catch (IOException e) {
            Log.e(TAG, "cannot prepare the root payload", e);
            return false;
        }

        final File script = new File(filesDir, "root-launch.sh");
        Log.i(TAG, "starting " + script + " as root, port " + port);

        try {
            // Deliberately not waited for: the script stays alive as the supervisor of the
            // server, so this process runs for as long as the server does.
            new ProcessBuilder("su", "-c", "sh " + script.getAbsolutePath())
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(new File(context.getCacheDir(), "root-launch.log")))
                    .start();
        } catch (IOException e) {
            Log.e(TAG, "cannot run su", e);
            return false;
        }

        // The su prompt may have to be answered first, so be generous with the timeout.
        for (int i = 0; i < 120; i++) {
            if (isServerListening(port)) {
                Log.i(TAG, "server is listening on " + port);
                return true;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Log.w(TAG, "server did not come up on " + port);
        return false;
    }

    /**
     * @return true once nothing listens on the loopback VNC port anymore.
     */
    public static boolean stop(Context context) {
        final File filesDir = context.getFilesDir();
        final int port = PreferenceManager.getDefaultSharedPreferences(context)
                .getInt(Constants.PREFS_KEY_SETTINGS_PORT, new Defaults(context).getPort());

        final String output = runAndWait(new String[]{"su", "-c", "sh " + new File(filesDir, "root-stop.sh").getAbsolutePath()}, 30000);
        Log.i(TAG, "stop: " + output.trim());

        for (int i = 0; i < 40; i++) {
            if (!isServerListening(port)) {
                return true;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return !isServerListening(port);
    }

    private static void extractDexFiles(String apkPath, File dexDir) throws IOException {
        try (ZipFile zipFile = new ZipFile(apkPath)) {
            final Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                final ZipEntry entry = entries.nextElement();
                final String name = entry.getName();
                if (!DEX_ENTRY_PATTERN.matcher(name).matches()) {
                    continue;
                }
                final File target = new File(dexDir, name);
                try (InputStream in = zipFile.getInputStream(entry);
                     OutputStream out = new FileOutputStream(target)) {
                    final byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                }
                // root has to read these, and so has the server process running as uid 1000
                target.setReadable(true, false);
            }
        }
    }

    private static void writeScript(File filesDir, String name, String content) throws IOException {
        final File script = new File(filesDir, name);
        try (OutputStream out = new FileOutputStream(script)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
        script.setReadable(true, false);
        script.setExecutable(true, false);
    }

    /**
     * The settings of the app are the source of truth while the app drives the server, so the
     * config file is updated from the preferences on every start. The desktop name is left alone,
     * it can only be edited in the config file.
     */
    private static String buildLaunchScript(File filesDir, int port, String password, float scaling) {
        return "#!/system/bin/sh\n"
                + "BASE=" + BASE_DIR + "\n"
                + "LOG=$BASE/boot.log\n"
                + "CLS=" + DAEMON_CLASS + "\n"
                + "if [ -f $BASE/supervisor.pid ]; then\n"
                + "  OTHER=$(cat $BASE/supervisor.pid 2>/dev/null)\n"
                + "  if [ -n \"$OTHER\" ] && [ \"$OTHER\" != \"$$\" ] && kill -0 $OTHER 2>/dev/null; then\n"
                + "    echo \"$(date) supervisor $OTHER is already running, not starting another\" >> $LOG\n"
                + "    exit 0\n"
                + "  fi\n"
                + "  rm -f $BASE/supervisor.pid\n"
                + "fi\n"
                + "mkdir -p $BASE/dex\n"
                + "cp -f " + filesDir.getAbsolutePath() + "/dex/*.dex $BASE/dex/ 2>>$LOG\n"
                + "chmod 644 $BASE/dex/*.dex 2>>$LOG\n"
                + "CONF=$BASE/vnc.conf\n"
                + "if [ -f $CONF ]; then\n"
                + "  sed -i \"s|^port=.*|port=" + port + "|\" $CONF\n"
                + "  sed -i \"s|^password=.*|password=" + password + "|\" $CONF\n"
                + "  sed -i \"s|^scaling=.*|scaling=" + scaling + "|\" $CONF\n"
                + "else\n"
                + "  printf 'port=" + port + "\\nname=droidvnc-ng\\npassword=" + password + "\\nscaling=" + scaling + "\\n' > $CONF\n"
                + "fi\n"
                + "chmod 644 $CONF 2>>$LOG\n"
                + "CP=$(ls $BASE/dex/*.dex | tr '\\n' ':')\n"
                + "CLASSPATH=$CP /system/bin/app_process /system/bin $CLS prepare >> $LOG 2>&1\n"
                + "PREP=$?\n"
                + "chmod -R a+rX $BASE/lib $BASE/novnc 2>/dev/null\n"
                + "echo \"=== $(date) app-launched supervisor uid=$(id -u) prepare=$PREP\" >> $LOG\n"
                + "echo $$ > $BASE/supervisor.pid\n"
                + "chmod 644 $BASE/supervisor.pid\n"
                + "while true; do\n"
                + "  su -g 1000 -G 3003 -G 3004 1000 -c \"cd $BASE && CLASSPATH='$CP' exec /system/bin/app_process"
                + " -Djava.library.path=$BASE/lib /system/bin $CLS serve\" >> $LOG 2>&1\n"
                + "  echo \"daemon exited rc=$? at $(date), restarting in 5s\" >> $LOG\n"
                + "  sleep 5\n"
                + "done\n";
    }

    /**
     * Killing the supervisor alone is not enough, the server is its child and would keep the port.
     */
    private static String buildStopScript() {
        return "#!/system/bin/sh\n"
                + "BASE=" + BASE_DIR + "\n"
                + "if [ -f $BASE/supervisor.pid ]; then kill $(cat $BASE/supervisor.pid) 2>/dev/null; fi\n"
                + "if [ -f $BASE/daemon.pid ]; then kill $(cat $BASE/daemon.pid) 2>/dev/null; fi\n"
                + "sleep 1\n"
                + "rm -f $BASE/supervisor.pid $BASE/daemon.pid\n";
    }

    /**
     * Bars and ampersands would end or corrupt the sed replacement text.
     */
    private static String escapeForSed(String value) {
        return value.replace("\\", "\\\\").replace("|", "\\|").replace("&", "\\&");
    }

    private static String runAndWait(String[] command, long timeoutMillis) {
        final StringBuilder output = new StringBuilder();
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append('\n');
                }
            }
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                process.destroy();
            }
        } catch (Exception e) {
            Log.w(TAG, "command failed: " + e);
            if (process != null) {
                process.destroy();
            }
        }
        return output.toString();
    }
}
