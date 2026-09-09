package com.quest.navigatormods;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Parcel;
import android.os.Parcelable;
import android.util.DisplayMetrics;
import android.util.Log;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;


/**
 * Moves sideloaded apps with a launcher activity from Unknown Sources into the normal library,
 * with a name and a 512 px icon.
 *
 * <p>Promotion runs on the thread Library decodes its whole app list on, its own apps included, so
 * it is kept to what a page of records can afford: the label is read once per install and remembered
 * in preferences, and the store's name and artwork are read from what is already saved. The icon is
 * a 512 px render and waits for a worker, as does a store lookup. Every late arrival is pushed to
 * Library through the app manager's own package-changed callback, batched on its own thread so a
 * boot produces a handful of redraws rather than one per icon, or one at the end.
 */
final class Sideloaded {
    private static final int ICON_SIZE = 512;
    private static final String[] LAUNCHER_CATEGORIES = {
            Intent.CATEGORY_INFO, Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER};

    interface Redraw { void redraw(Object info) throws Exception; }

    private record App(long updated, String label, String icon) {}

    private final QuestNavigatorMods module;
    private final Context context;
    // Read once: each of these is answered by restarting Library anyway, and reading them again
    // for every one of the hundreds of records Library decodes is work on its first frame.
    private final boolean promoteApps;
    private final boolean highResIcons;
    private final boolean storeMetadata;
    private final boolean storeCovers;
    private final SharedPreferences labels;
    private final QuestNavigatorMods.PackageInfoFields fields;
    private final Redraw redraw;
    private final File art;
    final Catalogue store;
    private final Map<String, ResolveInfo> launchers = new ConcurrentHashMap<>();
    private final Map<String, App> apps = new ConcurrentHashMap<>();
    // Latest records for promoted apps. Never mutate a record already handed to Library.
    private final Map<String, Object> shown = new ConcurrentHashMap<>();
    private final Set<String> dirty = new LinkedHashSet<>();
    private final Set<String> rendering = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService worker = Worker.single("qnm-apps");
    // Redraws run away from the icon rendering: queued behind a boot's worth of it, every app's
    // artwork would land in one batch at the end instead of in the batch it was ready for.
    private final ScheduledExecutorService redraws = Worker.single("qnm-redraw");
    private ScheduledFuture<?> flush;

    Sideloaded(QuestNavigatorMods module, Context context, SharedPreferences settings,
               QuestNavigatorMods.PackageInfoFields fields, Redraw redraw) {
        this.module = module;
        this.context = context;
        this.promoteApps = settings.getBoolean("promote_apps", true);
        this.highResIcons = settings.getBoolean("high_res_icons", true);
        this.storeMetadata = settings.getBoolean("store_metadata", true);
        this.storeCovers = settings.getBoolean("store_covers", true);
        this.fields = fields;
        this.redraw = redraw;
        // Kept out of the cache directory: a 512 px render and a store lookup per app is too
        // much to redo whenever the system reclaims space. sweep() is what keeps it honest.
        this.art = new File(context.getFilesDir(), "navigator-art");
        this.labels = context.getSharedPreferences("qnm-labels", Context.MODE_PRIVATE);
        this.rememberedFile = new File(context.getFilesDir(), "remembered-apps.bin");
        loadRemembered();
        this.store = new Catalogue(module, art, context.getSharedPreferences("qnm-store", Context.MODE_PRIVATE),
                this::invalidate, () -> Worker.online(context));

        PackageManager pm = context.getPackageManager();
        for (String category : LAUNCHER_CATEGORIES) {
            for (ResolveInfo activity : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(category), 0)) {
                if (activity.activityInfo != null && activity.activityInfo.exported) {
                    launchers.putIfAbsent(activity.activityInfo.packageName, activity);
                }
            }
        }

