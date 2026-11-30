package com.example.parsecdemo;

import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class PcControlLayout {
    static final int MAX_BUTTONS = 32;
    static final String PAD = "WASD";
    static final String MOVE_STICK = "MoveStick";
    static final String LOOK_STICK = "LookStick";
    static final Binding W = key("W", KeyEvent.KEYCODE_W);
    static final Binding A = key("A", KeyEvent.KEYCODE_A);
    static final Binding S = key("S", KeyEvent.KEYCODE_S);
    static final Binding D = key("D", KeyEvent.KEYCODE_D);
    static final Binding LEFT_MOUSE = new Binding("LMB", 1, true);
    static final Binding RIGHT_MOUSE = new Binding("RMB", 3, true);
    static final Binding MIDDLE_MOUSE = new Binding("MMB", 2, true);
    static final List<Binding> BINDINGS = createBindings();

    record Binding(String label, int code, boolean mouse) {}

    // A negative position uses the original edge-anchored default for that slot.
    record Control(String slot, Binding binding, float x, float y) {
        boolean isPad() { return PAD.equals(slot); }
        boolean isJoystick() { return MOVE_STICK.equals(slot) || LOOK_STICK.equals(slot); }
        boolean isLookStick() { return LOOK_STICK.equals(slot); }
        Control move(float x, float y) { return new Control(slot, binding, x, y); }
        Control rebind(Binding binding) { return new Control(slot, binding, x, y); }
    }

    private static Binding key(String label, int androidCode) {
        return new Binding(label, KeyMap.fromAndroidKey(androidCode), false);
    }

    private static List<Binding> createBindings() {
        List<Binding> result = new ArrayList<>();
        for (int i = 0; i < 26; i++) result.add(key(String.valueOf((char) ('A' + i)), KeyEvent.KEYCODE_A + i));
        for (int i = 0; i < 10; i++) result.add(key(Integer.toString(i), KeyEvent.KEYCODE_0 + i));
        for (int i = 0; i < 12; i++) result.add(key("F" + (i + 1), KeyEvent.KEYCODE_F1 + i));
        result.addAll(Arrays.asList(key("Space", KeyEvent.KEYCODE_SPACE), key("Shift", KeyEvent.KEYCODE_SHIFT_LEFT),
                key("Ctrl", KeyEvent.KEYCODE_CTRL_LEFT), key("Alt", KeyEvent.KEYCODE_ALT_LEFT),
                key("Enter", KeyEvent.KEYCODE_ENTER), key("Esc", KeyEvent.KEYCODE_ESCAPE),
                key("Tab", KeyEvent.KEYCODE_TAB), key("Backspace", KeyEvent.KEYCODE_DEL),
                key("Delete", KeyEvent.KEYCODE_FORWARD_DEL), key("Up", KeyEvent.KEYCODE_DPAD_UP),
                key("Down", KeyEvent.KEYCODE_DPAD_DOWN), key("Left", KeyEvent.KEYCODE_DPAD_LEFT),
                key("Right", KeyEvent.KEYCODE_DPAD_RIGHT), LEFT_MOUSE, RIGHT_MOUSE, MIDDLE_MOUSE));
        return Collections.unmodifiableList(result);
    }

    static List<Control> defaults() {
        List<Control> result = new ArrayList<>();
        result.add(new Control(PAD, null, -1, -1));
        for (String label : new String[]{"Shift", "Ctrl", "Space", "E", "R", "Esc", "Tab", "1", "2", "LMB", "RMB"}) {
            Binding binding = BINDINGS.stream().filter(item -> item.label().equals(label)).findFirst()
                    .orElseThrow(IllegalStateException::new);
            result.add(new Control(label, binding, -1, -1));
        }
        return result;
    }

    static List<Control> read(String saved) {
        if (saved.isEmpty()) return defaults();
        try {
            List<Control> result = new ArrayList<>();
            JSONArray array = new JSONArray(saved);
            if (array.length() > MAX_BUTTONS) return defaults();
            Set<String> padSlots = new HashSet<>();
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.getJSONObject(i);
                String slot = item.getString("slot");
                float x = (float) item.getDouble("x"), y = (float) item.getDouble("y");
                if (!(x >= -1 && x <= 1 && y >= -1 && y <= 1)) return defaults();
                Control control = new Control(slot, null, x, y);
                if (control.isPad() || control.isJoystick()) {
                    if (!padSlots.add(slot)) return defaults();
                } else {
                    String label = item.getString("binding");
                    Binding binding = BINDINGS.stream().filter(candidate -> candidate.label().equals(label)).findFirst().orElse(null);
                    if (binding == null) return defaults();
                    control = control.rebind(binding);
                }
                result.add(control);
            }
            return result;
        } catch (JSONException ignored) {
            return defaults();
        }
    }

    static String write(List<Control> controls) {
        JSONArray array = new JSONArray();
        for (Control control : controls) {
            try {
                JSONObject item = new JSONObject().put("slot", control.slot()).put("x", control.x()).put("y", control.y());
                if (control.binding() != null) item.put("binding", control.binding().label());
                array.put(item);
            } catch (JSONException error) {
                throw new IllegalArgumentException("Invalid PC control position", error);
            }
        }
        return array.toString();
    }
}
