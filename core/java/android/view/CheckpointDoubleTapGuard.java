/*
 * Copyright (C) 2026 The Android Open Source Project
 * SPDX-License-Identifier: Apache-2.0
 */
package android.view;

import android.graphics.Rect;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Process;
import android.os.RemoteCallback;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.CompoundButton;

import java.lang.ref.WeakReference;

/** A short-lived, read-only proof for the two DOWNs of one checkpoint double tap. */
final class CheckpointDoubleTapGuard {
    static final String KEY = "android.view.checkpoint.DOUBLE_TAP_GUARD";
    private final WeakReference<View> mHost;
    private final AccessibilityNodeInfo mOriginal;
    private final int mVirtualId, mViewId;
    private final long mExpires = SystemClock.uptimeMillis() + 2000;
    private int mNextPhase = 1;

    static void attach(View host, AccessibilityNodeInfo node, int virtualId, Bundle args) {
        if (args == null || !args.getBoolean(KEY) || node == null || !node.isVisibleToUser()
                || node.isPassword() || !node.isEnabled()) return;
        CheckpointDoubleTapGuard guard = new CheckpointDoubleTapGuard(host, node, virtualId);
        node.getExtras().putParcelable(KEY, new RemoteCallback(guard::request));
    }

    private CheckpointDoubleTapGuard(View host, AccessibilityNodeInfo node, int virtualId) {
        mHost = new WeakReference<>(host);
        mOriginal = new AccessibilityNodeInfo(node);
        mVirtualId = virtualId;
        mViewId = host.getId();
    }

    private void request(Bundle request) {
        if (Binder.getCallingUid() != Process.SYSTEM_UID || request == null) return;
        RemoteCallback reply = request.getParcelable("reply", RemoteCallback.class);
        View host = mHost.get();
        Handler handler = host != null ? host.getHandler() : null;
        if (reply == null) return;
        if (handler == null || !handler.post(() -> {
            Bundle result = new Bundle();
            try {
                int phase = request.getInt("phase");
                if (phase == mNextPhase && phase <= 2 && SystemClock.uptimeMillis() <= mExpires) {
                    mNextPhase++;
                    point(host, result, phase);
                }
            } catch (RuntimeException stale) {
                result.clear();
            }
            reply.sendResult(result);
        })) reply.sendResult(new Bundle());
    }

    private static boolean nativeCheckedChange(View host, AccessibilityNodeInfo before,
            AccessibilityNodeInfo now, int phase, boolean virtual) {
        if (phase != 2 || virtual || !(host instanceof CompoundButton) || now == null
                || !before.isCheckable() || !now.isCheckable() || before.isChecked() == now.isChecked()
                || ((CompoundButton) host).isChecked() != now.isChecked()) return false;
        if (TextUtils.equals(before.getStateDescription(), now.getStateDescription())) return true;
        int checked = com.android.internal.R.string.checked;
        int unchecked = com.android.internal.R.string.not_checked;
        return TextUtils.equals(before.getStateDescription(),
                        host.getResources().getString(before.isChecked() ? checked : unchecked))
                && TextUtils.equals(now.getStateDescription(),
                        host.getResources().getString(now.isChecked() ? checked : unchecked));
    }

    private static boolean same(AccessibilityNodeInfo a, AccessibilityNodeInfo b,
            boolean checkedChangedByFirstTap) {
        return b != null && a.getSourceNodeId() == b.getSourceNodeId()
                && a.getParentNodeId() == b.getParentNodeId() && a.getWindowId() == b.getWindowId()
                && b.isVisibleToUser() && b.isEnabled() && !b.isPassword()
                && a.isSelected() == b.isSelected()
                && (a.isChecked() == b.isChecked() || checkedChangedByFirstTap)
                && a.isCheckable() == b.isCheckable() && a.isClickable() == b.isClickable()
                && a.isEditable() == b.isEditable() && a.isLongClickable() == b.isLongClickable()
                && TextUtils.equals(a.getClassName(), b.getClassName())
                && TextUtils.equals(a.getPackageName(), b.getPackageName())
                && TextUtils.equals(a.getUniqueId(), b.getUniqueId())
                && (b.getViewIdResourceName() == null || TextUtils.equals(a.getViewIdResourceName(), b.getViewIdResourceName()))
                && TextUtils.equals(a.getText(), b.getText())
                && TextUtils.equals(a.getContentDescription(), b.getContentDescription())
                && (TextUtils.equals(a.getStateDescription(), b.getStateDescription())
                        || checkedChangedByFirstTap);
    }

