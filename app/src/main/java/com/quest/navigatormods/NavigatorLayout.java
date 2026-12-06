package com.quest.navigatormods;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Parcel;
import android.os.Parcelable;
import android.util.Log;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.enums.StringMatchType;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Grid density, page speed, expanded labelled sidebar, hidden tabs and bottom-bar buttons.
 *
 * <p>Every hook is located by a source marker string Library retains (DexKit) and validated by
 * shape, never by obfuscated name. Each part installs independently: an unsupported one logs and
 * keeps the original behaviour.
 */
final class NavigatorLayout {
    private static final String TAG = QuestNavigatorMods.TAG;
    private static final float LABELLED_WIDTH = 196f;
    private static final float COLLAPSED_WIDTH = 56f;
    // Added to the 118 dp the sidebar already drops its rows by, when they are pinned to the top.
    private static final float ROW_DROP = 120f;

    private final QuestNavigatorMods module;
    private final SharedPreferences settings;
    private ClassLoader loader;
    private final ThreadLocal<Object[]> sideNavigation = new ThreadLocal<>();
    private final ThreadLocal<Boolean> libraryRendering = new ThreadLocal<>();
    private final ThreadLocal<Boolean> widenSidebar = new ThreadLocal<>();
    private final ThreadLocal<Boolean> labelSidebarButton = new ThreadLocal<>();
    private final Map<Object, Object[]> sidebarContent = Collections.synchronizedMap(new WeakHashMap<>());
    private final Set<Object> librarySidebars = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Set<Object> libraryMenuAnchors = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    NavigatorLayout(QuestNavigatorMods module, SharedPreferences settings) {
        this.module = module;
        this.settings = settings;
    }

    void install(ClassLoader loader) {
        this.loader = loader;
        long started = System.currentTimeMillis();
        try {
            System.loadLibrary("dexkit");
            // Read the dex Library already has mapped rather than opening its APK again.
            try (DexKitBridge dex = DexKitBridge.create(loader, true)) {
                part("grid", () -> grid(dex));
                part("page speed", () -> pageSpeed(dex));
                part("tabs", () -> tabs(dex));
                part("sidebar", () -> sidebar(dex));
                part("bottom bar", () -> bottomBar(dex));
                part("status indicators", () -> statusIndicators(dex));
                part("battery percentage", () -> batteryPercentage(dex));
                part("wayfinder menu", () -> wayfinderMenu(dex));
                part("feature gates", () -> featureGates(dex));
                part("hiding any app", () -> unlockHiding(dex));
                part("pinning apps", () -> pinning(dex));
            }
        } catch (Throwable error) {
            module.say(Log.ERROR, TAG, "Layout hooks unavailable", error);
        }
        // Library cannot start until this returns, so a slow start shows up here first.
        module.say(Log.INFO, TAG, "Layout hooks took " + (System.currentTimeMillis() - started) + " ms");
    }

    private interface Part { void run() throws Throwable; }

    private void part(String name, Part part) {
        try {
            part.run();
            module.say(Log.INFO, TAG, "Configured " + name);
        } catch (Throwable error) {
            module.say(Log.ERROR, TAG, "Unsupported " + name + "; keeping original behaviour", error);
        }
    }

    private volatile Context context;

    void setContext(Context context) {
        this.context = context;
    }

    private Context context() {
        return context;
    }

    // -------------------------------------------------------------------- Grid

    private void grid(DexKitBridge dex) throws Exception {
        if (!settings.getBoolean("custom_grid", true)) return;
        int columns = Math.max(4, Math.min(8, settings.getInt("columns", 6)));
        int rowCount = Math.max(2, Math.min(6, settings.getInt("rows", 4)));
        boolean aligned = settings.getBoolean("aligned", true);

        MethodData grid = find(dex, "com.oculus.navigator.common.ui.page.grid.KondoGrid (");
        Field rows = null;
        for (var used : grid.getUsingFields()) {
            Field field = used.getField().getFieldInstance(loader);
            if (Modifier.isStatic(field.getModifiers()) && List.class.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                if (Arrays.asList(4, 5, 4).equals(field.get(null))) rows = field;
            }
        }
        if (rows == null) throw new IllegalStateException("Unrecognized grid dimensions");
        Class<?> dimensions = rows.getDeclaringClass();
        // Collections lay out from their own equal-length row counts, kept in the same class but
        // read elsewhere. Left behind, a folder keeps the original columns inside the new width.
        Field collectionRows = null;
        for (Field field : dimensions.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || !List.class.isAssignableFrom(field.getType())
                    || field.equals(rows)) continue;
            if (collectionRows != null) throw new IllegalStateException("Ambiguous collection dimensions");
            field.setAccessible(true);
            collectionRows = field;
        }
        if (collectionRows == null) throw new IllegalStateException("Missing collection dimensions");
        Field width = floatConstant(dimensions, 1358f);
        float stockPadding = 103f;
        Field padding;
        try {
            padding = floatConstant(dimensions, 103f);
        } catch (IllegalStateException older) {
            stockPadding = 87f;
            padding = floatConstant(dimensions, 87f);
        }
        Field maximum = optionalStaticField(dimensions, int.class);
        if (maximum != null && maximum.getInt(null) != 5) {
            throw new IllegalStateException("Unrecognized grid column count");
        }

        // Preserve Navigator's own sizing formulas and assets, including drag/drop geometry.
        int stockRows = ((List<?>) rows.get(null)).size();
        float stockWidth = width.getFloat(null);
        boolean customCollections = settings.getBoolean("custom_collection_grid", false);
        int colColumns = customCollections
                ? Math.max(4, Math.min(8, settings.getInt("collection_columns", columns))) : columns;
        int colRowCount = customCollections
                ? Math.max(2, Math.min(6, settings.getInt("collection_rows", rowCount))) : rowCount;
        List<Integer> counts = new ArrayList<>();
        List<Integer> even = new ArrayList<>();
        for (int row = 0; row < rowCount; row++) {
            counts.add(aligned || row % 2 == 1 ? columns : columns - 1);
        }
        for (int row = 0; row < colRowCount; row++) {
            even.add(colColumns);
        }

        // A tile is sized from the reference width alone, so a row only fits if the reference grows
        // with the rows: a page is 202 tall per row plus 18 between, against the stock width.
        int maxCols = Math.max(columns, colColumns);
        int maxRows = Math.max(rowCount, colRowCount);
        float rowSpan = stockWidth * page(maxRows) / page(stockRows);
        float columnSpan = maxCols * 160f + (maxCols - 1) * 88f + 80f;
        float span = Math.max(columnSpan, rowSpan);

