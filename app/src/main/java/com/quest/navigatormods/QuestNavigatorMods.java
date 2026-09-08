package com.quest.navigatormods;

import android.app.Application;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Parcel;
import android.os.Parcelable;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.libxposed.api.XposedModule;

/**
 * Entry point. Runs in two processes: Library (grid, sidebar, sideloaded apps) and the app manager
 * (account token for store lookups, "Restore App" dialog). Everything is fail-open: a broken hook
 * logs and leaves the original behaviour.
 */
public final class QuestNavigatorMods extends XposedModule {
    static final String TAG = "QuestNavigatorMods";
    static final String LIBRARY = "com.oculus.panelapp.library";
    static final String OCMS = "com.oculus.ocms";
    private static final String AIDL = "com.meta.libraries.appmanager.aidl.";
    private static final String LAUNCH_RECEIVER = "com.oculus.ocms.library.receiver.ThirdPartyPackageStartedReceiver";
    private static final String OCMS_AUTH_PREFS = "ocms.auth.prefs";
    private static final String OCMS_TOKEN_KEY = "ocms.auth.access_token";
    private static final String ACTION_TOKEN = "com.quest.navigatormods.META_TOKEN";
    private static final String ACTION_TOKEN_REQUEST = "com.quest.navigatormods.META_TOKEN_REQUEST";
    // Held by Library and other system apps; a sideloaded app cannot be granted it.
    private static final String APP_MANAGER_ACCESS = "com.oculus.ocms.am.service.permission.ACCESS";

