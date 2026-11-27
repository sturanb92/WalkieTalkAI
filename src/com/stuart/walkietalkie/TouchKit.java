package com.stuart.walkietalkie;

import android.content.res.ColorStateList;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.MotionEvent;
import android.view.TouchDelegate;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Press feedback and minimum touch size for every tappable view under a root.
 * Rescans on each layout pass, so views built later are covered too.
 */
final class TouchKit {
    private TouchKit() { }

    private static final WeakHashMap<View, Boolean> RIPPLED = new WeakHashMap<View, Boolean>();

    static void install(final View root, final int minTouchPx) {
        root.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            public void onGlobalLayout() { scan(root, minTouchPx); }
        });
    }

    private static void scan(View root, int minPx) {
        Map<ViewGroup, List<TouchDelegate>> delegates = new HashMap<ViewGroup, List<TouchDelegate>>();
        walk(root, minPx, delegates);
        for (Map.Entry<ViewGroup, List<TouchDelegate>> e : delegates.entrySet()) {
            e.getKey().setTouchDelegate(new Multi(e.getKey(), e.getValue()));
        }
    }

    private static void walk(View v, int minPx, Map<ViewGroup, List<TouchDelegate>> out) {
        if (v.isClickable() && v.getVisibility() == View.VISIBLE && !(v instanceof android.widget.EditText)) {
            addRipple(v);
            if (v.getHeight() > 0 && (v.getHeight() < minPx || v.getWidth() < minPx)) expand(v, minPx, out);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) walk(g.getChildAt(i), minPx, out);
        }
    }

    // Ripple in the view's own shape, so rounded chips stay rounded.
    private static void addRipple(View v) {
        if (RIPPLED.containsKey(v) || v.getForeground() != null) return;
        Drawable bg = v.getBackground();
        Drawable mask = (bg instanceof GradientDrawable && bg.getConstantState() != null)
                ? bg.getConstantState().newDrawable().mutate() : new ColorDrawable(0xFFFFFFFF);
        if (mask instanceof GradientDrawable) ((GradientDrawable) mask).setColor(0xFFFFFFFF);
        v.setForeground(new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), null, mask));
        RIPPLED.put(v, Boolean.TRUE);
    }

    // Grow the hit area (not the visual) to minPx, delegated from the nearest
    // ancestor big enough to receive the touch.
    private static void expand(View v, int minPx, Map<ViewGroup, List<TouchDelegate>> out) {
        Rect r = new Rect();
        v.getDrawingRect(r);
        int padY = Math.max(0, (minPx - r.height()) / 2), padX = Math.max(0, (minPx - r.width()) / 2);
        r.inset(-padX, -padY);
        View p = (View) v.getParent();
        ViewGroup host = null;
        while (p instanceof ViewGroup) {
            host = (ViewGroup) p;
            if (p.getHeight() >= minPx && p.getWidth() >= minPx) break;
            p = (View) p.getParent();
        }
        if (host == null) return;
        host.offsetDescendantRectToMyCoords(v, r);
        List<TouchDelegate> list = out.get(host);
        if (list == null) { list = new ArrayList<TouchDelegate>(); out.put(host, list); }
        list.add(new TouchDelegate(r, v));
    }

    /** One host, several delegates; the first whose area holds the touch wins. */
    private static final class Multi extends TouchDelegate {
        private final List<TouchDelegate> list;
        private TouchDelegate active;
        Multi(View host, List<TouchDelegate> list) { super(new Rect(), host); this.list = list; }
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                active = null;
                for (TouchDelegate d : list) {
                    MotionEvent c = MotionEvent.obtain(e);
                    boolean hit = d.onTouchEvent(c);
                    c.recycle();
                    if (hit) { active = d; return true; }
                }
                return false;
            }
            if (active == null) return false;
            boolean r = active.onTouchEvent(e);
            if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) active = null;
            return r;
        }
    }
}
