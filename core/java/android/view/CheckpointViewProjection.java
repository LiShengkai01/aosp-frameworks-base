/*
 * Copyright (C) 2026 The Android Open Source Project
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package android.view;

import android.app.Activity;
import android.app.ActivityThread;
import android.content.res.Resources;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.text.method.SingleLineTransformationMethod;
import android.widget.Checkable;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import com.android.internal.util.FastPrintWriter;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintWriter;

/** A read-only snapshot of the focused application's native Views. */
final class CheckpointViewProjection {
    private static final int MAX_VIEWS = 2048;
    private static final int MAX_DEPTH = 96;
    private static final int MAX_TEXT = 256;
    private static final int MAX_OUTPUT_CHARS = 2 * 1024 * 1024;
    private static final int TIMEOUT_MS = 1500;

    private final JSONArray rows = new JSONArray();
    private final JSONArray attachCounts = new JSONArray();
    private final JSONArray touchBlockers = new JSONArray();
    private final long deadline;
    private final String pkg;
    private final String windowId;
    private int visited;
    private int composeHosts;
    private View composeFocus;
    private JSONObject composeRow;

    private CheckpointViewProjection(String pkg, int windowId, long deadline) {
        this.pkg = pkg;
        this.windowId = Integer.toString(windowId);
        this.deadline = deadline;
    }

    static boolean dumpIfRequested(String[] args, FileDescriptor fd) {
        if (args == null) return false;
        int at = -1;
        for (int i = 0; i < args.length; i++) {
            if ("checkpoint-views".equals(args[i])) {
                at = i;
                break;
            }
        }
        if (at == -1) return false;
        String[] reply = {null};
        try {
            if (!android.os.Build.IS_DEBUGGABLE || at != 1 || args.length != 3) {
                throw new IllegalArgumentException("INVALID_ARGUMENTS");
            }
            int display = Integer.parseInt(args[at + 1]);
            if (display < 0) throw new IllegalArgumentException("INVALID_DISPLAY");
            final long deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
            Handler main = new Handler(Looper.getMainLooper());
            boolean finished = main.runWithScissors(() -> {
                try {
                    reply[0] = snapshot(args[0], display, deadline);
                } catch (JSONException | RuntimeException e) {
                    String reason = e instanceof Unavailable ? e.getMessage() : "VIEW_READ_FAILED";
                    reply[0] = unavailable(reason);
                }
            }, TIMEOUT_MS);
            if (!finished) reply[0] = unavailable("WINDOW_THREAD_TIMEOUT");
        } catch (IllegalArgumentException e) {
            reply[0] = unavailable("INVALID_ARGUMENTS");
        }
        PrintWriter writer = new FastPrintWriter(new FileOutputStream(fd));
        writer.println("CHECKPOINT_VIEWS " + reply[0]);
        writer.flush();
        return true;
    }

    private static String unavailable(String reason) {
        return "{\"version\":1,\"status\":\"UNAVAILABLE\",\"reason\":" + JSONObject.quote(reason) + "}";
    }

    private static final class Unavailable extends RuntimeException {
        Unavailable(String reason) { super(reason); }
    }

