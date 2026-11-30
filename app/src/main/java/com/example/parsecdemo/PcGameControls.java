package com.example.parsecdemo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.example.parsecdemo.PcControlLayout.*;

/** Keyboard buttons and mouse gestures layered over the running stream. */
final class PcGameControls extends FrameLayout {
    interface Listener {
        void onKey(int key, boolean pressed);
        void onMouseButton(int button, boolean pressed);
        void onMouseMove(float dx, float dy);
        void onTrackpadTouch(MotionEvent event);
        void onTrackpadCancel();
    }

    private static final List<Binding> DIRECTIONS = Arrays.asList(W, A, S, D);
    private static final float STICK_DEAD_ZONE = 0.2f;
    private static final long LOOK_INTERVAL_MS = 16;
    private static final class Touch {
        List<Binding> bindings = Collections.emptyList();
        boolean movement;
        boolean aim;
        Tile tile;
        float x, y;
    }

    private final class Tile {
        final RectF bounds = new RectF();
        final List<KeyView> views = new ArrayList<>();
        Control control;
        int stickPointer = -1;

        Tile(Control control) {
            this.control = control;
            if (control.isPad()) {
                for (Binding direction : DIRECTIONS) addKey(direction.label(), false);
            } else if (control.isJoystick()) {
                addKey(control.isLookStick() ? "Look" : "Move", true);
            } else {
                addKey(control.binding().label(), false);
            }
        }

        private void addKey(String label, boolean joystick) {
            KeyView view = new KeyView(getContext(), label, joystick);
            views.add(view);
            addView(view);
        }
    }

    private final Listener listener;
    private final List<Tile> tiles = new ArrayList<>();
    private final SparseArray<Touch> touches = new SparseArray<>();
    private final Set<Binding> held = new HashSet<>();
    private final Set<Binding> nextHeld = new HashSet<>();
    private final MotionEvent.PointerProperties[] trackpadProperties = {
            new MotionEvent.PointerProperties(), new MotionEvent.PointerProperties()
    };
    private final MotionEvent.PointerCoords[] trackpadCoordinates = {
            new MotionEvent.PointerCoords(), new MotionEvent.PointerCoords()
    };
    private boolean hybrid;
    private int aimPointer = -1;
    private final Runnable lookFrame = this::sendLookFrame;
    private long lastLookFrame = -1;
    private float lookX, lookY;
    /** Look stick speed at a sensitivity of 1: a quarter of the stick's raw
     *  travel, since the raw rate spun the view several turns a second. */
    private static final float LOOK_BASE_GAIN = 0.25f;
    /** Look stick speed per axis; vertical defaults below horizontal. */
    private float lookGainX = LOOK_BASE_GAIN, lookGainY = LOOK_BASE_GAIN * 0.6f;
    private int trackpadFingers;
    private long trackpadDownTime;
    private float unit;
    private boolean editing;
    private int selected = -1, dragPointer = -1;
    private float dragOffsetX, dragOffsetY;

    PcGameControls(Context context, Listener listener, List<Control> layout, boolean hybrid) {
        super(context);
        this.listener = listener;
        this.hybrid = hybrid;
        setWillNotDraw(true);
        replaceLayout(layout);
    }

    void replaceLayout(List<Control> layout) {
        releaseAll();
        removeAllViews();
        tiles.clear();
        selected = -1;
        dragPointer = -1;
        for (Control control : layout) tiles.add(new Tile(control));
        requestLayout();
    }

    List<Control> controls() {
        List<Control> result = new ArrayList<>();
        for (Tile tile : tiles) result.add(tile.control);
        return result;
    }

    void setHybrid(boolean enabled) {
        releaseAll();
        hybrid = enabled;
        requestLayout();
    }

    void setEditing(boolean enabled, int topInset) {
        releaseAll();
        editing = enabled;
        setPadding(0, enabled ? topInset : 0, 0, 0);
        select(-1);
        dragPointer = -1;
        requestLayout();
    }

    boolean editing() { return editing; }

    void addButton(Binding binding) {
        addControl("", binding);
    }

    boolean hasControl(String slot) {
        for (Tile tile : tiles) if (tile.control.slot().equals(slot)) return true;
        return false;
    }

    void addControl(String slot, Binding binding) {
        if (tiles.size() >= MAX_BUTTONS || (!slot.isEmpty() && hasControl(slot))) return;
        float offset = (tiles.size() % 5) * 0.035f;
        float x = MOVE_STICK.equals(slot) ? 0.22f : LOOK_STICK.equals(slot) ? 0.78f : 0.5f + offset;
        tiles.add(new Tile(new Control(slot, binding, x, 0.46f + offset)));
        select(tiles.size() - 1);
        requestLayout();
    }