        rows.set(null, listAs(rows.getType(), counts));
        collectionRows.set(null, listAs(collectionRows.getType(), even));
        if (maximum != null) maximum.setInt(null, maxCols);
        width.setFloat(null, span);
        // Navigator centres a row by padding it to the reference width.
        float margin = stockPadding == 87f ? 32f : 0f;
        padding.setFloat(null, (span - columns * 160f - (columns - 1) * 88f - margin) / 2f);
    }

    private static float page(int rows) {
        return 202f * rows + 18f * (rows - 1);
    }

    private void pageSpeed(DexKitBridge dex) throws Exception {
        int speed = Math.max(1, Math.min(4, settings.getInt("page_speed", 2)));
        if (speed == 1) return;
        Class<?> joystick = find(dex, "com.oculus.navigator.common.ui.page.grid.handleJoystickScroll.<anonymous> (", 3)
                .getMethodInstance(loader).getDeclaringClass();
        Field duration = accessible(joystick.getDeclaredField("$animationDurationMs"));
        Field debounce = accessible(joystick.getDeclaredField("$debounceDelayMs"));
        Field continuous = accessible(joystick.getDeclaredField("$continuousScrollThresholdMs"));
        for (Constructor<?> constructor : joystick.getDeclaredConstructors()) {
            module.hook(constructor).intercept(chain -> {
                Object result = chain.proceed();
                Object animation = chain.getThisObject();
                int original = duration.getInt(animation);
                int faster = Math.max(1, original / speed);
                long settling = Math.max(0, debounce.getLong(animation) - original);
                duration.setInt(animation, faster);
                // Do not shorten the threshold that distinguishes separate input gestures.
                debounce.setLong(animation, Math.max(continuous.getLong(animation), faster + settling));
                return result;
            });
        }
    }

    // -------------------------------------------------------------------- Tabs

    private Class<?> tabClass;
    private Class<?> tabItemClass;
    private Field tabVisible;

    private void tabs(DexKitBridge dex) throws Exception {
        tabItemClass = find(dex, "SideNavUiItem(item=", 0).getMethodInstance(loader).getDeclaringClass();
        Constructor<?> itemConstructor = Arrays.stream(tabItemClass.getDeclaredConstructors())
                .filter(c -> c.getParameterCount() == 5 && c.getParameterTypes()[0].isEnum())
                .findFirst().orElseThrow();
        tabClass = itemConstructor.getParameterTypes()[0];
        Object probe = itemConstructor.newInstance(tabClass.getEnumConstants()[0], 0, false, false, false);
        for (Field field : tabItemClass.getDeclaredFields()) {
            if (field.getType() != boolean.class || Modifier.isStatic(field.getModifiers())) continue;
            field.setAccessible(true);
            field.setBoolean(probe, true);
            if (probe.toString().contains(", isVisible=true,")) tabVisible = field;
            field.setBoolean(probe, false);
        }
        if (tabVisible == null) throw new IllegalStateException("Missing tab visibility field");
        module.hook(itemConstructor).intercept(chain -> {
            Object[] args = chain.getArgs().toArray();
            Enum<?> tab = (Enum<?>) args[0];
            // A secret tab is never visible on its own, so it is written either way; the rest keep
            // Library's own answer, which turns Hidden, PC VR, Prototypes and Unknown sources on
            // as soon as they hold something.
            if (Hidden.TABS_SECRET.contains(tab.name())) args[2] = tabShown(tab);
            else if (!tabShown(tab)) args[2] = false;
            return chain.proceed(args);
        });
    }

    private boolean tabShown(Enum<?> tab) {
        return tabShown(tab.name());
    }

    private boolean tabShown(String tab) {
        return settings.getBoolean(Hidden.tabKey(tab), Hidden.tabShown(tab));
    }

    // ----------------------------------------------------------------- Sidebar

    private void sidebar(DexKitBridge dex) throws Exception {
        if (!settings.getBoolean("sidebar", true)) return;
        if (tabClass == null) throw new IllegalStateException("Tabs unavailable");

        Method section = method(dex, "com.oculus.navigator.library.ui.sidenav.SideNavSectionKondoImpl (");
        Method spatialSidebar = method(dex, "com.oculus.navigator.common.ui.components.sidenav.SpatialSideNavKondo (", 5);
        MethodData containerData = find(dex, "com.oculus.navigator.common.ui.components.sidenav.SideNavKondoContainer (", 7);
        Method sidebarContainer = containerData.getMethodInstance(loader);
        Method sidebarContents = method(dex, "com.oculus.navigator.common.ui.components.sidenav.SideNavKondoContents (", 3);
        Method spatialButton = method(dex, "com.oculus.navigator.common.ui.components.sidenav.SideNavKondoSpatializedButtonWithTooltip (", 9);
        Method iconButton = method(dex, "com.oculus.ocui.compose.button.OCIconButton (", 12);
        Method labelButton = method(dex, "com.oculus.ocui.compose.button.OCLabelButton (", 11);
        Method sideButtons = method(dex, "com.oculus.navigator.common.ui.components.sidenav.SideNavKondo (", 18);
        Method libraryContent = method(dex, "com.oculus.navigator.library.ui.grid.GridContentKondo.<anonymous> (", 2);
        Method layout = method(dex, "com.oculus.navigator.common.ui.page.layout.KondoSidenavLayout (");
        Method popup = method(dex, "com.oculus.ocui.compose.kondo.TitledKondoContextMenu (", 17);
        Method sidebarBody = method(dex, "com.oculus.navigator.library.ui.sidenav.SideNavSectionKondoImpl.<anonymous> (", 2);
        Method provider = compositionLocalProvider(dex);
        MethodData labelBodyData = find(dex, "com.oculus.ocui.compose.button.OCLabelButton.<anonymous> (", 3);
        Method labelBody = labelBodyData.getMethodInstance(loader);

        // Button config: (interaction, anchor, content, shouldRender, ?)
        Class<?> configClass = spatialButton.getReturnType();
        Constructor<?> configConstructor = Arrays.stream(configClass.getDeclaredConstructors())
                .filter(c -> c.getParameterCount() == 5).findFirst().orElseThrow();
        Class<?>[] configTypes = configConstructor.getParameterTypes();
        Field interaction = QuestNavigatorMods.onlyField(configClass, configTypes[0]);
        Field anchor = QuestNavigatorMods.onlyField(configClass, configTypes[1]);
        Field content = QuestNavigatorMods.onlyField(configClass, configTypes[2]);
        Object normalStyle = enumNamed(labelButton.getParameterTypes()[4], "Borderless");
        Object selectedStyle = enumNamed(labelButton.getParameterTypes()[4], "Secondary");
        Object above = enumNamed(popup.getParameterTypes()[7], "Top");

        // Tab model: the section's state holds the tab list and the selected tab.
        Field icon = tabClass.getField("icon");
        Class<?> stateClass = section.getParameterTypes()[2];
        Field tabs = QuestNavigatorMods.onlyField(stateClass, List.class);
        Field selected = QuestNavigatorMods.onlyField(stateClass, tabClass);
        Field tabField = QuestNavigatorMods.onlyField(tabItemClass, tabClass);
        Method title = Arrays.stream(tabClass.getDeclaredMethods())
                .filter(m -> m.getReturnType() == int.class && Arrays.equals(m.getParameterTypes(), new Class<?>[]{Context.class}))
                .findFirst()
                .orElseGet(() -> Arrays.stream(tabClass.getDeclaredMethods())
                        .filter(m -> m.getReturnType() == int.class && m.getParameterCount() == 0
                                && Modifier.isAbstract(m.getModifiers()))
                        .findFirst().orElseThrow());
        Method navigate = Arrays.stream(section.getParameterTypes()[6].getMethods())
                .filter(m -> Modifier.isAbstract(m.getModifiers())).findFirst().orElseThrow();

        // Modifier.width(): the only (Modifier, float) -> Modifier that uses the number 10,
        // or on newer Compose builds, the (Modifier, float) -> Modifier invoked by KondoSidenavLayout.
        MethodData layoutData = find(dex, "com.oculus.navigator.common.ui.page.layout.KondoSidenavLayout (");
        Class<?> modifier = layout.getParameterTypes()[1];
        Method width = dex.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                .paramTypes(modifier, float.class).returnType(modifier).usingNumbers(10)))
                .stream().findFirst().map(m -> {
                    try { return m.getMethodInstance(loader); }
                    catch (NoSuchMethodException e) { throw new RuntimeException(e); }
                }).orElse(null);
        if (width == null) {
            for (var invoked : layoutData.getInvokes()) {
                if (invoked.getName().startsWith("<")) continue;
                Method m = invoked.getMethodInstance(loader);
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 2 && p[0] == modifier && p[1] == float.class && m.getReturnType() == modifier) {
                    if (width != null) throw new IllegalStateException("Ambiguous Modifier.width");
                    width = m;
                }
            }
        }
        if (width == null) throw new IllegalStateException("Missing Modifier.width");
        Object emptyModifier = Arrays.stream(modifier.getFields())
                .filter(f -> Modifier.isStatic(f.getModifiers()) && modifier.isAssignableFrom(f.getType()))
                .findFirst().orElseThrow().get(null);
        Object buttonWidth = width.invoke(null, emptyModifier, LABELLED_WIDTH);
        // Modifier.then(): the only (Modifier) -> Modifier the interface declares.
        Method then = null;
        for (Method m : modifier.getMethods()) {
            if (m.getParameterCount() != 1 || m.getParameterTypes()[0] != modifier
                    || m.getReturnType() != modifier) continue;
            if (then != null) throw new IllegalStateException("Ambiguous modifier chaining");
            then = m;
        }
        if (then == null) throw new IllegalStateException("Missing modifier chaining");
        Method chainModifier = then;

        // Modifier.offset(): the container already uses it to drop its rows clear of the top.
        Method offset = null;
        for (var invoked : containerData.getInvokes()) {
            if (invoked.getName().startsWith("<")) continue;
            Method m = invoked.getMethodInstance(loader);
            Class<?>[] p = m.getParameterTypes();
            if (p.length != 3 || p[0] != modifier || p[1] != float.class || p[2] != float.class
                    || m.getReturnType() != modifier) continue;
            if (offset != null) throw new IllegalStateException("Ambiguous sidebar offset");
            offset = m;
        }
        if (offset == null) throw new IllegalStateException("Missing sidebar offset");
        Method rowOffset = offset;

        // A CompositionLocal carrying the section's arguments survives independent child
        // recomposition; a ThreadLocal does not.
        Class<?> providedValue = provider.getParameterTypes()[1];
        Class<?> localBase = providedValue.getDeclaredConstructors()[0].getParameterTypes()[0];
        Constructor<?> localConstructor = localBase.getDeclaredConstructors()[0];
        Object navigationLocal = null;
        for (Field field : loader.loadClass("androidx.compose.ui.platform.AndroidCompositionLocals_androidKt").getFields()) {
            if (!Modifier.isStatic(field.getModifiers())) continue;
            Object local = field.get(null);
            if (!localBase.isInstance(local) || Arrays.stream(local.getClass().getDeclaredFields())
                    .anyMatch(f -> !Modifier.isStatic(f.getModifiers()))) continue;
            Object defaultValue = Proxy.newProxyInstance(loader, new Class<?>[]{localConstructor.getParameterTypes()[0]},
                    (proxy, m, args) -> null);
            // R8 removes this fieldless subclass's constructor and calls its ancestor directly.
            navigationLocal = module.getInvoker(localConstructor).newInstanceSpecial(local.getClass(), defaultValue);
            break;
        }
        if (navigationLocal == null) throw new IllegalStateException("Missing Compose local factory");
        Object local = navigationLocal;
        Method provide = Arrays.stream(local.getClass().getMethods())
                .filter(m -> m.getReturnType() == providedValue && Arrays.equals(m.getParameterTypes(), new Class<?>[]{Object.class}))
                .findFirst().orElseThrow();
        Class<?> composerType = section.getParameterTypes()[0];
        Method consume = Arrays.stream(composerType.getMethods())
                .filter(m -> m.getReturnType() == Object.class && m.getParameterCount() == 1 && m.getParameterTypes()[0].isInstance(local))
                .findFirst().orElse(null);
        Function inSidebar;
        if (consume != null) {
            // Reads the section arguments from a composer, or null outside Library's sidebar.
            inSidebar = args -> consume.invoke(args[0], local);
        } else {
            Method staticConsume = null;
            for (MethodData candidate : dex.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                    .modifiers(Modifier.STATIC).returnType(Object.class).paramCount(2)))) {
                Method m = candidate.getMethodInstance(loader);
                Class<?>[] p = m.getParameterTypes();
                if (p[0].isInstance(local) && composerType.isAssignableFrom(p[1])) {
                    if (staticConsume != null) throw new IllegalStateException("Ambiguous CompositionLocal consume");
                    staticConsume = m;
                }
            }
            if (staticConsume == null) throw new IllegalStateException("Missing CompositionLocal consume");
            Method readLocal = staticConsume;
            inSidebar = args -> readLocal.invoke(null, local, args[0]);
        }

        // Column arrangement / alignment used to left-justify labels.
        Method spacing = null;
        for (var invoked : labelBodyData.getInvokes()) {
            if (invoked.getName().startsWith("<")) continue;
            Method m = invoked.getMethodInstance(loader);
            if (m.getParameterCount() == 2 && m.getParameterTypes()[1] == float.class
                    && m.getParameterTypes()[0].isInterface() && !m.getReturnType().isInterface()) {
                if (spacing != null) throw new IllegalStateException("Ambiguous label spacing");
                spacing = m;
            }
        }
        if (spacing == null) throw new IllegalStateException("Missing label spacing");
        Object top = staticNamed(spacing.getDeclaringClass(), "Arrangement#Top");
        Object center = staticNamed(spacing.getDeclaringClass(), "Arrangement#Center");
        Object left = null;
        for (var used : labelBodyData.getUsingFields()) {
            Field field = used.getField().getFieldInstance(loader);
            if (!Modifier.isStatic(field.getModifiers()) || field.getType() != spacing.getParameterTypes()[0]) continue;
            for (Field alignment : field.getDeclaringClass().getFields()) {
                if (Modifier.isStatic(alignment.getModifiers()) && alignment.getType() == field.getType()
                        && String.valueOf(alignment.get(null)).contains("bias=-1.0")) left = alignment.get(null);
            }
        }
        if (left == null) throw new IllegalStateException("Missing start alignment");
        Object startAlignment = left;

        boolean fromTop = settings.getBoolean("top_sidebar", true);

        // wrapContentHeight(alignment, modifier, unbounded): measure the whole expanded sidebar.
        // A bounded Column spends its height on the first rows and squeezes Search / Sort last.
        Method wrapHeight = Arrays.stream(width.getDeclaringClass().getDeclaredMethods())
                .filter(m -> Modifier.isStatic(m.getModifiers()) && m.getReturnType() == modifier
                        && m.getParameterCount() == 3 && m.getParameterTypes()[0].isInterface()
                        && m.getParameterTypes()[1] == modifier && m.getParameterTypes()[2] == boolean.class)
                .reduce((a, b) -> { throw new IllegalStateException("Ambiguous wrap height"); })
                .orElseThrow(() -> new IllegalStateException("Missing wrap height"));
        Object verticalAlignment = null;
        for (var used : labelBodyData.getUsingFields()) {
            Class<?> owner = used.getField().getFieldInstance(loader).getDeclaringClass();
            for (Field field : owner.getFields()) {
                if (Modifier.isStatic(field.getModifiers()) && field.getType() == wrapHeight.getParameterTypes()[0]
                        && String.valueOf(field.get(null)).contains(fromTop ? "bias=-1.0" : "bias=0.0")) {
                    verticalAlignment = field.get(null);
                }
            }
        }
        if (verticalAlignment == null) throw new IllegalStateException("Missing sidebar vertical alignment");
        Object sidebarAlignment = verticalAlignment;

        // --- Hooks ---

        // Remember the section arguments for the sidebar body, and provide them as a local.
        final boolean[] initialTabApplied = {false};
        module.hook(section).intercept(chain -> {
            libraryMenuAnchors.add(chain.getArg(4));
            Object state = chain.getArg(2);
            Object onNavigate = chain.getArg(6);
            if (context() != null && state != null && onNavigate != null) {
                Enum<?> current = (Enum<?>) selected.get(state);
                String mode = settings.getString("default_tab", "DEFAULT");
                SharedPreferences navState = context().getSharedPreferences("navigator_mods_state", Context.MODE_PRIVATE);
                if (!initialTabApplied[0]) {
                    initialTabApplied[0] = true;
                    String desired = "REMEMBER".equals(mode) ? navState.getString("last_tab", null) : mode;
                    if (desired != null && !"DEFAULT".equals(desired) && (current == null || !desired.equals(current.name()))) {
                        for (Object item : (List<?>) tabs.get(state)) {
                            Enum<?> tab = (Enum<?>) tabField.get(item);
                            if (desired.equals(tab.name())) {
                                navigate.invoke(onNavigate, tab);
                                break;
                            }
                        }
                    }
                } else if ("REMEMBER".equals(mode) && current != null) {
                    navState.edit().putString("last_tab", current.name()).apply();
                }
            }
            return withThreadLocal(sideNavigation, chain.getArgs().toArray(), chain::proceed);
        });
        for (Constructor<?> constructor : sidebarBody.getDeclaringClass().getDeclaredConstructors()) {
            module.hook(constructor).intercept(chain -> {
                Object result = chain.proceed();
                if (sideNavigation.get() != null) sidebarContent.put(chain.getThisObject(), sideNavigation.get());
                return result;
            });
        }
        var renderSidebar = module.getInvoker(sidebarBody).setType(io.github.libxposed.api.XposedInterface.Invoker.Type.ORIGIN);
        module.hook(sidebarBody).intercept(chain -> {
            Object[] navigation = sidebarContent.get(chain.getThisObject());
            if (navigation == null) return chain.proceed();
            Object body = chain.getThisObject();
            Object callback = function(provider.getParameterTypes()[2], call -> renderSidebar.invoke(body, call));
            return provider.invoke(null, chain.getArg(0), provide.invoke(local, (Object) navigation), callback, 0);
        });

        // Replace the spatial sidebar's rows with one labelled button per visible tab, then the
        // stock Search / tab picker / Sort / Store rows with Sort last.
        module.hook(spatialSidebar).intercept(chain -> {
            Object[] navigation = (Object[]) inSidebar.invoke(new Object[]{chain.getArg(0)});
            if (navigation == null) return chain.proceed();
            Object state = navigation[2];
            Object onNavigate = navigation[6];
            Object composer = chain.getArg(0);
            List<Object> buttons = new ArrayList<>();
            for (Object item : (List<?>) tabs.get(state)) {
                Enum<?> tab = (Enum<?>) tabField.get(item);
                if (tab.name().equals("STORE") || !tabShown(tab)) continue;
                String label = context().getString((int) (title.getParameterCount() == 0
                        ? title.invoke(tab) : title.invoke(tab, context())));
                Object click = function(labelButton.getParameterTypes()[7], ignored -> navigate.invoke(onNavigate, tab));
                Object buttonContent = function(spatialButton.getParameterTypes()[3], call -> {
                    labelButton.invoke(null, call[1], call[2], buttonWidth, null,
                            tab == selected.get(state) ? selectedStyle : normalStyle,
                            icon.get(tab), label, click, 0, 16, true);
                    return null;
                });
                buttons.add(spatialButton.invoke(null, composer, null, label, buttonContent,
                        0, 8, tabVisible.getBoolean(item), false, false));
            }
            List<?> stock = new ArrayList<>((List<?>) chain.getArg(2));
            // Native order is Search, tab picker, Sort, Store. Keep the conditional Sort row last.
            if (stock.size() == 4) Collections.swap(stock, 2, 3);
            for (Object button : stock) {
                // Keep only controls that render; Sort's optional animation is unnecessary here.
                if (!button.toString().startsWith("SideNavKondoButtonConfig(shouldRender=true,")) continue;
                buttons.add(configConstructor.newInstance(interaction.get(button), anchor.get(button), content.get(button), true, false));
            }
            Object items = listAs(spatialSidebar.getParameterTypes()[2], buttons);
            Object render = function(sidebarContainer.getParameterTypes()[2], call -> {
                sidebarContents.invoke(null, call[0], items, 0);
                return null;
            });
            // Keep the native controls on Library's input surface, not a separate raised hit plane.
            // The drop rides on the modifier, not on a hook: the container recomposes on its own
            // and would otherwise snap back to the top the moment it did.
            Object sidebarModifier = fromTop
                    ? rowOffset.invoke(null, chain.getArg(1), 0f, ROW_DROP) : chain.getArg(1);
            sidebarModifier = wrapHeight.invoke(null, sidebarAlignment, sidebarModifier, true);
            return sidebarContainer.invoke(null, composer, sidebarModifier, render, items, 0, 0, chain.getArg(4));
        });

        // Visible labels replace hover tooltips.
        module.hook(spatialButton).intercept(chain -> {
            if (inSidebar.invoke(new Object[]{chain.getArg(0)}) == null) return chain.proceed();
            Object[] args = chain.getArgs().toArray();
            args[7] = true;
            args[5] = (int) args[5] & ~4;
            return chain.proceed(args);
        });
        // Sort's menu opens above its button.
        module.hook(popup).intercept(chain -> {
            if (!libraryMenuAnchors.contains(chain.getArg(4))) return chain.proceed();
            Object[] args = chain.getArgs().toArray();
            args[7] = above;
            return chain.proceed(args);
        });
        // Rows stack from the top so Sort coming and going does not move everything, then drop
        // by a fixed amount, because the top of a taller row set is far above where the native
        // one is centred. Turning this off leaves the sidebar's own centred arrangement.
        if (fromTop) {
            for (var invoked : containerData.getInvokes()) {
                if (invoked.getName().startsWith("<")) continue;
                Method m = invoked.getMethodInstance(loader);
                Class<?>[] p = m.getParameterTypes();
                if (p.length != 4 || p[1] != section.getParameterTypes()[0] || !p[0].isInstance(top) || p[3] != int.class) continue;
                module.hook(m).intercept(chain -> {
                    if (chain.getArg(0) != center || inSidebar.invoke(new Object[]{chain.getArg(1)}) == null) return chain.proceed();
                    Object[] args = chain.getArgs().toArray();
                    args[0] = top;
                    return chain.proceed(args);
                });
            }
        }
        // Left-justify label buttons inside the sidebar.
        for (Method m : List.of(labelButton, labelBody)) {
            module.hook(m).intercept(chain -> inSidebar.invoke(new Object[]{chain.getArg(1)}) == null ? chain.proceed()
                    : withThreadLocal(labelSidebarButton, true, chain::proceed));
        }
        module.hook(spacing).intercept(chain -> Boolean.TRUE.equals(labelSidebarButton.get())
                ? chain.proceed(new Object[]{startAlignment, chain.getArg(1)}) : chain.proceed());
        // Stock icon buttons (Search, Sort, Store) become labelled buttons of the same width.
        module.hook(iconButton).intercept(chain -> {
            if (inSidebar.invoke(new Object[]{chain.getArg(1)}) == null) return chain.proceed();
            int defaults = (int) chain.getArg(10);
            boolean enabled = (defaults & 128) != 0 || (boolean) chain.getArg(11);
            // Keep Sort's popup anchor inside the shared button width.
            Object original = (defaults & 8) != 0 ? emptyModifier : chain.getArg(2);
            Object geometry = chainModifier.invoke(buttonWidth, original);
            return labelButton.invoke(null, chain.getArg(0), chain.getArg(1), geometry,
                    null, chain.getArg(4), chain.getArg(5), chain.getArg(6), chain.getArg(7), 0, 16, enabled);
        });
        module.hook(sideButtons).intercept(chain -> {
            if (inSidebar.invoke(new Object[]{chain.getArg(0)}) == null) return chain.proceed();
            Object[] args = chain.getArgs().toArray();
            args[14] = false; // Expanded tabs replace the tab picker, not Search or Sort.
            args[4] = null; // Use Store's original icon, with its text, instead of the image-only control.
            if (!tabShown("STORE")) args[13] = false;
            args[12] = (int) args[12] & ~(16 | 32 | 256);
            return chain.proceed(args);
        });

        // Widen the sidebar column from 56 to 196 for Library's own layout. The sidebar lambda is
        // remembered because a popup can restart this layout without recomposing Library's parent.
        module.hook(libraryContent).intercept(chain -> withThreadLocal(libraryRendering, true, chain::proceed));
        module.hook(layout).intercept(chain -> {
            Object sidebar = chain.getArg(4);
            if (Boolean.TRUE.equals(libraryRendering.get())) librarySidebars.add(sidebar);
            if (!librarySidebars.contains(sidebar)) return chain.proceed();
            return withThreadLocal(widenSidebar, true, chain::proceed);
        });
        // The page indicator and the loading shimmer's trailing spacer are the only other 56 dp
        // widths Library asks for, and both belong to the content column. The arm cannot rely on
        // the sidebar column's own width coming first: Compose skips the sidenav layout's body
        // whenever its arguments are unchanged and recomposes the invalidated children inside that
        // same skipped call, which is what a late icon or catalogue name does to the grid seconds
        // after the panel opens. The layout's width then never runs and the arm lands on one of
        // theirs, taking 140 dp from the grid for as long as that column is not recomposed again.
        for (String marker : List.of("com.oculus.navigator.common.ui.page.grid.PageIndicatorColumn (",
                "com.oculus.navigator.common.ui.page.navigatorshimmer.KondoShimmerGridContent (")) {
            // Optional: a build that draws its page indicator inside the grid has neither, and
            // then nothing but the sidebar column asks for 56 dp in the first place.
            for (MethodData column : dex.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                    .usingStrings(Collections.singletonList(marker), StringMatchType.StartsWith, false)))) {
                module.hook(column.getMethodInstance(loader))
                        .intercept(chain -> withThreadLocal(widenSidebar, false, chain::proceed));
            }
        }
        module.hook(width).intercept(chain -> {
            if (!Boolean.TRUE.equals(widenSidebar.get())
                    || (float) chain.getArg(1) != COLLAPSED_WIDTH) return chain.proceed();
            return chain.proceed(new Object[]{chain.getArg(0), LABELLED_WIDTH});
        });
    }

    // -------------------------------------------------------------- Bottom bar

    private void bottomBar(DexKitBridge dex) throws Exception {
        Method bar = method(dex, "com.oculus.navigator.systembar.ui.KondoSystemBar (");
        Class<?>[] barTypes = bar.getParameterTypes();
        int listIdx = -1;
        for (int i = 0; i < barTypes.length; i++) {
            if (List.class.isAssignableFrom(barTypes[i])) {
                listIdx = i;
                break;
            }
        }
        if (listIdx < 0 || listIdx + 6 >= barTypes.length) {
            throw new IllegalStateException("Missing KondoSystemBar list parameter");
        }
        final int suppliedArg = listIdx;

        module.hook(bar).intercept(chain -> {
            List<?> supplied = (List<?>) chain.getArg(suppliedArg);
            Map<String, Object> byName = new java.util.HashMap<>();
            for (Object item : supplied) byName.put(((Enum<?>) item).name(), item);
            if (!supplied.isEmpty()) {
                for (Object item : ((Enum<?>) supplied.get(0)).getDeclaringClass().getEnumConstants()) {
                    if (((Enum<?>) item).name().equals("DIVIDER")) {
                        byName.putIfAbsent("DIVIDER", item);
                        break;
                    }
                }
            }
            List<String> order = Hidden.buttonOrder(settings.getString(Hidden.BUTTON_ORDER_KEY, null));
            List<Object> visible = new ArrayList<>(order.size());
            for (String name : order) {
                Object item = Hidden.isDivider(name) ? byName.get("DIVIDER") : byName.get(name);
                if (item != null && buttonShown(name)) visible.add(item);
            }
            for (Object item : supplied) {
                if (!Hidden.BUTTONS.contains(((Enum<?>) item).name())) visible.add(item);
            }

            Object[] args = chain.getArgs().toArray();
            args[suppliedArg] = listAs(bar.getParameterTypes()[suppliedArg], visible);
            // Store and Browser are the two non-tab items with explicit availability gates.
            args[suppliedArg + 5] = buttonShown("STORE");
            args[suppliedArg + 6] = buttonShown("BROWSER");
            // The three change masks, so the bar compares the substituted list itself. Argument
            // suppliedArg + 4 is the default mask and has to survive: the modifier it stands in for arrives null.
            args[suppliedArg + 1] = 0;
            args[suppliedArg + 2] = 0;
            args[suppliedArg + 3] = 0;
            return chain.proceed(args);
        });
    }

    private boolean buttonShown(String button) {
        return settings.getBoolean(Hidden.buttonKey(button), Hidden.buttonShown(button));
    }

    // ------------------------------------------------------ Status & Wayfinder

    private void statusIndicators(DexKitBridge dex) throws Exception {
        Map<String, String> markers = Map.of(
                "TIME", "com.oculus.navigator.systembar.ui.systemindicators.KondoTimeText (",
                "WIFI", "com.oculus.navigator.systembar.ui.systemindicators.KondoWifiIndicator (",
                "BATTERY", "com.oculus.navigator.systembar.ui.systemindicators.BatteryIndicator (",
                "PRIVACY", "com.oculus.navigator.systembar.ui.privacyindicator.KondoPrivacyIndicatorView ("
        );
        for (var entry : markers.entrySet()) {
            String key = Hidden.statusKey(entry.getKey());
            if (settings.getBoolean(key, true)) continue;
            Method indicator = find(dex, entry.getValue()).getMethodInstance(loader);
            module.hook(indicator).intercept(chain -> null);
        }
    }

    private void batteryPercentage(DexKitBridge dex) throws Exception {
        if (!settings.getBoolean("battery_percentage", false)) return;
        Method labeled = find(dex,
                "com.oculus.navigator.common.ui.components.batteryicon.NavigatorBatteryIconLabeled (")
                .getMethodInstance(loader);
        module.hook(labeled).intercept(chain -> {
            Object[] args = chain.getArgs().toArray();
            if (args.length >= 6 && args[2] == null && args[3] instanceof Float level) {
                args[2] = Math.round(level * 100f) + "%";
                args[5] = 0;
            }
            return chain.proceed(args);
        });
    }

    private void wayfinderMenu(DexKitBridge dex) throws Exception {
        Class<?> wayfinderEnum = null;
        for (var cls : dex.findClass(FindClass.create().matcher(ClassMatcher.create()
                .usingStrings("TRAVEL_MR_OR_VR_HOME", "REPORT_ABUSE", "QUIT", "LEAVE")))) {
            Class<?> c = cls.getInstance(loader);
            if (c.isEnum()) {
                wayfinderEnum = c;
                break;
            }
        }
        if (wayfinderEnum == null) throw new IllegalStateException("Missing Wayfinder enum");
        final Class<?> wayfinderType = wayfinderEnum;
        MethodData menuData = find(dex, "com.oculus.navigator.systembar.ui.wayfinder.KondoWayfinderMenu (");
        Method listRenderer = null;
        for (var invoked : menuData.getInvokes()) {
            if (!invoked.isConstructor()) continue;
            for (var lambdaMethod : invoked.getDeclaredClass().getMethods()) {
                for (var call : lambdaMethod.getInvokes()) {
                    if (call.isConstructor() || call.getName().startsWith("<")) continue;
                    Method m = call.getMethodInstance(loader);
                    if (m.getParameterCount() == 3 && m.getReturnType() == void.class
                            && List.class.isAssignableFrom(m.getParameterTypes()[0])) {
                        listRenderer = m;
                        break;
                    }
                }
                if (listRenderer != null) break;
            }
            if (listRenderer != null) break;
        }
        if (listRenderer == null) throw new IllegalStateException("Missing Wayfinder menu renderer");
        final Field[] typeField = {null};
        module.hook(listRenderer).intercept(chain -> {
            List<?> original = (List<?>) chain.getArg(0);
            if (original == null || original.isEmpty()) return chain.proceed();
            if (typeField[0] == null) {
                typeField[0] = QuestNavigatorMods.onlyField(original.get(0).getClass(), wayfinderType);
            }
            List<String> order = Hidden.wayfinderOrder(settings.getString(Hidden.WAYFINDER_ORDER_KEY, null));
            List<Object> filtered = new ArrayList<>(original.size());
            for (Object item : original) {
                String name = ((Enum<?>) typeField[0].get(item)).name();
                if (settings.getBoolean(Hidden.wayfinderKey(name), true)) filtered.add(item);
            }
            filtered.sort((left, right) -> {
                try {
                    return Integer.compare(
                            order.indexOf(((Enum<?>) typeField[0].get(left)).name()),
                            order.indexOf(((Enum<?>) typeField[0].get(right)).name()));
                } catch (IllegalAccessException e) {
                    return 0;
                }
            });
            Object[] args = chain.getArgs().toArray();
            args[0] = Collections.unmodifiableList(filtered);
            return chain.proceed(args);
        });
    }

    private void featureGates(DexKitBridge dex) throws Exception {
        boolean hideBanner = settings.getBoolean("hide_horizon_plus_banner", false);
        String collectionBar = settings.getString("collection_system_bar", "DEFAULT");
        if (!hideBanner && "DEFAULT".equals(collectionBar)) return;

        MethodData sysApps = find(dex, "oc_library:is_systemapp_calculator_enabled", 1);
        Method gateReader = null;
        for (var invoked : sysApps.getInvokes()) {
            if (invoked.getName().startsWith("<")) continue;
            Method m = invoked.getMethodInstance(loader);
            if (!Modifier.isStatic(m.getModifiers()) && m.getReturnType() == boolean.class
                    && Arrays.equals(m.getParameterTypes(), new Class<?>[]{String.class})) {
                gateReader = m;
                break;
            }
        }
        if (gateReader == null) throw new IllegalStateException("Missing feature gate reader");
        module.hook(gateReader).intercept(chain -> {
            String gate = (String) chain.getArg(0);
            if (hideBanner && "oc_navigator:platform_subscription_nonsubscriber_banner_cta".equals(gate)) {
                return false;
            }
            if (!"DEFAULT".equals(collectionBar)
                    && "oc_navigator:is_hide_system_bar_in_collection_view_enabled".equals(gate)) {
                return "HIDE".equals(collectionBar);
            }
            return chain.proceed();
        });
    }

    // ------------------------------------------------------------- Hiding apps

    /** Library refuses these tile types a Hide, and every one of them is an installed app. */
    private static final Set<String> APPS_IN_DISGUISE = Set.of("SYSTEM_APP", "SHORTCUT", "UNKNOWN_SOURCE");

    /**
     * Library hides apps already. It refuses on two counts: a blocklist holding {@code
     * com.oculus.store}, and a tile type check that admits only ordinary packages and links, which
     * leaves out every system app. The blocklist is emptied, and a tile of a type that is an app all
     * the same is presented as an ordinary package for as long as Library is asking about it.
     *
     * <p>The type has to be swapped wherever Library asks about a tile and one of its actions, not
     * only where it decides which actions there are: the label and the icon are chosen by switching
     * on the tile's own type, and the branch a system app lands in has no answer for Hide — which is
     * a menu entry with no text on it.
     */
    private void unlockHiding(DexKitBridge dex) throws Exception {
        boolean hideAny = settings.getBoolean("hide_any_app", true);
        boolean oneClick = settings.getBoolean("one_click_hide", false);
        if (!hideAny && !oneClick) return;
        Class<?> provider = dex.findClass(FindClass.create().matcher(ClassMatcher.create()
                .usingStrings("com.oculus.store", "HIDE", "UNHIDE", "DISABLE_HIDE_CONFIRMATION")))
                .single().getInstance(loader);
        Class<?> actionClass = null;
        Object disableHideConfirm = null;
        for (Field field : provider.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) continue;
            field.setAccessible(true);
            if (Set.class.isAssignableFrom(field.getType())) {
                if (hideAny && ((Set<?>) field.get(null)).contains("com.oculus.store")) field.set(null, Set.of());
            } else {
                actionClass = field.getType();
                Object val = field.get(null);
                if (val != null && String.valueOf(val).contains("DISABLE_HIDE_CONFIRMATION")) {
                    disableHideConfirm = val;
                }
            }
        }
        if (actionClass == null) throw new IllegalStateException("Missing the tile action type");

        Method actions = Arrays.stream(provider.getDeclaredMethods())
                .filter(m -> !m.isSynthetic() && m.getParameterCount() == 1
                        && Set.class.isAssignableFrom(m.getReturnType()))
                .findFirst().orElseThrow(() -> new IllegalStateException("No tile action lookup"));
        Class<?> itemClass = actions.getParameterTypes()[0];
        Field found = null;
        for (Field field : itemClass.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || !field.getType().isEnum()) continue;
            if (found != null) throw new IllegalStateException("Ambiguous tile type");
            field.setAccessible(true);
            found = field;
        }
        if (found == null) throw new IllegalStateException("Missing tile type");
        Field type = found;
        Object asPackage = enumNamed(type.getType(), "PACKAGE_INFO");
        final Object skipConfirmAction = disableHideConfirm;

        module.hook(actions).intercept(chain -> {
            Object result = hideAny
                    ? asOrdinaryApp(chain.getArg(0), type, asPackage, chain::proceed)
                    : chain.proceed();
            if (oneClick && skipConfirmAction != null && result instanceof Set<?> set && !set.isEmpty()) {
                boolean hasHide = set.stream().anyMatch(a -> {
                    String s = String.valueOf(a);
                    return s.contains("HIDE") && !s.contains("UNHIDE");
                });
                if (hasHide && !set.contains(skipConfirmAction)) {
                    var copy = new HashSet<Object>(set);
                    copy.add(skipConfirmAction);
                    return Collections.unmodifiableSet(copy);
                }
            }
            return result;
        });
        if (hideAny) {
            for (MethodData asked : dex.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                    .paramTypes(actionClass, itemClass)))) {
                if (asked.getName().startsWith("<")) continue;
                Method lookup = asked.getMethodInstance(loader);
                if (Modifier.isAbstract(lookup.getModifiers())) continue;
                module.hook(lookup).intercept(chain ->
                        asOrdinaryApp(chain.getArg(1), type, asPackage, chain::proceed));
            }
        }
    }

    private static Object asOrdinaryApp(Object item, Field type, Object asPackage, Body body) throws Throwable {
        Object was = type.get(item);
        if (!(was instanceof Enum<?> named) || !APPS_IN_DISGUISE.contains(named.name())) return body.run();
        type.set(item, asPackage);
        try {
            return body.run();
        } finally {
            type.set(item, was);
        }
    }

    // -------------------------------------------------------------- Pin to top

    private SharedPreferences pins() {
        return context().getSharedPreferences("navigator_mods_pins", Context.MODE_PRIVATE);
    }

    private volatile Field navigationItemId;

    private String itemId(Object nav) throws ReflectiveOperationException {
        Field field = navigationItemId;
        if (field == null) {
            String text = nav.toString();
            String prefix = "NavigationItem(itemId=";
            int start = text.indexOf(prefix);
            if (start < 0) throw new IllegalStateException("Unexpected NavigationItem string: " + text);
            int end = text.indexOf(", ", start + prefix.length());
            String value = end > 0 ? text.substring(start + prefix.length(), end) : text.substring(start + prefix.length());
            for (Field candidate : nav.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(candidate.getModifiers()) || candidate.getType() != String.class) continue;
                candidate.setAccessible(true);
                if (value.equals(candidate.get(nav))) {
                    navigationItemId = field = candidate;
                    break;
                }
            }
            if (field == null) throw new IllegalStateException("Missing navigation item ID for " + value);
        }
        return (String) field.get(nav);
    }

    private void pinning(DexKitBridge dex) throws Exception {
        // Off by default: Library ships its own pin to top.
        if (!settings.getBoolean("pinning", false)) return;
        Class<?> navigationItem = find(dex, "NavigationItem(itemId=", 0).getMethodInstance(loader).getDeclaringClass();
        Class<?> libraryItem = find(dex, "LibraryNavItem(navigationItem=", 0).getMethodInstance(loader).getDeclaringClass();
        Field navigation = QuestNavigatorMods.onlyField(libraryItem, navigationItem);
        Class<?> content = find(dex, "NavItemsContent(items=", 0).getMethodInstance(loader).getDeclaringClass();
        Field items = Arrays.stream(content.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers()) && List.class.isAssignableFrom(f.getType()))
                .map(NavigatorLayout::accessible).findFirst().orElseThrow();
        Constructor<?> contentConstructor = content.getDeclaredConstructor(items.getType());

        // A native snapshot state invalidates the grid when a pin changes, without restarting Library.
        Class<?> mutableState = loader.loadClass("androidx.compose.runtime.MutableState");
        Parcelable.Creator<?> creator = (Parcelable.Creator<?>) loader
                .loadClass("androidx.compose.runtime.ParcelableSnapshotMutableState").getField("CREATOR").get(null);
        Object revision;
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeValue(0);
            parcel.writeInt(1); // Structural equality policy in the native Parcelable contract.
            parcel.setDataPosition(0);
            revision = creator.createFromParcel(parcel);
        } finally {
            parcel.recycle();
        }
        Method read = mutableState.getMethod("getValue");
        Method write = Arrays.stream(mutableState.getMethods())
                .filter(m -> !Modifier.isStatic(m.getModifiers()) && m.getReturnType() == void.class
                        && Arrays.equals(m.getParameterTypes(), new Class<?>[]{Object.class}))
                .findFirst().orElseThrow();

        // Reorder full content before paging and drag/drop derive their positions. Keep the input
        // untouched so unpinning restores the selected native sort, including manual ordering.
        Map<Object, Object> unsortedContent = Collections.synchronizedMap(new WeakHashMap<>());
        for (String marker : List.of("ReorderableNavItemGridKondo", "NavItemGridKondo")) {
            Method grid = dex.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                    .usingStrings(Collections.singletonList("com.oculus.navigator.library.ui.common.grid." + marker + " ("),
                            StringMatchType.StartsWith, false))).single().getMethodInstance(loader);
            Class<?>[] types = grid.getParameterTypes();
            int contentIndex = -1;
            List<Integer> changedFlags = new ArrayList<>();
            for (int i = 0; i < types.length; i++) {
                if (types[i].isInterface() && types[i].isAssignableFrom(content)) contentIndex = i;
                if (types[i] == int.class) changedFlags.add(i);
            }
            if (contentIndex < 0 || changedFlags.size() < 2) throw new IllegalStateException("Missing grid content arguments");
            int contentArgument = contentIndex;
            changedFlags.remove(changedFlags.size() - 1); // Keep the default-argument mask.
            module.hook(grid).intercept(chain -> {
                read.invoke(revision);
                Object[] args = chain.getArgs().toArray();
                // Cleared on every call, including the loading grid that carries no items. The
                // flags decide how many parameters Compose compares itself, and each comparison
                // spends a slot of the group, so clearing them for some calls and not others
                // shifts every remembered value after it and strands the grid on its last frame.
                for (int index : changedFlags) args[index] = 0;
                Object original = chain.getArg(contentArgument);
                if (content.isInstance(original) && context() != null) {
                    // A Compose restart can pass our previous result back as this method's argument.
                    original = unsortedContent.getOrDefault(original, original);
                    Set<String> pinned = pins().getStringSet("items", Set.of());
                    List<?> source = (List<?>) items.get(original);
                    List<Object> first = new ArrayList<>();
                    List<Object> rest = new ArrayList<>();
                    for (Object item : source) {
                        (pinned.contains(itemId(navigation.get(item))) ? first : rest).add(item);
                    }
                    first.addAll(rest);
                    args[contentArgument] = original;
                    if (!first.equals(source)) {
                        Object reordered = contentConstructor.newInstance(listAs(items.getType(), first));
                        unsortedContent.put(reordered, original);
                        args[contentArgument] = reordered;
                    }
                }
                return chain.proceed(args);
            });
        }
        // The Navigator tile menu, which is not the one Meta's own PIN entry belongs to: that
        // one is Global Search's, and its gate is off whenever library customization is on. This
        // menu asks a function for the item's actions and reports a click through another, and
        // both arrive as arguments, so the entry and its click are added by wrapping them.
        Method menu = method(dex, "com.oculus.navigator.library.ui.common.grid.tile.contextmenu."
                + "NavLibraryTileContextMenu (", 8);
        Class<?>[] types = menu.getParameterTypes();
        int itemArgument = -1, actionsArgument = -1, clickArgument = -1;
        for (int i = 0; i < types.length; i++) {
            if (types[i] == libraryItem) itemArgument = i;
            if (!types[i].isInterface()) continue;
            Method single = single(types[i]);
            if (single == null) continue;
            if (single.getParameterCount() == 1) actionsArgument = i;
            if (single.getParameterCount() == 5) clickArgument = i;
        }
        if (itemArgument < 0 || actionsArgument < 0 || clickArgument < 0) {
            throw new IllegalStateException("Missing tile menu arguments");
        }
        Class<?> actionsType = types[actionsArgument];
        Class<?> clickType = types[clickArgument];
        Method askActions = single(actionsType);
        Method reportClick = single(clickType);
        int item = itemArgument, actions = actionsArgument, click = clickArgument;

        module.hook(menu).intercept(chain -> {
            Object tile = chain.getArg(item);
            if (tile == null || context() == null) return chain.proceed();
            String key = itemId(navigation.get(tile));
            if (key == null) return chain.proceed();
            Object askOriginal = chain.getArg(actions);
            Object clickOriginal = chain.getArg(click);
            // One instance per composition, compared by identity when the click comes back, so
            // nothing of Library's own is ever mistaken for it.
            Object[] entry = new Object[1];
            Object[] args = chain.getArgs().toArray();
            args[actions] = function(actionsType, in -> {
                Object result = askActions.invoke(askOriginal, in[0]);
                if (!(result instanceof List<?> original) || original.isEmpty()) return result;
                Object added = pinEntry(original.get(0), pins().getStringSet("items", Set.of()).contains(key));
                if (added == null) return result;
                entry[0] = actionOf(added);
                var all = new ArrayList<Object>(original);
                all.add(added);
                return listAs(List.class, all);
            });
            args[click] = function(clickType, in -> {
                if (entry[0] != null && in[1] == entry[0]) {
                    Set<String> next = new HashSet<>(pins().getStringSet("items", Set.of()));
                    if (!next.remove(key)) next.add(key);
                    pins().edit().putStringSet("items", next).apply();
                    write.invoke(revision, (int) read.invoke(revision) + 1);
                    return null;
                }
                return reportClick.invoke(clickOriginal, in[0], in[1], in[2], in[3], in[4]);
            });
            return chain.proceed(args);
        });
    }

    /** The single abstract method of a function interface, or null if it is not one. */
    private static Method single(Class<?> type) {
        Method found = null;
        for (Method method : type.getDeclaredMethods()) {
            if (method.isSynthetic() || method.isDefault() || Modifier.isStatic(method.getModifiers())) continue;
            if (found != null) return null;
            found = method;
        }
        return found;
    }

    private Field entryAction;
    private Constructor<?> entryConstructor;
    private Constructor<?> actionConstructor;
    private Object orderCategory;

    /** The action an entry carries, which is what a click reports back. */
    private Object actionOf(Object entry) throws ReflectiveOperationException {
        return entryAction.get(entry);
    }

    /**
     * An entry shaped like the ones already in the list. The action is named PIN or UNPIN because
     * that is what the menu switches on to choose the pin icon, and what it looks up for the row's
     * description; both names take the same icon. Nothing removes them — only UPDATE is lifted out
     * as a primary — and the action never reaches Library's own pin, which is a separate bar the
     * Navigator does not draw: the click wrapper matches this instance by identity and answers it.
     */
    private Object pinEntry(Object sample, boolean pinned) {
        try {
            if (entryConstructor == null) {
                entryConstructor = Arrays.stream(sample.getClass().getDeclaredConstructors())
                        .filter(c -> c.getParameterCount() == 3).findFirst().orElseThrow();
                Class<?> actionType = Arrays.stream(entryConstructor.getParameterTypes())
                        .filter(t -> !t.isPrimitive() && t != String.class).skip(1).findFirst()
                        .orElseThrow();
                for (Field field : sample.getClass().getDeclaredFields()) {
                    if (field.getType() == actionType) entryAction = accessible(field);
                }
                actionConstructor = Arrays.stream(actionType.getDeclaredConstructors())
                        .filter(c -> c.getParameterCount() == 8).findFirst().orElseThrow();
                actionConstructor.setAccessible(true);
                orderCategory = enumNamed(actionConstructor.getParameterTypes()[0], "ITEM_ORDER");
            }
            Object action = actionConstructor.newInstance(orderCategory, null,
                    pinned ? "UNPIN" : "PIN", Collections.emptyList(), false, true, false, false);
            Object[] made = new Object[3];
            Class<?>[] shape = entryConstructor.getParameterTypes();
            for (int i = 0; i < shape.length; i++) {
                if (shape[i] == String.class) made[i] = pinned ? "Unpin from top" : "Pin to top";
                else if (shape[i].isInstance(action)) made[i] = action;
                else made[i] = fieldOfType(sample, shape[i]);
            }
            return entryConstructor.newInstance(made);
        } catch (Throwable error) {
            module.say(Log.WARN, TAG, "Could not build the pin entry", error);
            return null;
        }
    }

    private static Object fieldOfType(Object owner, Class<?> type) throws ReflectiveOperationException {
        for (Field field : owner.getClass().getDeclaredFields()) {
            if (field.getType() == type) return accessible(field).get(owner);
        }
        return null;
    }

    // ----------------------------------------------------------------- Helpers

    private static String shortName(Object value) {
        if (value == null) return "null";
        String name = value.getClass().getName();
        return name.substring(name.lastIndexOf('.') + 1) + (value instanceof Enum<?> e ? ":" + e.name() : "");
    }

    private interface Function { Object invoke(Object[] args) throws Throwable; }
    private interface Body { Object run() throws Throwable; }

    private static <T> Object withThreadLocal(ThreadLocal<T> slot, T value, Body body) throws Throwable {
        T previous = slot.get();
        slot.set(value);
        try {
            return body.run();
        } finally {
            if (previous == null) slot.remove(); else slot.set(previous);
        }
    }

    /**
     * Compose's own marker carries a source line that moves with every Compose release, so only the
     * prefix is matched. Two overloads share it; the one taking a single provided value is wanted,
     * the other takes an array.
     */
    private Method compositionLocalProvider(DexKitBridge dex) throws NoSuchMethodException {
        for (MethodData candidate : dex.findMethod(FindMethod.create().matcher(MethodMatcher.create().paramCount(4)
                .usingStrings(Collections.singletonList("androidx.compose.runtime.CompositionLocalProvider (CompositionLocal.kt:"),
                        StringMatchType.StartsWith, false)))) {
            Method method = candidate.getMethodInstance(loader);
            if (Arrays.stream(method.getParameterTypes()).noneMatch(Class::isArray)) return method;
        }
        throw new IllegalStateException("Missing CompositionLocalProvider");
    }

    private MethodData find(DexKitBridge dex, String marker) {
        return dex.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                .usingStrings(Collections.singletonList(marker), StringMatchType.StartsWith, false))).single();
    }

    private MethodData find(DexKitBridge dex, String marker, int parameters) {
        return dex.findMethod(FindMethod.create().matcher(MethodMatcher.create().paramCount(parameters)
                .usingStrings(Collections.singletonList(marker), StringMatchType.StartsWith, false))).single();
    }

    private Method method(DexKitBridge dex, String marker) throws NoSuchMethodException {
        return find(dex, marker).getMethodInstance(loader);
    }

    private Method method(DexKitBridge dex, String marker, int parameters) throws NoSuchMethodException {
        return find(dex, marker, parameters).getMethodInstance(loader);
    }

    private static Field accessible(Field field) {
        field.setAccessible(true);
        return field;
    }

    private static Object enumNamed(Class<?> type, String name) {
        return Arrays.stream(type.getEnumConstants()).filter(v -> ((Enum<?>) v).name().equals(name)).findFirst().orElseThrow();
    }

    private static Field optionalStaticField(Class<?> owner, Class<?> type) {
        Field found = null;
        for (Field field : owner.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || field.getType() != type) continue;
            if (found != null) throw new IllegalStateException("Ambiguous static " + type);
            field.setAccessible(true);
            found = field;
        }
        return found;
    }

    private static Object staticNamed(Class<?> owner, String toString) throws IllegalAccessException {
        for (Field field : owner.getFields()) {
            if (Modifier.isStatic(field.getModifiers()) && toString.equals(String.valueOf(field.get(null)))) return field.get(null);
        }
        throw new IllegalStateException("Missing " + toString);
    }

    private static Field floatConstant(Class<?> owner, float value) throws IllegalAccessException {
        Field result = null;
        for (Field field : owner.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || field.getType() != float.class) continue;
            field.setAccessible(true);
            if (field.getFloat(null) != value) continue;
            if (result != null) throw new IllegalStateException("Ambiguous grid constant " + value);
            result = field;
        }
        if (result == null) throw new IllegalStateException("Grid constant " + value + " changed");
        return result;
    }

    private Object listAs(Class<?> type, List<?> values) {
        List<?> list = Collections.unmodifiableList(values);
        return Proxy.newProxyInstance(loader, new Class<?>[]{type}, (proxy, m, args) -> m.invoke(list, args));
    }

    private Object function(Class<?> type, Function body) {
        return Proxy.newProxyInstance(loader, new Class<?>[]{type}, (proxy, m, args) -> {
            if (m.getDeclaringClass() == Object.class) {
                return switch (m.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> "QuestNavigatorMods callback";
                };
            }
            return body.invoke(args);
        });
    }
}