    private static String snapshot(String requestedPackage, int display, long deadline) throws JSONException {
        long started = SystemClock.elapsedRealtimeNanos();
        long cpu = Debug.threadCpuTimeNanos();
        View view = null;
        java.util.ArrayList<View> windows = WindowManagerGlobal.getInstance().getWindowViews();
        for (View candidate : windows) {
            ViewRootImpl owner = candidate.getViewRootImpl();
            if (owner == null || owner.getDisplayId() != display) continue;
            if (owner.mHandler.getLooper() != Looper.myLooper()) {
                throw new Unavailable("WINDOW_ON_OTHER_THREAD");
            }
            if (candidate.hasWindowFocus() && candidate.isAttachedToWindow()
                    && candidate.getWindowVisibility() == View.VISIBLE) {
                if (view != null) throw new Unavailable("AMBIGUOUS_WINDOW");
                view = candidate;
            }
        }
        if (view == null) throw new Unavailable("NO_FOCUSED_WINDOW");
        final ViewRootImpl root = view.getViewRootImpl();
        WindowManager.LayoutParams attrs = root.mWindowAttributes;
        if (attrs.type < WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW
                || attrs.type > WindowManager.LayoutParams.LAST_SUB_WINDOW
                || (attrs.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
            throw new Unavailable("WINDOW_NOT_READABLE");
        }
        ActivityThread thread = ActivityThread.currentActivityThread();
        // DecorContext can wrap an application context. The token in the Window
        // layout parameters binds a top-level window to its actual Activity.
        android.os.IBinder token = attrs.token;
        if (attrs.type >= WindowManager.LayoutParams.FIRST_SUB_WINDOW) {
            View owner = null;
            for (View other : windows) {
                if (token != null && token == other.getWindowToken()) {
                    if (owner != null) throw new Unavailable("AMBIGUOUS_WINDOW_PARENT");
                    owner = other;
                }
            }
            if (owner == null || owner.getViewRootImpl() == null
                    || owner.getViewRootImpl().getDisplayId() != display) {
                throw new Unavailable("WINDOW_PARENT_UNBOUND");
            }
            WindowManager.LayoutParams parent = owner.getViewRootImpl().mWindowAttributes;
            if ((parent.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
                throw new Unavailable("WINDOW_NOT_READABLE");
            }
            token = parent.token;
        }
        Activity activity = thread == null || token == null ? null : thread.getActivity(token);
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            throw new Unavailable("ACTIVITY_UNBOUND");
        }
        int taskId = activity.getTaskId();
        if (taskId < 0) throw new Unavailable("TASK_UNBOUND");
        String pkg = activity.getPackageName();
        if (!pkg.equals(requestedPackage) || !pkg.equals(view.getContext().getPackageName())) throw new Unavailable("PACKAGE_UNBOUND");
        int windowId = System.identityHashCode(root);
        Rect frame = new Rect(root.mWinFrame);
        if (frame.isEmpty()) throw new Unavailable("EMPTY_WINDOW");
        CheckpointViewProjection read = new CheckpointViewProjection(pkg, windowId, deadline);
        read.collect(view, -1, 0, frame, frame, frame, true);
        if (read.composeHosts == 1 && read.composeFocus != null) {
            JSONObject field = CheckpointComposeEditor.read(read.composeFocus, deadline);
            if ("VERIFIED".equals(field.optString("status"))) {
                read.composeRow.put("compose-editor-key", field.getString("key"))
                        .put("native-editor-local-id", Integer.toString(field.getInt("node")))
                        .put("editor-role", "android.widget.EditText").put("editable", "true")
                        .put("text", field.getString("text"))
                        .put("selection-start", Integer.toString(field.getInt("start")))
                        .put("selection-end", Integer.toString(field.getInt("end")));
            }
        }
        if (read.rows.length() == 0 || !view.hasWindowFocus() || view.getViewRootImpl() != root
                || view.getWindowVisibility() != View.VISIBLE
                || (attrs.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
            throw new Unavailable("WINDOW_CHANGED");
        }
        JSONObject result = new JSONObject();
        result.put("version", 1).put("status", "OK").put("package", pkg).put("display_id", display)
                .put("task_id", taskId).put("window", WindowManagerGlobal.getWindowName(root))
                .put("window_id", windowId).put("window_type", attrs.type)
                .put("pid", android.os.Process.myPid())
                .put("source_process_started_ms", android.os.Process.getStartElapsedRealtime())
                .put("live_attach_counts", read.attachCounts)
                .put("bounds", new JSONArray().put(frame.left).put(frame.top)
                        .put(frame.right).put(frame.bottom))
                .put("rows", read.rows).put("touch_blockers", read.touchBlockers).put("started_ns", started);
        result.put("completed_ns", SystemClock.elapsedRealtimeNanos())
                .put("thread_cpu_ns", Debug.threadCpuTimeNanos() - cpu);
        String output = result.toString();
        if (output.length() > MAX_OUTPUT_CHARS) throw new Unavailable("VIEW_OUTPUT_LIMIT");
        return output;
    }

    private static String box(Rect r) {
        return "[" + r.left + "," + r.top + "][" + r.right + "," + r.bottom + "]";
    }

    private void collect(View v, int parent, int depth, Rect inheritedClip, Rect parentHit, Rect parentSafe, boolean axes)
            throws JSONException {
        if (++visited > MAX_VIEWS || depth > MAX_DEPTH) throw new Unavailable("VIEW_LIMIT");
        if ((visited & 31) == 1 && SystemClock.uptimeMillis() >= deadline) {
            throw new Unavailable("VIEW_READ_TIMEOUT");
        }
        if (!v.isAttachedToWindow() || (v.getVisibility() != View.VISIBLE && v.getAnimation() == null)) return;
        Rect hit = new Rect();
        v.getBoundsOnScreen(hit);
        // Rect.intersect does not reject an empty operand. Empty hit geometry cannot receive touch.
        if (hit.isEmpty() || parentHit.isEmpty() || !hit.intersect(parentHit)) return;
        Rect rect = new Rect(hit);
        if (v.getVisibility() != View.VISIBLE || v.getAlpha() <= 0f
                || inheritedClip.isEmpty() || !rect.intersect(inheritedClip)) {
            // Input dispatch can still reach a transparent or draw-clipped native View.
            // Suppress its content while retaining the possible routing obstruction.
            addBlocker(hit);
            return;
        }
        Rect localClip = v.getClipBounds();
        if (localClip != null) {
            RectF mapped = new RectF(localClip);
            v.mapRectFromViewToScreenCoords(mapped, true);
            if (!rect.intersect((int) Math.ceil(mapped.left), (int) Math.ceil(mapped.top),
                    (int) Math.floor(mapped.right), (int) Math.floor(mapped.bottom)) || rect.isEmpty()) {
                addBlocker(hit);
                return;
            }
        }
        axes &= v.getMatrix().rectStaysRect() && v.getAnimation() == null;
        Rect safe = rect;
        if (axes && !parentSafe.contains(rect)) {
            safe = new Rect(rect);
            axes = !parentSafe.isEmpty() && safe.intersect(parentSafe);
        }
        if (axes && v.getClipToOutline()) {
            Rect inside = outlineInterior(v);
            if (inside == null) {
                axes = false;
            } else if (!inside.contains(safe)) {
                safe = new Rect(safe);
                axes = !inside.isEmpty() && safe.intersect(inside);
            }
        }
        boolean secret = v.isContentSensitive() || v.isCredential()
                || (v instanceof TextView && isPassword((TextView) v));
        JSONObject row = new JSONObject();
        int index = rows.length();
        rows.put(row);
        attachCounts.put(v.getWindowAttachCount());
        row.put("_parent", parent < 0 ? JSONObject.NULL : parent)
                .put("package", pkg).put("class", v.getClass().getName()).put("base-class", frameworkClass(v))
                .put("window-id", windowId).put("native-view-id", Long.toString(v.getUniqueDrawingId()))
                .put("bounds", box(rect)).put("native-hit-bounds", box(hit)).put("visible-to-user", "true")
                .put("password", Boolean.toString(secret));
        if (axes && !safe.equals(rect)) row.put("native-safe-bounds", box(safe));
        if (secret) {
            addBlocker(hit);
            return;
        }
        if (CheckpointComposeEditor.HOST.equals(v.getClass().getName())) {
            composeHosts++;
            if (v.isFocused()) {
                composeFocus = v;
                composeRow = row;
            }
        }
        if (v.getId() != View.NO_ID) {
            try {
                row.put("resource-id", v.getResources().getResourceName(v.getId()));
            } catch (Resources.NotFoundException ignored) {
                // Runtime-generated IDs have no stable resource name.
            }
        }
        row.put("enabled", Boolean.toString(v.isEnabled()))
                .put("clickable", Boolean.toString(v.isClickable()))
                .put("long-clickable", Boolean.toString(v.isLongClickable()))
                .put("selected", Boolean.toString(v.isSelected()))
                .put("focused", Boolean.toString(v.isFocused()))
                .put("native-axis-aligned", Boolean.toString(axes))
                .put("native-touch-listener", Boolean.toString(v.hasCheckpointTouchListener()))
                .put("native-touch-delegate", Boolean.toString(v.getTouchDelegate() != null));
        text(row, "content-desc", v.getContentDescription());
        text(row, "state-description", v.getStateDescription());
        boolean up = v.canScrollVertically(-1), down = v.canScrollVertically(1);
        boolean left = v.canScrollHorizontally(-1), right = v.canScrollHorizontally(1);
        row.put("can-scroll-up", Boolean.toString(up)).put("can-scroll-down", Boolean.toString(down))
                .put("can-scroll-left", Boolean.toString(left)).put("can-scroll-right", Boolean.toString(right))
                .put("scrollable", Boolean.toString(up || down || left || right));
        boolean checkable = v instanceof Checkable;
        row.put("checkable", Boolean.toString(checkable));
        if (checkable) row.put("checked", Boolean.toString(((Checkable) v).isChecked()));
        if (v instanceof ProgressBar) {
            ProgressBar bar = (ProgressBar) v;
            if (!bar.isIndeterminate()) {
                row.put("range-min", Integer.toString(bar.getMin()))
                        .put("range-max", Integer.toString(bar.getMax()))
                        .put("range-current", Integer.toString(bar.getProgress()));
            }
        }
        if (v.getClass() == android.widget.SeekBar.class) {
            row.put("native-range-key-step", Integer.toString(((android.widget.SeekBar) v).getKeyProgressIncrement()));
            row.put("native-layout-rtl", Boolean.toString(v.isLayoutRtl()));
        }
        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            android.text.Layout layout = tv.getLayout();
            if (layout != null && layout.getLineCount() > 0) {
                row.put("native-editor-single-ltr", Boolean.toString(layout.getLineCount() == 1
                        && layout.getParagraphDirection(0) == android.text.Layout.DIR_LEFT_TO_RIGHT));
            }
            boolean editor = tv.getEditableText() != null && tv.getKeyListener() != null;
            row.put("editable", Boolean.toString(editor));
            boolean allCaps = tv.getTransformationMethod() != null
                    && tv.getTransformationMethod().getClass() == android.text.method.AllCapsTransformationMethod.class;
            if (allCaps && layout != null) {
                // Preserve the native label and its rendered capitalization as separate evidence.
                text(row, "rendered-text", layout.getText());
            }
            if (tv.getTransformationMethod() == null || allCaps
                    || tv.getTransformationMethod().getClass() == SingleLineTransformationMethod.class) {
                CharSequence value = tv.getText();
                text(row, "text", value);
                text(row, "hint-text", tv.getHint());
                if (value != null) {
                    row.put("showing-hint-text", Boolean.toString(value.length() == 0 && tv.getHint() != null));
                    int start = tv.getSelectionStart(), end = tv.getSelectionEnd();
                    if (editor && row.has("text") && start >= 0 && end >= 0
                            && start <= value.length() && end <= value.length()) {
                        row.put("selection-start", Integer.toString(start)).put("selection-end", Integer.toString(end));
                    }
                }
            } else if (!editor) {
                publishVerifiedStaticLabel(row, tv, layout);
            }
        } else {
            row.put("editable", "false");
        }
        if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) v;
            Rect childClip = rect;
            if (group.getClipToPadding() && (v.getPaddingLeft() | v.getPaddingTop()
                    | v.getPaddingRight() | v.getPaddingBottom()) != 0) {
                RectF inner = new RectF(v.getPaddingLeft(), v.getPaddingTop(),
                        v.getWidth() - v.getPaddingRight(), v.getHeight() - v.getPaddingBottom());
                v.mapRectFromViewToScreenCoords(inner, true);
                childClip = new Rect(rect);
                if (!childClip.intersect((int) Math.ceil(inner.left), (int) Math.ceil(inner.top),
                        (int) Math.floor(inner.right), (int) Math.floor(inner.bottom)) || childClip.isEmpty()) {
                    if (group.getChildCount() > 0) addBlocker(hit);
                    return;
                }
            }
            int count = group.getChildCount();
            for (int i = 0; i < count; i++) {
                View child = group.getChildAt(i);
                if (child == null) throw new Unavailable("VIEW_HIERARCHY_CHANGED");
                collect(child, index, depth + 1, childClip, hit, safe, axes);
            }
        }
    }

    private static Rect outlineInterior(View v) {
        final ViewOutlineProvider provider = v.getOutlineProvider();
        final Rect local = new Rect(0, 0, v.getWidth(), v.getHeight());
        if (provider == ViewOutlineProvider.PADDED_BOUNDS) {
            local.set(v.getPaddingLeft(), v.getPaddingTop(), v.getWidth() - v.getPaddingRight(),
                    v.getHeight() - v.getPaddingBottom());
        } else if (provider == ViewOutlineProvider.BACKGROUND) {
            android.graphics.drawable.Drawable bg = v.getBackground();
            if (bg != null) {
                Class<?> type = bg.getClass();
                // These framework implementations compute from their own drawable bounds.
                // A custom provider or drawable may delegate to application code.
                if (type != android.graphics.drawable.ColorDrawable.class
                        && type != android.graphics.drawable.GradientDrawable.class) return null;
                android.graphics.Outline outline = new android.graphics.Outline();
                bg.getOutline(outline);
                if (!outline.getRect(local)) return null;
                float radius = outline.getRadius();
                if (!Float.isFinite(radius) || radius < 0) return null;
                double clipped = Math.min(radius, Math.min(local.width(), local.height()) * 0.5);
                // Distance from each edge to a corner of an inscribed rectangle.
                int inset = (int) Math.ceil(clipped * (1.0 - 1.0 / Math.sqrt(2.0)));
                local.inset(inset, inset);
            }
        } else if (provider != null && provider != ViewOutlineProvider.BOUNDS) {
            return null;
        }
        if (local.isEmpty()) return null;
        RectF screen = new RectF(local);
        v.mapRectFromViewToScreenCoords(screen, true);
        return new Rect((int) Math.ceil(screen.left), (int) Math.ceil(screen.top),
                (int) Math.floor(screen.right), (int) Math.floor(screen.bottom));
    }

    private void addBlocker(Rect hit) {
        touchBlockers.put(new JSONArray().put(hit.left).put(hit.top).put(hit.right).put(hit.bottom));
    }

    private static String frameworkClass(View view) {
        Class<?> type = view.getClass();
        while (type != null && View.class.isAssignableFrom(type)) {
            String name = type.getName();
            if (name.startsWith("android.widget.") || name.startsWith("android.view.")
                    || name.startsWith("android.webkit.")) return name;
            type = type.getSuperclass();
        }
        return View.class.getName();
    }

    private static boolean isPassword(TextView v) {
        if (v.getTransformationMethod() instanceof PasswordTransformationMethod) return true;
        int type = v.getInputType();
        int variation = type & InputType.TYPE_MASK_VARIATION;
        switch (type & InputType.TYPE_MASK_CLASS) {
            case InputType.TYPE_CLASS_TEXT:
                return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                        || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
            case InputType.TYPE_CLASS_NUMBER:
                return variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
            default:
                return false;
        }
    }

    private static void publishVerifiedStaticLabel(JSONObject row, TextView view,
            android.text.Layout layout) throws JSONException {
        if (layout == null || layout.getLineCount() != 1 || layout.getEllipsisCount(0) != 0
                || view.getKeyListener() != null) return;
        int available = view.getWidth() - view.getCompoundPaddingLeft() - view.getCompoundPaddingRight();
        float width = layout.getLineWidth(0);
        if (available <= 0 || !Float.isFinite(width) || width > available
                || view.getScrollX() != 0 || view.getScrollY() != 0) return;
        CharSequence shown = layout.getText();
        if (shown == null) return;
        int length = shown.length();
        if (length == 0 || length > MAX_TEXT || layout.getLineStart(0) != 0
                || layout.getLineEnd(0) != length) return;
        if (shown instanceof android.text.Spanned spanned
                && (spanned.nextSpanTransition(-1, length, android.text.style.CharacterStyle.class) < length
                || spanned.nextSpanTransition(-1, length, android.text.style.ParagraphStyle.class) < length)) return;
        CharSequence value = view.getText();
        if (value == null || value instanceof android.text.Editable || value.length() != length) return;
        // Read the already laid-out sequence character by character. A transformed
        // sequence's toString() may expose different text from its rendered chars.
        char[] visible = new char[length];
        for (int i = 0; i < length; i++) {
            char ch = shown.charAt(i);
            if (ch != value.charAt(i) || Character.isISOControl(ch)) return;
            visible[i] = ch;
        }
        row.put("text", new String(visible));
    }

    private static void text(JSONObject row, String key, CharSequence value) throws JSONException {
        if (value != null && value.length() <= MAX_TEXT) row.put(key, value.toString());
    }
}
