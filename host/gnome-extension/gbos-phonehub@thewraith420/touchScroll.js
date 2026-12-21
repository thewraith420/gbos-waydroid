// Finger scrolling for the Phone Hub's scroll views (the menu and its apps grid, the dialer's contacts, the widget picker).
//
// St.ScrollView scrolls with a wheel or a touchpad, never with a finger. The apps grid is made of buttons, and a finger on
// one gives that button the grab, so only the button sees the finger move (TESTED 2026-12-19 in a headless shell: the
// scroll view saw the touch begin and nothing after it, and lifting the finger counted the swipe as a tap). So every actor
// a finger can start on reports here: the tiles and the scroll views themselves (for the gaps between tiles).
//
// A quick vertical swipe scrolls: the innermost view first, then what it cannot take goes to the view around it (the
// apps grid, then the whole menu). The tile it started on is released without a click. A finger held still for longer
// than HOLD_MS before it moves is left alone: that is the drag that pins an app, as in GNOME's own app grid.
import Clutter from 'gi://Clutter';
import St from 'gi://St';

const T = Clutter.EventType;

// The tiles' DND timeoutThreshold. DND compares the same event times against it, so a swipe that scrolls here is one
// that DND has already declined to drag.
export const HOLD_MS = 200;

const FLING_MS = 500;                 // momentum after a flick, eased out
const FLING_MIN = 0.3;                // px/ms below which lifting the finger just stops
const SAMPLE_MS = 100;                // finger speed is measured over this last stretch
const STALE_MS = 1000;                // a scrolling finger silent this long is taken to have lifted unseen

function adjustmentOf(view) {
    return view.vadjustment ?? view.get_vscroll_bar?.()?.get_adjustment() ?? null;
}

// the scroll views around actor (actor included), innermost first, that have something to scroll
function scrollViewsAround(actor) {
    const out = [];
    for (let a = actor; a; a = a.get_parent()) {
        if (a instanceof St.ScrollView) {
            const adj = adjustmentOf(a);
            if (adj && adj.upper - adj.page_size > 0.5)
                out.push(adj);
        }
    }
    return out;
}

// The press under a finger that turned into a scroll must not become a tap: release the tile's button and any click
// action (GNOME's menu items) without a click. They still get the lift afterwards, which is what resets them: keeping
// it from a menu item left its click action waiting, and its next tap did nothing (TESTED).
function releasePressesAround(actor) {
    for (let a = actor; a; a = a.get_parent()) {
        if (a instanceof St.Button)
            a.fake_release();
        for (const action of a.get_actions?.() ?? []) {
            if (action instanceof Clutter.ClickAction) {
                action.release?.();                   // GNOME 48's ClickAction
                action.cancel?.();                    // a gesture-based one
            }
        }
    }
}

export class TouchScroller {
    constructor() {
        this._g = null;             // the finger being followed
        this._lastKey = '';
        this._lastResult = Clutter.EVENT_PROPAGATE;
    }

    track(actor) {
        actor.connect('captured-event', (_a, ev) => this._onEvent(ev));
    }

    _onEvent(ev) {
        const t = ev.type();
        if (t !== T.TOUCH_BEGIN && t !== T.TOUCH_UPDATE && t !== T.TOUCH_END && t !== T.TOUCH_CANCEL)
            return Clutter.EVENT_PROPAGATE;
        const [x, y] = ev.get_coords();
        // An event wrapper is new on every call, so compare the sequence's slot (as keyboard.js does), not the object.
        const slot = ev.get_event_sequence()?.get_slot() ?? -1;
        // With no grab, one event passes both the scroll view and the tile under the finger: handle it once.
        const key = `${t}:${slot}:${ev.get_time()}:${x}:${y}`;
        if (key === this._lastKey)
            return this._lastResult;
        this._lastKey = key;
        this._lastResult = this._handle(ev, t, slot, x, y);
        return this._lastResult;
    }

