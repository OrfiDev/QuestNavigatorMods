package com.quest.navigatormods;

import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;


/**
 * Names and artwork for sideloaded apps, from the community catalogue Lightning Launcher uses
 * (threethan/MetaMetadata, keyed by package name). It carries the same square cover and icon
 * Meta serves, needs no account and counts no requests, so there is nothing to pace or pause.
 *
 * <p>Answers are saved beside the rendered icons and refreshed weekly; the saved one stays on
 * screen while that runs. A package the catalogue does not know is a permanent miss until
 * <b>Clear saved artwork</b>. A failed lookup caches nothing and rests that package for ten
 * minutes; no network means no attempt and no rest, so the first lookup after the headset
 * connects runs normally. Modded {@code .mrf.} builds look up the base package.
 */
final class Catalogue {
    private static final String URL =
            "https://raw.githubusercontent.com/threethan/MetaMetadata/main/data/common/%s.json";
    private static final long REFRESH_MS = 7L * 24 * 60 * 60 * 1000;
    private static final long REST_MS = 10L * 60 * 1000;
    private static final String MISS = "miss";

    record Artwork(String name, String cover, String icon, long fetchedAt) {
        boolean hasImages() { return cover != null || icon != null; }
    }

    private final QuestNavigatorMods module;
    private final File directory;
    private final SharedPreferences saved; // package -> "miss" | "<fetchedAt>|<name>"
    private final Consumer<String> updated;
    private final BooleanSupplier online;
    private final ExecutorService lookups = Worker.pool("qnm-store", 4);
    private final Map<String, Artwork> cache = new ConcurrentHashMap<>();
    private final Map<String, Long> restUntil = new ConcurrentHashMap<>();
    private final Map<String, Boolean> pending = new ConcurrentHashMap<>();

    Catalogue(QuestNavigatorMods module, File directory, SharedPreferences saved,
              Consumer<String> updated, BooleanSupplier online) {
        this.module = module;
        this.directory = directory;
        this.saved = saved;
        this.updated = updated;
        this.online = online;
    }

    /** What is known now, or null while a lookup runs. A stale answer shows while it refreshes. */
    Artwork available(String packageName) {
        String record = saved.getString(packageName, null);
        if (MISS.equals(record)) return null;
        Artwork known = cache.get(packageName);
        if (known == null && record != null) {
            known = fromRecord(packageName, record);
            if (known != null) cache.put(packageName, known);
        }
        if (known == null || !known.hasImages()
                || System.currentTimeMillis() - known.fetchedAt() > REFRESH_MS) {
            start(packageName);
        }
        return known;
    }

    void forgetAll() {
        cache.clear();
        restUntil.clear();
        saved.edit().clear().apply();
    }

    private void start(String packageName) {
        if (System.currentTimeMillis() < restUntil.getOrDefault(packageName, 0L)) return;
        if (pending.putIfAbsent(packageName, Boolean.TRUE) != null) return;
        lookups.execute(() -> {
            try {
                // Network state is read here, not by the caller: it is a pair of binder calls and
                // the caller is the thread Library decodes its whole app list on.
                if (!online.getAsBoolean()) return;
                Artwork listing = fetch(packageName.replace(".mrf.", "."));
                if (listing == null) {
                    saved.edit().putString(packageName, MISS).apply();
                    module.say(Log.INFO, QuestNavigatorMods.TAG,
                            "The community catalogue does not know " + packageName);
                    return;
                }
                load(packageName, listing);
            } catch (IOException error) {
                module.say(Log.WARN, QuestNavigatorMods.TAG,
                        "Lookup failed for " + packageName + ": " + error.getMessage());
            } finally {
                // An answer with no usable image would otherwise be asked for on every page of
                // records Library decodes. A complete one needs no rest; it is fresh enough.
                Artwork known = cache.get(packageName);
                if (known != null && known.hasImages()) restUntil.remove(packageName);
                else restUntil.put(packageName, System.currentTimeMillis() + REST_MS);
                pending.remove(packageName);
            }
        });
    }

    /** Returns null when the catalogue has no record for the package. */
    private Artwork fetch(String base) throws IOException {
        byte[] response = Worker.http(String.format(URL, base));
        if (response == null) return null;
        try {
            JSONObject json = new JSONObject(new String(response, StandardCharsets.UTF_8));
            String name = json.optString("name", "").trim();
            if (name.isEmpty()) throw new IOException("Missing app name");
            String icon = json.optString("icon", "");
            String square = json.optString("square", "");
            return new Artwork(name, square.isEmpty() ? null : square,
                    icon.isEmpty() ? null : icon, 0);
        } catch (JSONException error) {
            throw new IOException("Malformed record", error);
        }
    }

    /** The title lands first, so a slow download never holds the name back. */
    private void load(String packageName, Artwork listing) {
        publish(packageName, fromDisk(packageName, listing.name(), System.currentTimeMillis()));
        String icon = image(packageName, "icon", listing.icon());
        String cover = image(packageName, "cover", listing.cover());
        Artwork loaded = new Artwork(listing.name(), cover, icon, System.currentTimeMillis());
        publish(packageName, loaded);
        module.say(Log.INFO, QuestNavigatorMods.TAG, "Named " + packageName + " \"" + listing.name()
                + "\"" + (loaded.hasImages() ? " with artwork" : ", no artwork"));
    }

    private void publish(String packageName, Artwork artwork) {
        cache.put(packageName, artwork);
        saved.edit().putString(packageName, artwork.fetchedAt() + "|" + artwork.name()).apply();
        updated.accept(packageName);
    }

    /**
     * {@code <fetchedAt>|<name>}. Records written before Meta lookups were dropped carry a
     * {@code 0}/{@code 1} field between the two; a saved name is worth more than a clean parser.
     */
    private Artwork fromRecord(String packageName, String record) {
        int first = record.indexOf('|');
        if (first <= 0) return null;
        long fetchedAt;
        try {
            fetchedAt = Long.parseLong(record.substring(0, first));
        } catch (NumberFormatException malformed) {
            return null;
        }
        int second = record.indexOf('|', first + 1);
        String middle = second > first ? record.substring(first + 1, second) : null;
        boolean tagged = "0".equals(middle) || "1".equals(middle);
        return fromDisk(packageName, record.substring(tagged ? second + 1 : first + 1), fetchedAt);
    }

    private String image(String packageName, String kind, String url) {
        if (url == null) return onDisk(packageName, kind);
        // The catalogue names artwork the CDN may no longer serve: its links are signed and
        // expire. That costs the image, and must not cost the name and the rest with it.
        try {
            byte[] bytes = Worker.http(url);
            if (bytes != null) Worker.writeFile(new File(directory, file(packageName, kind)), bytes);
        } catch (IOException error) {
            module.say(Log.WARN, QuestNavigatorMods.TAG, "Could not load " + kind + " for "
                    + packageName + ": " + error.getMessage());
        }
        return onDisk(packageName, kind);
    }

    /** Keep the title even if its images are missing; available() retries image-less records. */
    private Artwork fromDisk(String packageName, String name, long fetchedAt) {
        return new Artwork(name, onDisk(packageName, "cover"), onDisk(packageName, "icon"), fetchedAt);
    }

    private String onDisk(String packageName, String kind) {
        File file = new File(directory, file(packageName, kind));
        return file.exists() ? Uri.fromFile(file).buildUpon()
                .appendQueryParameter("v", Long.toString(file.lastModified())).build().toString() : null;
    }

    private static String file(String packageName, String kind) {
        return packageName + "-store." + kind;
    }
}
