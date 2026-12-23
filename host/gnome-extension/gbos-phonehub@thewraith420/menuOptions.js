// What the Phone Hub menu shows: one switch per part of it. Shared by the menu (extension.js) and its settings window
// (prefs.js), so it imports nothing from the shell or from GTK.
//
// The choices live with the other settings in ~/.config/gbos (phonehub-menu.json), not in GSettings: a schema has to be
// compiled where the extension is installed, and an extension whose schema is missing does not start at all. Only the
// switches turned away from their default are written, so a later default still reaches everyone who never touched it.

import Gio from 'gi://Gio';
import GLib from 'gi://GLib';

// gbos: true = a GBOS item, left out on a GNOME Integration install (there is no GBOS there to open or put to sleep)
export const MENU_GROUPS = [
    {
        title: 'Top bar',
        items: [
            {id: 'panel-battery', title: 'Phone battery', subtitle: 'The phone\u2019s charge next to its icon',
                icon: 'battery-level-80-symbolic', default: false},
        ],
    },
    {
        title: 'Buttons',
        description: 'Under the phone\u2019s status',
        items: [
            {id: 'btn-desktop', title: 'Desktop', subtitle: 'The phone\u2019s Desktop in a window',
                icon: 'computer-symbolic', default: true},
            {id: 'btn-mirror', title: 'Mirror', subtitle: 'The phone\u2019s screen in a window',
                icon: 'phone-symbolic', default: true},
            {id: 'btn-call', title: 'Call', subtitle: 'The dialer', icon: 'call-start-symbolic', default: true},
        ],
    },
    {
        title: 'Battery',
        items: [
            {id: 'battery', title: 'Battery', subtitle: 'The phone\u2019s charge, in the menu',
                icon: 'battery-level-80-symbolic', default: true},
            {id: 'battery-devices', title: 'Bluetooth devices', subtitle: 'Watch, earbuds and others connected to the phone',
                icon: 'bluetooth-active-symbolic', default: true, needs: 'battery'},
        ],
    },
    {
        title: 'Switches',
        items: [
            {id: 'tile-pocket', title: 'Pocket mode', icon: 'view-conceal-symbolic', default: true},
            {id: 'tile-audio', title: 'Audio to laptop', icon: 'audio-speakers-symbolic', default: true},
            {id: 'tile-notifications', title: 'Notifications', subtitle: 'Hiding the switch leaves the setting as it is',
                icon: 'preferences-system-notifications-symbolic', default: true},
            {id: 'tile-dnd', title: 'Do Not Disturb sync', subtitle: 'Hiding the switch leaves the setting as it is',
                icon: 'notifications-disabled-symbolic', default: true},
        ],
    },
    {
        title: 'Phone apps',
        items: [
            {id: 'apps-search', title: 'Search', icon: 'edit-find-symbolic', default: true},
            {id: 'apps-recent', title: 'Recent', icon: 'document-open-recent-symbolic', default: true},
            {id: 'apps-pinned', title: 'Pinned', subtitle: 'Your pinned apps are kept while it is hidden',
                icon: 'view-pin-symbolic', default: true},
            {id: 'apps-all', title: 'All apps', subtitle: 'With the Sync button. A search still shows what it finds',
                icon: 'view-app-grid-symbolic', default: true},
        ],
    },
    {
        title: 'Bottom row',
        items: [
            {id: 'act-open-gbos', title: 'Open GBOS', icon: 'computer-symbolic', default: true, gbos: true},
            {id: 'act-close-ui', title: 'Close UI', icon: 'window-close-symbolic', default: true, gbos: true},
            {id: 'act-auto-sleep', title: 'Auto sleep', icon: 'weather-clear-night-symbolic', default: true, gbos: true},
            {id: 'act-shutdown', title: 'Shut down', icon: 'system-shutdown-symbolic', default: true, gbos: true},
            {id: 'act-ring', title: 'Ring phone', icon: 'audio-volume-high-symbolic', default: true},
            {id: 'act-send-files', title: 'Send files', subtitle: 'Quick Share to your phone or a device nearby',
                icon: 'document-send-symbolic', default: true},
            {id: 'act-add-widget', title: 'Add widget', icon: 'view-app-grid-symbolic', default: true},
        ],
    },
];

const DEFAULTS = Object.fromEntries(MENU_GROUPS.flatMap(g => g.items).map(i => [i.id, i.default]));

export function menuOptionsFile() {
    return Gio.File.new_for_path(GLib.build_filenamev([GLib.get_user_config_dir(), 'gbos', 'phonehub-menu.json']));
}

/** Every switch, {id: true|false}: the saved ones, the rest at their default. */
export function loadMenuOptions() {
    const out = {...DEFAULTS};
    try {
        const [, bytes] = menuOptionsFile().load_contents(null);
        const saved = JSON.parse(new TextDecoder().decode(bytes));
        for (const [id, on] of Object.entries(saved?.show ?? {})) {
            if (id in DEFAULTS && typeof on === 'boolean')
                out[id] = on;
        }
    } catch (_e) {
        // no file yet (all defaults), or unreadable
    }
    return out;
}

/** Saves `options` ({id: bool}); only the switches away from their default are written. */
export function saveMenuOptions(options) {
    const show = {};
    for (const [id, on] of Object.entries(options)) {
        if (id in DEFAULTS && on !== DEFAULTS[id])
            show[id] = on;
    }
    const file = menuOptionsFile();
    GLib.mkdir_with_parents(file.get_parent().get_path(), 0o700);
    // atomic (temporary file, then renamed over it), so the menu never reads half a file
    GLib.file_set_contents(file.get_path(), `${JSON.stringify({show}, null, 1)}\n`);
}

/** True on a GNOME Integration install (the phone link without GBOS): GB_INTEGRATION_ONLY in gbos.env. */
export function integrationOnly() {
    let val = GLib.getenv('GB_INTEGRATION_ONLY');
    if (val === null) {
        try {
            const path = GLib.getenv('GB_CONFIG') ||
                GLib.build_filenamev([GLib.get_user_config_dir(), 'gbos', 'gbos.env']);
            const [, bytes] = Gio.File.new_for_path(path).load_contents(null);
            val = new TextDecoder().decode(bytes).match(/^\s*GB_INTEGRATION_ONLY\s*=\s*["']?([^\s"'#]*)/m)?.[1] ?? '';
        } catch (_e) {
            val = '';
        }
    }
    return ['1', 'yes', 'true'].includes(val);
}
