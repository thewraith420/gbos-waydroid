package com.gbos.touch;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelUuid;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Battery of the Bluetooth devices connected to the phone (watch, earbuds, headphones...), for the Phone Hub battery
 * panel on the PCs. One line: "btdevices [{"name":..,"kind":..,"level":..,"charging":..,"left":..,"right":..,"case":..}]".
 *
 * Runs from the shell uid, which holds BLUETOOTH_CONNECT and BLUETOOTH_PRIVILEGED. Two app_process details: the
 * Bluetooth service wrapper is a mainline module that ActivityThread only registers in initializeMainlineModules()
 * (without it getDefaultAdapter() returns null), and getBatteryLevel / isConnected / getMetadata are hidden API.
 * Devices that report no battery at all (a car stereo, most speakers) are left out: the panel is about batteries.
 *
 * Not connected but nearby: earbuds with Fast Pair (Pixel Buds...) broadcast while their case is open, and Google Play
 * services on the phone reads the levels out of that broadcast (they are encrypted with the buds' key, which only it
 * holds) and stores them as the device's battery metadata. So a bonded device seen broadcasting in the last two minutes
 * is listed too, with "nearby": true and those stored levels. The watch is an opportunistic scan: it only receives what
 * the phone's own Fast Pair scanning already picks up, so it costs no extra radio time. The stack resolves the rotating
 * broadcast address to the bonded one, which is what tells these buds from anyone else's.
 *
 * With the case closed (Pixel Buds Pro 2 and newer firmware) the case keeps broadcasting its levels every 20-40 s, but
 * from an address that does not resolve to the bond; Play services still matches it to the buds by their account key
 * and keeps a battery list in its Fast Pair discovery service, with the time of the last broadcast. So while any Fast
 * Pair broadcast is about, that list is read (dumpsys, about 0.5 s, at most once a minute) and a bonded device with an
 * entry under two minutes old counts as nearby too. Its dump lists the address with only the last two bytes shown,
 * which is enough to pick the bonded device. If the dump format ever changes, only the closed-case case is lost.
 */
final class PhoneDevices {
    private PhoneDevices() {
    }

    // BluetoothDevice.METADATA_* keys (hidden constants, stable since Android 10)
    private static final int META_LEFT_BATTERY = 10, META_RIGHT_BATTERY = 11, META_CASE_BATTERY = 12;
    private static final int META_LEFT_CHARGING = 13, META_RIGHT_CHARGING = 14, META_CASE_CHARGING = 15;
    private static final int META_DEVICE_TYPE = 17, META_MAIN_BATTERY = 18, META_MAIN_CHARGING = 19;

    private static final ParcelUuid FAST_PAIR = ParcelUuid.fromString("0000FE2C-0000-1000-8000-00805F9B34FB");
    private static final long NEARBY_MS = 120_000;
    private static final long REWATCH_MS = 10 * 60_000;     // register again now and then: Bluetooth off/on drops it
    private static final long GMS_READ_MS = 60_000;

    private static boolean ready;
    private static Method isConnected, batteryLevel, metadata;

    private static final Map<String, Long> seen = new ConcurrentHashMap<>();  // bonded address -> last broadcast
    private static volatile long lastFastPairAd = -NEARBY_MS;   // any Fast Pair broadcast at all, ours or not
    private static long lastGmsRead = -GMS_READ_MS;
    // last two address bytes ("AB:CD") -> {time of last broadcast, left, left charging, right, ..., case, ...}
    private static volatile Map<String, long[]> gmsBattery = new HashMap<>();

    private static final String GMS_DISCOVERY = "com.google.android.gms/.nearby.discovery.service.DiscoveryService";
    private static final Pattern GMS_ENTRY = Pattern.compile("BatteryAdvertisement, mac=[0-9A-FX:]*([0-9A-F]{2}:[0-9A-F]{2}),"
            + ".*?timestamp:(\\d+).*?batteryValues: \\[0\\]\\((true|false), (-?\\d+)\\) \\[1\\]\\((true|false), (-?\\d+)\\)"
            + " \\[2\\]\\((true|false), (-?\\d+)\\)");
    private static volatile BluetoothLeScanner watching;
    private static long watchSince;
    private static ScanCallback watch;
    private static HandlerThread watchThread;

    private static synchronized boolean init() {
        if (ready) return true;
        try {
            VirtualScreen.systemContext();          // installs the current ActivityThread the adapter reads its identity from
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method im = at.getDeclaredMethod("initializeMainlineModules");
            im.setAccessible(true);
            im.invoke(null);                        // must run once only: the module initializers refuse a second call
        } catch (Throwable t) {
            System.err.println("gb-touch: bluetooth init: " + t);
        }
        try {
            isConnected = BluetoothDevice.class.getMethod("isConnected");
            batteryLevel = BluetoothDevice.class.getMethod("getBatteryLevel");
            metadata = BluetoothDevice.class.getMethod("getMetadata", int.class);
            ready = true;
        } catch (Throwable t) {
            System.err.println("gb-touch: bluetooth api: " + t);
        }
        return ready;
    }

