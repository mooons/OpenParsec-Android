package com.example.parsecdemo;

import android.content.Context;
import android.graphics.Matrix;
import android.opengl.GLSurfaceView;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.ViewConfiguration;

import javax.microedition.khronos.opengles.GL10;

import parsec.bindings.Parsec;

/**
 * GLSurfaceView wrapper that:
 *  - renders Parsec stream
 *  - exposes Touchpad and Direct input modes (OpenParsec-equivalent)
 *  - reports a local visual cursor position to a TrackpadListener for an
 *    Android overlay view that traverses the entire visible viewport
 *  - maps client coordinates to host coordinates with the OpenParsec
 *    aspect-ratio (letterbox) math so the host cursor can reach the
 *    edges of the rendered frame even when aspects mismatch
 */
public class ClientGLSurface extends GLSurfaceView {
    public interface TrackpadListener {
        void onTrackpadCursorChanged(float x, float y, boolean visible);
    }

    private Parsec parsec;
    private final Object parsecLock = new Object();
    private final Matrix overlayTouchTransform = new Matrix();
    private volatile boolean parsecAlive = false;
    private long newVideoFrames;
    private long lastNewVideoFrameMs;
    private int lastVideoRenderStatus = SessionStatus.NOT_RUNNING;

    private volatile int surfaceWidth = 0;
    private volatile int surfaceHeight = 0;

    private boolean trackpadMode = true;
    private float sensitivity = 1.6f;
    /** Set by external mouse-button row: when any virtual mouse button is held,
     *  the trackpad surface should NOT generate tap-clicks (we're in drag mode). */
    private volatile boolean externalButtonHeld = false;
    /** When middle-button scroll mode is active, vertical finger movement on the
     *  trackpad is translated into mouse wheel events instead of cursor motion. */
    private volatile boolean scrollMode = false;
    private float scrollAccum = 0f;
    /** Pixels of centroid drift per emitted wheel tick. Smaller = snappier
     *  scrolling. 8px feels close to a Mac/Windows precision touchpad — a
     *  100px finger swipe produces ~12 wheel ticks, which on Windows with
     *  the default 3-lines-per-tick setting is ~36 lines of scroll. */
    private static final float SCROLL_PX_PER_TICK = 8f;
    /** Base multiplier applied to each emitted wheel tick. The Parsec SDK
     *  wheel delta is a small integer; sending 2 per tick gives noticeably
     *  stronger scroll without overflowing the field or causing page-warps.
     *  The user-controllable {@link #scrollSensitivity} scales on top of this. */
    private static final int WHEEL_TICK_BASE = 2;
    /** User-configurable scroll sensitivity multiplier (Settings → Interactivity).
     *  1.0 = default, < 1.0 = slower, > 1.0 = faster. */
    private volatile float scrollSensitivity = 1.0f;
    private boolean reverseScroll;
    private String rightClickPosition = Settings.RIGHTCLICK_FIRST;
    private float firstFingerX, firstFingerY, secondFingerX, secondFingerY;
    private float mouseScrollX, mouseScrollY;
    private int preferredFps = 60;
    private long nextFrameNanos;
    private boolean rendering;
    private volatile boolean renderPaused;
    private final Choreographer.FrameCallback frameTick = this::renderTick;
    private boolean touchActive;
    private int zoomGesture;
    private float pinchSpan;
    private float cursorX = 0f;
    private float cursorY = 0f;
    private float lastX = 0f;
    private float lastY = 0f;
    private float downX = 0f;
    private float downY = 0f;
    private long downTime = 0L;
    private final int tapSlop;
    private final int doubleTapSlop;
    private boolean tapMoved;
    private Runnable trackpadPendingLongPress;
    private boolean trackpadLongPressFired;
    private boolean liftOffProtection = true;
    private boolean liftGuardArmed, liftMotionPending;
    private long lastTouchMotionTime;
    private float liftGuardOriginX, liftGuardOriginY, liftPendingX, liftPendingY;
    private final float liftGuardRadius;
    // Captured release tails started after a pause and ended within 36 ms.
    // shortcut: tiny final corrections can be dropped; revisit if a reliable device lift signal exists.
    private static final long LIFT_QUIET_MS = 80, LIFT_HOLD_MS = 40;
    private final Runnable commitLiftMotion = this::flushLiftMotion;

    // ----- Multi-touch scroll state (used in both direct & trackpad modes) -----
    /** Engaged when a second finger touches down during a gesture. While true,
     *  finger motion translates to wheel events instead of cursor motion. */
    private boolean twoFingerScroll = false;
    private float twoFingerLastCentroidY = 0f;
    private float twoFingerLastCentroidX = 0f;
    private float twoFingerScrollAccum = 0f;
    private float twoFingerScrollAccumX = 0f;
    /** Tracks whether a two-finger gesture actually scrolled (moved enough to
     *  cross a scroll-tick threshold). Used to distinguish a two-finger TAP
     *  (right click on Win/Mac touchpads) from a two-finger drag. */
    private boolean twoFingerScrollFired = false;
    /** Cursor position at the moment ACTION_DOWN fired. When a second finger
     *  lands shortly after, we restore the cursor to this value so the brief
     *  one-finger drift before the multi-touch gesture engaged doesn't move
     *  the host mouse. */
    private float gestureStartCursorX = 0f, gestureStartCursorY = 0f;
    private long twoFingerDownTime = 0L;
    private float twoFingerDownCentroidX = 0f;
    private float twoFingerDownCentroidY = 0f;
    private static final long TWO_FINGER_TAP_MAX_MS = 220L;
    private static final float TWO_FINGER_TAP_SLOP_PX = 24f;

    // ----- Tap-tap-hold drag (trackpad mode) -----
    /** Time of the most recent ACTION_UP that completed a quick tap. A second
     *  ACTION_DOWN within Android's double-tap timeout of this time engages
     *  click-and-drag: the left button is held while that finger moves, and
     *  released on its lift. Standard trackpad behavior. */
    private long lastTapUpMs = 0L;
    private float lastTapUpX = 0f, lastTapUpY = 0f;
    private boolean tapTapHoldDragActive = false;

