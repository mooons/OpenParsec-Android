package com.example.parsecdemo;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.DrawableRes;

import com.google.android.material.card.MaterialCardView;

import java.util.List;

/**
 * Draggable in-session settings button. Built from the same primitives as
 * the {@link DebugGrid} tiles — a plain {@link FrameLayout} with a solid
 * {@link GradientDrawable} background — to guarantee it renders in the same
 * compositing layer as every other view and never clips against the
 * GLSurfaceView.
 */
public final class SessionFab {

    public interface MenuItemAction { void run(); }

    public static final class Item {
        public final String label;
        @DrawableRes public final int icon;
        public final MenuItemAction action;
        public final boolean highlight;
        public Item(String label, @DrawableRes int icon, boolean highlight, MenuItemAction action) {
            this.label = label;
            this.icon = icon;
            this.highlight = highlight;
            this.action = action;
        }
        public Item(String label, @DrawableRes int icon, MenuItemAction action) { this(label, icon, false, action); }
    }

    private final Activity activity;
    private final FrameLayout root;
    private final FrameLayout fab;
    private List<Item> items;
    private FrameLayout menu;
    private boolean menuOpen = false;

    private static final int FAB_SIZE_DP = 56;
    private static final int EDGE_PAD_DP = 16;
    private static final int TAP_SLOP_DP = 8;

    private float touchOffsetX, touchOffsetY;
    private float downRawX, downRawY;
    private boolean dragging = false;
    private long downTimeMs;
    private boolean dockRight = true;
    private float dockHeight = 1f / 3;

    public SessionFab(Activity activity, FrameLayout root, List<Item> items) {
        this.activity = activity;
        this.root = root;
        this.items = items;

        // Plain FrameLayout with an oval background — same primitives the
        // DebugGrid uses, which renders correctly at every screen position.
        FrameLayout container = new FrameLayout(activity);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(MaterialUi.color(activity,
                com.google.android.material.R.attr.colorPrimaryContainer));
        container.setBackground(bg);
        container.setClickable(true);
        container.setFocusable(true);

        ImageView icon = new ImageView(activity);
        icon.setImageResource(R.drawable.ic_tune);
        icon.setImageTintList(ColorStateList.valueOf(MaterialUi.color(activity,
                com.google.android.material.R.attr.colorOnPrimaryContainer)));
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        FrameLayout.LayoutParams iconLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER);
        int p = dp(14);
        iconLp.setMargins(p, p, p, p);
        container.addView(icon, iconLp);

