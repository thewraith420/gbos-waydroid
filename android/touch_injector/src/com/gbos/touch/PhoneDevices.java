package com.gbos.touch;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.Set;

/**
 * Battery of the Bluetooth devices connected to the phone (watch, earbuds, headphones...), for the Phone Hub battery
 * panel on the PCs. One line: "btdevices [{"name":..,"kind":..,"level":..,"charging":..,"left":..,"right":..,"case":..}]".
 *
 * Runs from the shell uid, which holds BLUETOOTH_CONNECT and BLUETOOTH_PRIVILEGED. Two app_process details: the
 * Bluetooth service wrapper is a mainline module that ActivityThread only registers in initializeMainlineModules()
 * (without it getDefaultAdapter() returns null), and getBatteryLevel / isConnected / getMetadata are hidden API.
 * Devices that report no battery at all (a car stereo, most speakers) are left out: the panel is about batteries.
 */
final class PhoneDevices {
    private PhoneDevices() {
    }

    // BluetoothDevice.METADATA_* keys (hidden constants, stable since Android 10)
    private static final int META_LEFT_BATTERY = 10, META_RIGHT_BATTERY = 11, META_CASE_BATTERY = 12;
    private static final int META_LEFT_CHARGING = 13, META_RIGHT_CHARGING = 14, META_CASE_CHARGING = 15;
    private static final int META_DEVICE_TYPE = 17, META_MAIN_BATTERY = 18, META_MAIN_CHARGING = 19;

    private static boolean ready;
    private static Method isConnected, batteryLevel, metadata;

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

    private static JSONObject describe(BluetoothDevice d) throws Exception {
        if (!Boolean.TRUE.equals(isConnected.invoke(d))) return null;
        int main = intMeta(d, META_MAIN_BATTERY);
        if (main < 0) {
            Object lv = batteryLevel.invoke(d);     // -1 unknown, -100 Bluetooth off
            if (lv instanceof Integer && (Integer) lv >= 0) main = (Integer) lv;
        }
        int left = intMeta(d, META_LEFT_BATTERY), right = intMeta(d, META_RIGHT_BATTERY), box = intMeta(d, META_CASE_BATTERY);
        if (main < 0 && left < 0 && right < 0 && box < 0) return null;
        JSONObject o = new JSONObject();
        String name = d.getAlias();
        o.put("name", name != null && !name.isEmpty() ? name : d.getName());
        o.put("kind", kind(d));
        if (main >= 0) o.put("level", main);
        o.put("charging", boolMeta(d, META_MAIN_CHARGING));
        if (left >= 0) { o.put("left", left); o.put("leftCharging", boolMeta(d, META_LEFT_CHARGING)); }
        if (right >= 0) { o.put("right", right); o.put("rightCharging", boolMeta(d, META_RIGHT_CHARGING)); }
        if (box >= 0) { o.put("case", box); o.put("caseCharging", boolMeta(d, META_CASE_CHARGING)); }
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
