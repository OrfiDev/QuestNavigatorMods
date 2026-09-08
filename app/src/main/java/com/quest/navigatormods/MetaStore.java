package com.quest.navigatormods;

import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;


/**
 * Store names and artwork for sideloaded apps.
 *
 * <p>Meta's catalogue is asked first, with the account token the app manager hands over: a package
 * name resolves to a store id ({@code AppsForPackageNames}), then {@code AppStoreItems} gives the
 * name, square cover, icon and the two icon layers. When Meta does not know the package, or no
 * token is available, the community catalogue Lightning Launcher uses (threethan/MetaMetadata,
 * keyed by package name) is tried; it carries the name, icon and square art.
 *
 * <p>Answers are saved beside the rendered icons and refreshed weekly. A package neither source
 * knows is a permanent miss until saved artwork is cleared. A failed query caches nothing and rests
 * that package for ten minutes; no network means no attempt and no rest, so the first query after
 * the headset connects runs normally.
 */
final class MetaStore {
    private static final String GRAPHQL = "https://graph.oculus.com/graphql";
    private static final String APPS_FOR_PACKAGE_NAMES = "13028964962570063503684690842";
    private static final String APP_STORE_ITEMS = "17484810601851969456301072582";
    private static final String COMMUNITY = "https://raw.githubusercontent.com/threethan/MetaMetadata/main/data/common/%s.json";
    private static final String IMAGE_SIZE = "512x512";
    private static final long REFRESH_MS = 7L * 24 * 60 * 60 * 1000;
    private static final long REST_MS = 10L * 60 * 1000;
    // A gap between store requests, kept well under what one lookup already costs in round trips.
    private static final long SPACING_MS = 1000;
    private static final String MISS = "miss";
    private static final String TOKEN_KEY = "_token";
    private static final String PAUSE_KEY = "_pause";

    /**
     * {@code provisional} marks an answer taken from the community catalogue only because Meta could
     * not be asked — paused, failing, or no token yet. It is shown and kept like any other, but it is
     * asked about again as soon as Meta is reachable rather than held for the week.
     */
    record Artwork(String name, String cover, String icon, String foreground, String background,
                   long fetchedAt, boolean provisional) {
        boolean isLayered() { return foreground != null && background != null; }
    }

    private final QuestNavigatorMods module;
    private final File directory;
    private final SharedPreferences saved; // package -> "miss" | "<fetchedAt>|<name>"
    private final Consumer<String> updated;
    private final BooleanSupplier online;
    private final ExecutorService lookups = Worker.single("qnm-store");
    private final Map<String, Artwork> cache = new ConcurrentHashMap<>();
    private final Map<String, Long> restUntil = new ConcurrentHashMap<>();
    private final Map<String, Boolean> pending = new ConcurrentHashMap<>();
    private volatile String token;
    private volatile long pausedUntil;
    private long nextRequest; // Lookup worker only.

    MetaStore(QuestNavigatorMods module, File directory, SharedPreferences saved, Consumer<String> updated, BooleanSupplier online) {
        this.module = module;
        this.directory = directory;
        this.saved = saved;
        this.updated = updated;
        this.online = online;
        // The token is kept so lookups survive a Library restart while the app manager is quiet.
        this.token = saved.getString(TOKEN_KEY, null);
        // So is the pause: it is Meta counting requests, and it does not forget on a restart.
        this.pausedUntil = saved.getLong(PAUSE_KEY, 0);
    }

    void setToken(String token) {
        if (token.equals(this.token)) return;
        this.token = token;
        saved.edit().putString(TOKEN_KEY, token).remove(PAUSE_KEY).apply();
        restUntil.clear();
        pausedUntil = 0;
    }

    boolean hasToken() { return token != null; }

    /** What is known now, or null while a lookup runs. A stale answer shows while it refreshes. */
    Artwork available(String packageName) {
        String record = saved.getString(packageName, null);
        if (MISS.equals(record)) return null;
        Artwork known = cache.get(packageName);
        if (known == null && record != null) {
            known = fromRecord(packageName, record);
            if (known != null) cache.put(packageName, known);
        }
        if (known == null || System.currentTimeMillis() - known.fetchedAt() > REFRESH_MS
                || (known.provisional() && canAskMeta())) {
            start(packageName);
        }
        return known;
    }

    private boolean canAskMeta() {
        return token != null && System.currentTimeMillis() >= pausedUntil;
    }

