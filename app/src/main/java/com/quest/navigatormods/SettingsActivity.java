package com.quest.navigatormods;

import androidx.appcompat.app.AppCompatActivity;
import android.content.SharedPreferences;
import android.content.ClipData;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.View;
import com.google.android.material.button.MaterialButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import com.google.android.material.slider.Slider;
import com.google.android.material.materialswitch.MaterialSwitch;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

public final class SettingsActivity extends AppCompatActivity {
    private static final int ACCENT = 0xffa9c7ff;
    private static WeakReference<SettingsActivity> visible = new WeakReference<>(null);
    private static XposedService service;
    private static boolean listening;
    private SharedPreferences preferences;
    private LinearLayout content;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        visible = new WeakReference<>(this);
        if (!listening) {
            listening = true;
            XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                @Override
                public void onServiceBind(XposedService bound) {
                    android.util.Log.i(QuestNavigatorMods.TAG, "XposedService bound: " + bound);
                    service = bound;
                    refresh();
                }

                @Override
                public void onServiceDied(XposedService dead) {
                    android.util.Log.w(QuestNavigatorMods.TAG, "XposedService died: " + dead);
                    if (service == dead) service = null;
                    refresh();
                }

                private void refresh() {
                    SettingsActivity activity = visible.get();
                    if (activity != null) activity.runOnUiThread(activity::showSettings);
                }
            });
        }
        showSettings();
    }

    private void showSettings() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xff14171d);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(32), dp(28), dp(32), dp(28));
        scroll.addView(content);
        setContentView(scroll);
        text("Quest Navigator", 28, Color.WHITE);

        try {
            preferences = service == null ? null : service.getRemotePreferences("settings");
        } catch (RuntimeException error) {
            android.util.Log.e(QuestNavigatorMods.TAG, "getRemotePreferences failed", error);
            preferences = null;
        }
        if (preferences == null) {
            section("Module not connected");
            text("Enable QuestNavigatorMods in your Xposed manager, select Quest Library and reopen this app.", 16, Color.WHITE);
            return;
        }

        restartButton();
        text("Settings save automatically. Restart Library to apply changes.", 15, 0xffb6bfce);
        section("App grid");
        toggle("Customize grid", "custom_grid", true);
        toggle("Aligned rows", "aligned", true);
        slider("Columns", "columns", 4, 8, 6, value -> value + " columns");
        slider("Rows", "rows", 2, 6, 4, value -> value + " rows");
        text("Tiles shrink to fit the rows on a page. Raise the columns to fill the width again.",
                14, 0xffb6bfce);
        slider("Page animation", "page_speed", 1, 4, 2, value -> value + "× speed");

        section("Navigation");
        toggle("Expanded left tabs", "sidebar", true);
        text("Search and Sort remain available.", 14, 0xffb6bfce);
        toggle("Sidebar rows from the top", "top_sidebar", true);
        text("On, the rows start from the top, dropped clear of it, and hold still when Sort comes "
                + "and goes. Off, Library centres them and they shift by half a row.", 14, 0xffb6bfce);
        toggle("Pin to top menu entry", "pinning", false);
        text("Off by default: Library already has its own pin to top.", 14, 0xffb6bfce);

        section("Show and hide");
        submenu("Sidebar tabs", () -> {
            text("Off hides the tab. Search and Sort always stay, and a tab this Library does not "
                    + "have, or has nothing to put in, is a switch that does nothing.", 14, 0xffb6bfce);
            for (String tab : Hidden.TABS) toggle(Hidden.label(tab), Hidden.tabKey(tab), Hidden.tabShown(tab));
        });
        submenu("Bottom bar", () -> {
            text("Use each switch to show or hide an item. Long-press and drag a row to reorder it.",
                    14, 0xffb6bfce);
            bottomBarEditor();
        });
        toggle("Allow hiding any app", "hide_any_app", true);
        text("Library will not offer Hide on Store, Chats or the other system apps. On, every tile's "
                + "menu offers it, and the Hidden section unhides them again.", 14, 0xffb6bfce);

        section("Sideloaded apps");
        toggle("Move launcher apps into the library", "promote_apps", true);
        toggle("High-resolution original icons", "high_res_icons", true);
        toggle("Store names and artwork", "store_metadata", true);
        text("Looks up names and store artwork for sideloaded apps in the community catalogue and "
                + "saves them. They appear the next time Library asks for the app.", 14, 0xffb6bfce);
        toggle("Prefer square cover art", "store_covers", true);
        text("On, tiles use the store's square art, as they do for store apps; off, they use the "
                + "store icon. The other one, then the app's own icon, fill in where it is "
                + "missing.", 14, 0xffb6bfce);
        clearArtworkButton();

        section("App safety");
        toggle("Hide “Restore App” warning", "hide_unofficial_dialog", true);
        text("Stops the app manager's warning that a store app has been sideloaded or modified. "
                + "It takes effect on the app's next launch; the first time needs a reboot.", 14, 0xffb6bfce);
    }

    /**
     * A collapsible group. The body draws into the panel rather than the page, so the toggle and
     * slider helpers work inside one unchanged.
     */
    private void submenu(String title, Runnable body) {
        TextView header = text("\u25b8  " + title, 16, Color.WHITE);
        header.setPadding(0, dp(12), 0, dp(12));
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(20), 0, 0, dp(10));
        panel.setVisibility(View.GONE);
        LinearLayout page = content;
        content = panel;
        body.run();
        content = page;
        content.addView(panel, new LinearLayout.LayoutParams(-1, -2));
        header.setOnClickListener(view -> {
            boolean open = panel.getVisibility() != View.VISIBLE;
            panel.setVisibility(open ? View.VISIBLE : View.GONE);
            header.setText((open ? "\u25be  " : "\u25b8  ") + title);
        });
    }

    private void clearArtworkButton() {
        MaterialButton clear = new MaterialButton(this);
        clear.setText("Clear saved artwork");
        clear.setAllCaps(false);
        clear.setOnClickListener(view -> {
            try {
                preferences.edit().putLong("clear_artwork_request", System.currentTimeMillis()).apply();
                Toast.makeText(this, "Saved artwork cleared. Reopen Library.", Toast.LENGTH_SHORT).show();
            } catch (RuntimeException error) {
                Toast.makeText(this, "Xposed connection lost. Reopen settings.", Toast.LENGTH_LONG).show();
            }
        });
        content.addView(clear, new LinearLayout.LayoutParams(-1, dp(64)));
    }

    private void restartButton() {
        MaterialButton restart = new MaterialButton(this);
        restart.setText("Kill launcher");
        restart.setAllCaps(false);
        restart.setOnClickListener(view -> {
            try {
                preferences.edit().putLong("restart_request", System.currentTimeMillis()).apply();
                Toast.makeText(this, "Kill request sent. Reopen Library.", Toast.LENGTH_SHORT).show();
            } catch (RuntimeException error) {
                Toast.makeText(this, "Xposed connection lost. Reopen settings.", Toast.LENGTH_LONG).show();
            }
        });
        content.addView(restart, new LinearLayout.LayoutParams(-1, dp(64)));
    }

    private void toggle(String title, String key, boolean defaultValue) {
        MaterialSwitch control = new MaterialSwitch(this);
        control.setText(title);
        control.setTextSize(16);
        control.setTextColor(Color.WHITE);
        control.setPadding(0, dp(8), 0, dp(8));
        control.setMinHeight(dp(52));
        control.setChecked(preferences.getBoolean(key, defaultValue));
        control.setOnCheckedChangeListener((button, checked) -> preferences.edit().putBoolean(key, checked).apply());
        content.addView(control, new LinearLayout.LayoutParams(-1, -2));
    }

    private void bottomBarEditor() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        content.addView(panel, new LinearLayout.LayoutParams(-1, -2));
        List<String> order = new ArrayList<>(Hidden.buttonOrder(
                preferences.getString(Hidden.BUTTON_ORDER_KEY, null)));
        drawBottomBarEditor(panel, order);
        panel.setOnDragListener((view, event) -> reorderDrag(panel, order, event));

        MaterialButton addDivider = new MaterialButton(this);
        addDivider.setText("Add divider");
        addDivider.setAllCaps(false);
        addDivider.setOnClickListener(view -> {
            int n = 2;
            while (order.contains("DIVIDER_" + n)) n++;
            String next = "DIVIDER_" + n;
            int wayfinder = order.indexOf("WAYFINDER");
            order.add(wayfinder < 0 ? order.size() : wayfinder, next);
            preferences.edit()
                    .putBoolean(Hidden.buttonKey(next), true)
                    .putString(Hidden.BUTTON_ORDER_KEY, String.join(",", order))
                    .apply();
            drawBottomBarEditor(panel, order);
        });
        content.addView(addDivider, new LinearLayout.LayoutParams(-1, dp(56)));
    }

    private void drawBottomBarEditor(LinearLayout panel, List<String> order) {
        panel.removeAllViews();
        for (String item : order) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setTag(item);
            MaterialSwitch control = new MaterialSwitch(this);
            control.setText(Hidden.label(item));
            control.setTextSize(16);
            control.setTextColor(Color.WHITE);
            control.setChecked(preferences.getBoolean(
                    Hidden.buttonKey(item), Hidden.buttonShown(item)));
            control.setOnCheckedChangeListener((button, checked) ->
                    preferences.edit().putBoolean(Hidden.buttonKey(item), checked).apply());
            row.addView(control, new LinearLayout.LayoutParams(0, dp(56), 1));
            if (Hidden.isExtraDivider(item)) {
                TextView remove = new TextView(this);
                remove.setText("✕");
                remove.setTextSize(20);
                remove.setTextColor(0xffb6bfce);
                remove.setGravity(Gravity.CENTER);
                remove.setOnClickListener(view -> {
                    order.remove(item);
                    preferences.edit()
                            .remove(Hidden.buttonKey(item))
                            .putString(Hidden.BUTTON_ORDER_KEY, String.join(",", order))
                            .apply();
                    drawBottomBarEditor(panel, order);
                });
                row.addView(remove, new LinearLayout.LayoutParams(dp(48), dp(56)));
            }
            TextView handle = new TextView(this);
            handle.setText("☰");
            handle.setTextSize(24);
            handle.setTextColor(0xffb6bfce);
            handle.setGravity(Gravity.CENTER);
            row.addView(handle, new LinearLayout.LayoutParams(dp(56), dp(56)));
            View.OnLongClickListener drag = view -> {
                row.startDragAndDrop(ClipData.newPlainText("bottom-bar-item", item),
                        new View.DragShadowBuilder(row), item, 0);
                return true;
            };
            row.setOnLongClickListener(drag);
            handle.setOnLongClickListener(drag);
            panel.addView(row, new LinearLayout.LayoutParams(-1, dp(56)));
        }
    }

    private boolean reorderDrag(LinearLayout panel, List<String> order, DragEvent event) {
        if (!(event.getLocalState() instanceof String item) || !order.contains(item)) return false;
        if (event.getAction() == DragEvent.ACTION_DRAG_LOCATION) {
            int from = order.indexOf(item);
            int to = panel.getChildCount() - 1;
            for (int i = 0; i < panel.getChildCount(); i++) {
                View child = panel.getChildAt(i);
                if (event.getY() < child.getTop() + child.getHeight() / 2f) {
                    to = i;
                    break;
                }
            }
            if (to != from) {
                View row = panel.getChildAt(from);
                panel.removeViewAt(from);
                panel.addView(row, to);
                order.remove(from);
                order.add(to, item);
                preferences.edit().putString(
                        Hidden.BUTTON_ORDER_KEY, String.join(",", order)).apply();
            }
        }
        return true;
    }

    private void slider(String title, String key, int minimum, int maximum, int defaultValue,
                        IntFunction<String> label) {
        int value = preferences.getInt(key, defaultValue);
        TextView caption = text(title + " · " + label.apply(value), 16, Color.WHITE);
        Slider slider = new Slider(this);
        slider.setValueFrom(minimum);
        slider.setValueTo(maximum);
        slider.setStepSize(1);
        slider.setValue(Math.max(minimum, Math.min(maximum, value)));
        slider.setContentDescription(title);
        slider.setLabelFormatter(number -> label.apply((int) number));
        slider.addOnChangeListener((bar, number, fromUser) -> {
            caption.setText(title + " · " + label.apply((int) number));
            if (fromUser) preferences.edit().putInt(key, (int) number).apply();
        });
        content.addView(slider, new LinearLayout.LayoutParams(-1, dp(56)));
    }

    private void section(String title) {
        TextView label = text(title, 14, ACCENT);
        label.setTypeface(null, Typeface.BOLD);
        label.setPadding(0, dp(22), 0, dp(6));
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setPadding(0, 0, 0, dp(8));
        content.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