        this.fab = container;

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(FAB_SIZE_DP), dp(FAB_SIZE_DP));
        lp.gravity = Gravity.TOP | Gravity.START;
        root.addView(fab, lp);

        root.post(this::resetPosition);

        fab.setOnTouchListener((v, ev) -> onFabTouch(ev));
    }

    public void setVisible(boolean visible) {
        fab.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) hideMenu();
    }

    public void setItems(List<Item> items) {
        hideMenu();
        this.items = items;
    }

    /** Snap the FAB back to a known-good visible position. Used as a recovery
     *  hatch (e.g. invoked by the activity's 4-finger tap) in case the FAB
     *  ends up offscreen after a rotation, fold, or other layout change. */
    public void resetPosition() {
        hideMenu();
        Runnable apply = () -> {
            int rw = root.getWidth();
            int rh = root.getHeight();
            if (rw <= 0 || rh <= 0) { root.post(this::resetPosition); return; }
            dockRight = true;
            dockHeight = (rh / 3f) / Math.max(1, rh - fab.getHeight());
            reclampPosition();
        };
        if (root.getWidth() == 0 || root.getHeight() == 0) root.post(apply);
        else apply.run();
    }

    public void reclampPosition() {
        hideMenu();
        if (root.getWidth() <= 0 || root.getHeight() <= 0) return;
        float maxX = Math.max(0, root.getWidth() - fab.getWidth());
        float maxY = Math.max(0, root.getHeight() - fab.getHeight());
        float padX = Math.min(dp(EDGE_PAD_DP), maxX / 2);
        float padY = Math.min(dp(EDGE_PAD_DP), maxY / 2);
        fab.setX(dockRight ? maxX - padX : padX);
        fab.setY(Math.max(padY, Math.min(dockHeight * maxY, maxY - padY)));
    }

    public void reveal() {
        setVisible(true);
        if (!menuOpen) showMenu();
    }

    public boolean isMenuOpen() { return menuOpen; }

    public void hideMenu() {
        if (menu != null) {
            root.removeView(menu);
            menu = null;
        }
        menuOpen = false;
    }

    private boolean onFabTouch(MotionEvent ev) {
        switch (ev.getAction()) {
            case MotionEvent.ACTION_DOWN:
                touchOffsetX = ev.getRawX() - fab.getX();
                touchOffsetY = ev.getRawY() - fab.getY();
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                downTimeMs = System.currentTimeMillis();
                dragging = false;
                // Do NOT hideMenu() here. Hiding on every DOWN flipped
                // menuOpen to false so the toggleMenu() in ACTION_UP always
                // saw a closed menu and re-opened it, making a second FAB
                // tap fail to dismiss. We let ACTION_UP do the real toggle.
                return true;
            case MotionEvent.ACTION_MOVE: {
                float nx = ev.getRawX() - touchOffsetX;
                float ny = ev.getRawY() - touchOffsetY;
                float dragDist = Math.abs(ev.getRawX() - downRawX) + Math.abs(ev.getRawY() - downRawY);
                if (dragDist > dp(TAP_SLOP_DP)) {
                    if (!dragging) {
                        dragging = true;
                        // Dragging the FAB closes the menu; tapping just toggles.
                        hideMenu();
                    }
                }
                if (dragging) {
                    float maxX = root.getWidth() - fab.getWidth();
                    float maxY = root.getHeight() - fab.getHeight();
                    nx = Math.max(0, Math.min(nx, maxX));
                    ny = Math.max(0, Math.min(ny, maxY));
                    fab.setX(nx);
                    fab.setY(ny);
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                long dt = System.currentTimeMillis() - downTimeMs;
                if (!dragging && dt < 400) {
                    toggleMenu();
                } else {
                    snapToNearestEdge();
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                snapToNearestEdge();
                return true;
        }
        return false;
    }

    private void snapToNearestEdge() {
        float cx = fab.getX() + fab.getWidth() / 2f;
        dockRight = cx >= root.getWidth() / 2f;
        dockHeight = Math.max(0, Math.min(1,
                fab.getY() / Math.max(1, root.getHeight() - fab.getHeight())));
        reclampPosition();
    }

    private void toggleMenu() {
        if (menuOpen) { hideMenu(); return; }
        showMenu();
    }

    private void showMenu() {
        if (items == null || items.isEmpty()) return;

        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(6);
        list.setPadding(pad, pad, pad, pad);

        for (final Item it : items) {
            TextView t = new TextView(activity);
            t.setText(it.label);
            int color = it.highlight
                    ? MaterialUi.color(activity, com.google.android.material.R.attr.colorError)
                    : MaterialUi.color(activity, com.google.android.material.R.attr.colorOnSurface);
            t.setTextColor(color);
            t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            t.setGravity(Gravity.CENTER_VERTICAL);
            t.setMinHeight(dp(48));
            t.setPaddingRelative(dp(14), dp(8), dp(16), dp(8));
            Drawable icon = activity.getDrawable(it.icon);
            if (icon != null) {
                icon = icon.mutate();
                icon.setTint(color);
                icon.setBounds(0, 0, dp(22), dp(22));
                t.setCompoundDrawablesRelative(icon, null, null, null);
                t.setCompoundDrawablePadding(dp(12));
            }
            t.setClickable(true);
            t.setFocusable(true);
            t.setOnClickListener(v -> {
                hideMenu();
                if (it.action != null) it.action.run();
            });
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            list.addView(t, ilp);
        }

        // Wrap the list in a plain FrameLayout with a rounded background to
        // match the rendering primitives used by the FAB and DebugGrid.
        FrameLayout menuContainer = new FrameLayout(activity);
        GradientDrawable menuBg = new GradientDrawable();
        menuBg.setShape(GradientDrawable.RECTANGLE);
        menuBg.setColor(MaterialUi.color(activity,
                com.google.android.material.R.attr.colorSurfaceContainerHigh));
        menuBg.setCornerRadius(dp(20));
        menuContainer.setBackground(menuBg);
        android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
        scroll.addView(list);
        menuContainer.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Math.min(dp(items.size() * 48 + 12),
                Math.max(dp(96), root.getHeight() - dp(32)))));
        menu = menuContainer;
        root.addView(menu, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        menu.getViewTreeObserver().addOnGlobalLayoutListener(
            new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                menu.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                positionMenuAdaptive();
            }
        });
        menuOpen = true;
    }

    private void positionMenuAdaptive() {
        int rw = root.getWidth();
        int rh = root.getHeight();
        int mw = menu.getWidth();
        int mh = menu.getHeight();
        float fx = fab.getX();
        float fy = fab.getY();
        int fw = fab.getWidth();
        int fh = fab.getHeight();
        float fabCx = fx + fw / 2f;
        float fabCy = fy + fh / 2f;
        int gap = dp(12);

        float leftRoom = fx;
        float rightRoom = rw - (fx + fw);
        float menuX;
        boolean placedLaterally = false;
        if (rightRoom >= mw + gap && rightRoom >= leftRoom) {
            menuX = fx + fw + gap;
            placedLaterally = true;
        } else if (leftRoom >= mw + gap) {
            menuX = fx - mw - gap;
            placedLaterally = true;
        } else {
            menuX = Math.max(gap, Math.min(rw - mw - gap, fabCx - mw / 2f));
        }

        float menuY;
        if (placedLaterally) {
            menuY = fabCy - mh / 2f;
            menuY = Math.max(gap, Math.min(menuY, rh - mh - gap));
        } else {
            float topRoom = fy;
            float bottomRoom = rh - (fy + fh);
            if (bottomRoom >= mh + gap && bottomRoom >= topRoom) {
                menuY = fy + fh + gap;
            } else {
                menuY = fy - mh - gap;
            }
            menuY = Math.max(gap, Math.min(menuY, rh - mh - gap));
        }

        menu.setX(menuX);
        menu.setY(menuY);
    }

    private int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }
}