    _handle(ev, t, slot, x, y) {
        const g = this._g;
        if (t === T.TOUCH_BEGIN) {
            // A second finger while one is scrolling is not ours. Anything else replaces what was followed: a lift this
            // code never saw (a tap that closed the menu, a drag that ended on its own grab) must not leave every later
            // finger ignored (TESTED: after one pin drag, no swipe scrolled again).
            if (g && g.state === 'panning' && ev.get_time() - g.last < STALE_MS)
                return Clutter.EVENT_PROPAGATE;
            const from = global.stage.get_event_actor(ev);
            const adjs = from ? scrollViewsAround(from) : [];
            for (const adj of adjs)
                adj.remove_transition('value');          // a finger on the list stops its fling, as on a phone
            this._g = {slot, from, adjs, x0: x, y0: y, t0: ev.get_time(), last: ev.get_time(), state: 'pending', samples: []};
            return Clutter.EVENT_PROPAGATE;
        }
        if (!g || g.slot !== slot)
            return Clutter.EVENT_PROPAGATE;
        g.last = ev.get_time();

        if (t === T.TOUCH_UPDATE) {
            if (g.state === 'pending') {
                // DND's own test, with its threshold: the same event decides for both
                const scale = St.ThemeContext.get_for_stage(global.stage).scale_factor;
                const threshold = St.Settings.get().drag_threshold * scale;
                const dx = x - g.x0, dy = y - g.y0;
                if (Math.abs(dx) <= threshold && Math.abs(dy) <= threshold)
                    return Clutter.EVENT_PROPAGATE;
                if (ev.get_time() - g.t0 > HOLD_MS || Math.abs(dx) > Math.abs(dy) || !g.adjs.length) {
                    this._g = null;                      // a held tile being dragged, or a sideways move: not ours
                    return Clutter.EVENT_PROPAGATE;
                }
                g.state = 'panning';
                g.yStart = y;
                g.starts = g.adjs.map(a => a.value);
                releasePressesAround(g.from);            // no click on the tile or item the swipe started on
                this._sample(ev, y);
                // Let this one move through: the tile's DND sees it come sooner than its timeout and lets go.
                return Clutter.EVENT_PROPAGATE;
            }
            if (g.state === 'panning') {
                this._pan(g, y);
                this._sample(ev, y);
                return Clutter.EVENT_STOP;
            }
            return Clutter.EVENT_PROPAGATE;
        }

        // TOUCH_END / TOUCH_CANCEL: passed on either way (see releasePressesAround)
        this._g = null;
        if (g.state === 'panning' && t === T.TOUCH_END)
            this._fling(g);
        return Clutter.EVENT_PROPAGATE;
    }

    _sample(ev, y) {
        const s = this._g?.samples;
        if (!s)
            return;
        const now = ev.get_time();
        s.push([now, y]);
        while (s.length > 2 && now - s[0][0] > SAMPLE_MS)
            s.shift();
    }

    // finger moved from yStart to y: the innermost view takes what it can, the rest goes outward
    _pan(g, y) {
        let rest = g.yStart - y;
        g.adjs.forEach((adj, i) => {
            const want = g.starts[i] + rest;
            const got = Math.max(adj.lower, Math.min(adj.upper - adj.page_size, want));
            adj.value = got;
            rest = want - got;
        });
    }

    _fling(g) {
        const s = g.samples;
        if (s.length < 2)
            return;
        const [t0, y0] = s[0], [t1, y1] = s[s.length - 1];
        if (t1 <= t0)
            return;
        const v = (y1 - y0) / (t1 - t0);              // px/ms, positive = finger moving down
        if (Math.abs(v) < FLING_MIN)
            return;
        // ease-out-quad starts at twice its average speed: travel v * FLING_MS / 2 to leave at the finger's speed
        const travel = -v * FLING_MS / 2;
        const adj = g.adjs.find(a => travel > 0 ? a.value < a.upper - a.page_size - 0.5 : a.value > a.lower + 0.5);
        if (!adj)
            return;
        const target = Math.max(adj.lower, Math.min(adj.upper - adj.page_size, adj.value + travel));
        if (typeof adj.ease === 'function')
            adj.ease(target, {duration: FLING_MS, mode: Clutter.AnimationMode.EASE_OUT_QUAD});
        else
            adj.value = target;
    }
}
