package net.christianbeier.droidvnc_ng.root;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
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
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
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

    private static final String DEFAULT_PACKAGE = "net.christianbeier.droidvnc_ng";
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
        String pkg = DEFAULT_PACKAGE;
        for (String arg : args) {
            if (arg.startsWith("--config=")) {
                configPath = arg.substring("--config=".length());
            } else if (arg.startsWith("--pkg=")) {
                pkg = arg.substring("--pkg=".length());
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
            boolean ok = prepareRuntime(context, pkg);
            Log.i(TAG, "prepare done ok=" + ok);
            if (!ok) {
                System.exit(1);
            }
            return;
        }

        if (Os.getuid() == 0) {
            // Convenience for a plain "start as root" launch. A service.d script normally
            // starts the server through su with the right gid/groups already, because this
            // drop needs CAP_SETGID, which some su implementations drop.
            if (!prepareRuntime(context, pkg)) {
                Log.e(TAG, "runtime preparation failed, exiting");
                System.exit(1);
                return;
            }
            trySetGroups(EXTRA_GIDS);
            try {
                Os.setgid(SYSTEM_UID);
                Os.setuid(SYSTEM_UID);
                Log.i(TAG, "dropped to uid=" + Os.getuid() + " gid=" + Os.getgid()
                        + " selinux=" + selinuxContext());
            } catch (Throwable t) {
                Log.e(TAG, "setuid(" + SYSTEM_UID + ") failed: " + t);
            }
            if (Os.getuid() != SYSTEM_UID) {
                Log.e(TAG, "still uid=" + Os.getuid() + " after dropping privileges, exiting");
                System.exit(6);
                return;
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

        final RootInput rootInput = new RootInput(metrics.widthPixels, metrics.heightPixels,
                framebufferWidth, framebufferHeight);
        InputService.setRootInputSink(rootInput);

        final DisplayManager dm = displayManager;
        final DisplayMetrics currentMetrics = metrics;
        final Config cfg = config;
        final RootCapture[] captureHolder = new RootCapture[1];
        RootCapture capture = new RootCapture(dm, framebufferWidth, framebufferHeight,
                currentMetrics.densityDpi);
        if (!capture.start()) {
            MainService.vncStopServer();
            System.exit(5);
            return;
        }
        captureHolder[0] = capture;

        // Rotation / resolution / density changes: the framebuffer geometry is fixed at start,
        // so rebuild capture and framebuffer when the default display changes.
        dm.registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int displayId) {
            }

            @Override
            public void onDisplayRemoved(int displayId) {
            }

            @Override
            public void onDisplayChanged(int displayId) {
                if (displayId != Display.DEFAULT_DISPLAY) {
                    return;
                }
                Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
                if (d == null) {
                    return;
                }
                DisplayMetrics m = new DisplayMetrics();
                d.getRealMetrics(m);
                int nw = Math.max(1, (int) (m.widthPixels * cfg.scaling));
                int nh = Math.max(1, (int) (m.heightPixels * cfg.scaling));
                if (nw == captureHolder[0].getWidth() && nh == captureHolder[0].getHeight()
                        && m.widthPixels == currentMetrics.widthPixels
                        && m.heightPixels == currentMetrics.heightPixels
                        && m.densityDpi == currentMetrics.densityDpi) {
                    return;
                }
                Log.i(TAG, "display changed: " + m.widthPixels + "x" + m.heightPixels
                        + " density=" + m.densityDpi + ", new framebuffer " + nw + "x" + nh);
                currentMetrics.setTo(m);
                synchronized (RootCapture.class) {
                    captureHolder[0].stop();
                    MainService.vncNewFramebuffer(nw, nh);
                    rootInput.setGeometry(m.widthPixels, m.heightPixels, nw, nh);
                    RootCapture next = new RootCapture(dm, nw, nh, m.densityDpi);
                    if (next.start()) {
                        captureHolder[0] = next;
                    } else {
                        Log.e(TAG, "capture restart failed after display change");
                    }
                }
            }
        }, new Handler(Looper.getMainLooper()));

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

    /** {@code android.system.Os} has no {@code setgroups(int[])}, so this is a small JNI helper. */
    private static native int nativeSetGroups(int[] gids);

    private static void trySetGroups(int[] gids) {
        try {
            System.loadLibrary("droidvnc-ng");
            int rc = nativeSetGroups(gids);
            StringBuilder sb = new StringBuilder();
            for (int gid : gids) {
                sb.append(sb.length() == 0 ? "" : ",").append(gid);
            }
            if (rc == 0) {
                Log.i(TAG, "supplementary groups set: " + sb);
            } else {
                Log.w(TAG, "native setgroups(" + sb + ") failed: errno=" + rc);
            }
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
    private static boolean prepareRuntime(Context context, String requestedPackage) {
        try {
            mkdirs(BASE_DIR);
            mkdirs(LIB_DIR);
            mkdirs(NOVNC_DIR);

            String pkg = requestedPackage;
            if (pkg == null || pkg.isEmpty()) {
                pkg = context.getPackageName();
            }
            if (pkg == null || pkg.isEmpty()) {
                pkg = DEFAULT_PACKAGE;
            }

            // The server runs as uid 1000 but this directory is owned by root (created by the
            // prepare run), so the pid file has to be prepared writable for it.
            File pidFile = new File(BASE_DIR, "daemon.pid");
            if (!pidFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                pidFile.createNewFile();
            }
            //noinspection ResultOfMethodCallIgnored
            pidFile.setReadable(true, false);
            //noinspection ResultOfMethodCallIgnored
            pidFile.setWritable(true, false);

            ApplicationInfo appInfo = null;
            String apk = null;
            try {
                appInfo = context.getPackageManager().getApplicationInfo(pkg, 0);
                apk = appInfo.sourceDir;
            } catch (Throwable t) {
                Log.w(TAG, "getApplicationInfo(" + pkg + ") failed: " + t);
            }
            if (apk == null) {
                Log.e(TAG, "app APK not found, cannot extract native lib");
                return false;
            }
            Log.i(TAG, "app apk: " + apk + ", nativeLibraryDir="
                    + (appInfo == null ? null : appInfo.nativeLibraryDir));

            boolean libOk = prepareNativeLib(appInfo, apk);
            int novncCount = 0;

            ZipFile zip = new ZipFile(apk);
            try {
                novncCount = extractDir(zip, "assets/novnc/", NOVNC_DIR);
            } finally {
                zip.close();
            }
            normalizePermissions(new File(NOVNC_DIR));
            normalizePermissions(new File(LIB_DIR));
            Log.i(TAG, "runtime prepared under " + BASE_DIR + " (nativeLib=" + libOk
                    + ", noVNC=" + novncCount + ")");
            return libOk && novncCount > 0;
        } catch (Throwable t) {
            Log.e(TAG, "prepareRuntime failed", t);
            return false;
        }
    }

    /**
     * Copies the native lib for this process' ABI. The app's extracted native lib dir is tried
     * first (it is the only place a split APK's libs are guaranteed to be), the APK itself is
     * the fallback and also covers the single-APK case.
     */
    private static boolean prepareNativeLib(ApplicationInfo appInfo, String apk) {
        final boolean is64 = isProcess64Bit();
        final File dest = new File(LIB_DIR, "libdroidvnc-ng.so");

        if (appInfo != null && appInfo.nativeLibraryDir != null) {
            File source = new File(appInfo.nativeLibraryDir, "libdroidvnc-ng.so");
            if (source.isFile()) {
                if (!matchesProcessBitness(source, is64)) {
                    Log.w(TAG, "nativeLibraryDir lib has wrong bitness: " + source);
                } else {
                    try {
                        copyFile(source, dest);
                        Log.i(TAG, "copied native lib from " + source + " -> " + dest
                                + " (" + dest.length() + " B)");
                        return true;
                    } catch (Throwable t) {
                        Log.w(TAG, "cannot copy " + source + ": " + t);
                    }
                }
            }
        }

        try (ZipFile zip = new ZipFile(apk)) {
            for (String abi : candidateAbis(is64)) {
                String entryName = "lib/" + abi + "/libdroidvnc-ng.so";
                if (!extractEntry(zip, entryName, dest)) {
                    continue;
                }
                if (!matchesProcessBitness(dest, is64)) {
                    Log.w(TAG, "apk lib " + entryName + " has wrong bitness, skipping");
                    //noinspection ResultOfMethodCallIgnored
                    dest.delete();
                    continue;
                }
                Log.i(TAG, "extracted native lib " + entryName + " -> " + dest
                        + " (" + dest.length() + " B)");
                return true;
            }
            Log.e(TAG, "no native lib for abi " + java.util.Arrays.toString(candidateAbis(is64))
                    + " (process64=" + is64 + ")");
        } catch (Throwable t) {
            Log.e(TAG, "native lib extraction failed", t);
        }
        return false;
    }

    private static String[] candidateAbis(boolean is64) {
        List<String> out = new ArrayList<>();
        if (Build.SUPPORTED_ABIS != null) {
            for (String abi : Build.SUPPORTED_ABIS) {
                if (abi == null) {
                    continue;
                }
                if (abi.contains("64") == is64) {
                    out.add(abi);
                }
            }
        }
        if (out.isEmpty()) {
            String arch = System.getProperty("os.arch");
            String fallback = null;
            if ("aarch64".equals(arch)) {
                fallback = "arm64-v8a";
            } else if ("x86_64".equals(arch)) {
                fallback = "x86_64";
            } else if (arch != null && (arch.startsWith("arm") || "armv8l".equals(arch))) {
                fallback = "armeabi-v7a";
            } else if (arch != null && (arch.equals("i686") || arch.equals("i386") || arch.equals("x86"))) {
                fallback = "x86";
            } else if (arch != null && arch.startsWith("riscv")) {
                fallback = "riscv64";
            }
            if (fallback != null) {
                out.add(fallback);
            }
        }
        return out.toArray(new String[0]);
    }

    private static boolean isProcess64Bit() {
        try {
            return android.os.Process.is64Bit();
        } catch (Throwable ignored) {
            try (FileInputStream in = new FileInputStream("/proc/self/exe")) {
                byte[] hdr = new byte[5];
                return in.read(hdr) == 5 && hdr[0] == 0x7f && hdr[1] == 'E'
                        && hdr[2] == 'L' && hdr[3] == 'F' && hdr[4] == 2;
            } catch (Throwable t) {
                String arch = System.getProperty("os.arch");
                return arch != null && (arch.contains("64") || arch.equals("aarch64"));
            }
        }
    }

    private static boolean matchesProcessBitness(File file, boolean is64) {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] hdr = new byte[5];
            if (in.read(hdr) < 5 || hdr[0] != 0x7f || hdr[1] != 'E'
                    || hdr[2] != 'L' || hdr[3] != 'F') {
                return false;
            }
            return hdr[4] == (is64 ? 2 : 1);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void copyFile(File source, File dest) throws Exception {
        mkdirs(dest.getParent());
        try (InputStream in = new FileInputStream(source);
             FileOutputStream out = new FileOutputStream(dest)) {
            copy(in, out);
        }
        //noinspection ResultOfMethodCallIgnored
        dest.setReadable(true, false);
    }

    private static boolean extractEntry(ZipFile zip, String entryName, File destination) {
        ZipEntry entry = zip.getEntry(entryName);
        if (entry == null) {
            return false;
        }
        try {
            mkdirs(destination.getParent());
            try (InputStream in = zip.getInputStream(entry);
                 FileOutputStream out = new FileOutputStream(destination)) {
                copy(in, out);
            }
            //noinspection ResultOfMethodCallIgnored
            destination.setReadable(true, false);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "cannot extract " + entryName + ": " + t);
            return false;
        }
    }

    private static int extractDir(ZipFile zip, String prefix, String destinationDir)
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
        return count;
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