    /** {@code <fetchedAt>|<0 or 1>|<name>}. A record saved before the middle field is settled. */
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
        return fromDisk(packageName, record.substring(tagged ? second + 1 : first + 1), fetchedAt,
                "1".equals(middle));
    }

    /** Every package with a saved record, for a caller that knows which are still installed. */
    java.util.Set<String> knownPackages() {
        var names = new java.util.HashSet<>(saved.getAll().keySet());
        names.remove(TOKEN_KEY);
        names.remove(PAUSE_KEY);
        return names;
    }

    void forget(String packageName) {
        cache.remove(packageName);
        restUntil.remove(packageName);
        saved.edit().remove(packageName).apply();
    }

    void forgetAll() {
        cache.clear();
        restUntil.clear();
        saved.edit().clear().putString(TOKEN_KEY, token).apply();
    }

    private void start(String packageName) {
        if (System.currentTimeMillis() < restUntil.getOrDefault(packageName, 0L)) return;
        if (pending.putIfAbsent(packageName, Boolean.TRUE) != null) return;
        lookups.execute(() -> {
            try {
                // Network state is read here, not by the caller: it is a pair of binder calls and
                // the caller is the thread Library decodes its whole app list on.
                if (!online.getAsBoolean()) return;
                space();
                lookup(packageName);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                pending.remove(packageName);
            }
        });
    }

    /**
     * Keeps a gap between store requests. Left to itself the worker asks as fast as the network
     * answers, which for a library of sideloaded apps is what provokes the rate limit in the first
     * place. Only this thread touches {@code nextRequest}.
     */
    private void space() throws InterruptedException {
        long wait = nextRequest - System.currentTimeMillis();
        if (wait > 0) Thread.sleep(wait);
        nextRequest = System.currentTimeMillis() + SPACING_MS;
    }

    /** Meta counts requests across restarts, so the pause it earns has to survive one too. */
    private void pause() {
        pausedUntil = System.currentTimeMillis() + REST_MS;
        saved.edit().putLong(PAUSE_KEY, pausedUntil).apply();
        module.say(Log.WARN, QuestNavigatorMods.TAG, "Meta rate limit: asking only the community catalogue for ten minutes");
    }

    private void lookup(String packageName) {
        // Modded builds carry the original app's content, so they look up the base package.
        String base = packageName.replace(".mrf.", ".");
        boolean conclusive = true;
        try {
            Artwork found = null;
            boolean fromStore = false;
            // The pause is Meta's alone. The community catalogue is not counting requests, so it is
            // still worth asking while Meta is not, and a name and icon keep arriving meanwhile.
            if (token != null && System.currentTimeMillis() >= pausedUntil) {
                try {
                    found = fromMeta(packageName, base);
                    fromStore = found != null;
                } catch (Worker.RateLimited limited) {
                    pause();
                    conclusive = false;
                } catch (IOException error) {
                    conclusive = false;
                    module.say(Log.WARN, QuestNavigatorMods.TAG, "Meta lookup failed for " + packageName + ": " + error.getMessage());
                }
            } else {
                conclusive = false;
            }
            if (found == null) {
                try {
                    found = fromCommunity(packageName, base);
                } catch (Worker.RateLimited limited) {
                    conclusive = false; // Rare, and it rests this package rather than every lookup.
                }
            }
            if (found != null) {
                // Meta answered, or said it does not know the package: either way this is settled.
                // Anything else means the community catalogue stood in and should not hold the slot.
                found = new Artwork(found.name(), found.cover(), found.icon(), found.foreground(),
                        found.background(), found.fetchedAt(), !conclusive);
                saved.edit().putString(packageName,
                        found.fetchedAt() + (found.provisional() ? "|1|" : "|0|") + found.name()).apply();
                cache.put(packageName, found);
                restUntil.remove(packageName);
                updated.accept(packageName);
                module.say(Log.INFO, QuestNavigatorMods.TAG, "Named " + packageName + " \"" + found.name()
                        + "\" from " + (fromStore ? "Meta" : "the community catalogue")
                        + (found.provisional() ? ", until Meta can be asked" : ""));
            } else if (conclusive) {
                saved.edit().putString(packageName, MISS).apply();
                module.say(Log.INFO, QuestNavigatorMods.TAG,
                        "Neither Meta nor the community catalogue knows " + packageName);
            } else {
                restUntil.put(packageName, System.currentTimeMillis() + REST_MS);
            }
        } catch (IOException error) {
            // Cache nothing; a connection lost part-way through is not the store failing.
            if (online.getAsBoolean()) restUntil.put(packageName, System.currentTimeMillis() + REST_MS);
            module.say(Log.WARN, QuestNavigatorMods.TAG, "Lookup failed for " + packageName + ": " + error.getMessage());
        }
    }

    // -------------------------------------------------------------------- Meta

    private Artwork fromMeta(String packageName, String base) throws IOException {
        JSONObject variables = new JSONObject(Map.of("package_names", new JSONArray().put(base)));
        JSONArray apps = graphql(APPS_FOR_PACKAGE_NAMES, variables).optJSONArray("xoc_apps_for_package_names");
        if (apps == null) throw new IOException("Missing package lookup result");
        if (apps.length() == 0) return null;
        JSONObject app = apps.optJSONObject(0);
        String id = app == null ? "" : app.optString("id", "");
        if (id.isEmpty()) throw new IOException("Missing store app id");

        JSONArray nodes = graphql(APP_STORE_ITEMS, storeItem(id)).optJSONArray("nodes");
        JSONObject node = nodes == null ? null : nodes.optJSONObject(0);
        if (node == null) throw new IOException("No store record for " + packageName);
        String name = node.optString("display_name", "").trim();
        if (name.isEmpty()) throw new IOException("Missing store app name");
        String foreground = uri(node, "icon_foreground_image");
        String background = uri(node, "icon_background_image");
        boolean layered = foreground != null && background != null;
        return save(packageName, name, uri(node, "cover_square_image"), uri(node, "icon_image"),
                layered ? foreground : null, layered ? background : null);
    }

    /** Every image size is a required variable, including the ones this module has no use for. */
    private static JSONObject storeItem(String id) {
        return new JSONObject(Map.ofEntries(
                Map.entry("entitlement_ids", new JSONArray().put(id)),
                Map.entry("allFields", true),
                Map.entry("imageScale", 1.0),
                Map.entry("iconImageSize", IMAGE_SIZE),
                Map.entry("coverSquareImageSize", IMAGE_SIZE),
                Map.entry("landscapeImageSize", "405x720"),
                Map.entry("smallLandscapeImageSize", "203x360"),
                Map.entry("compatibilityFilter", "DEFAULT"),
                Map.entry("skipFetchingRequiredUpdates", true),
                Map.entry("includePcBinaries", false),
                Map.entry("includeLatestAvailableBinary", false),
                Map.entry("fetchAchievementBasedTrialInfo", false),
                Map.entry("fetch_fallback_uris", false),
                Map.entry("machine_id", ""),
                Map.entry("gpu_hash", "")));
    }

    private JSONObject graphql(String docId, JSONObject variables) throws IOException {
        String body = "access_token=" + encode(token) + "&client_doc_id=" + docId + "&variables=" + encode(variables.toString());
        byte[] response = Worker.http(GRAPHQL, body);
        if (response == null) throw new IOException("GraphQL endpoint missing");
        try {
            JSONObject json = new JSONObject(new String(response, StandardCharsets.UTF_8));
            JSONObject data = json.optJSONObject("data");
            JSONArray errors = json.optJSONArray("errors");
            if (errors != null) {
                for (int i = 0; i < errors.length(); i++) {
                    JSONObject error = errors.optJSONObject(i);
                    if (error != null && error.optInt("code") == 1675004) throw new Worker.RateLimited();
                }
            }
            // A refused or failed query answers without data; nothing about it may be cached.
            if (data == null || (errors != null && errors.length() != 0)) throw new IOException("Store query failed");
            return data;
        } catch (JSONException error) {
            throw new IOException("Malformed store response", error);
        }
    }

    /** An image field is present but empty for artwork an app does not have. */
    private static String uri(JSONObject node, String field) {
        JSONObject image = node.optJSONObject(field);
        String uri = image == null ? "" : image.optString("uri", "");
        return uri.isEmpty() ? null : uri;
    }

    // --------------------------------------------------------------- Community

    private Artwork fromCommunity(String packageName, String base) throws IOException {
        byte[] response = Worker.http(String.format(COMMUNITY, base), null);
        if (response == null) return null;
        try {
            JSONObject json = new JSONObject(new String(response, StandardCharsets.UTF_8));
            String name = json.optString("name", "").trim();
            if (name.isEmpty()) return null;
            String icon = json.optString("icon", "");
            String square = json.optString("square", "");
            return save(packageName, name, square.isEmpty() ? null : square, icon.isEmpty() ? null : icon, null, null);
        } catch (JSONException error) {
            throw new IOException("Malformed community record", error);
        }
    }

    // ------------------------------------------------------------------- Files

    /** Downloads the artwork the listing has, as served, and drops anything it no longer has. */
    private Artwork save(String packageName, String name, String cover, String icon,
                         String foreground, String background) throws IOException {
        return new Artwork(name, image(packageName, "cover", cover), image(packageName, "icon", icon),
                image(packageName, "fg", foreground), image(packageName, "bg", background),
                System.currentTimeMillis(), false);
    }

    private String image(String packageName, String kind, String url) throws IOException {
        File file = new File(directory, packageName + "-store." + kind);
        // A listing names artwork the CDN may no longer serve: the community catalogue's links are
        // signed and expire. That costs the image, and must not cost the name and the rest with it.
        byte[] bytes = url == null ? null : Worker.http(url, null);
        if (bytes == null) {
            file.delete();
            return null;
        }
        Worker.writeFile(file, bytes);
        return Uri.fromFile(file).toString();
    }

    /** Null when the saved record outlived its files, so the package is looked up again. */
    private Artwork fromDisk(String packageName, String name, long fetchedAt, boolean provisional) {
        Artwork artwork = new Artwork(name, onDisk(packageName, "cover"), onDisk(packageName, "icon"),
                onDisk(packageName, "fg"), onDisk(packageName, "bg"), fetchedAt, provisional);
        boolean empty = artwork.cover() == null && artwork.icon() == null && !artwork.isLayered();
        return empty ? null : artwork;
    }

    private String onDisk(String packageName, String kind) {
        File file = new File(directory, packageName + "-store." + kind);
        return file.exists() ? Uri.fromFile(file).toString() : null;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
