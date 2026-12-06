package com.quest.navigatormods;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the sidebar and the bottom bar are able to show, and which of it starts switched on.
 *
 * <p>The module reads the live enums and only needs the defaults; the settings screen needs the
 * names too, and the two have to agree on both, so they come from here. Library shows whichever of
 * these its own build defines: a name it does not have is simply a setting that never applies.
 */
final class Hidden {
    /**
     * Sidebar tabs. WORLDS is gone from the latest firmware and kept for the older one. PC VR,
     * Prototypes, For work and For school are switches that can only hide: whether they appear at
     * all is Library's own call — the first two once they hold something, the other two on a work
     * or school headset — and forcing one on elsewhere gives a tab with nothing behind it.
     */
    static final List<String> TABS = List.of("ALL", "STORE", "HORIZON_PLUS", "WORLDS",
            "DOWNLOADS", "HIDDEN", "UNKNOWN_SOURCES", "PCVR", "PROTOTYPES", "FOR_WORK", "FOR_SCHOOL",
            "EMPLOYEE_ONLY");

    /**
     * Bottom-bar buttons, without the two that are spacing rather than buttons. Search is not one of
     * them: Library offers it only in the search-first bar its own firmware flag selects, and every
     * other bar leaves it out of the destinations it will navigate to. Forcing it on there starts a
     * second task of Library's own app, which VR Shell places as a panel of its own that outlives
     * Library and can only be cleared by restarting the headset.
     */
    static final List<String> BUTTONS = List.of("ME", "STORE", "BROWSER", "NOTIFICATIONS",
            "PEOPLE", "LIBRARY", "QUICK_CONTROLS", "PERSONAL_DISPLAY", "DIVIDER", "WAYFINDER");
    static final String BUTTON_ORDER_KEY = "bottom_bar_order";

    static final List<String> WAYFINDER_ITEMS = List.of(
            "TRAVEL_MR_OR_VR_HOME", "REPORT_ABUSE", "LEAVE", "QUIT");
    static final String WAYFINDER_ORDER_KEY = "wayfinder_order";

    static final List<String> STATUS_INDICATORS = List.of(
            "TIME", "WIFI", "BATTERY", "PRIVACY");

    /**
     * Sidebar tabs Library keeps to itself and must be added rather than merely unhidden. The bottom
     * bar needs no such list: Store and Browser are its own parameters, and the rest it decides from
     * the destinations it will navigate to, which is not ours to add to.
     */
    static final Set<String> TABS_SECRET = Set.of("EMPLOYEE_ONLY");

    /** Where each switch starts, secret or not. Everything not named here starts on. */
    private static final Set<String> TABS_OFF = Set.of("STORE", "HORIZON_PLUS", "WORLDS");
    private static final Set<String> BUTTONS_OFF = Set.of(
            "ME", "PEOPLE", "STORE", "BROWSER", "DIVIDER");
    private static final Map<String, String> NAMES = Map.of(
            "HORIZON_PLUS", "Horizon+",
            "PCVR", "PC VR",
            "TRAVEL_MR_OR_VR_HOME", "Travel / MR / VR Home",
            "WIFI", "Wi-Fi");

    private Hidden() {}

    static String tabKey(String tab) {
        return "show_tab_" + tab;
    }

    static String buttonKey(String button) {
        return "show_button_" + button;
    }

    static String wayfinderKey(String item) {
        return "show_wayfinder_" + item;
    }

    static String statusKey(String item) {
        return "show_status_" + item;
    }

    static List<String> wayfinderOrder(String saved) {
        var order = new java.util.ArrayList<String>();
        if (saved != null) {
            for (String name : saved.split(",")) {
                if (WAYFINDER_ITEMS.contains(name) && !order.contains(name)) order.add(name);
            }
        }
        for (String name : WAYFINDER_ITEMS) if (!order.contains(name)) order.add(name);
        return order;
    }

    static boolean isDivider(String name) {
        return "DIVIDER".equals(name) || isExtraDivider(name);
    }

    static boolean isExtraDivider(String name) {
        return name.startsWith("DIVIDER_") && name.length() > "DIVIDER_".length();
    }

    static boolean isButton(String name) {
        return BUTTONS.contains(name) || isExtraDivider(name);
    }

    /** On shows it and off hides it, so these are the positions a switch starts in. */
    static boolean tabShown(String tab) {
        return !TABS_OFF.contains(tab);
    }

    static boolean buttonShown(String button) {
        return !BUTTONS_OFF.contains(button);
    }

    static List<String> buttonOrder(String saved) {
        var order = new java.util.ArrayList<String>();
        if (saved != null) {
            for (String name : saved.split(",")) {
                if (isButton(name) && !order.contains(name)) order.add(name);
            }
        }
        if (!order.isEmpty() && !order.contains("DIVIDER")) {
            int wayfinder = order.indexOf("WAYFINDER");
            order.add(wayfinder < 0 ? order.size() : wayfinder, "DIVIDER");
        }
        for (String name : BUTTONS) if (!order.contains(name)) order.add(name);
        return order;
    }

    /** The name as it reads to a person: {@code UNKNOWN_SOURCES} is "Unknown sources". */
    static String label(String name) {
        String known = NAMES.get(name);
        if (known != null) return known;
        String words = name.replace('_', ' ').toLowerCase();
        return Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }
}
