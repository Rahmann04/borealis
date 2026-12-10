package com.borealis.demo;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public final class CompendiumLogger {
    private static final String TAG = "CompendiumLogger";
    private static File logFile;
    private static Thread.UncaughtExceptionHandler previous;
    private static boolean initialized;

    private CompendiumLogger() {}

    private static boolean hasSharedStorageAccess(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            return Environment.isExternalStorageManager();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            return context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        return true;
    }

    private static File legacyLogFile(Context context) {
        File base = context.getApplicationContext().getExternalFilesDir(null);
        if (base == null) base = context.getFilesDir();
        return new File(new File(base, "logs"), "ERROR_RUNTIME.txt");
    }

    private static File fallbackLogFile(Context context) {
        File legacy = legacyLogFile(context);
        File directory = legacy.getParentFile();
        if (directory == null || (!directory.isDirectory() && !directory.mkdirs()))
            return null;
        return legacy;
    }

    private static boolean canAppend(File file) {
        try (FileOutputStream ignored = new FileOutputStream(file, true)) {
            return true;
        } catch (Exception error) {
            return false;
        }
    }

    private static boolean copyFile(File source, File destination) {
        try (BufferedInputStream input = new BufferedInputStream(new FileInputStream(source));
             BufferedOutputStream output = new BufferedOutputStream(new FileOutputStream(destination))) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            output.flush();
            return true;
        } catch (Exception error) {
            Log.e(TAG, "Legacy log migration failed", error);
            return false;
        }
    }

    public static synchronized void initialize(Context context) {
        if (initialized) {
            log("INFO", "LOGGER_ALREADY_INITIALIZED", "Keeping the current process log; no reset performed");
            return;
        }
        Context appContext = context.getApplicationContext();
        File selected = null;
        String storageMode = "fallback";
        try {
            if (hasSharedStorageAccess(appContext)) {
                File root = new File(Environment.getExternalStorageDirectory(), "CompendiumNX");
                if ((root.isDirectory() || root.mkdirs()) && root.isDirectory()) {
                    File candidate = new File(root, "ERROR_RUNTIME.txt");
                    File legacy = legacyLogFile(appContext);
                    if (legacy != null && legacy.isFile() && !legacy.equals(candidate)
                            && !candidate.exists() && copyFile(legacy, candidate))
                        legacy.delete();
                    if (canAppend(candidate)) {
                        selected = candidate;
                        storageMode = "shared";
                    }
                }
            }
        } catch (Exception error) {
            Log.e(TAG, "Shared diagnostic storage unavailable; using fallback", error);
        }
        if (selected == null) selected = fallbackLogFile(appContext);

        // Start a fresh log only once per Android process. Activity recreation must not
        // erase entries from the same app session.
        boolean reset = false;
        if (selected != null) {
            try (FileOutputStream output = new FileOutputStream(selected, false)) {
                output.flush();
                reset = true;
            } catch (Exception error) {
                Log.e(TAG, "Unable to reset runtime log", error);
            }
        }
        if (!reset) {
            File fallback = fallbackLogFile(appContext);
            if (fallback != null && !fallback.equals(selected)) {
                try (FileOutputStream output = new FileOutputStream(fallback, false)) {
                    output.flush();
                    selected = fallback;
                    storageMode = "fallback";
                    reset = true;
                } catch (Exception error) {
                    Log.e(TAG, "Unable to reset fallback runtime log", error);
                }
            }
        }
        logFile = reset ? selected : null;
        initialized = true;
        log("INFO", "LOGGER_RESET", reset
                ? "Previous session cleared; this session will be kept until the next app launch"
                : "Unable to reset diagnostic file; logging continues to Logcat");

        String versionName = "unknown";
        long versionCode = -1;
        try {
            PackageInfo info = appContext.getPackageManager()
                    .getPackageInfo(appContext.getPackageName(), 0);
            if (info.versionName != null) versionName = info.versionName;
            versionCode = Build.VERSION.SDK_INT >= 28
                    ? info.getLongVersionCode() : info.versionCode;
        } catch (Exception error) {
            Log.w(TAG, "Unable to read package version", error);
        }

        String path = logFile == null ? "unavailable" : logFile.getAbsolutePath();
        log("INFO", "LOGGER_READY",
                "Android=" + Build.VERSION.RELEASE +
                " SDK=" + Build.VERSION.SDK_INT +
                " Manufacturer=" + Build.MANUFACTURER +
                " Model=" + Build.MODEL +
                " ABI=" + android.text.TextUtils.join(",", Build.SUPPORTED_ABIS) +
                " Package=" + appContext.getPackageName() +
                " Version=" + versionName + "(" + versionCode + ")" +
                " PID=" + Process.myPid() +
                " Thread=" + Thread.currentThread().getName() +
                " Storage=" + storageMode +
                " File=" + path +
                " SharedAccess=" + hasSharedStorageAccess(appContext));
    }

    public static synchronized void log(String level, String stage, String message) {
        String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date());
        String line = time + " [" + level + "] [JAVA] [" + stage + "] "
                + (message == null ? "" : message) + "\n";
        try {
            if (logFile != null) {
                try (FileOutputStream output = new FileOutputStream(logFile, true)) {
                    output.write(line.getBytes("UTF-8"));
                    output.flush();
                }
            }
        } catch (Exception error) {
            Log.e(TAG, "Diagnostic file write failed: "
                    + (logFile == null ? "no file selected" : logFile.getAbsolutePath()), error);
        }
        try {
            int priority = "FATAL".equals(level) || "ERROR".equals(level) ? Log.ERROR
                    : "WARN".equals(level) ? Log.WARN
                    : "DEBUG".equals(level) ? Log.DEBUG : Log.INFO;
            Log.println(priority, TAG, line);
        } catch (Exception ignored) {
            // Logging must never become a second startup failure.
        }
    }

    public static synchronized void logNative(String level, String stage, String message) {
        log(level, stage == null ? "NATIVE" : stage, message == null ? "" : message);
    }

    public static synchronized void installCrashLogger() {
        previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                StringWriter writer = new StringWriter();
                error.printStackTrace(new PrintWriter(writer));
                log("FATAL", "UNCAUGHT_JAVA_EXCEPTION",
                        "Thread=" + thread.getName() + "\n" + writer);
            } catch (Throwable loggingError) {
                Log.e(TAG, "Unable to record uncaught exception", loggingError);
            }
            if (previous != null) previous.uncaughtException(thread, error);
        });
        log("INFO", "CRASH_HANDLER_READY", "Java uncaught exception handler installed");
    }
}