    /** Left button is currently held by direct-touch mode (1-finger drag). */
    private boolean directLeftHeld = false;
    /** Direct-mode click is deferred briefly so a quick second finger can
     *  cancel it (preventing a stray click+drag at the start of a 2-finger
     *  scroll). Null when no pending click. */
    private Runnable directPendingClick = null;
    private static final long DIRECT_CLICK_DEFER_MS = 60L;

    // ----- Pinch zoom + pan (RustDesk-style, opt-in) -----
    /** Gating flag. When OFF (default), pinch / two-finger gestures pass
     *  through to the regular trackpad-style touch handler so the host
     *  sees them as normal scroll/touch input — no view-level zoom. When
     *  ON, two fingers zoom + pan the local GL surface. Toggled from the
     *  in-session FAB menu. */
    private volatile boolean zoomEnabled = false;
    private ScaleGestureDetector scaleDetector;
    private float zoom = 1.0f;
    private float panX = 0f, panY = 0f;
    private static final float MIN_ZOOM = 1.0f;
    private static final float MAX_ZOOM = 5.0f;
    /** Triggered when the user is actively pinching. Suppresses cursor /
     *  scroll handling so the pinch doesn't double-fire as e.g. a wheel
     *  event. */
    private boolean pinching = false;
    /** True for the duration of a 2-finger gesture once we've decided it's
     *  a PAN (not a scroll). Switching mid-gesture would feel jittery, so
     *  the decision sticks until all fingers lift. */
    private boolean panning = false;

    private int hostWidth = 1920;
    private int hostHeight = 1080;

    private TrackpadListener trackpadListener;

