package dev.n2k02.updater.smoke;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayDeque;

/** Real accessibility clicks on the signed, minified fixture app; no AndroidX test runner. */
public final class ArneUpdaterSmokeInstrumentation extends Instrumentation {
    private static final String TAG = "UpdaterArneSmoke";
    private static final String TEST = "realUpdatePageDownloadsAndVerifiesSyntheticSignedNewerApk";
    private static final String PACKAGE = "dev.n2k02.updater.smoke";
    private static final String ACCELERATE = "Accelerated Wi-Fi download (experimental)";
    private static final int NODE_LIMIT = 2048;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        UiAutomation ui = null;
        Bundle result = new Bundle();
        sendStatus(1, testStatus());
        try {
            if (!PACKAGE.equals(getTargetContext().getPackageName())) {
                throw new AssertionError("Unexpected test target");
            }
            Intent launch = new Intent()
                    .setClassName(PACKAGE, PACKAGE + ".SmokeActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivitySync(launch);
            ui = getUiAutomation();
            click(ui, awaitVisible(ui, ACCELERATE, 90_000, true, true));
            awaitVisible(ui, "Accelerated Wi-Fi download?", 10_000, false, true);
            click(ui, awaitVisible(ui, "Accelerate", 10_000, false, true));

            // This can appear only after the shared downloader verified the entire
            // synthetic newer APK. The strict ARNE route does not fall back.
            awaitVisible(ui, "Install update", 150_000, true, true);
            awaitVisible(ui, "Ready to install", 20_000, true, false);

            // The fixture host install guard denies actual installation.
            Log.i(TAG, "ARNE_UPDATER_NATIVE_OK");
            sendStatus(0, testStatus());
            result.putInt("tests", 1);
            result.putInt("failures", 0);
            result.putString("stream", "\nARNE_UPDATER_SMOKE_PASS tests=1 failures=0\n");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            Log.e(TAG, "ARNE_UPDATER_SMOKE_FAILED", failure);
            if (ui != null) {
                try { logBoundedFixtureLabels(ui); }
                catch (RuntimeException ignored) { /* Original failure must still be reported. */ }
            }
            Bundle failed = testStatus();
            failed.putString("stack", Log.getStackTraceString(failure));
            sendStatus(-2, failed);
            result.putInt("tests", 1);
            result.putInt("failures", 1);
            result.putString("stream", "\nARNE_UPDATER_SMOKE_FAIL tests=1 failures=1\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private Bundle testStatus() {
        Bundle status = new Bundle();
        status.putString("id", "ArneUpdaterSmokeInstrumentation");
        status.putString("class", getClass().getName());
        status.putString("test", TEST);
        status.putInt("numtests", 1);
        status.putInt("current", 1);
        return status;
    }

    private static boolean matches(AccessibilityNodeInfo node, String text) {
        return node.isVisibleToUser()
                && PACKAGE.contentEquals(node.getPackageName() == null ? "" : node.getPackageName())
                && (text.contentEquals(node.getText() == null ? "" : node.getText())
                    || text.contentEquals(node.getContentDescription() == null ? "" : node.getContentDescription()));
    }

    private static AccessibilityNodeInfo find(UiAutomation ui, String text) {
        AccessibilityNodeInfo root = ui.getRootInActiveWindow();
        if (root == null) return null;
        ArrayDeque<AccessibilityNodeInfo> pending = new ArrayDeque<>();
        pending.add(root);
        int inspected = 0;
        while (!pending.isEmpty() && inspected++ < NODE_LIMIT) {
            AccessibilityNodeInfo node = pending.remove();
            if (matches(node, text)) return node;
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) pending.add(child);
            }
        }
        return null;
    }

    private static AccessibilityNodeInfo awaitVisible(
            UiAutomation ui, String text, long timeoutMs, boolean scroll, boolean forward) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        long nextScroll = 0;
        boolean direction = forward;
        while (SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo node = find(ui, text);
            if (node != null) return node;
            long now = SystemClock.uptimeMillis();
            if (scroll && now >= nextScroll) {
                if (!scrollOnce(ui, direction)) direction = !direction;
                nextScroll = now + 1000;
            }
            SystemClock.sleep(250);
        }
        throw new AssertionError("Visible fixture label not found: " + text);
    }

    private static boolean scrollOnce(UiAutomation ui, boolean forward) {
        AccessibilityNodeInfo root = ui.getRootInActiveWindow();
        if (root == null) return false;
        ArrayDeque<AccessibilityNodeInfo> pending = new ArrayDeque<>();
        pending.add(root);
        int inspected = 0;
        int action = forward ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                             : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
        while (!pending.isEmpty() && inspected++ < NODE_LIMIT) {
            AccessibilityNodeInfo node = pending.remove();
            if (node.isVisibleToUser() && node.isScrollable()
                    && PACKAGE.contentEquals(node.getPackageName() == null ? "" : node.getPackageName())
                    && node.performAction(action)) return true;
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) pending.add(child);
            }
        }
        return false;
    }

    private static void click(UiAutomation ui, AccessibilityNodeInfo node) {
        AccessibilityNodeInfo ancestor = node;
        for (int i = 0; ancestor != null && i < 6; i++, ancestor = ancestor.getParent()) {
            if (ancestor.isClickable() && ancestor.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
        }
        // Some Compose merged semantic nodes expose the text on a non-clickable child.
        // Inject a real tap at that exact visible node's bounds if no accessibility action exists.
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (bounds.isEmpty()) throw new AssertionError("Fixture button bounds empty");
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
                bounds.centerX(), bounds.centerY(), 0);
        MotionEvent up = MotionEvent.obtain(now, now + 60, MotionEvent.ACTION_UP,
                bounds.centerX(), bounds.centerY(), 0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            if (!ui.injectInputEvent(down, true) || !ui.injectInputEvent(up, true)) {
                throw new AssertionError("Fixture input injection rejected");
            }
        } finally {
            down.recycle();
            up.recycle();
        }
    }

    private static void logBoundedFixtureLabels(UiAutomation ui) {
        // The only app under test is the synthetic fixture, never a user's phone.
        // Restrict diagnostics to known public fixture labels rather than arbitrary text.
        String[] labels = { ACCELERATE, "Accelerated Wi-Fi download?", "Accelerate",
                "Install update", "Ready to install", "Download update", "Check for updates",
                "Download or verification failed", "Cancel download" };
        StringBuilder visible = new StringBuilder();
        for (String label : labels) {
            if (find(ui, label) != null) {
                if (visible.length() > 0) visible.append(", ");
                visible.append(label);
            }
        }
        Log.i(TAG, "Synthetic fixture visible labels: " + visible);
    }
}
