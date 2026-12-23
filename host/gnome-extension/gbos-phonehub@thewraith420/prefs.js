// The Phone Hub settings window (the gear in Extensions, or the one in the menu): which parts the menu shows. Each switch
// is saved as it is flipped and the menu follows at once (it watches the file), with no logout.

import Adw from 'gi://Adw';
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import Gtk from 'gi://Gtk';

import {ExtensionPreferences} from 'resource:///org/gnome/Shell/Extensions/js/extensions/prefs.js';

import {MENU_GROUPS, loadMenuOptions, saveMenuOptions, integrationOnly} from './menuOptions.js';

export default class GbosPhoneHubPreferences extends ExtensionPreferences {
    fillPreferencesWindow(window) {
        window.set_default_size(560, 760);
        window.search_enabled = false;

        const options = loadMenuOptions();
        const noGbos = integrationOnly();
        const rows = new Map();         // id -> {row, item}
        let quiet = false;              // while Reset sets every switch: save once, at the end

        const save = () => {
            try {
                saveMenuOptions(options);
            } catch (e) {
                logError(e, 'gbos-phonehub prefs: could not save');
                window.add_toast(new Adw.Toast({title: 'Could not save the menu settings', timeout: 4}));
            }
        };
        // a switch that only means something while another is on (Bluetooth devices: the battery panel)
        const syncNeeds = () => {
            for (const {row, item} of rows.values()) {
                if (item.needs)
                    row.sensitive = options[item.needs];
            }
        };

        const page = new Adw.PreferencesPage({title: 'Menu', icon_name: 'view-list-symbolic'});
        const intro = new Adw.PreferencesGroup({
            description: 'Choose what the Phone Hub menu shows. Changes apply right away.',
        });
        page.add(intro);

        for (const group of MENU_GROUPS) {
            const items = group.items.filter(i => !(noGbos && i.gbos));
            if (!items.length)
                continue;
            const pg = new Adw.PreferencesGroup({title: group.title, description: group.description ?? null});
            for (const item of items) {
                const row = new Adw.SwitchRow({title: item.title, subtitle: item.subtitle ?? '', active: options[item.id]});
                row.add_prefix(new Gtk.Image({icon_name: item.icon}));
                row.connect('notify::active', () => {
                    options[item.id] = row.active;
                    syncNeeds();
                    if (!quiet)
                        save();
                });
                rows.set(item.id, {row, item});
                pg.add(row);
            }
            page.add(pg);
        }
        syncNeeds();

        const resetGroup = new Adw.PreferencesGroup();
        const resetRow = new Adw.ActionRow({
            title: 'Reset',
            subtitle: 'Show the menu as it first was',
        });
        const resetBtn = new Gtk.Button({label: 'Reset', valign: Gtk.Align.CENTER});
        resetBtn.connect('clicked', () => {
            quiet = true;
            for (const {row, item} of rows.values())
                row.active = item.default;
            quiet = false;
            save();
        });
        resetRow.add_suffix(resetBtn);
        resetRow.activatable_widget = resetBtn;
        resetGroup.add(resetRow);
        page.add(resetGroup);

        window.add(page);
        window.add(this._sharingPage(window));
    }

    // Quick Share (gb-quickshare.service): on unless ~/.config/gbos/quickshare-off exists; the service checks every few
    // seconds, so the switch needs no restart.
    _sharingPage(window) {
        const flag = Gio.File.new_for_path(GLib.build_filenamev([GLib.get_user_config_dir(), 'gbos', 'quickshare-off']));
        const page = new Adw.PreferencesPage({title: 'Sharing', icon_name: 'folder-download-symbolic'});
        const group = new Adw.PreferencesGroup({
            title: 'Quick Share',
            description: 'Android phones and Windows PCs on the same network can send files to this PC with Quick ' +
                'Share. Each transfer asks you first, with a code to compare; files go to Downloads. With the GBOS ' +
                'firewall, this PC is visible only on networks you trust. To send, use Send files in the menu, ' +
                'or Send with Quick Share in Files.',
        });
        const row = new Adw.SwitchRow({
            title: 'Receive with Quick Share',
            subtitle: "Show this PC in other devices' Quick Share list",
            active: !flag.query_exists(null),
        });
        row.add_prefix(new Gtk.Image({icon_name: 'folder-download-symbolic'}));
        row.connect('notify::active', () => {
            try {
                if (row.active) {
                    flag.delete(null);
                } else {
                    GLib.mkdir_with_parents(flag.get_parent().get_path(), 0o700);
                    GLib.file_set_contents(flag.get_path(), 'Quick Share receiving is off (Phone Hub settings).\n');
                }
            } catch (e) {
                if (!e.matches?.(Gio.IOErrorEnum, Gio.IOErrorEnum.NOT_FOUND)) {
                    logError(e, 'gbos-phonehub prefs: Quick Share switch');
                    window.add_toast(new Adw.Toast({title: 'Could not change the Quick Share setting', timeout: 4}));
                }
            }
        });
        group.add(row);
        page.add(group);
        return page;
    }
}
