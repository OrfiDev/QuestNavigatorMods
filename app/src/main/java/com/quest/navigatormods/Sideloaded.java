package com.quest.navigatormods;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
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

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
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

/** Adds installed launcher apps when OCMS has not supplied their Library records. */
final class Sideloaded {
    private static final int ICON_SIZE = 512;
    private static final String[] LAUNCHER_CATEGORIES = {
            Intent.CATEGORY_INFO, Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER};

    interface Redraw { void redraw(Object info) throws Exception; }
    private record App(long updated, String label, String icon) {}

    private final QuestNavigatorMods module;
    private final Context context;
    private final boolean promoteApps;
    private final boolean highResIcons;
    private final boolean storeMetadata;
    private final boolean storeCovers;
    private final Set<String> excluded;
    private final SharedPreferences labels;
    private final QuestNavigatorMods.PackageInfoFields fields;
    private final Redraw redraw;
    private final File art;
    final Catalogue store;
    private final Map<String, ResolveInfo> launchers = new ConcurrentHashMap<>();
    private final Map<String, App> apps = new ConcurrentHashMap<>();
    private final Set<String> rendering = ConcurrentHashMap.newKeySet();
    private final Map<String, Object> shown = new ConcurrentHashMap<>();
    private final Set<String> dirty = new LinkedHashSet<>();
    private final Set<String> seen = new HashSet<>();
    private List<String> pending;
    private Object template;
    private boolean complete;
    private final ScheduledExecutorService worker = Worker.single("qnm-apps");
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
        this.excluded = settings.getStringSet("excluded_sideloaded", Set.of());
        this.fields = fields;
        this.redraw = redraw;
        this.art = new File(context.getFilesDir(), "navigator-art");
        this.labels = context.getSharedPreferences("qnm-labels", Context.MODE_PRIVATE);
        this.store = new Catalogue(module, art,
                context.getSharedPreferences("qnm-store", Context.MODE_PRIVATE),
                this::invalidate, () -> Worker.online(context));