    private SharedPreferences settings;
    private NavigatorLayout layout;
    private Sideloaded sideloaded;
    // SharedPreferences keeps listeners weakly; these fields keep them alive.
    private SharedPreferences.OnSharedPreferenceChangeListener settingsListener;
    private SharedPreferences.OnSharedPreferenceChangeListener authListener;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        String process = param.getProcessName();
        boolean wanted = !param.isSystemServer() && (sameApp(process, LIBRARY) || sameApp(process, OCMS));
        if (!wanted) detach();
    }

    private static boolean sameApp(String process, String app) {
        return process.equals(app) || process.startsWith(app + ":");
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        try {
            settings = getRemotePreferences("settings");
        } catch (RuntimeException error) {
            say(Log.ERROR, TAG, "Settings unavailable", error);
            return;
        }
        if (OCMS.equals(param.getPackageName())) {
            installTokenProvider();
            suppressRestoreDialog(param.getClassLoader());
        } else if (LIBRARY.equals(param.getPackageName())) {
            installLibrary(param.getClassLoader());
        }
    }

    // ---------------------------------------------------------------- Library

    @SuppressWarnings("unchecked")
    private void installLibrary(ClassLoader loader) {
        settingsListener = (prefs, key) -> {
            if ("clear_artwork_request".equals(key) && sideloaded != null) sideloaded.clearArtwork();
            if ("restart_request".equals(key) || "clear_artwork_request".equals(key)) {
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        };
        settings.registerOnSharedPreferenceChangeListener(settingsListener);
        layout = new NavigatorLayout(this, settings);
        layout.install(loader);

        try {
            Class<?> infoClass = loader.loadClass(AIDL + "PackageInfo");
            Class<?> extrasClass = loader.loadClass(AIDL + "PackageExtras");
            Class<?> queryClass = loader.loadClass(AIDL + "PackageInfoArg");
            Class<?> listenerClass = loader.loadClass(AIDL + "IAppManagerListenerOneway$Stub");
            Object creator = infoClass.getField("CREATOR").get(null);

            PackageInfoFields fields = new PackageInfoFields(infoClass, extrasClass);
            Method packageChanged = onlyMethod(listenerClass, infoClass);
            // This dispatcher forwards to Library's registered listeners; it needs no remote registration.
            Object listener = getInvoker(listenerClass.getDeclaredConstructor()).newInstanceSpecial(
                    loader.loadClass("com.meta.libraries.appmanager.AppManagerClient$binderAppManagerListener$1"));

            hook(Instrumentation.class.getMethod("callApplicationOnCreate", Application.class)).intercept(chain -> {
                Context app = (Context) chain.getArg(0);
                layout.setContext(app);
                sideloaded = new Sideloaded(this, app, settings, fields,
                        info -> packageChanged.invoke(listener, info));
                startTokenClient(app);
                return chain.proceed();
            });

            hook(queryClass.getMethod("writeToParcel", Parcel.class, int.class)).intercept(chain -> {
                Parcel parcel = (Parcel) chain.getArg(0);
                int start = parcel.dataPosition();
                Object result = chain.proceed();
                try {
                    if (sideloaded != null && sideloaded.wantsScan()) includeSideloaded(parcel, start);
                } catch (RuntimeException error) {
                    say(Log.WARN, TAG, "Could not include sideloaded apps", error);
                }
                return result;
            });

            // The paged list query: the last page is topped up with remembered apps the app
            // manager left out this time (still loading after boot, or an entitlement that lapsed).
            Method listQuery = onlyMethod(loader.loadClass(AIDL + "IAppManager$Stub$Proxy"), queryClass, int.class, int.class);
            hook(listQuery).intercept(chain -> {
                long asked = System.currentTimeMillis();
                Object result = chain.proceed();
                long answered = System.currentTimeMillis();
                if (sideloaded != null && result instanceof List<?> page) {
                    try {
                        sideloaded.fill((Parcelable) chain.getArg(0), (int) chain.getArg(1), (int) chain.getArg(2),
                                (List<Object>) page, (Parcelable.Creator<?>) creator);
                    } catch (Throwable error) {
                        say(Log.WARN, TAG, "Could not fill in remembered apps", error);
                    }
                    // Only a slow page is worth a line; a normal one is a few milliseconds.
                    long spent = System.currentTimeMillis() - asked;
                    if (spent > 50) {
                        say(Log.INFO, TAG, "Library page " + chain.getArg(1) + "+" + chain.getArg(2) + " of "
                                + page.size() + " took " + spent + " ms, " + (answered - asked) + " of it asking");
                    }
                }
                return result;
            });

            hook(creator.getClass().getMethod("createFromParcel", Parcel.class)).intercept(chain -> {
                Object result = chain.proceed();
                // Redex shares Creator classes between unrelated parcelables.
                if (chain.getThisObject() == creator && infoClass.isInstance(result) && sideloaded != null) {
                    try {
                        sideloaded.promote(result);
                    } catch (Throwable error) {
                        say(Log.WARN, TAG, "Could not promote an app", error);
                    }
                }
                return result;
            });
            say(Log.INFO, TAG, "Active");
        } catch (Throwable error) {
            say(Log.ERROR, TAG, "Could not install hooks", error);
        }
    }

    /** Widens a package query so the app manager also returns unknown-source apps. */
    private static void includeSideloaded(Parcel parcel, int start) {
        int end = parcel.dataPosition();
        try {
            parcel.setDataPosition(start);
            int size = parcel.readInt();
            if (size < 28 || size != end - start) return;
            parcel.readLong(); // Field mask: leave it unchanged.
            long mask = parcel.readLong();
            // Origin bits: 1 STORE, 2 Q4B, 4 UNKNOWN. 0 means the default (STORE + Q4B). Explicit
            // PC-only and UNKNOWN-only queries are left alone so those tabs keep their meaning.
            if (mask == 0) mask = 7;
            else if ((mask & 4) != 0) mask |= 1;
            parcel.setDataPosition(start + 12);
            parcel.writeLong(mask);
        } finally {
            parcel.setDataPosition(end);
        }
    }

    // ------------------------------------------------------------ Token client

    private void startTokenClient(Context app) {
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context unused, Intent intent) {
                String token = intent.getStringExtra("token");
                if (token == null) return;
                sideloaded.store.setToken(token);
                sideloaded.retryLookups();
            }
        };
        // Only an app allowed to install packages, as the app manager is, can offer a token.
        app.registerReceiver(receiver, new IntentFilter(ACTION_TOKEN),
                android.Manifest.permission.INSTALL_PACKAGES, null, Context.RECEIVER_EXPORTED);
        app.sendBroadcast(new Intent(ACTION_TOKEN_REQUEST).setPackage(OCMS));

        try {
            app.getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(
                    new ConnectivityManager.NetworkCallback() {
                        @Override
                        public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return;
                            if (!sideloaded.store.hasToken()) {
                                app.sendBroadcast(new Intent(ACTION_TOKEN_REQUEST).setPackage(OCMS));
                            }
                            sideloaded.retryLookups();
                        }
                    });
        } catch (RuntimeException error) {
            say(Log.WARN, TAG, "Could not watch the network", error);
        }
    }

    // --------------------------------------------------------------- App manager

    private void installTokenProvider() {
        try {
            hook(Instrumentation.class.getMethod("callApplicationOnCreate", Application.class)).intercept(chain -> {
                provideToken((Context) chain.getArg(0));
                return chain.proceed();
            });
        } catch (NoSuchMethodException error) {
            say(Log.ERROR, TAG, "Could not install token provider", error);
        }
    }

    private void provideToken(Context ocms) {
        SharedPreferences auth = ocms.getSharedPreferences(OCMS_AUTH_PREFS, Context.MODE_PRIVATE);
        Runnable send = () -> {
            String token = auth.getString(OCMS_TOKEN_KEY, null);
            if (token != null) {
                ocms.sendBroadcast(new Intent(ACTION_TOKEN).setPackage(LIBRARY).putExtra("token", token));
            }
        };
        // Only an app allowed to reach the app manager service, as Library is, can ask for a token.
        ocms.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context unused, Intent intent) {
                send.run();
            }
        }, new IntentFilter(ACTION_TOKEN_REQUEST), APP_MANAGER_ACCESS, null, Context.RECEIVER_EXPORTED);
        // Push a rotated token so Library never keeps using an expired one, and offer it on start in
        // case Library came up first after a reboot and its request was lost.
        authListener = (prefs, key) -> {
            if (OCMS_TOKEN_KEY.equals(key)) send.run();
        };
        auth.registerOnSharedPreferenceChangeListener(authListener);
        send.run();
    }

    /**
     * The app manager warns on every launch of a store app whose installed binary is not the
     * store-signed one, offering to "restore" it. The receiver is that warning's only decision
     * point, so every onReceive overload it declares is skipped. The setting is read live.
     */
    private void suppressRestoreDialog(ClassLoader loader) {
        try {
            int hooked = 0;
            for (Class<?> type = loader.loadClass(LAUNCH_RECEIVER);
                 type != null && type != BroadcastReceiver.class && type != Object.class;
                 type = type.getSuperclass()) {
                for (Method method : type.getDeclaredMethods()) {
                    if (!method.getName().equals("onReceive") || Modifier.isAbstract(method.getModifiers())) continue;
                    hook(method).intercept(chain -> {
                        if (!settings.getBoolean("hide_unofficial_dialog", true)) return chain.proceed();
                        say(Log.INFO, TAG, "Skipped Restore App warning");
                        return null;
                    });
                    hooked++;
                }
            }
            if (hooked == 0) throw new IllegalStateException("No onReceive on " + LAUNCH_RECEIVER);
            say(Log.INFO, TAG, "Restore App suppressor active (" + hooked + " hooks) in "
                    + Application.getProcessName());
        } catch (Throwable error) {
            say(Log.ERROR, TAG, "Could not install Restore App suppressor", error);
        }
    }

    // ------------------------------------------------------------- Reflection

    /** The PackageInfo fields the module reads and writes, found by AIDL wire order, not name. */
    static final class PackageInfoFields {
        final Field packageName, displayName, origin, extras, images;

        PackageInfoFields(Class<?> info, Class<?> extrasClass) throws ReflectiveOperationException {
            extras = onlyField(info, extrasClass);
            images = onlyField(extrasClass, Map.class);

            Object probe = info.getDeclaredConstructor().newInstance();
            var markers = new HashMap<Object, Field>();
            for (Field field : info.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                Object marker;
                if (field.getType() == String.class) marker = "qnm_" + markers.size();
                else if (field.getType() == int.class) marker = 1000 + markers.size();
                else continue;
                field.setAccessible(true);
                field.set(probe, marker);
                markers.put(marker, field);
            }
            Parcel parcel = Parcel.obtain();
            try {
                ((Parcelable) probe).writeToParcel(parcel, 0);
                parcel.setDataPosition(4);
                parcel.readString(); // id
                packageName = Objects.requireNonNull(markers.get(parcel.readString()));
                displayName = Objects.requireNonNull(markers.get(parcel.readString()));
                parcel.readString(); // version
                parcel.readLong();
                parcel.readLong();
                parcel.readBoolean();
                origin = Objects.requireNonNull(markers.get(parcel.readInt()));
            } finally {
                parcel.recycle();
            }
        }
    }

    /** The framework log, which the manager already mirrors into logcat under the module's tag. */
    void say(int level, String tag, String message, Throwable error) {
        log(level, tag, message, error);
    }

    void say(int level, String tag, String message) {
        say(level, tag, message, null);
    }

    static Method onlyMethod(Class<?> owner, Class<?>... parameters) {
        Method found = null;
        for (Method method : owner.getMethods()) {
            if (method.isSynthetic() || !java.util.Arrays.equals(method.getParameterTypes(), parameters)) continue;
            if (found != null) throw new IllegalStateException("Ambiguous method taking " + parameters[0]);
            found = method;
        }
        return Objects.requireNonNull(found, "Missing method taking " + parameters[0]);
    }

    static Field onlyField(Class<?> owner, Class<?> type) {
        Field found = null;
        for (Field field : owner.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.getType() != type) continue;
            if (found != null) throw new IllegalStateException("Ambiguous field of " + type);
            field.setAccessible(true);
            found = field;
        }
        return Objects.requireNonNull(found, "Missing field of " + type);
    }
}