    public ClientGLSurface(Context context) {
        super(context);
        ViewConfiguration config = ViewConfiguration.get(context);
        tapSlop = config.getScaledTouchSlop();
        doubleTapSlop = config.getScaledDoubleTapSlop();
        liftGuardRadius = 6f * getResources().getDisplayMetrics().density;
        scaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                        pinching = true;
                        return true;
                    }
                    @Override public boolean onScale(ScaleGestureDetector d) {
                        float prevZoom = zoom;
                        float newZoom = clamp(zoom * d.getScaleFactor(), MIN_ZOOM, MAX_ZOOM);
                        if (newZoom == prevZoom) return true;
                        // Zoom around the gesture focal point so the pixel
                        // under the user's fingers stays put.
                        float fx = d.getFocusX();
                        float fy = d.getFocusY();
                        float ratio = newZoom / prevZoom;
                        // Solve: new_pan + fx * new_zoom = old_pan + fx * old_zoom
                        // (we want the host pixel currently under fx to remain
                        // under fx after the scale change).
                        panX = fx - (fx - panX) * ratio;
                        panY = fy - (fy - panY) * ratio;
                        zoom = newZoom;
                        clampPanAndApply();
                        return true;
                    }
                    @Override public void onScaleEnd(ScaleGestureDetector d) {
                        pinching = false;
                    }
                });
    }

    /** Apply current zoom/pan as View transforms. Touch events are
     *  matrix-inverted by Android automatically, so motion coordinates
     *  reported to onTouchEvent stay in the un-transformed local space —
     *  no manual remapping required for cursor / direct-touch dispatch. */
    private void applyTransform() {
        setPivotX(0f);
        setPivotY(0f);
        setScaleX(zoom);
        setScaleY(zoom);
        setTranslationX(panX);
        setTranslationY(panY);
        notifyCursor(!relativeMouseMode);
    }

    /** Clamp pan so the scaled surface can't be dragged completely off the
     *  visible area. At zoom=1 this snaps pan to (0,0). */
    private void clampPanAndApply() {
        int w = getWidth();
        int h = getHeight();
        if (w > 0 && h > 0) {
            float scaledW = w * zoom;
            float scaledH = h * zoom;
            float minX = w - scaledW; // negative or zero
            float minY = h - scaledH;
            if (zoom <= 1.001f) {
                panX = 0f;
                panY = 0f;
            } else {
                if (panX > 0) panX = 0;
                if (panX < minX) panX = minX;
                if (panY > 0) panY = 0;
                if (panY < minY) panY = minY;
            }
        }
        applyTransform();
    }

    /** Reset zoom/pan back to 1× / centered. Called from the FAB menu. */
    public void resetZoom() {
        zoom = 1.0f;
        panX = panY = 0f;
        clampPanAndApply();
    }

    public boolean isZoomed() { return zoom > 1.001f; }

    /** Enable / disable view-level pinch zoom. When disabled, two-finger
     *  gestures fall through to the regular trackpad / direct-touch path
     *  (which translates them to host scroll events). Snaps view back to
     *  1× when toggled off so the user doesn't have a permanently-zoomed
     *  surface after disabling. */
    public void setZoomEnabled(boolean enabled) {
        this.zoomEnabled = enabled;
        if (!enabled) {
            pinching = false;
            panning = false;
            resetZoom();
        }
    }
    public boolean isZoomEnabled() { return zoomEnabled; }

    public void setParsec(Parsec parsec) {
        synchronized (parsecLock) {
            this.parsec = parsec;
            this.parsecAlive = parsec != null;
            newVideoFrames = 0;
            lastNewVideoFrameMs = 0;
            lastVideoRenderStatus = SessionStatus.NOT_RUNNING;
        }
    }

    long videoFrameAgeMs() {
        synchronized (parsecLock) {
            return newVideoFrames == 0 ? -1 : SystemClock.elapsedRealtime() - lastNewVideoFrameMs;
        }
    }

    String videoDiagnostics() {
        synchronized (parsecLock) {
            return "newFrames=" + newVideoFrames + " frameAgeMs=" + videoFrameAgeMs()
                    + " renderStatus=" + lastVideoRenderStatus;
        }
    }

    public void setTrackpadListener(TrackpadListener l) {
        this.trackpadListener = l;
    }

    public void setTrackpadMode(boolean enabled) {
        if (trackpadMode != enabled) resetTouchState();
        this.trackpadMode = enabled;
        if (enabled) {
            if (surfaceWidth > 0 && surfaceHeight > 0) {
                cursorX = surfaceWidth / 2f;
                cursorY = surfaceHeight / 2f;
                sendAbsoluteMotionMapped(cursorX, cursorY);
            }
        }
        notifyCursor(!relativeMouseMode);
    }

    public boolean isTrackpadMode() { return trackpadMode; }

    public void setSensitivity(float v) { this.sensitivity = Math.max(0.1f, v); }

    public void setLiftOffProtection(boolean enabled) {
        if (liftOffProtection != enabled) cancelLiftMotion();
        liftOffProtection = enabled;
    }

    /** Setter for the scroll-sensitivity multiplier. Lower bound at 0.1f to
     *  avoid swallowing scroll entirely; upper bound is enforced by the UI
     *  slider in {@code SettingsPanel}. */
    public void setScrollSensitivity(float v) {
        this.scrollSensitivity = Math.max(0.1f, v);
    }

    public void setReverseScroll(boolean reverse) { reverseScroll = reverse; }
    public void setRightClickPosition(String position) { rightClickPosition = position; }
    public void setPreferredFps(int fps) { preferredFps = fps; nextFrameNanos = 0; }

    private void renderTick(long time) {
        if (!rendering) return;
        float displayRate = getDisplay() == null ? 60 : getDisplay().getRefreshRate();
        int fps = preferredFps > 0 ? preferredFps : Math.round(displayRate);
        long interval = 1_000_000_000L / Math.max(1, fps);
        if (time >= nextFrameNanos) {
            requestRender();
            nextFrameNanos = nextFrameNanos == 0 || time - nextFrameNanos > interval
                    ? time + interval : nextFrameNanos + interval;
        }
        Choreographer.getInstance().postFrameCallback(frameTick);
    }

    @Override public void onPause() {
        touchActive = false;
        cancelLiftMotion();
        cancelTrackpadLongPress();
        cancelDirectPendingClick();
        if (tapTapHoldDragActive || directLeftHeld) sendButton(false);
        tapTapHoldDragActive = directLeftHeld = false;
        lastTapUpMs = 0;
        if (renderPaused) return;
        renderPaused = true;
        rendering = false;
        Choreographer.getInstance().removeFrameCallback(frameTick);
        if (hasPointerCapture()) releasePointerCapture();
        super.onPause();
    }

    @Override public void onResume() {
        super.onResume();
        renderPaused = false;
        if (!rendering) {
            rendering = true;
            nextFrameNanos = 0;
            Choreographer.getInstance().postFrameCallback(frameTick);
        }
    }

    /** Destroy SDK GL resources on the owning thread before its instance is freed. */
    public void releaseGl(Parsec old) {
        if (old == null || renderPaused) return;
        java.util.concurrent.CountDownLatch released = new java.util.concurrent.CountDownLatch(1);
        queueEvent(() -> {
            try { old.clientGLDestroy(); } finally { released.countDown(); }
        });
        try { released.await(1, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** Resolved per-tick wheel delta (base × user multiplier, rounded). */
    private int scaledTick(int ticks) {
        if (reverseScroll) ticks = -ticks;
        int out = Math.round(ticks * (float) WHEEL_TICK_BASE * scrollSensitivity);
        // Preserve sign even for very small multipliers — at least one notch
        // in the direction the user is dragging so scroll never feels dead.
        if (out == 0 && ticks != 0) out = ticks > 0 ? 1 : -1;
        return out;
    }

    /** When true, suppress the auto-tap-to-click behaviour so the user can hold
     *  an external mouse button and drag with another finger. */
    public void setExternalButtonHeld(boolean held) {
        this.externalButtonHeld = held;
        if (held) {
            cancelTrackpadLongPress();
            cancelLiftMotion();
        }
    }

    /** When true, vertical drags on the trackpad are translated to wheel ticks. */
    public void setScrollMode(boolean on) {
        this.scrollMode = on;
        this.scrollAccum = 0f;
        if (on) {
            cancelTrackpadLongPress();
            cancelLiftMotion();
        }
    }

    /** Emit a wheel event with the user's scroll-sensitivity multiplier
     *  applied. Called by the on-screen middle-button row when the user
     *  drags up/down on the M button itself. */
    public void sendScrollDelta(int ticksX, int ticksY) {
        synchronized (parsecLock) {
            if (parsecAlive && parsec != null) {
                parsec.clientSendMouseWheel(scaledTick(ticksX), scaledTick(ticksY));
            }
        }
    }

    /** Press or release a specific mouse button (used by the on-screen button row). */
    public void sendButtonExternal(int parsecButton, boolean pressed) {
        synchronized (parsecLock) {
            if (parsecAlive && parsec != null) parsec.clientSendMouseButton(parsecButton, pressed);
        }
    }

    public void setHostDimensions(int w, int h) {
        if (w > 0) this.hostWidth = w;
        if (h > 0) this.hostHeight = h;
    }

    /** Called by ParsecActivity when the visible view is resized (fold/unfold, rotation).
     *  Note: this does NOT push dimensions to Parsec directly — the GL renderer's
     *  onSurfaceChanged is the authoritative source and runs against the actual
     *  EGL surface size. Passing root dimensions here would race with that and
     *  could leave the host renderer with the wrong viewport (off-center). */
    public void onClientResize(int width, int height) {
        cancelLiftMotion();
        // Only update bookkeeping if it isn't already matching the GL side.
        if (surfaceWidth != width || surfaceHeight != height) {
            surfaceWidth = width;
            surfaceHeight = height;
        }
        // Re-center cursor to the new viewport
        cursorX = width / 2f;
        cursorY = height / 2f;
        notifyCursor(!relativeMouseMode);
    }

    /** Wipe transient input state so a fold/unfold (which can drop touch events
     *  mid-gesture) doesn't leave us with phantom held buttons, stuck scroll
     *  mode, or a frozen finger position. Releases all mouse buttons on the
     *  host side, clears scroll accumulation, and re-centers the cursor. */
    public void resetTouchState() {
        cancelTouchGestures();
        if (surfaceWidth > 0 && surfaceHeight > 0) {
            cursorX = surfaceWidth / 2f;
            cursorY = surfaceHeight / 2f;
            if (trackpadMode) {
                sendAbsoluteMotionMapped(cursorX, cursorY);
            }
        }
    }

    void cancelTouchGestures() {
        touchActive = false;
        cancelLiftMotion();
        cancelTrackpadLongPress();
        trackpadLongPressFired = false;
        cancelDirectPendingClick();
        mouseScrollX = mouseScrollY = 0;
        lastMouseButtons = 0;
        pinching = panning = false;
        zoomGesture = 0;
        scrollMode = false;
        scrollAccum = 0f;
        externalButtonHeld = false;
        downTime = 0L;
        downX = downY = 0f;
        lastX = lastY = 0f;
        twoFingerScroll = false;
        twoFingerScrollAccum = 0f;
        twoFingerLastCentroidY = 0f;
        tapTapHoldDragActive = false;
        directLeftHeld = false;
        lastTapUpMs = 0L;
        synchronized (parsecLock) {
            if (parsecAlive && parsec != null) {
                // Release all standard mouse buttons defensively.
                parsec.clientSendMouseButton(1 /* MOUSE_L */, false);
                parsec.clientSendMouseButton(2 /* MOUSE_MIDDLE */, false);
                parsec.clientSendMouseButton(3 /* MOUSE_R */, false);
            }
        }
    }

    public void renderInit() {
        setEGLContextClientVersion(2);
        setRenderer(new Renderer() {
            @Override public void onSurfaceCreated(GL10 gl10, javax.microedition.khronos.egl.EGLConfig eglConfig) {
                synchronized (parsecLock) {
                    if (parsecAlive && parsec != null) parsec.clientGLDestroy();
                }
            }
            @Override public void onSurfaceChanged(GL10 gl10, int width, int height) {
                surfaceWidth = width;
                surfaceHeight = height;
                if (cursorX == 0f && cursorY == 0f) {
                    cursorX = width / 2f;
                    cursorY = height / 2f;
                }
                synchronized (parsecLock) {
                    if (parsecAlive && parsec != null) parsec.clientSetDimensions(width, height);
                }
                notifyCursor(!relativeMouseMode);
            }
            @Override public void onDrawFrame(GL10 gl10) {
                synchronized (parsecLock) {
                    if (!parsecAlive || parsec == null) return;
                    // Drain client events (cursor mode, rumble, host clipboard)
                    // once per frame; the UI-thread IO pump reads the results.
                    parsec.clientPollEvents();
                    lastVideoRenderStatus = parsec.clientGLRenderFrame();
                    // The SDK reports OK for a new frame and a warning when it redraws the old one.
                    if (lastVideoRenderStatus == SessionStatus.OK) {
                        newVideoFrames++;
                        lastNewVideoFrameMs = SystemClock.elapsedRealtime();
                    }
                }
                framesRendered++; // for the stats-overlay FPS estimate
            }
        });
        setRenderMode(RENDERMODE_WHEN_DIRTY);
        rendering = true;
        Choreographer.getInstance().postFrameCallback(frameTick);
        setPreserveEGLContextOnPause(true);
    }

    public void shutdown() {
        rendering = false;
        Choreographer.getInstance().removeFrameCallback(frameTick);
        resetTouchState();
        synchronized (parsecLock) {
            parsecAlive = false;
            parsec = null;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        super.onTouchEvent(ev);
        if (!parsecAlive) return true;

        // External mouse / trackpad input (Bluetooth, USB, DeX, ChromeOS) —
        // route to a dedicated handler so right-click + middle-click +
        // wheel land on the right host buttons.
        if (isMouseSource(ev)) return handleMouseTouchEvent(ev);

        int action = ev.getActionMasked();
        updateTouchActive(action);
        if (action == MotionEvent.ACTION_DOWN) {
            zoomGesture = 0;
        }
        if (zoomEnabled && !relativeMouseMode) {
            if (action == MotionEvent.ACTION_POINTER_DOWN && ev.getPointerCount() == 2)
                pinchSpan = distance(ev);
            if (action == MotionEvent.ACTION_MOVE && ev.getPointerCount() == 2 && zoomGesture == 0) {
                float spanChange = Math.abs(distance(ev) - pinchSpan);
                float travel = Math.abs(centroidX(ev) - twoFingerDownCentroidX)
                        + Math.abs(centroidY(ev) - twoFingerDownCentroidY);
                if (spanChange > Math.max(12, pinchSpan * 0.08f)) zoomGesture = 2;
                else if (travel > 12) zoomGesture = 1;
                else return true;
            }
            if (zoomGesture != 1) scaleDetector.onTouchEvent(ev);
            if (zoomGesture == 2) {
                cancelDirectPendingClick();
                if (directLeftHeld || tapTapHoldDragActive) sendButton(false);
                directLeftHeld = tapTapHoldDragActive = twoFingerScroll = false;
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    pinching = false;
                    zoomGesture = 0;
                }
                return true;
            }
        }
        return relativeMouseMode || trackpadMode ? onTrackpadEvent(ev, trackpadMode) : onDirectTouchEvent(ev);
    }

    private void updateTouchActive(int action) {
        if (action == MotionEvent.ACTION_DOWN) touchActive = true;
        else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) touchActive = false;
    }

    void onOverlayTrackpadTouch(MotionEvent event) {
        if (!parsecAlive) return;
        // The overlay is a sibling of the video view. Convert its coordinates
        // as Android does for gestures dispatched directly to the scaled view.
        event.offsetLocation(-getLeft(), -getTop());
        if (getMatrix().invert(overlayTouchTransform) && !overlayTouchTransform.isIdentity()) {
            event.transform(overlayTouchTransform);
        }
        updateTouchActive(event.getActionMasked());
        onTrackpadEvent(event, true);
    }

    private float distance(MotionEvent event) {
        return (float) Math.hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1));
    }

    private void followCursor() {
        if (zoom > 1.001f) {
            panX = getWidth() / 2f - cursorX * zoom;
            panY = getHeight() / 2f - cursorY * zoom;
            clampPanAndApply();
        }
    }

    private void cancelLiftMotion() {
        removeCallbacks(commitLiftMotion);
        liftMotionPending = liftGuardArmed = false;
        liftPendingX = liftPendingY = 0;
    }

    private void flushLiftMotion() {
        removeCallbacks(commitLiftMotion);
        liftMotionPending = false;
        float dx = liftPendingX, dy = liftPendingY;
        liftPendingX = liftPendingY = 0;
        if (touchActive && parsecAlive && (dx != 0 || dy != 0)) moveTrackpadCursor(dx, dy);
    }

    private void moveTrackpadCursor(float dx, float dy) {
        cursorX = clamp(cursorX + dx * sensitivity, 0, surfaceWidth - 1);
        cursorY = clamp(cursorY + dy * sensitivity, 0, surfaceHeight - 1);
        if (relativeMouseMode) {
            sendRelativeMotion(dx, dy);
            notifyCursor(false);
        } else {
            followCursor();
            sendAbsoluteMotionMapped(cursorX, cursorY);
        }
    }

    void moveCursorFromOverlay(float dx, float dy) {
        if (relativeMouseMode) {
            sendRelativeMotion(dx, dy);
        } else if (surfaceWidth > 0 && surfaceHeight > 0) {
            // The overlay is outside the video view's zoom transform.
            moveTrackpadCursor(dx / zoom, dy / zoom);
        }
    }

    private float panLastCx = 0f, panLastCy = 0f;

    /** Send a relative (pointer-lock) motion delta to the host. */
    private void sendRelativeMotion(float dx, float dy) {
        int rx = Math.round(dx * sensitivity);
        int ry = Math.round(dy * sensitivity);
        if (rx == 0 && ry == 0) return;
        synchronized (parsecLock) {
            if (parsecAlive && parsec != null) parsec.clientSendMouseMotion(true, rx, ry);
        }
    }

    /** Last-seen mouse button bitmask (BUTTON_PRIMARY, BUTTON_SECONDARY, ...).
     *  We diff against the new state on each event so left→right transitions
     *  generate one release + one press, never a stuck button. */
    private int lastMouseButtons = 0;

    /** Monotonic count of rendered frames; the stats overlay diffs this each
     *  second to estimate FPS. */
    private volatile long framesRendered = 0;
    public long framesRenderedSnapshot() { return framesRendered; }

    /** When true, the host has requested relative (pointer-lock / FPS) mouse
     *  mode: touch + hardware-mouse movement is sent as signed deltas via
     *  clientSendMouseMotion(true, dx, dy) instead of absolute coordinates,
     *  and the local cursor is hidden (the host draws its own). Toggled by the
     *  activity's IO pump from Parsec.clientGetCursorRelative(). */
    private volatile boolean relativeMouseMode = false;
    public void setRelativeMouseMode(boolean on) {
        if (relativeMouseMode != on) cancelLiftMotion();
        relativeMouseMode = on;
        if (on && isAttachedToWindow() && hasWindowFocus()) requestPointerCapture();
        else if (!on && hasPointerCapture()) releasePointerCapture();
        notifyCursor(!on);
    }

    public void restoreCursor(float x, float y) {
        cursorX = clamp(x, 0, Math.max(0, surfaceWidth - 1));
        cursorY = clamp(y, 0, Math.max(0, surfaceHeight - 1));
        notifyCursor(!relativeMouseMode);
    }

    @Override public boolean onCapturedPointerEvent(MotionEvent event) {
        if (isMouseSource(event)) return handleMouseTouchEvent(event);
        return super.onCapturedPointerEvent(event);
    }
    public boolean isRelativeMouseMode() { return relativeMouseMode; }
    public boolean isCursorLocallyControlled() { return touchActive; }

    @Override
    public boolean onGenericMotionEvent(MotionEvent ev) {
        if (!parsecAlive) return false;
        if (!isMouseSource(ev)) return super.onGenericMotionEvent(ev);
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_HOVER_MOVE
                || action == MotionEvent.ACTION_HOVER_ENTER
                || action == MotionEvent.ACTION_HOVER_EXIT) {
            if (relativeMouseMode) {
                // Pointer-lock: send the hardware mouse delta. RELATIVE-source
                // devices report deltas in X/Y directly; absolute-source mice
                // are diffed against the last position.
                sendHardwareMouseRelative(ev);
            } else {
                sendAbsoluteMotionMapped(ev.getX(), ev.getY());
                lastMouseRawX = ev.getX();
                lastMouseRawY = ev.getY();
            }
            return true;
        }
        if (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE)
            return handleMouseTouchEvent(ev);
        if (action == MotionEvent.ACTION_SCROLL) {
            float vs = ev.getAxisValue(MotionEvent.AXIS_VSCROLL);
            float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL);
            // Parsec wheel y is "positive = scroll down", Android VSCROLL is
            // "positive = away from user = scroll up", so we invert.
            mouseScrollY -= vs;
            mouseScrollX += hs;
            int ticksY = (int) mouseScrollY;
            int ticksX = (int) mouseScrollX;
            mouseScrollY -= ticksY;
            mouseScrollX -= ticksX;
            if (ticksY != 0 || ticksX != 0) {
                sendWheel(scaledTick(ticksX), scaledTick(ticksY));
            }
            return true;
        }
        return super.onGenericMotionEvent(ev);
    }

    private float lastMouseRawX = 0f, lastMouseRawY = 0f;

    /** Emit a relative motion delta from a hardware-mouse event for pointer-lock. */
    private void sendHardwareMouseRelative(MotionEvent ev) {
        float dx, dy;
        if ((ev.getSource() & InputDevice.SOURCE_MOUSE_RELATIVE)
                == InputDevice.SOURCE_MOUSE_RELATIVE) {
            // Relative-source device: X/Y already carry the delta.
            dx = ev.getX();
            dy = ev.getY();
        } else {
            dx = ev.getX() - lastMouseRawX;
            dy = ev.getY() - lastMouseRawY;
            lastMouseRawX = ev.getX();
            lastMouseRawY = ev.getY();
        }
        int rx = Math.round(dx);
        int ry = Math.round(dy);
        if (rx == 0 && ry == 0) return;
        synchronized (parsecLock) {
            if (parsecAlive && parsec != null) parsec.clientSendMouseMotion(true, rx, ry);
        }
    }

    /** Handle a SOURCE_MOUSE touch event: position update + edge-triggered
     *  button press/release. */
    private boolean handleMouseTouchEvent(MotionEvent ev) {
        // Position update — relative delta under pointer-lock, else absolute.
        if (relativeMouseMode) {
            sendHardwareMouseRelative(ev);
        } else {
            sendAbsoluteMotionMapped(ev.getX(), ev.getY());
            lastMouseRawX = ev.getX();
            lastMouseRawY = ev.getY();
        }

        int now = ev.getButtonState();
        int changed = now ^ lastMouseButtons;
        if (changed != 0) {
            dispatchMouseButton(changed, now, MotionEvent.BUTTON_PRIMARY,
                    1 /* MOUSE_L */);
            dispatchMouseButton(changed, now, MotionEvent.BUTTON_SECONDARY,
                    3 /* MOUSE_R */);
            dispatchMouseButton(changed, now, MotionEvent.BUTTON_TERTIARY,
                    2 /* MOUSE_MIDDLE */);
            dispatchMouseButton(changed, now, MotionEvent.BUTTON_BACK, 4);
            dispatchMouseButton(changed, now, MotionEvent.BUTTON_FORWARD, 5);
            lastMouseButtons = now;
        }
        return true;
    }

    private void dispatchMouseButton(int changed, int now, int androidMask,
                                     int parsecButton) {
        if ((changed & androidMask) == 0) return;
        boolean pressed = (now & androidMask) != 0;
        synchronized (parsecLock) {
            if (parsecAlive && parsec != null) {
                parsec.clientSendMouseButton(parsecButton, pressed);
            }
        }
    }

    private static boolean isMouseSource(MotionEvent ev) {
        int s = ev.getSource();
        return (s & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
            || (s & InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE;
    }

    private boolean onDirectTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        int pointers = ev.getPointerCount();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                final float x = ev.getX();
                final float y = ev.getY();
                cursorX = x; cursorY = y;
                // Defer the actual click + position-send briefly so a quick
                // second finger landing within DIRECT_CLICK_DEFER_MS can
                // cancel it. Prevents a stray click+drag at the start of a
                // 2-finger scroll gesture in direct mode.
                cancelDirectPendingClick();
                directPendingClick = () -> {
                    if (directPendingClick == null) return;
                    directPendingClick = null;
                    sendAbsoluteMotionMapped(x, y);
                    sendButton(true);
                    directLeftHeld = true;
                };
                postDelayed(directPendingClick, DIRECT_CLICK_DEFER_MS);
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                // Second finger joined — enter two-finger scroll mode. If a
                // direct-mode click was still pending we cancel it cleanly so
                // the host never sees the press. If it had already fired,
                // release the held button so we don't drag-select.
                cancelDirectPendingClick();
                if (directLeftHeld) {
                    sendButton(false);
                    directLeftHeld = false;
                }
                beginTwoFingerScroll(ev);
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (twoFingerScroll && pointers >= 2) {
                    updateTwoFingerScroll(ev);
                } else if (!twoFingerScroll && directPendingClick == null) {
                    float x = ev.getX();
                    float y = ev.getY();
                    cursorX = x; cursorY = y;
                    sendAbsoluteMotionMapped(x, y);
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                // Stay in scroll mode until the LAST finger lifts — bouncing
                // back to drag mid-gesture causes spurious clicks.
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (twoFingerScroll) {
                    if (action == MotionEvent.ACTION_UP) maybeFireTwoFingerTap(ev, true);
                    twoFingerScroll = false;
                } else if (directLeftHeld) {
                    sendButton(false);
                    directLeftHeld = false;
                } else if (directPendingClick != null) {
                    // Very fast tap that lifted before the defer window: fire
                    // a synchronous click+release at the touch position so
                    // the user still gets a click.
                    final float x = ev.getX();
                    final float y = ev.getY();
                    cancelDirectPendingClick();
                    if (action == MotionEvent.ACTION_CANCEL) return true;
                    sendAbsoluteMotionMapped(x, y);
                    sendButton(true);
                    sendButton(false);
                }
                return true;
            }
        }
        return true;
    }

    private void cancelDirectPendingClick() {
        if (directPendingClick != null) {
            removeCallbacks(directPendingClick);
            directPendingClick = null;
        }
    }

    private void cancelTrackpadLongPress() {
        if (trackpadPendingLongPress != null) {
            removeCallbacks(trackpadPendingLongPress);
            trackpadPendingLongPress = null;
        }
    }

    private boolean onTrackpadEvent(MotionEvent ev, boolean longPressForRightClick) {
        int action = ev.getActionMasked();
        int pointers = ev.getPointerCount();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                cancelLiftMotion();
                lastTouchMotionTime = ev.getEventTime();
                cancelTrackpadLongPress();
                trackpadLongPressFired = false;
                twoFingerScroll = false;
                lastX = ev.getX();
                lastY = ev.getY();
                downX = lastX;
                downY = lastY;
                downTime = ev.getEventTime();
                tapMoved = false;
                // Snapshot the cursor so we can roll it back if a second
                // finger lands and turns this into a 2-finger scroll.
                gestureStartCursorX = cursorX;
                gestureStartCursorY = cursorY;
                notifyCursor(true);

                // Tap-tap-hold drag: if this DOWN follows a quick recent tap-up
                // near the same spot, engage left-button drag for this gesture.
                long sinceLastTap = downTime - lastTapUpMs;
                double distFromLastTap = Math.hypot(downX - lastTapUpX, downY - lastTapUpY);
                if (lastTapUpMs > 0
                        && sinceLastTap >= 0 && sinceLastTap <= ViewConfiguration.getDoubleTapTimeout()
                        && distFromLastTap <= doubleTapSlop
                        && !externalButtonHeld && !scrollMode) {
                    tapTapHoldDragActive = true;
                    sendButton(true);
                }
                // Consume the trigger either way so a slow third tap doesn't
                // re-engage drag.
                lastTapUpMs = 0L;
                if (longPressForRightClick && !tapTapHoldDragActive && !externalButtonHeld && !scrollMode) {
                    trackpadPendingLongPress = () -> {
                        trackpadPendingLongPress = null;
                        if (!touchActive || tapMoved || twoFingerScroll || tapTapHoldDragActive
                                || externalButtonHeld || scrollMode) return;
                        trackpadLongPressFired = true;
                        sendRightClick();
                    };
                    postDelayed(trackpadPendingLongPress, ViewConfiguration.getLongPressTimeout());
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                cancelLiftMotion();
                cancelTrackpadLongPress();
                // Second finger → two-finger scroll. If a tap-tap-hold drag was
                // in progress, release the left button so we don't drag-select.
                if (tapTapHoldDragActive) {
                    sendButton(false);
                    tapTapHoldDragActive = false;
                }
                // Restore the cursor to where the gesture started so the brief
                // one-finger drift before finger 2 landed doesn't leak through
                // to the host as a small mouse move.
                cursorX = gestureStartCursorX;
                cursorY = gestureStartCursorY;
                sendAbsoluteMotionMapped(cursorX, cursorY);
                beginTwoFingerScroll(ev);
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (twoFingerScroll) {
                    // Stays engaged for the entire gesture even after one
                    // finger has lifted. Without this, the intermediate MOVE
                    // event between ACTION_POINTER_UP and ACTION_UP would
                    // compute dx = currentX - lastX where lastX was set at
                    // ACTION_DOWN before any scroll happened — leaking the
                    // full finger travel as a final cursor jump.
                    if (pointers >= 2) updateTwoFingerScroll(ev);
                    return true;
                }
                float dx = ev.getX() - lastX;
                float dy = ev.getY() - lastY;
                if (liftOffProtection && !relativeMouseMode && !scrollMode
                        && !externalButtonHeld && !tapTapHoldDragActive
                        && !liftGuardArmed && ev.getEventTime() - lastTouchMotionTime >= LIFT_QUIET_MS) {
                    liftGuardArmed = true;
                    liftGuardOriginX = lastX;
                    liftGuardOriginY = lastY;
                }
                if (dx != 0 || dy != 0) lastTouchMotionTime = ev.getEventTime();
                if (Math.hypot(ev.getX() - downX, ev.getY() - downY) > tapSlop) {
                    tapMoved = true;
                    cancelTrackpadLongPress();
                }
                lastX = ev.getX();
                lastY = ev.getY();
                if (scrollMode) {
                    // Middle-button scroll mode: vertical drag → wheel ticks.
                    scrollAccum += dy;
                    int ticks = (int) (scrollAccum / SCROLL_PX_PER_TICK);
                    if (ticks != 0) {
                        scrollAccum -= ticks * SCROLL_PX_PER_TICK;
                        // Parsec wheel: positive y = scroll down (SDK header).
                        sendWheel(0, scaledTick(ticks));
                    }
                } else {
                    if (liftGuardArmed) {
                        liftPendingX += dx;
                        liftPendingY += dy;
                        if (Math.hypot(lastX - liftGuardOriginX, lastY - liftGuardOriginY) > liftGuardRadius) {
                            flushLiftMotion();
                            liftGuardArmed = false;
                        } else if (!liftMotionPending && (dx != 0 || dy != 0)) {
                            liftMotionPending = true;
                            postDelayed(commitLiftMotion, LIFT_HOLD_MS);
                        }
                    } else {
                        moveTrackpadCursor(dx, dy);
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                // Sync lastX/Y to whichever finger remains so if scroll mode
                // somehow ends mid-gesture, a subsequent MOVE doesn't fire a
                // huge cursor jump from stale ACTION_DOWN coordinates.
                int upIdx = ev.getActionIndex();
                int remainingIdx = upIdx == 0 ? 1 : 0;
                if (remainingIdx < ev.getPointerCount()) {
                    lastX = ev.getX(remainingIdx);
                    lastY = ev.getY(remainingIdx);
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                cancelLiftMotion();
                cancelTrackpadLongPress();
                if (twoFingerScroll) {
                    if (!trackpadLongPressFired) maybeFireTwoFingerTap(ev, false);
                    twoFingerScroll = false;
                    return true;
                }
                if (trackpadLongPressFired) return true;
                if (tapTapHoldDragActive) {
                    sendButton(false);
                    tapTapHoldDragActive = false;
                    return true;
                }
                long dt = ev.getEventTime() - downTime;
                float totalDx = ev.getX() - downX;
                float totalDy = ev.getY() - downY;
                boolean moved = tapMoved || Math.hypot(totalDx, totalDy) > tapSlop;
                // Tap-to-click is suppressed while an external mouse button is held
                // (the user is mid-click-drag) and while in scroll mode.
                if (!moved && dt < ViewConfiguration.getLongPressTimeout() && !externalButtonHeld && !scrollMode) {
                    sendButton(true);
                    sendButton(false);
                    // Remember this tap so a quick follow-up tap-and-hold can
                    // promote into a click-drag gesture.
                    lastTapUpMs = ev.getEventTime();
                    lastTapUpX = ev.getX();
                    lastTapUpY = ev.getY();
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                cancelLiftMotion();
                cancelTrackpadLongPress();
                trackpadLongPressFired = false;
                if (twoFingerScroll) twoFingerScroll = false;
                if (tapTapHoldDragActive) {
                    sendButton(false);
                    tapTapHoldDragActive = false;
                }
                return true;
        }
        return true;
    }

    private void beginTwoFingerScroll(MotionEvent ev) {
        firstFingerX = ev.getX(0);
        firstFingerY = ev.getY(0);
        secondFingerX = ev.getX(1);
        secondFingerY = ev.getY(1);
        twoFingerScroll = true;
        twoFingerScrollAccum = 0f;
        twoFingerScrollAccumX = 0f;
        twoFingerScrollFired = false;
        twoFingerLastCentroidY = centroidY(ev);
        twoFingerLastCentroidX = centroidX(ev);
        twoFingerDownTime = ev.getEventTime();
        twoFingerDownCentroidY = twoFingerLastCentroidY;
        twoFingerDownCentroidX = twoFingerLastCentroidX;
    }

    private void updateTwoFingerScroll(MotionEvent ev) {
        float cy = centroidY(ev);
        float cx = centroidX(ev);
        float dy = cy - twoFingerLastCentroidY;
        float dx = cx - twoFingerLastCentroidX;
        twoFingerLastCentroidY = cy;
        twoFingerLastCentroidX = cx;
        twoFingerScrollAccum += dy;
        twoFingerScrollAccumX += dx;
        int ticksY = (int) (twoFingerScrollAccum  / SCROLL_PX_PER_TICK);
        int ticksX = (int) (twoFingerScrollAccumX / SCROLL_PX_PER_TICK);
        if (ticksY != 0 || ticksX != 0) {
            twoFingerScrollAccum  -= ticksY * SCROLL_PX_PER_TICK;
            twoFingerScrollAccumX -= ticksX * SCROLL_PX_PER_TICK;
            // Parsec wheel.x: positive = scroll right; wheel.y: positive = down
            sendWheel(scaledTick(ticksX), scaledTick(ticksY));
            twoFingerScrollFired = true;
        }
    }

    /** Emit a right-click if the just-ended two-finger gesture qualifies as a
     *  tap (short duration, minimal centroid drift, no wheel ticks fired).
     *  Matches Windows precision touchpad / macOS secondary-click. */
    private void maybeFireTwoFingerTap(MotionEvent ev, boolean absoluteClick) {
        if (twoFingerScrollFired) return;
        long dt = ev.getEventTime() - twoFingerDownTime;
        if (dt > TWO_FINGER_TAP_MAX_MS) return;
        float totalDx = Math.abs(twoFingerLastCentroidX - twoFingerDownCentroidX);
        float totalDy = Math.abs(twoFingerLastCentroidY - twoFingerDownCentroidY);
        if (totalDx + totalDy > TWO_FINGER_TAP_SLOP_PX) return;
        if (absoluteClick) {
            float x = Settings.RIGHTCLICK_SECOND.equals(rightClickPosition) ? secondFingerX
                    : Settings.RIGHTCLICK_MIDDLE.equals(rightClickPosition) ? (firstFingerX + secondFingerX) / 2 : firstFingerX;
            float y = Settings.RIGHTCLICK_SECOND.equals(rightClickPosition) ? secondFingerY
                    : Settings.RIGHTCLICK_MIDDLE.equals(rightClickPosition) ? (firstFingerY + secondFingerY) / 2 : firstFingerY;
            sendAbsoluteMotionMapped(x, y);
        }
        sendRightClick();
    }

    private void sendRightClick() {
        synchronized (parsecLock) {
            if (parsecAlive && parsec != null) {
                parsec.clientSendMouseButton(3 /* MOUSE_R */, true);
                parsec.clientSendMouseButton(3 /* MOUSE_R */, false);
            }
        }
    }

    private float centroidY(MotionEvent ev) {
        int n = ev.getPointerCount();
        if (n <= 0) return 0f;
        float sum = 0f;
        for (int i = 0; i < n; i++) sum += ev.getY(i);
        return sum / n;
    }

    private float centroidX(MotionEvent ev) {
        int n = ev.getPointerCount();
        if (n <= 0) return 0f;
        float sum = 0f;
        for (int i = 0; i < n; i++) sum += ev.getX(i);
        return sum / n;
    }

    private float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /**
     * Absolute mouse motion in Parsec's SDK is interpreted in the client-window
     * coordinate space configured via ParsecClientSetDimensions — NOT the host's
     * native desktop resolution. Parsec handles the host-side mapping internally,
     * so we just forward the raw client coordinates to get 1:1 behaviour.
     */
    private void sendAbsoluteMotionMapped(float clientX, float clientY) {
        int w = surfaceWidth > 0 ? surfaceWidth : 1;
        int h = surfaceHeight > 0 ? surfaceHeight : 1;
        cursorX = clamp(clientX, 0, w - 1);
        cursorY = clamp(clientY, 0, h - 1);
        sendAbsoluteMotion((int) cursorX, (int) cursorY);
        notifyCursor(!relativeMouseMode);
    }

    private void sendAbsoluteMotion(int x, int y) {
        synchronized (parsecLock) {
            if (parsecAlive && parsec != null) parsec.clientSendMouseMotion(false, x, y);
        }
    }

    private void sendButton(boolean pressed) {
        synchronized (parsecLock) {
            if (parsecAlive && parsec != null) parsec.clientSendMouseButton(parsec.MOUSE_L, pressed);
        }
    }

    private void sendWheel(int x, int y) {
        synchronized (parsecLock) {
            if (parsecAlive && parsec != null) parsec.clientSendMouseWheel(x, y);
        }
    }

    private void notifyCursor(final boolean visible) {
        if (trackpadListener == null) return;
        final float x = cursorX;
        final float y = cursorY;
        post(new Runnable() {
            @Override public void run() {
                if (trackpadListener != null) trackpadListener.onTrackpadCursorChanged(
                        getX() + x * zoom, getY() + y * zoom, visible && !relativeMouseMode);
            }
        });
    }
}
