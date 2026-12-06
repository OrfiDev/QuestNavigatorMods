package com.quest.navigatormods;

import android.app.Application;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.Context;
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
 * ("Restore App" dialog). Everything is fail-open: a broken hook logs and leaves the original
 * behaviour.
 */
public final class QuestNavigatorMods extends XposedModule {
    static final String TAG = "QuestNavigatorMods";
    static final String LIBRARY = "com.oculus.panelapp.library";
    static final String OCMS = "com.oculus.ocms";
    private static final String AIDL = "com.meta.libraries.appmanager.aidl.";
    private static final String LAUNCH_RECEIVER = "com.oculus.ocms.library.receiver.ThirdPartyPackageStartedReceiver";
    private static final String WARN_SERVICE = "com.oculus.ocms.library.service.ThirdPartyPackageWarnOrBlockIntentService";

    private SharedPreferences settings;
    private NavigatorLayout layout;
    private Sideloaded sideloaded;
    // SharedPreferences keeps listeners weakly; these fields keep them alive.
    private SharedPreferences.OnSharedPreferenceChangeListener settingsListener;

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
            Field queryMask = parcelLongField(queryClass, 12);

            PackageInfoFields fields = new PackageInfoFields(infoClass, extrasClass);
            Method packageChanged = onlyMethod(listenerClass, infoClass);
            Class<?> tileImages = loader.loadClass(
                    "com.oculus.navigator.library.usecase.TileImageUrlsUseCase$invoke$1");
            hook(tileImages.getDeclaredMethod("invokeSuspend", Object.class)).intercept(chain -> {
                Object result = chain.proceed();
                if (sideloaded != null && result instanceof Map<?, ?>) {
                    return sideloaded.tileImages((Map<String, String>) result);
                }
                return result;
            });
            // This dispatcher forwards to Library's registered listeners; it needs no remote registration.
            Object listener = getInvoker(listenerClass.getDeclaredConstructor()).newInstanceSpecial(
                    loader.loadClass("com.meta.libraries.appmanager.AppManagerClient$binderAppManagerListener$1"));

            hook(Instrumentation.class.getMethod("callApplicationOnCreate", Application.class)).intercept(chain -> {
                Context app = (Context) chain.getArg(0);
                layout.setContext(app);
                sideloaded = new Sideloaded(this, app, settings, fields,
                        info -> packageChanged.invoke(listener, info));
                watchNetwork(app);
                return chain.proceed();
            });

            Class<?> proxyClass = loader.loadClass(AIDL + "IAppManager$Stub$Proxy");
            Method listQuery = onlyMethod(proxyClass, queryClass, int.class, int.class);
            hook(listQuery).intercept(chain -> {
                long asked = System.currentTimeMillis();
                Object query = chain.getArg(0);
                Object result = chain.proceed();
                if (sideloaded != null && result instanceof List<?> page) {
                    try {
                        sideloaded.fill(queryMask.getLong(query), (Integer) chain.getArg(1),
                                (Integer) chain.getArg(2), (List<Object>) page);
                    } catch (Throwable error) {
                        say(Log.WARN, TAG, "Could not add launcher apps", error);
                    }
                    long answered = System.currentTimeMillis();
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

    // --------------------------------------------------------------- Network

    /** A lookup that found no network is asked for again as soon as one arrives. */
    private void watchNetwork(Context app) {
        try {
            app.getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(
                    new ConnectivityManager.NetworkCallback() {
                        @Override
                        public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                                sideloaded.retryLookups();
                            }
                        }
                    });
        } catch (RuntimeException error) {
            say(Log.WARN, TAG, "Could not watch the network", error);
        }
    }

    // --------------------------------------------------------------- App manager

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
            try {
                Class<?> warnService = loader.loadClass(WARN_SERVICE);
                for (Method method : warnService.getDeclaredMethods()) {
                    if (!method.getName().equals("onHandleIntent") || Modifier.isAbstract(method.getModifiers())) continue;
                    hook(method).intercept(chain -> {
                        if (!settings.getBoolean("hide_unofficial_dialog", true)) return chain.proceed();
                        say(Log.INFO, TAG, "Skipped ThirdPartyPackageWarnOrBlockIntentService");
                        return null;
                    });
                    hooked++;
                }
            } catch (Throwable ignored) {
                // Optional on older OCMS builds.
            }
            say(Log.INFO, TAG, "Restore App suppressor active (" + hooked + " hooks) in "
                    + Application.getProcessName());
        } catch (Throwable error) {
            say(Log.ERROR, TAG, "Could not install Restore App suppressor", error);
        }
    }

    // ------------------------------------------------------------- Reflection

    /** The PackageInfo fields the module reads and writes, found by AIDL wire order, not name. */
    static final class PackageInfoFields {
        final Field id, packageName, displayName, origin, state, extras, images, kind;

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
                id = Objects.requireNonNull(markers.get(parcel.readString()));
                packageName = Objects.requireNonNull(markers.get(parcel.readString()));
                displayName = Objects.requireNonNull(markers.get(parcel.readString()));
                parcel.readString(); // version
                parcel.readLong();
                parcel.readLong();
                parcel.readBoolean();
                origin = Objects.requireNonNull(markers.get(parcel.readInt()));
                state = Objects.requireNonNull(markers.get(parcel.readInt()));
                kind = Objects.requireNonNull(markers.get(parcel.readInt()));
            } finally {
                parcel.recycle();
            }
        }
    }

    /** The framework log, which the manager mirrors into logcat under the module's tag.
     *  The ring buffer churns in seconds, so read a start live: build.ps1 -Log. */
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

    /** Finds one of an AIDL parcelable's long fields by its stable wire offset. */
    static Field parcelLongField(Class<?> owner, int offset) throws ReflectiveOperationException {
        Object probe = owner.getDeclaredConstructor().newInstance();
        for (Field field : owner.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.getType() != long.class) continue;
            field.setAccessible(true);
            field.setLong(probe, 1);
            Parcel parcel = Parcel.obtain();
            try {
                ((Parcelable) probe).writeToParcel(parcel, 0);
                parcel.setDataPosition(offset);
                if (parcel.readLong() == 1) return field;
            } finally {
                parcel.recycle();
                field.setLong(probe, 0);
            }
        }
        throw new NoSuchFieldException(owner.getName() + " long at parcel offset " + offset);
    }
}