    boolean hasSelection() { return selected >= 0; }

    boolean canEditBinding() { return hasSelection() && tiles.get(selected).control.binding() != null; }

    void bindSelected(Binding binding) {
        if (!canEditBinding()) return;
        Tile previous = tiles.get(selected);
        for (KeyView view : previous.views) removeView(view);
        tiles.set(selected, new Tile(previous.control.rebind(binding)));
        select(selected);
        requestLayout();
    }

    void removeSelected() {
        if (!hasSelection()) return;
        Tile previous = tiles.remove(selected);
        for (KeyView view : previous.views) removeView(view);
        select(-1);
        requestLayout();
    }

    private void select(int index) {
        selected = index;
        for (int i = 0; i < tiles.size(); i++) {
            for (KeyView view : tiles.get(i).views) view.setSelected(i == index);
        }
    }

    private boolean visible(Tile tile) {
        if (editing || !hybrid) return true;
        Control control = tile.control;
        return !("LMB".equals(control.slot()) && LEFT_MOUSE.equals(control.binding()))
                && !("RMB".equals(control.slot()) && RIGHT_MOUSE.equals(control.binding()));
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec), height = MeasureSpec.getSize(heightSpec);
        int available = Math.max(0, height - getPaddingTop());
        setMeasuredDimension(width, height);
        unit = Math.min(60 * getResources().getDisplayMetrics().density, Math.min(width / 8f, available / 6f));
        for (Tile tile : tiles) {
            position(tile, width, height);
            boolean show = visible(tile);
            for (int i = 0; i < tile.views.size(); i++) {
                KeyView view = tile.views.get(i);
                view.setVisibility(show ? VISIBLE : GONE);
                if (!show) continue;
                RectF box = childBounds(tile, i);
                view.measure(MeasureSpec.makeMeasureSpec((int) box.width(), MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec((int) box.height(), MeasureSpec.EXACTLY));
            }
        }
    }

    private void position(Tile tile, int width, int height) {
        Control control = tile.control;
        int top = getPaddingTop();
        float left = unit * 0.35f, right = width - left, bottom = height - left;
        float padTop = bottom - 4 * unit;
        float x = left, y = padTop, widthUnits = 1.5f;
        switch (control.slot()) {
            case PAD: widthUnits = 3; break;
            case MOVE_STICK:
            case LOOK_STICK: widthUnits = 2.2f; break;
            case "Shift": y = bottom - unit; break;
            case "Ctrl": x += 1.5f * unit; y = bottom - unit; break;
            case "Space": x = right - 3 * unit; y = bottom - unit; widthUnits = 3; break;
            case "E": x = right - 3 * unit; y = bottom - 2 * unit; break;
            case "R": x = right - 1.5f * unit; y = bottom - 2 * unit; break;
            case "LMB": x = right - 3 * unit; y = bottom - 3 * unit; break;
            case "RMB": x = right - 1.5f * unit; y = bottom - 3 * unit; break;
            case "Esc": x += unit; y = top + left; widthUnits = 1; break;
            case "Tab": x += 2 * unit; y = top + left; widthUnits = 1; break;
            case "1": x = right - 3 * unit; y = top + left; widthUnits = 1; break;
            case "2": x = right - 2 * unit; y = top + left; widthUnits = 1; break;
        }
        float w = widthUnits * unit, h = (control.isPad() || control.isJoystick()) ? w : unit;
        if (control.x() >= 0) x = clamp(control.x() * width - w / 2, 0, width - w);
        if (control.y() >= 0) y = clamp(top + control.y() * (height - top) - h / 2, top, height - h);
        tile.bounds.set(x, y, x + w, y + h);
    }

    private RectF childBounds(Tile tile, int index) {
        RectF box = tile.bounds;
        if (!tile.control.isPad()) return rounded(box.left, box.top, box.right, box.bottom);
        float x = box.left + (index == 1 ? 0 : index == 3 ? 2 : 1) * unit;
        float y = box.top + (index == 0 ? 0 : index == 2 ? 2 : 1) * unit;
        return rounded(x, y, x + unit, y + unit);
    }

