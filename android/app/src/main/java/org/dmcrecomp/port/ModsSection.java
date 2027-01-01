package org.dmcrecomp.port;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.Uri;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

/** The "Mods" card in the launcher: import, switch on or off, and remove mods. */
final class ModsSection {

    interface Host {
        /** The validated game folder, or null when none is selected yet. */
        File getGameDir();
        void openModPicker();
        void onModsBusyChanged(boolean busy);
    }

    private interface ModAction {
        /** Returns a message to show, or null. */
        String run() throws IOException;
    }

    private final Activity        activity;
    private final Host            host;
    private final ExecutorService executor;
    private final ModManager      manager;
    private final ViewGroup       list;
    private final TextView        status;
    private final Button          addButton;

    ModsSection(Activity activity, ExecutorService executor, Host host) {
        this.activity  = activity;
        this.executor  = executor;
        this.host      = host;
        this.manager   = new ModManager(activity.getFilesDir());
        this.list      = activity.findViewById(R.id.modList);
        this.status    = activity.findViewById(R.id.txtModStatus);
        this.addButton = activity.findViewById(R.id.btnAddMod);
        addButton.setOnClickListener(v -> host.openModPicker());
    }

    /** Re-reads the installed mods and checks them against the selected game folder. */
    void refresh() {
        run(() -> null);
    }

    void importMods(List<Uri> uris) {
        run(() -> {
            List<String> messages = new ArrayList<>();
            for (Uri uri : uris) {
                String name = SaveDataManager.queryDisplayName(activity, uri);
                try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
                    if (in == null) throw new IOException("Could not open the file");
                    ModManager.Mod mod = manager.importZip(in, name);
                    messages.add(activity.getString(R.string.mod_added_fmt, mod.name, mod.paths.size()));
                } catch (IOException | SecurityException e) {
                    messages.add(name + ": " + e.getMessage());
                }
            }
            return String.join("\n", messages);
        });
    }

    /** Called right before the engine starts. */
    void applyForLaunch() throws IOException {
        manager.apply(host.getGameDir());
    }

    private void run(ModAction action) {
        if (executor.isShutdown()) return; /* the launcher is closing */
        addButton.setEnabled(false);
        host.onModsBusyChanged(true);
        final File gameDir = host.getGameDir();
        executor.execute(() -> {
            List<String> messages = new ArrayList<>();
            try {
                String message = action.run();
                if (message != null) messages.add(message);
                messages.addAll(manager.apply(gameDir));
            } catch (IOException e) {
                messages.add(activity.getString(R.string.mod_failed_fmt, e.getMessage()));
            }
            List<ModManager.Mod> mods = manager.list();
            activity.runOnUiThread(() -> {
                showMods(mods);
                status.setText(!messages.isEmpty() ? String.join("\n", messages)
                        : activity.getString(mods.isEmpty() ? R.string.mods_none : R.string.mods_ready));
                addButton.setEnabled(true);
                host.onModsBusyChanged(false);
            });
        });
    }

    private void showMods(List<ModManager.Mod> mods) {
        list.removeAllViews();
        for (ModManager.Mod mod : mods) {
            View row = LayoutInflater.from(activity).inflate(R.layout.item_mod, list, false);
            CheckBox enabled = row.findViewById(R.id.chkModEnabled);
            enabled.setText(activity.getString(R.string.mod_row_fmt, mod.name,
                    mod.paths.size(), SaveDataManager.formatBytes(mod.bytes)));
            enabled.setChecked(mod.enabled);
            enabled.setOnCheckedChangeListener((button, isChecked) -> run(() -> {
                manager.setEnabled(mod, isChecked);
                return null;
            }));
            row.findViewById(R.id.btnRemoveMod).setOnClickListener(v -> new AlertDialog.Builder(activity)
                    .setTitle(activity.getString(R.string.mod_remove_title_fmt, mod.name))
                    .setMessage(R.string.mod_remove_message)
                    .setNegativeButton(R.string.pause_btn_cancel, null)
                    .setPositiveButton(R.string.mod_remove, (dialog, which) -> run(() -> {
                        manager.remove(mod);
                        return null;
                    }))
                    .show());
            list.addView(row);
        }
    }
}