        PackageManager pm = context.getPackageManager();
        for (String category : LAUNCHER_CATEGORIES) {
            for (ResolveInfo activity : pm.queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(category), 0)) {
                rememberLauncher(activity);
            }
        }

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
        worker.execute(this::sweep);
    }

    private void rememberLauncher(ResolveInfo launcher) {
        if (launcher.activityInfo != null && launcher.activityInfo.exported) {
            launchers.putIfAbsent(launcher.activityInfo.packageName, launcher);
        }
    }

    private void sweep() {
        var stale = new HashSet<>(labels.getAll().keySet());
        stale.removeAll(launchers.keySet());
        SharedPreferences.Editor edit = labels.edit();
        for (String name : stale) edit.remove(name);
        edit.apply();
        File[] files = art.listFiles();
        module.say(Log.INFO, QuestNavigatorMods.TAG, "Found " + launchers.size()
                + " launcher apps and " + (files == null ? 0 : files.length) + " artwork files");
    }

    void promote(Object info) throws ReflectiveOperationException {
        if (!promoteApps || fields.origin.getInt(info) != 0) return;
        String name = (String) fields.packageName.get(info);
        if (name == null || name.isEmpty()) return;
        ResolveInfo launcher = launchers.get(name);
        if (!userLauncher(launcher) || !isSideloaded(name)) return;

        App app = apps.computeIfAbsent(name, unused -> resolve(name, launcher));
        describe(info, name, app);
        fields.origin.setInt(info, 1); // Match the normal Library list's accepted origin.
        shown.put(name, info);
        if (highResIcons && app.icon() == null && rendering.add(name)) {
            worker.execute(() -> renderIcon(name, launcher, app));
        }
    }

    /**
     * OCMS can return only its store records even though PackageManager already knows the
     * installed sideloaded launchers. Keep the original page size and append those missing
     * records across the following pages, so this remains a Library-local change.
     */
    synchronized void fill(long queryMask, int offset, int limit, List<Object> page)
            throws ReflectiveOperationException {
        if (!promoteApps || queryMask != 0) return;
        if (offset == 0) {
            seen.clear();
            pending = null;
            template = null;
            complete = false;
        }
        if (complete) return;

        int originalSize = page.size();
        if (template == null && !page.isEmpty()) template = page.get(0);
        if (pending == null) {
            for (Object info : page) {
                String name = (String) fields.packageName.get(info);
                if (name != null) seen.add(name);
            }
            if (limit > 0 && originalSize >= limit) return;
            if (template == null) {
                complete = true;
                return;
            }
            pending = new ArrayList<>();
            for (String name : launchers.keySet()) {
                ResolveInfo launcher = launchers.get(name);
                if (!seen.contains(name) && userLauncher(launcher) && isSideloaded(name)) pending.add(name);
            }
            Collections.sort(pending);
        }

        int room = limit <= 0 ? pending.size() : Math.max(0, limit - page.size());
        int added = Math.min(room, pending.size());
        for (int i = 0; i < added; i++) {
            String name = pending.remove(0);
            Object info = copy(template);
            fields.id.set(info, name);
            fields.packageName.set(info, name);
            fields.displayName.set(info, null);
            // The template is only a parcel shape. Its extras can carry the stock app's
            // destination marker (including LIBRARY), which the repository filters out on its
            // next refresh. A fresh extras object makes this an ordinary installed package.
            Object extra = fields.extras.getType().getDeclaredConstructor().newInstance();
            fields.images.set(extra, new HashMap<String, String>());
            fields.extras.set(info, extra);
            // Library's list pipeline excludes several entitlement kinds (including the
            // store-only kind carried by the first page template). Synthetic local launchers
            // are ordinary package records, so use the normal package kind.
            fields.kind.setInt(info, 0);
            fields.state.setInt(info, 2); // installed; Library should dispatch LAUNCH, not DOWNLOAD
            fields.origin.setInt(info, 0);
            promote(info);
            page.add(info);
        }
        if (pending.isEmpty()) complete = true;
    }

    private static boolean userLauncher(ResolveInfo launcher) {
        ApplicationInfo app = launcher == null || launcher.activityInfo == null
                ? null : launcher.activityInfo.applicationInfo;
        return app != null && (app.flags & ApplicationInfo.FLAG_SYSTEM) == 0;
    }

    private boolean isSideloaded(String name) {
        if (excluded.contains(name)) return false;
        try {
            String installer = context.getPackageManager().getInstallSourceInfo(name)
                    .getInstallingPackageName();
            return !"com.oculus.ocms".equals(installer);
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            return false;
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
        long updated = updateTime(name);
        String saved = labels.getString(name, null);
        String label;
        if (saved != null && saved.startsWith(updated + "|")) {
            label = saved.substring(saved.indexOf('|') + 1);
        } else {
            CharSequence text = launcher.loadLabel(context.getPackageManager());
            label = text == null ? "" : text.toString().trim();
            labels.edit().putString(name, updated + "|" + label).apply();
        }
        File icon = iconFile(name, updated);
        return new App(updated, label.isEmpty() ? null : label,
                icon.exists() ? fileUri(icon) : null);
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

        ResolveInfo launcher = launchers.get(name);
        if (highResIcons) {
            if (app.icon() != null) artwork.put("1", app.icon());
            else if (launcher != null) artwork.put("1", new Uri.Builder().scheme("activityicon")
                    .appendPath(name).appendPath(launcher.activityInfo.name).build().toString());
        }

        String title = app.label();
        Catalogue.Artwork found = storeMetadata ? store.available(name) : null;
        if (found != null) {
            if (found.name() != null) title = found.name();
            String first = storeCovers ? found.cover() : found.icon();
            String second = storeCovers ? found.icon() : found.cover();
            if (first != null) artwork.put("3", first); // COVER_SQUARE
            if (second != null) artwork.put("1", second); // ICON
        }
        if (title != null) fields.displayName.set(info, title);
        fields.images.set(extra, artwork);
        fields.extras.set(info, extra);
    }

    private static int iconResource(ActivityInfo activity) {
        int icon = activity.getIconResource();
        return icon != 0 ? icon : activity.applicationInfo.icon;
    }

    /** OCMS's later square-image cache must not replace artwork for our promoted apps. */
    Map<String, String> tileImages(Map<String, String> original) throws ReflectiveOperationException {
        Map<String, String> result = null;
        for (Object info : shown.values()) {
            String id = "PACKAGE_INFO:" + fields.id.get(info);
            if (!original.containsKey(id)) continue;
            Object extra = fields.extras.get(info);
            Map<?, ?> images = extra == null ? null : (Map<?, ?>) fields.images.get(extra);
            if (images == null) continue;
            String uri = null;
            for (String type : new String[]{"3", "1", "2"}) {
                Object value = images.get(type);
                if (value instanceof String image && !image.isBlank()) {
                    uri = image;
                    break;
                }
            }
            if (uri == null || uri.equals(original.get(id))) continue;
            if (result == null) result = new HashMap<>(original);
            result.put(id, uri);
        }
        return result == null ? original : result;
    }

    private File iconFile(String name, long updated) {
        return new File(art, name + "-launcher-" + updated + ".png");
    }

    private void renderIcon(String name, ResolveInfo launcher, App app) {
        File file = iconFile(name, app.updated());
        try {
            if (!file.exists()) Worker.writeFile(file, render(launcher));
            if (apps.replace(name, app,
                    new App(app.updated(), app.label(), fileUri(file)))) {
                invalidate(name);
            }
        } catch (IOException | PackageManager.NameNotFoundException | RuntimeException error) {
            module.say(Log.WARN, QuestNavigatorMods.TAG, "Could not render icon for " + name, error);
        } finally {
            rendering.remove(name);
        }
    }

    private static String fileUri(File file) {
        return Uri.fromFile(file).buildUpon()
                .appendQueryParameter("v", Long.toString(file.lastModified())).build().toString();
    }

    private byte[] render(ResolveInfo launcher) throws PackageManager.NameNotFoundException {
        PackageManager pm = context.getPackageManager();
        ActivityInfo activity = launcher.activityInfo;
        Drawable drawable = launcher.loadIcon(pm);
        int resourceId = iconResource(activity);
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
                drawable.setBounds((ICON_SIZE - w) / 2, (ICON_SIZE - h) / 2,
                        (ICON_SIZE + w) / 2, (ICON_SIZE + h) / 2);
                drawable.draw(canvas);
            }
            var png = new java.io.ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, png);
            return png.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }

    private static boolean present(String uri) {
        if (!uri.startsWith("file:")) return true;
        String path = Uri.parse(uri).getPath();
        return path != null && new File(path).exists();
    }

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
            flush = null;
        }
        for (String name : names) {
            Object info = shown.get(name);
            App app = apps.get(name);
            if (info == null || app == null) continue;
            try {
                Object updated = copy(info);
                describe(updated, name, app);
                shown.replace(name, info, updated);
                redraw.redraw(updated);
            } catch (Exception error) {
                module.say(Log.WARN, QuestNavigatorMods.TAG, "Could not redraw " + name, error);
            }
        }
    }

    private static Object copy(Object info) throws ReflectiveOperationException {
        Parcelable.Creator<?> creator =
                (Parcelable.Creator<?>) info.getClass().getField("CREATOR").get(null);
        Parcel parcel = Parcel.obtain();
        try {
            ((Parcelable) info).writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            return creator.createFromParcel(parcel);
        } finally {
            parcel.recycle();
        }
    }

    private void forget(String name) {
        launchers.remove(name);
        PackageManager pm = context.getPackageManager();
        for (String category : LAUNCHER_CATEGORIES) {
            for (ResolveInfo activity : pm.queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(category).setPackage(name), 0)) {
                rememberLauncher(activity);
            }
        }
        apps.remove(name);
        shown.remove(name);
        labels.edit().remove(name).apply();
    }

    void clearArtwork() {
        apps.clear();
        shown.clear();
        labels.edit().clear().apply();
        store.forgetAll();
        File[] files = art.listFiles();
        if (files != null) for (File file : files) file.delete();
    }
}
