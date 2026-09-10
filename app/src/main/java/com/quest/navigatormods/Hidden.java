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
    static final List<String> TABS = List.of("ALL", "APPS", "STORE", "HORIZON_PLUS", "WORLDS",
            "DOWNLOADS", "HIDDEN", "UNKNOWN_SOURCES", "PCVR", "PROTOTYPES", "FOR_WORK", "FOR_SCHOOL",
            "EMPLOYEE_ONLY");

    /** Bottom-bar buttons, without the two that are spacing rather than buttons. */
    static final List<String> BUTTONS = List.of("ME", "STORE", "BROWSER", "NOTIFICATIONS",
            "PEOPLE", "SEARCH", "LIBRARY", "QUICK_CONTROLS", "PERSONAL_DISPLAY", "DIVIDER",
            "WAYFINDER");
    static final String BUTTON_ORDER_KEY = "bottom_bar_order";

    /** Sidebar tabs Library keeps to itself and must be added rather than merely unhidden. */
    static final Set<String> TABS_SECRET = Set.of("APPS", "EMPLOYEE_ONLY");
    static final Set<String> BUTTONS_SECRET = Set.of("STORE", "BROWSER", "SEARCH");

    /** Where each switch starts, secret or not. Everything not named here starts on. */
    private static final Set<String> TABS_OFF = Set.of("APPS", "STORE", "HORIZON_PLUS", "WORLDS");
    private static final Set<String> BUTTONS_OFF = Set.of(
            "ME", "PEOPLE", "STORE", "BROWSER", "SEARCH", "DIVIDER");
    private static final Map<String, String> NAMES = Map.of(
            "HORIZON_PLUS", "Horizon+", "PCVR", "PC VR");

    private Hidden() {}

    static String tabKey(String tab) {
        return "show_tab_" + tab;
    }

    static String buttonKey(String button) {
        return "show_button_" + button;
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
                if (BUTTONS.contains(name) && !order.contains(name)) order.add(name);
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