    private static RectF rounded(float left, float top, float right, float bottom) {
        return new RectF(Math.round(left), Math.round(top), Math.round(right), Math.round(bottom));
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        for (Tile tile : tiles) {
            if (!visible(tile)) continue;
            for (int i = 0; i < tile.views.size(); i++) {
                RectF box = childBounds(tile, i);
                tile.views.get(i).layout((int) box.left, (int) box.top, (int) box.right, (int) box.bottom);
            }
        }
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        releaseAll();
        dragPointer = -1;
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) { return !isMouse(event) || editing; }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (editing) return editTouch(event);
        if (isMouse(event)) return false;
        int index = event.getActionIndex();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (touches.size() != 0) releaseAll();
                // Capture the first finger in the same way as later fingers.
            case MotionEvent.ACTION_POINTER_DOWN:
                int downId = event.getPointerId(index);
                capture(downId, event.getX(index), event.getY(index));
                if (hybrid && touches.get(downId).aim) {
                    if (trackpadFingers++ == 0) trackpadDownTime = event.getEventTime();
                    forwardTrackpadTouch(event, trackpadFingers == 1 ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_POINTER_DOWN);
                }
                break;
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getPointerCount(); i++) {
                    move(event.getPointerId(i), event.getX(i), event.getY(i));
                }
                if (trackpadFingers > 0) forwardTrackpadTouch(event, MotionEvent.ACTION_MOVE);
                break;
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
                int upId = event.getPointerId(index);
                Touch lifted = touches.get(upId);
                if (hybrid && lifted != null && lifted.aim) {
                    forwardTrackpadTouch(event, trackpadFingers == 1 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_POINTER_UP);
                    trackpadFingers--;
                }
                finishTouch(upId);
                break;
            case MotionEvent.ACTION_CANCEL:
                releaseAll();
                return true;
            default:
                return false;
        }
        updateButtons();
        return true;
    }

    private static boolean isMouse(MotionEvent event) {
        return event.isFromSource(InputDevice.SOURCE_MOUSE) || event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE);
    }

    private int tileAt(float x, float y) {
        for (int i = tiles.size() - 1; i >= 0; i--) {
            Tile tile = tiles.get(i);
            if (visible(tile) && tile.bounds.contains(x, y)
                    && (!tile.control.isJoystick() || Math.hypot(x - tile.bounds.centerX(),
                    y - tile.bounds.centerY()) <= tile.bounds.width() / 2f)) return i;
        }
        return -1;
    }

    private boolean editTouch(MotionEvent event) {
        int index = event.getActionIndex();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                float x = event.getX(), y = event.getY();
                select(tileAt(x, y));
                if (selected >= 0) {
                    RectF box = tiles.get(selected).bounds;
                    dragOffsetX = x - box.centerX();
                    dragOffsetY = y - box.centerY();
                    dragPointer = event.getPointerId(0);
                }
                break;
            case MotionEvent.ACTION_MOVE:
                int finger = event.findPointerIndex(dragPointer);
                if (finger >= 0 && selected >= 0 && getWidth() > 0 && getHeight() > getPaddingTop()) {
                    Tile tile = tiles.get(selected);
                    float centerX = clamp(event.getX(finger) - dragOffsetX, 0, getWidth());
                    float centerY = clamp(event.getY(finger) - dragOffsetY, getPaddingTop(), getHeight());
                    tile.control = tile.control.move(centerX / getWidth(),
                            (centerY - getPaddingTop()) / (getHeight() - getPaddingTop()));
                    requestLayout();
                }
                break;
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
                if (event.getPointerId(index) == dragPointer) dragPointer = -1;
                break;
            case MotionEvent.ACTION_CANCEL:
                dragPointer = -1;
                break;
        }
        return true;
    }

    private void capture(int id, float x, float y) {
        Touch touch = new Touch();
        touch.x = x;
        touch.y = y;
        int hit = tileAt(x, y);
        if (hit >= 0) {
            Tile tile = tiles.get(hit);
            touch.tile = tile;
            touch.movement = tile.control.isPad();
            if (tile.control.isJoystick()) {
                if (tile.stickPointer == -1) {
                    tile.stickPointer = id;
                    updateStick(touch, x, y);
                }
            } else {
                touch.bindings = touch.movement ? movementKeys(tile, x, y)
                        : Collections.singletonList(tile.control.binding());
            }
        } else {
            touch.aim = hybrid ? trackpadFingers < trackpadProperties.length : x >= getWidth() / 2f;
        }
        if ((!hybrid && touch.aim) || touch.bindings.stream().anyMatch(Binding::mouse)) {
            Touch currentAim = touches.get(aimPointer);
            if (currentAim == null || (touch.aim && !currentAim.aim)) aimPointer = id;
        }
        touches.put(id, touch);
    }

    private void move(int id, float x, float y) {
        Touch touch = touches.get(id);
        if (touch == null) return;
        if (touch.movement) touch.bindings = movementKeys(touch.tile, x, y);
        if (touch.tile != null && touch.tile.stickPointer == id) updateStick(touch, x, y);
        if (id == aimPointer && trackpadFingers == 0) {
            listener.onMouseMove(x - touch.x, y - touch.y);
        }
        touch.x = x;
        touch.y = y;
    }

    private void finishTouch(int id) {
        Touch lifted = touches.get(id);
        if (lifted != null && lifted.tile != null && lifted.tile.stickPointer == id) resetStick(lifted.tile);
        touches.remove(id);
        if (id == aimPointer) {
            aimPointer = -1;
            for (int i = 0; i < touches.size(); i++) {
                Touch remaining = touches.valueAt(i);
                if ((!hybrid && remaining.aim) || remaining.bindings.stream().anyMatch(Binding::mouse)) {
                    aimPointer = touches.keyAt(i);
                    break;
                }
            }
        }
    }

    private void forwardTrackpadTouch(MotionEvent original, int action) {
        int count = 0;
        int actionIndex = 0;
        for (int i = 0; i < original.getPointerCount(); i++) {
            Touch touch = touches.get(original.getPointerId(i));
            if (touch == null || !touch.aim) continue;
            if (i == original.getActionIndex()) actionIndex = count;
            original.getPointerProperties(i, trackpadProperties[count]);
            original.getPointerCoords(i, trackpadCoordinates[count++]);
        }
        if (count == 0) return;
        if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP) {
            action |= actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
        }
        // The touchpad sees only fingers that began in free space. Holding WASD
        // therefore cannot turn a one-finger drag into a two-finger gesture.
        MotionEvent filtered = MotionEvent.obtain(trackpadDownTime, original.getEventTime(), action,
                count, trackpadProperties, trackpadCoordinates, original.getMetaState(), original.getButtonState(),
                original.getXPrecision(), original.getYPrecision(), original.getDeviceId(),
                original.getEdgeFlags(), original.getSource(), original.getFlags());
        try {
            listener.onTrackpadTouch(filtered);
        } finally {
            filtered.recycle();
        }
    }

    private List<Binding> movementKeys(Tile tile, float x, float y) {
        float dx = x - tile.bounds.centerX(), dy = y - tile.bounds.centerY();
        float deadZone = unit / 2f;
        Binding horizontal = dx < -deadZone ? A : dx > deadZone ? D : null;
        Binding vertical = dy < -deadZone ? W : dy > deadZone ? S : null;
        return directionKeys(horizontal, vertical);
    }

    private static List<Binding> directionKeys(Binding horizontal, Binding vertical) {
        if (horizontal != null && vertical != null) return Arrays.asList(horizontal, vertical);
        if (horizontal != null) return Collections.singletonList(horizontal);
        return vertical == null ? Collections.emptyList() : Collections.singletonList(vertical);
    }

    private void updateStick(Touch touch, float x, float y) {
        Tile tile = touch.tile;
        float travel = tile.bounds.width() * 0.32f;
        if (travel <= 0) return;
        float dx = (x - tile.bounds.centerX()) / travel, dy = (y - tile.bounds.centerY()) / travel;
        float distance = (float) Math.hypot(dx, dy);
        float limit = Math.max(1, distance);
        tile.views.get(0).setStick(dx / limit, dy / limit);
        if (tile.control.isLookStick()) {
            if (distance <= STICK_DEAD_ZONE) {
                stopLook();
            } else {
                float strength = (Math.min(1, distance) - STICK_DEAD_ZONE) / (1 - STICK_DEAD_ZONE);
                lookX = dx / distance * strength;
                lookY = dy / distance * strength;
                if (lastLookFrame < 0) {
                    lastLookFrame = SystemClock.uptimeMillis();
                    postDelayed(lookFrame, LOOK_INTERVAL_MS);
                }
            }
        } else if (distance <= STICK_DEAD_ZONE) {
            touch.bindings = Collections.emptyList();
        } else {
            // Eight equal sectors, with two held keys in each diagonal.
            float diagonal = 0.41421356f; // tan(22.5°)
            Binding horizontal = Math.abs(dx) > diagonal * Math.abs(dy) ? (dx < 0 ? A : D) : null;
            Binding vertical = Math.abs(dy) > diagonal * Math.abs(dx) ? (dy < 0 ? W : S) : null;
            touch.bindings = directionKeys(horizontal, vertical);
        }
    }

    private void sendLookFrame() {
        long now = SystemClock.uptimeMillis();
        // Cap elapsed time so a delayed UI frame cannot jump the camera.
        float travel = Math.min(now - lastLookFrame, 2 * LOOK_INTERVAL_MS) * unit / 80f;
        lastLookFrame = now;
        listener.onMouseMove(lookX * travel * lookGainX, lookY * travel * lookGainY);
        postDelayed(lookFrame, LOOK_INTERVAL_MS);
    }

    /** Look stick speed: {@code horizontal} as a multiplier, and the vertical
     *  as a share of it, never above 1. */
    public void setLookSensitivity(float horizontal, float verticalRatio) {
        lookGainX = LOOK_BASE_GAIN * Math.max(0.1f, horizontal);
        lookGainY = lookGainX * Math.max(0.1f, Math.min(1f, verticalRatio));
    }

    private void stopLook() {
        removeCallbacks(lookFrame);
        lastLookFrame = -1;
    }

    private void resetStick(Tile tile) {
        tile.stickPointer = -1;
        tile.views.get(0).setStick(0, 0);
        if (tile.control.isLookStick()) stopLook();
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(value, max));
    }

    void releaseAll() {
        if (hybrid) listener.onTrackpadCancel();
        for (Tile tile : tiles) if (tile.stickPointer != -1) resetStick(tile);
        touches.clear();
        aimPointer = -1;
        trackpadFingers = 0;
        updateButtons();
    }

    private void updateButtons() {
        nextHeld.clear();
        for (int i = 0; i < touches.size(); i++) nextHeld.addAll(touches.valueAt(i).bindings);
        if (held.equals(nextHeld)) return;
        for (Binding button : held) if (!nextHeld.contains(button)) send(button, false);
        for (Binding button : nextHeld) if (!held.contains(button)) send(button, true);
        held.clear();
        held.addAll(nextHeld);
        for (Tile tile : tiles) {
            if (tile.control.isPad()) {
                for (int i = 0; i < DIRECTIONS.size(); i++) tile.views.get(i).setPressed(held.contains(DIRECTIONS.get(i)));
            } else if (!tile.control.isJoystick()) {
                tile.views.get(0).setPressed(held.contains(tile.control.binding()));
            }
        }
    }

    private void send(Binding button, boolean pressed) {
        if (button.mouse()) listener.onMouseButton(button.code(), pressed);
        else listener.onKey(button.code(), pressed);
    }

    private static final class KeyView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String label;
        private final boolean joystick;
        private float stickX, stickY;

        KeyView(Context context, String label, boolean joystick) {
            super(context);
            this.label = label;
            this.joystick = joystick;
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }

        @Override protected void onDraw(Canvas canvas) {
            float height = getHeight();
            if (joystick) {
                drawStick(canvas, height);
                return;
            }
            float gap = height * 0.055f;
            float radius = height * 0.22f;
            boolean held = isPressed();
            boolean highlighted = held || isSelected();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(highlighted ? 0xDD1E617D : 0x8C111820);
            canvas.drawRoundRect(gap, gap, getWidth() - gap, height - gap, radius, radius, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, height * 0.025f));
            paint.setColor(highlighted ? 0xFFD3F4FF : 0xA0FFFFFF);
            canvas.drawRoundRect(gap, gap, getWidth() - gap, height - gap, radius, radius, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFFFFFFFF);
            paint.setTextSize(height * 0.29f);
            float baseline = (paint.ascent() + paint.descent()) / 2f;
            canvas.drawText(label, getWidth() / 2f, height / 2f - baseline, paint);
        }

        void setStick(float x, float y) {
            stickX = x;
            stickY = y;
            invalidate();
        }

        private void drawStick(Canvas canvas, float size) {
            float cx = getWidth() / 2f, cy = size / 2f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(isSelected() ? 0xDD1E617D : 0x8C111820);
            canvas.drawCircle(cx, cy, size * 0.48f, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, size * 0.013f));
            paint.setColor(isSelected() ? 0xFFD3F4FF : 0xA0FFFFFF);
            canvas.drawCircle(cx, cy, size * 0.48f, paint);
            float knobX = cx + stickX * size * 0.32f, knobY = cy + stickY * size * 0.32f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xCC285269);
            canvas.drawCircle(knobX, knobY, size * 0.16f, paint);
            paint.setTextSize(size * 0.105f);
            paint.setColor(0xFFFFFFFF);
            canvas.drawText(label, knobX, knobY - (paint.ascent() + paint.descent()) / 2f, paint);
        }

        @Override protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }
    }
}