    static synchronized String list() {
        JSONArray arr = new JSONArray();
        try {
            if (init()) {
                BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
                if (ad != null) watchNearby(ad);
                readGmsBatterySoon();
                Set<BluetoothDevice> bonded = ad != null && ad.isEnabled() ? ad.getBondedDevices() : null;
                if (bonded != null) {
                    for (BluetoothDevice d : bonded) {
                        JSONObject o = describe(d);
                        if (o != null) arr.put(o);
                    }
                }
            }
        } catch (Throwable t) {
            System.err.println("gb-touch: btdevices: " + t);
        }
        return "btdevices " + arr;
    }

    /** Keep the opportunistic Fast Pair watch registered (see the class comment). */
    private static void watchNearby(BluetoothAdapter ad) {
        long now = SystemClock.elapsedRealtime();
        BluetoothLeScanner cur = watching;
        if (!ad.isEnabled()) {
            watching = null;
            return;
        }
        if (cur != null && now - watchSince < REWATCH_MS) return;
        try {
            if (cur != null) cur.stopScan(watch);
            BluetoothLeScanner sc = ad.getBluetoothLeScanner();
            if (sc == null) return;
            if (watchThread == null) {
                watchThread = new HandlerThread("gb-bt-nearby");
                watchThread.start();
            }
            // results are posted to the scanner's handler, which is on the main looper; this process never runs that
            // loop (its main thread serves the control port), so they would never arrive: use our own thread instead
            Handler h = new Handler(watchThread.getLooper());
            for (Field f : BluetoothLeScanner.class.getDeclaredFields()) {
                if (f.getType() == Handler.class) {
                    f.setAccessible(true);
                    f.set(sc, h);
                }
            }
            if (watch == null) {
                watch = new ScanCallback() {
                    @Override
                    public void onScanResult(int type, ScanResult r) {
                        note(r);
                    }

                    @Override
                    public void onBatchScanResults(List<ScanResult> results) {
                        for (ScanResult r : results) note(r);
                    }

                    @Override
                    public void onScanFailed(int code) {
                        if (code != SCAN_FAILED_ALREADY_STARTED) {
                            System.err.println("gb-touch: nearby watch failed: " + code);
                            watching = null;
                        }
                    }
                };
            }
            ScanFilter f = new ScanFilter.Builder().setServiceData(FAST_PAIR, new byte[0]).build();
            ScanSettings st = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_OPPORTUNISTIC)
                    .setLegacy(false).setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED).build();
            sc.startScan(Collections.singletonList(f), st, watch);
            watching = sc;
            watchSince = now;
        } catch (Throwable t) {
            System.err.println("gb-touch: nearby watch: " + t);
        }
    }

    private static void note(ScanResult r) {
        BluetoothDevice d = r.getDevice();
        lastFastPairAd = SystemClock.elapsedRealtime();
        try {
            if (d != null && d.getBondState() == BluetoothDevice.BOND_BONDED)
                seen.put(d.getAddress(), SystemClock.elapsedRealtime());
        } catch (Throwable ignored) {
        }
    }

    /** Read Play services' Fast Pair battery list on the watch thread, while Fast Pair broadcasts are about. */
    private static void readGmsBatterySoon() {
        long now = SystemClock.elapsedRealtime();
        if (watchThread == null || now - lastFastPairAd >= NEARBY_MS || now - lastGmsRead < GMS_READ_MS) return;
        lastGmsRead = now;
        new Handler(watchThread.getLooper()).post(() -> {
            Map<String, long[]> m = new HashMap<>();
            Matcher x = GMS_ENTRY.matcher(PhoneExtras.exec("dumpsys", "activity", "service", GMS_DISCOVERY));
            while (x.find()) {
                try {
                    long[] v = new long[7];
                    v[0] = Long.parseLong(x.group(2));
                    for (int i = 0; i < 3; i++) {
                        v[1 + 2 * i] = Long.parseLong(x.group(4 + 2 * i));
                        v[2 + 2 * i] = "true".equals(x.group(3 + 2 * i)) ? 1 : 0;
                    }
                    long[] old = m.get(x.group(1));
                    if (old == null || old[0] < v[0]) m.put(x.group(1), v);
                } catch (NumberFormatException ignored) {
                }
            }
            gmsBattery = m;
        });
    }

    private static JSONObject describe(BluetoothDevice d) throws Exception {
        boolean connected = Boolean.TRUE.equals(isConnected.invoke(d));
        long now = SystemClock.elapsedRealtime();
        Long at = seen.get(d.getAddress());
        boolean caseOpen = !connected && at != null && now - at < NEARBY_MS;
        String addr = d.getAddress();
        long[] g = addr != null && addr.length() >= 5 ? gmsBattery.get(addr.substring(addr.length() - 5)) : null;
        if (g != null && now - g[0] >= NEARBY_MS) g = null;
        boolean nearby = !connected && (caseOpen || g != null);
        if (!connected && !nearby) return null;
        int main = intMeta(d, META_MAIN_BATTERY);
        if (main < 0 && connected) {
            Object lv = batteryLevel.invoke(d);     // -1 unknown, -100 Bluetooth off
            if (lv instanceof Integer && (Integer) lv >= 0) main = (Integer) lv;
        }
        int left = intMeta(d, META_LEFT_BATTERY), right = intMeta(d, META_RIGHT_BATTERY), box = intMeta(d, META_CASE_BATTERY);
        boolean leftChg = boolMeta(d, META_LEFT_CHARGING), rightChg = boolMeta(d, META_RIGHT_CHARGING);
        boolean boxChg = boolMeta(d, META_CASE_CHARGING);
        if (nearby && g != null) {                  // the levels of the broadcast just heard
            if (g[1] >= 0 && g[1] <= 100) { left = (int) g[1]; leftChg = g[2] == 1; }
            if (g[3] >= 0 && g[3] <= 100) { right = (int) g[3]; rightChg = g[4] == 1; }
            if (g[5] >= 0 && g[5] <= 100) { box = (int) g[5]; boxChg = g[6] == 1; }
        }
        if (main < 0 && left < 0 && right < 0 && box < 0) return null;
        JSONObject o = new JSONObject();
        String name = d.getAlias();
        o.put("name", name != null && !name.isEmpty() ? name : d.getName());
        o.put("kind", kind(d));
        if (nearby) o.put("nearby", true);
        if (caseOpen) o.put("caseOpen", true);
        if (main >= 0) o.put("level", main);
        o.put("charging", boolMeta(d, META_MAIN_CHARGING));
        if (left >= 0) { o.put("left", left); o.put("leftCharging", leftChg); }
        if (right >= 0) { o.put("right", right); o.put("rightCharging", rightChg); }
        if (box >= 0) { o.put("case", box); o.put("caseCharging", boxChg); }
        return o;
    }

    /** watch | earbuds | headset | speaker | car | keyboard | mouse | stylus | hearing | device */
    private static String kind(BluetoothDevice d) {
        String t = strMeta(d, META_DEVICE_TYPE);
        if (t != null) {
            switch (t) {
                case "Watch": return "watch";
                case "Untethered Headset": return "earbuds";
                case "Headset": return "headset";
                case "Speaker": return "speaker";
                case "Carkit": return "car";
                case "Stylus": return "stylus";
                case "HearingAid": return "hearing";
                default: break;
            }
        }
        BluetoothClass c = d.getBluetoothClass();
        if (c == null) return "device";
        switch (c.getDeviceClass()) {
            case BluetoothClass.Device.WEARABLE_WRIST_WATCH: return "watch";
            case BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET:
            case BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES:
            case BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE: return "headset";
            case BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER:
            case BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO:
            case BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO: return "speaker";
            case BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO: return "car";
            case BluetoothClass.Device.PERIPHERAL_KEYBOARD:
            case BluetoothClass.Device.PERIPHERAL_KEYBOARD_POINTING: return "keyboard";
            case BluetoothClass.Device.PERIPHERAL_POINTING: return "mouse";
            default: break;
        }
        switch (c.getMajorDeviceClass()) {
            case BluetoothClass.Device.Major.WEARABLE: return "watch";
            case BluetoothClass.Device.Major.AUDIO_VIDEO: return "headset";
            case BluetoothClass.Device.Major.PERIPHERAL: return "keyboard";
            default: return "device";
        }
    }

    private static String strMeta(BluetoothDevice d, int key) {
        try {
            byte[] v = (byte[]) metadata.invoke(d, key);
            return v == null || v.length == 0 ? null : new String(v).trim();
        } catch (Throwable t) {
            return null;
        }
    }

    private static int intMeta(BluetoothDevice d, int key) {
        String s = strMeta(d, key);
        try {
            int v = s == null ? -1 : Integer.parseInt(s);
            return v <= 100 ? v : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean boolMeta(BluetoothDevice d, int key) {
        return "true".equalsIgnoreCase(strMeta(d, key));
    }
}