        // Install, update and removal only. PACKAGE_CHANGED is a component being enabled or
        // disabled, which a boot produces in bursts and which changes nothing that is cached here.
        var filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addDataScheme("package");
        context.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context unused, Intent intent) {
                if (intent.getData() != null) forget(intent.getData().getSchemeSpecificPart());
            }
        }, filter, Context.RECEIVER_NOT_EXPORTED);
        scan = remembered.isEmpty();
        worker.execute(this::sweep);
    }

    /**
     * Drops everything saved for a package that is no longer a launcher app, and every icon
     * that belongs to a version that is no longer installed. The package receiver covers this
     * while Library is running; an app removed or updated while it is not is never announced,
     * and none of what the module saves expires on its own any more.
     */
    private void sweep() {
        var stale = new HashSet<String>();
        stale.addAll(remembered.keySet());
        stale.addAll(labels.getAll().keySet());
        stale.removeAll(launchers.keySet());
        for (String name : stale) forget(name);
        File[] files = art.listFiles();
        module.say(Log.INFO, QuestNavigatorMods.TAG, "Remembered " + remembered.size() + " apps and "
                + (files == null ? 0 : files.length) + " artwork files, dropped " + stale.size() + " gone");
        if (files == null) return;

        var owners = new HashSet<String>();
        for (File file : files) {
            String owner = owner(file.getName());
            if (owner != null && launchers.containsKey(owner)) owners.add(owner);
        }
        var current = new HashSet<String>();
        for (String name : owners) current.add(iconFile(name, updateTime(name)).getName());
        for (File file : files) {
            // Store metadata survives uninstall/reinstall as well as APK updates.
            if (file.getName().contains("-store.")) continue;
            String owner = owner(file.getName());
            boolean installed = owner != null && launchers.containsKey(owner);
            // A rendered icon carries the version it was made from, so an update leaves the
            // old one behind, as does a write that never finished.
            boolean superseded = installed && file.getName().startsWith(owner + "-launcher-")
                    && !current.contains(file.getName());
            if (!installed || superseded) file.delete();
        }
    }

    /** The package a saved file belongs to; a package name cannot contain a hyphen. */
    private static String owner(String fileName) {
        int mark = fileName.indexOf("-launcher-");
        if (mark < 0) mark = fileName.indexOf("-store.");
        return mark <= 0 ? null : fileName.substring(0, mark);
    }

    /**
     * Whether the next query should be widened to unknown sources. Widening makes the app
     * manager list them, which after a boot means waiting for its scan, and Library's own apps
     * arrive behind that wait. Once every installed launcher app has been seen and remembered,
     * the plain query plus those records covers the same ground and nothing waits.
     */
    boolean wantsScan() {
        return promoteApps && scan;
    }

    // ------------------------------------------------------------ Remembering

    private final Map<String, byte[]> remembered = new ConcurrentHashMap<>();
    private final File rememberedFile;
    private final Set<String> seenThisQuery = ConcurrentHashMap.newKeySet();
    private volatile boolean scan;

    /**
     * Tops up the last page of the default library query with remembered records for installed
     * launcher apps the app manager left out, and remembers every launcher app it did return.
     * A sideloaded app is then on screen from the first query after a boot, and a Horizon+ app
     * whose entitlement check has not finished (or lapsed) stays where it was.
     */
    void fill(Parcelable query, int offset, int limit, List<Object> page, Parcelable.Creator<?> creator)
            throws ReflectiveOperationException {
        if (!promoteApps) return;
        // The default query, whether or not this one was widened. An explicit PC-only or
        // unknown-sources query keeps its own meaning.
        long mask = filterMask(query);
        if (mask != 0 && mask != 7) return;
        if (offset == 0) seenThisQuery.clear();
        boolean changed = false;
        for (Object info : page) {
            String name = (String) fields.packageName.get(info);
            if (name == null || !launchers.containsKey(name)) continue;
            seenThisQuery.add(name);
            // First sight only: forget() drops a package again on install, update and removal,
            // so re-marshalling every launcher app on every page buys nothing.
            if (remembered.containsKey(name)) continue;
            remembered.put(name, marshal(info, shown.containsKey(name)));
            changed = true;
        }
        boolean lastPage = limit <= 0 || page.size() < limit;
        if (lastPage) {
            scan = false;
            for (Map.Entry<String, byte[]> entry : remembered.entrySet()) {
                String name = entry.getKey();
                if (seenThisQuery.contains(name) || !launchers.containsKey(name)) continue;
                // Adding to a short page makes Library ask for another one. Count what was added as
                // seen, or the next page is topped up with the same apps and the paging never ends.
                seenThisQuery.add(name);
                Parcel parcel = Parcel.obtain();
                try {
                    parcel.unmarshall(entry.getValue(), 0, entry.getValue().length);
                    parcel.setDataPosition(0);
                    page.add(creator.createFromParcel(parcel)); // Promoted by the Creator hook.
                } finally {
                    parcel.recycle();
                }
            }
        }
        if (changed) worker.execute(this::saveRemembered);
    }

    /** The origin filter is the second long of the query, after the module has widened it. */
    private static long filterMask(Parcelable query) {
        Parcel parcel = Parcel.obtain();
        try {
            query.writeToParcel(parcel, 0);
            parcel.setDataPosition(12);
            return parcel.readLong();
        } finally {
            parcel.recycle();
        }
    }

    /** Saved before promotion, so a re-decoded record is promoted and described afresh. */
    private byte[] marshal(Object info, boolean promoted) throws ReflectiveOperationException {
        Parcel parcel = Parcel.obtain();
        try {
            if (promoted) fields.origin.setInt(info, 0);
            ((Parcelable) info).writeToParcel(parcel, 0);
            return parcel.marshall();
        } finally {
            if (promoted) fields.origin.setInt(info, 2);
            parcel.recycle();
        }
    }

    private void loadRemembered() {
        if (!rememberedFile.exists()) return;
        try (var in = new DataInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(rememberedFile)))) {
            for (int count = in.readInt(); count > 0; count--) {
                String name = in.readUTF();
                byte[] bytes = new byte[in.readInt()];
                in.readFully(bytes);
                remembered.put(name, bytes);
            }
        } catch (IOException error) {
            module.say(Log.WARN, QuestNavigatorMods.TAG, "Could not read remembered apps", error);
            remembered.clear();
        }
    }

    private void saveRemembered() {
        var out = new java.io.ByteArrayOutputStream();
        try (var data = new DataOutputStream(out)) {
            var snapshot = new HashMap<>(remembered);
            data.writeInt(snapshot.size());
            for (Map.Entry<String, byte[]> entry : snapshot.entrySet()) {
                data.writeUTF(entry.getKey());
                data.writeInt(entry.getValue().length);
                data.write(entry.getValue());
            }
            data.flush();
            Worker.writeFile(rememberedFile, out.toByteArray());
        } catch (IOException error) {
            module.say(Log.WARN, QuestNavigatorMods.TAG, "Could not save remembered apps", error);
        }
    }

    /** Called for every PackageInfo Library decodes. Runs on the decode thread: keep it cheap. */
    void promote(Object info) throws ReflectiveOperationException {
        if (!promoteApps || fields.origin.getInt(info) != 0) return;
        String name = (String) fields.packageName.get(info);
        if (name == null || name.isEmpty()) return;
        ResolveInfo launcher = launchers.get(name);
        if (launcher == null) return;

        // A page of records measures in single milliseconds, so the label and the artwork on
        // disk are read here and the app is named the moment it appears. Only the icon, which
        // is a 512 px render, waits for a worker.
        App app = apps.computeIfAbsent(name, unused -> resolve(name, launcher));
        describe(info, name, app);
        fields.origin.setInt(info, 2); // Q4B, only in Library's decoded copy.
        shown.put(name, info);
        if (app.icon() == null && hasIcon(launcher) && rendering.add(name)) {
            worker.execute(() -> renderIcon(name, launcher, app));
        }
    }

    private long updateTime(String name) {
        try {
            return context.getPackageManager().getPackageInfo(name, 0).lastUpdateTime;
        } catch (PackageManager.NameNotFoundException error) {
            return 0;
        }
    }

    private App resolve(String name, ResolveInfo launcher) {
        PackageManager pm = context.getPackageManager();
        long updated = updateTime(name);
        // Loading a label opens the APK's resources, the slow part of a cold boot; remember it.
        String saved = labels.getString(name, null);
        String label;
        if (saved != null && saved.startsWith(updated + "|")) {
            label = saved.substring(saved.indexOf('|') + 1);
        } else {
            CharSequence text = launcher.loadLabel(pm);
            label = text == null ? "" : text.toString().trim();
            labels.edit().putString(name, updated + "|" + label).apply();
        }
        File icon = iconFile(name, updated);
        return new App(updated, label.isEmpty() ? null : label, icon.exists() ? Uri.fromFile(icon).toString() : null);
    }

    @SuppressWarnings("unchecked")
    private void describe(Object info, String name, App app) throws ReflectiveOperationException {
        Object extra = fields.extras.get(info);
        if (extra == null) extra = fields.extras.getType().getDeclaredConstructor().newInstance();
        var artwork = new HashMap<String, String>();
        Map<String, String> existing = (Map<String, String>) fields.images.get(extra);
        if (existing != null) existing.forEach((key, value) -> {
            if (value != null && !value.isBlank() && present(value)) artwork.put(key, value);
        });

        if (highResIcons) {
            String androidIcon = app.icon();
            ResolveInfo launcher = launchers.get(name);
            if (androidIcon == null && launcher != null && hasIcon(launcher)) {
                // Usable on the first frame, before the worker finishes the high-resolution render.
                androidIcon = "android.resource://" + name + "/" + launcher.activityInfo.getIconResource();
            }
            if (androidIcon != null) artwork.put("1", androidIcon); // ICON
        }

        String title = app.label();
        Catalogue.Artwork found = storeMetadata ? store.available(name) : null;
        if (found != null) {
            if (found.name() != null) title = found.name();
            // Library draws COVER_SQUARE, then ICON, then whatever is left in the slot.
            String first = storeCovers ? found.cover() : found.icon();
            String second = storeCovers ? found.icon() : found.cover();
            if (first != null) artwork.put("3", first); // COVER_SQUARE
            if (second != null) artwork.put("1", second); // ICON
        }
        if (title != null) fields.displayName.set(info, title);
        fields.images.set(extra, artwork);
        fields.extras.set(info, extra);
    }

    /**
     * A remembered record carries the file URIs it was saved with, and those files live in the
     * cache. Passing on one that has been reclaimed shows a broken tile rather than a placeholder.
     */
    private static boolean present(String uri) {
        if (!uri.startsWith("file:")) return true;
        String path = Uri.parse(uri).getPath();
        return path != null && new File(path).exists();
    }

    /** Asks the catalogue again for every promoted app whose lookup has not finished. */
    void retryLookups() {
        for (String name : shown.keySet()) store.available(name);
    }

    private void invalidate(String name) {
        synchronized (dirty) {
            dirty.add(name);
            if (flush == null) flush = redraws.schedule(this::flushDirty, 400, TimeUnit.MILLISECONDS);
        }
    }

    private void flushDirty() {
        String[] names;
        synchronized (dirty) {
            names = dirty.toArray(new String[0]);
            dirty.clear();
            // Updates arriving during this batch must schedule another one, including the last
            // icon of a boot. A running future is not done yet and otherwise strands those updates.
            flush = null;
        }
        for (String name : names) {
            Object info = shown.get(name);
            App app = apps.get(name);
            if (info == null || app == null) continue;
            try {
                Object updated = copy(info);
                describe(updated, name, app);
                redraw.redraw(updated);
                shown.replace(name, info, updated);
            } catch (Exception error) {
                module.say(Log.WARN, QuestNavigatorMods.TAG, "Could not redraw " + name, error);
            }
        }
    }

    private static Object copy(Object info) throws ReflectiveOperationException {
        // Library compares incoming records with its stored record before notifying the grid.
        // Parcel round-tripping also copies extras, so changing images cannot alter the old value.
        Parcelable.Creator<?> creator = (Parcelable.Creator<?>) info.getClass().getField("CREATOR").get(null);
        Parcel parcel = Parcel.obtain();
        try {
            ((Parcelable) info).writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            return creator.createFromParcel(parcel);
        } finally {
            parcel.recycle();
        }
    }

    // ------------------------------------------------------------------ Icons

    private File iconFile(String name, long updated) {
        return new File(art, name + "-launcher-" + updated + ".png");
    }

    private static boolean hasIcon(ResolveInfo launcher) {
        ActivityInfo activity = launcher.activityInfo;
        // No icon at all: leave the slot empty so Library shows its own placeholder.
        return activity.getIconResource() != 0 || activity.applicationInfo.icon != 0;
    }

    private void renderIcon(String name, ResolveInfo launcher, App app) {
        File file = iconFile(name, app.updated());
        try {
            if (!file.exists()) Worker.writeFile(file, render(launcher));
            apps.replace(name, app, new App(app.updated(), app.label(), Uri.fromFile(file).toString()));
        } catch (IOException | PackageManager.NameNotFoundException | RuntimeException error) {
            module.say(Log.WARN, QuestNavigatorMods.TAG, "Could not render icon for " + name, error);
        } finally {
            rendering.remove(name);
        }
        invalidate(name);
    }

    private byte[] render(ResolveInfo launcher) throws PackageManager.NameNotFoundException {
        PackageManager pm = context.getPackageManager();
        ActivityInfo activity = launcher.activityInfo;
        Drawable drawable = launcher.loadIcon(pm);
        int resourceId = activity.getIconResource();
        // A raster icon is reloaded at the highest density. An adaptive icon keeps the system-built
        // drawable and is composited layer by layer: drawing it whole on a software canvas drops the
        // foreground. Quest applies its own adaptive-icon shape, so no mask is added here.
        if (resourceId != 0 && !(drawable instanceof AdaptiveIconDrawable)) {
            Drawable dense = pm.getResourcesForApplication(activity.applicationInfo)
                    .getDrawableForDensity(resourceId, DisplayMetrics.DENSITY_XXXHIGH, null);
            if (dense != null) drawable = dense;
        }
        Bitmap bitmap = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            if (drawable instanceof AdaptiveIconDrawable adaptive) {
                for (Drawable layer : new Drawable[]{adaptive.getBackground(), adaptive.getForeground()}) {
                    if (layer == null) continue;
                    layer.setBounds(0, 0, ICON_SIZE, ICON_SIZE);
                    layer.draw(canvas);
                }
            } else {
                int width = Math.max(1, drawable.getIntrinsicWidth());
                int height = Math.max(1, drawable.getIntrinsicHeight());
                float scale = ICON_SIZE / (float) Math.max(width, height);
                int w = Math.round(width * scale), h = Math.round(height * scale);
                drawable.setBounds((ICON_SIZE - w) / 2, (ICON_SIZE - h) / 2, (ICON_SIZE + w) / 2, (ICON_SIZE + h) / 2);
                drawable.draw(canvas);
            }
            var png = new java.io.ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, png);
            return png.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }

    // --------------------------------------------------------------- Forgetting

    /** Refresh installed-app state while retaining downloaded store names and artwork. */
    private void forget(String name) {
        ResolveInfo launcher = null;
        for (String category : LAUNCHER_CATEGORIES) {
            Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(category).setPackage(name);
            for (ResolveInfo activity : context.getPackageManager().queryIntentActivities(intent, 0)) {
                if (activity.activityInfo != null && activity.activityInfo.exported) { launcher = activity; break; }
            }
            if (launcher != null) break;
        }
        if (launcher == null) {
            launchers.remove(name);
        } else {
            launchers.put(name, launcher);
            scan = true; // A new or updated app has to be seen once before it is remembered.
        }
        apps.remove(name);
        shown.remove(name);
        remembered.remove(name);
        labels.edit().remove(name).apply();
        File[] files = art.listFiles((dir, file) -> file.startsWith(name + "-launcher-"));
        if (files != null) for (File file : files) file.delete();
    }

    void clearArtwork() {
        scan = true;
        apps.clear();
        rendering.clear();
        shown.clear();
        remembered.clear();
        rememberedFile.delete();
        labels.edit().clear().apply();
        store.forgetAll();
        File[] files = art.listFiles();
        if (files != null) for (File file : files) file.delete();
    }
}
