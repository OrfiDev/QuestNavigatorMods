package com.quest.navigatormods;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/** Small shared helpers: daemon workers, network state, atomic file writes and HTTP. */
final class Worker {
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 10000;
    static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

    private Worker() {}

    static ScheduledExecutorService single(String name) {
        return Executors.newSingleThreadScheduledExecutor(work -> {
            Thread thread = new Thread(work, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    static boolean online(Context context) {
        try {
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            NetworkCapabilities caps = manager == null ? null : manager.getNetworkCapabilities(manager.getActiveNetwork());
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (SecurityException error) {
            return true; // Cannot read network state here; attempt the lookup.
        }
    }

    /** Writes through a temp file so a reader never sees a half-written file. */
    static void writeFile(File file, byte[] content) throws IOException {
        File directory = Objects.requireNonNull(file.getParentFile());
        directory.mkdirs();
        File partial = File.createTempFile(file.getName(), ".part", directory);
        try {
            try (FileOutputStream out = new FileOutputStream(partial)) {
                out.write(content);
            }
            if (!partial.renameTo(file)) throw new IOException("Could not save " + file);
        } finally {
            partial.delete();
        }
    }

    /** GET, or POST when a form body is given. Returns the body, or null on 404. */
    static byte[] http(String url, String formBody) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setInstanceFollowRedirects(true);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            if (formBody != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(formBody.getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = connection.getResponseCode();
            if (status == 404) return null;
            if (status == 429) throw new RateLimited();
            if (status / 100 != 2) throw new IOException("HTTP " + status + " from " + url);
            try (InputStream in = connection.getInputStream()) {
                var content = new ByteArrayOutputStream();
                byte[] buffer = new byte[16 * 1024];
                for (int read; (read = in.read(buffer)) != -1; ) {
                    content.write(buffer, 0, read);
                    if (content.size() > MAX_RESPONSE_BYTES) throw new IOException("Oversized response");
                }
                return content.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    static final class RateLimited extends IOException {
        RateLimited() { super("Rate limited"); }
    }
}
