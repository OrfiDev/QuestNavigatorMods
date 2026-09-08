package com.quest.navigatormods;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the sidebar and the bottom bar are able to show, and which of it starts hidden.
 *
 * <p>The module reads the live enums and only needs the defaults; the settings screen needs the
 * names too, and the two have to agree on both, so they come from here. Library shows whichever of
 * these its own build defines: a name it does not have is simply a setting that never applies.
 */
final class Hidden {
    /** Sidebar tabs. WORLDS is gone from the latest firmware and kept for the older one. */
    static final List<String> TABS = List.of("ALL", "APPS", "STORE", "HORIZON_PLUS", "WORLDS",
            "DOWNLOADS", "HIDDEN", "UNKNOWN_SOURCES", "PCVR", "PROTOTYPES", "FOR_WORK", "FOR_SCHOOL",
            "EMPLOYEE_ONLY");

    /** Bottom-bar buttons, without the two that are spacing rather than buttons. */
    static final List<String> BUTTONS = List.of("ME", "PEOPLE", "WAYFINDER", "LIBRARY", "STORE",
            "BROWSER", "SEARCH", "QUICK_CONTROLS", "NOTIFICATIONS", "PERSONAL_DISPLAY");

    private static final Set<String> TABS_HIDDEN = Set.of("STORE", "HORIZON_PLUS", "WORLDS");
    private static final Set<String> BUTTONS_HIDDEN = Set.of("ME", "PEOPLE");
    private static final Map<String, String> NAMES = Map.of(
            "HORIZON_PLUS", "Horizon+", "PCVR", "PC VR", "WAYFINDER", "Loft", "ME", "User");

    private Hidden() {}

    static String tabKey(String tab) {
        return "hide_tab_" + tab;
    }

    static String buttonKey(String button) {
        return "hide_button_" + button;
    }

    static boolean tabHidden(String tab) {
        return TABS_HIDDEN.contains(tab);
    }

    static boolean buttonHidden(String button) {
        return BUTTONS_HIDDEN.contains(button);
    }

    /** The name as it reads to a person: {@code UNKNOWN_SOURCES} is "Unknown sources". */
    static String label(String name) {
        String known = NAMES.get(name);
        if (known != null) return known;
        String words = name.replace('_', ' ').toLowerCase();
        return Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }
}