    private void point(View host, Bundle result, int phase) {
        if (host.getId() != mViewId || !host.isAttachedToWindow() || !host.hasWindowFocus() || !host.isShown()
                || !host.isEnabled() || host.getAlpha() <= 0f) return;
        AccessibilityNodeProvider provider = host.getAccessibilityNodeProvider();
        boolean virtual = mVirtualId != AccessibilityNodeProvider.HOST_VIEW_ID;
        if (virtual && provider == null) return;
        AccessibilityNodeInfo live = virtual ? provider.createAccessibilityNodeInfo(mVirtualId)
                : host.createAccessibilityNodeInfo();
        if (!same(mOriginal, live, nativeCheckedChange(host, mOriginal, live, phase, virtual))) return;
        Rect area = new Rect();
        live.getBoundsInScreen(area);
        if (area.isEmpty()) return;
        int x = area.centerX(), y = area.centerY();
        Rect rect = new Rect();
        // Ambiguous dispatch, transforms and touch delegates require a new observation.
        // Never send a second DOWN through a different receiver.
        for (View view = host; view != null; ) {
            if (!view.isShown() || view.getAlpha() <= 0f || view.getAnimation() != null
                    || view.getTouchDelegate() != null || view.getRotation() != 0
                    || view.getRotationX() != 0 || view.getRotationY() != 0) return;
            view.getBoundsOnScreen(rect, true);
            if (!rect.contains(x, y)) return;
            ViewParent parent = view.getParent();
            if (!(parent instanceof ViewGroup)) break;
            ViewGroup group = (ViewGroup) parent;
            for (int i = 0; i < group.getChildCount(); i++) {
                View sibling = group.getChildAt(i);
                if (sibling == view || sibling.getVisibility() != View.VISIBLE) continue;
                sibling.getBoundsOnScreen(rect, true);
                if (rect.contains(x, y)) return;
            }
            view = group;
        }
        if (host instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) host;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child.getVisibility() != View.VISIBLE) continue;
                child.getBoundsOnScreen(rect, true);
                if (rect.contains(x, y)) return;
            }
        }
        if (provider != null && !virtualHit(provider, live, x, y)) return;
        result.putInt("x", x);
        result.putInt("y", y);
    }

    private static boolean virtualHit(AccessibilityNodeProvider provider, AccessibilityNodeInfo leaf,
            int x, int y) {
        if (leaf.getChildCount() != 0) return false;
        AccessibilityNodeInfo node = leaf;
        Rect rect = new Rect();
        int host = AccessibilityNodeInfo.getAccessibilityViewId(leaf.getSourceNodeId());
        int budget = 64;
        while (AccessibilityNodeInfo.getVirtualDescendantId(node.getSourceNodeId())
                != AccessibilityNodeProvider.HOST_VIEW_ID) {
            long parentId = node.getParentNodeId();
            if (AccessibilityNodeInfo.getAccessibilityViewId(parentId) != host || --budget < 0)
                return false;
            AccessibilityNodeInfo parent = provider.createAccessibilityNodeInfo(
                    AccessibilityNodeInfo.getVirtualDescendantId(parentId));
            if (parent == null || parent.getSourceNodeId() != parentId) return false;
            parent.getBoundsInScreen(rect);
            if (!rect.contains(x, y)) return false;
            int matches = 0;
            for (int i = 0; i < parent.getChildCount(); i++) {
                if (--budget < 0) return false;
                long id = parent.getChildId(i);
                if (id == node.getSourceNodeId()) { matches++; continue; }
                if (AccessibilityNodeInfo.getAccessibilityViewId(id) != host) return false;
                AccessibilityNodeInfo sibling = provider.createAccessibilityNodeInfo(
                        AccessibilityNodeInfo.getVirtualDescendantId(id));
                if (sibling == null || sibling.getSourceNodeId() != id) return false;
                sibling.getBoundsInScreen(rect);
                if (sibling.isVisibleToUser() && rect.contains(x, y)) return false;
            }
            if (matches != 1) return false;
            node = parent;
        }
        return true;
    }
}
