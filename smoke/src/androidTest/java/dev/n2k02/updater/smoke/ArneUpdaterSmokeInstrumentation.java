package dev.n2k02.updater.smoke;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Intent;
import android.content.Context;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.LinkProperties;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import javax.net.ssl.HttpsURLConnection;
import java.net.URL;
import java.io.InputStream;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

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
            Network wifi = awaitValidatedWifi();
            verifyFixtureTls(wifi);
            Intent launch = new Intent()
                    .setClassName(PACKAGE, PACKAGE + ".SmokeActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivitySync(launch);
            ui = getUiAutomation();
            AccessibilityServiceInfo service = ui.getServiceInfo();
            service.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                    | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            ui.setServiceInfo(service);
            click(ui, awaitInitialOffer(ui));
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
                try { logBoundedFixtureTree(ui); }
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

    // The smoke must use a genuinely validated unmetered Wi-Fi default route, just
    // as the shipped core does. Never alter production eligibility to appease CI.
    private Network awaitValidatedWifi() {
        ConnectivityManager cm = (ConnectivityManager) getTargetContext()
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        long until = SystemClock.uptimeMillis() + 60_000;
        String previous = "";
        while (SystemClock.uptimeMillis() < until) {
            Network active = cm.getActiveNetwork();
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            LinkProperties links = active == null ? null : cm.getLinkProperties(active);
            boolean wifi = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            boolean valid = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            boolean unmetered = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    && !cm.isActiveNetworkMetered();
            boolean clean = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    && links != null && links.getHttpProxy() == null && cm.getDefaultProxy() == null;
            String state = "wifi=" + wifi + ", validated=" + valid + ", unmetered=" + unmetered + ", noVpnProxy=" + clean;
            if (!state.equals(previous)) Log.i(TAG, "Synthetic emulator route: " + state);
            previous = state;
            if (wifi && valid && unmetered && clean) return active;
            SystemClock.sleep(500);
        }
        throw new AssertionError("Fixture emulator default Wi-Fi not eligible: " + previous);
    }

    // Exercise exact platform HTTPS trust and the fixture host alias over the same
    // Wi-Fi route before launching the real UI. Discard metadata; the app must
    // independently request its update and perform a real signed APK transfer.
    private void verifyFixtureTls(Network wifi) throws Exception {
        HttpsURLConnection c = (HttpsURLConnection) wifi.openConnection(
                new URL("https://10.0.2.2/repos/example/arne-smoke.invalid/releases/latest"));
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("User-Agent", "ARNE-smoke-preflight");
        try {
            if (c.getResponseCode() != 200) throw new AssertionError("Fixture TLS response " + c.getResponseCode());
            int total = 0, count;
            byte[] buf = new byte[4096];
            try (InputStream input = c.getInputStream()) {
                while ((count = input.read(buf)) != -1) {
                    total += count;
                    if (total > 65536) throw new AssertionError("Oversize synthetic manifest");
                }
            }
            if (total == 0) throw new AssertionError("Empty synthetic manifest");
            Log.i(TAG, "Synthetic fixture Wi-Fi TLS verified; app update not yet tested");
        } finally {
            c.disconnect();
        }
    }

    private static boolean fixturePackage(CharSequence pkg) {
        return pkg != null && (PACKAGE.contentEquals(pkg) || (PACKAGE + ".test").contentEquals(pkg));
    }

    private static boolean matches(AccessibilityNodeInfo node, String text) {
        CharSequence pkg = node.getPackageName();
        return node.isVisibleToUser() && (pkg == null || pkg.length() == 0 || fixturePackage(pkg))
                && (text.contentEquals(node.getText() == null ? "" : node.getText())
                    || text.contentEquals(node.getContentDescription() == null ? "" : node.getContentDescription()));
    }

    private static List<AccessibilityNodeInfo> roots(UiAutomation ui) {
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        AccessibilityNodeInfo active = ui.getRootInActiveWindow();
        if (active != null && fixturePackage(active.getPackageName())) roots.add(active);
        for (AccessibilityWindowInfo window : ui.getWindows()) {
            if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            AccessibilityNodeInfo root = window.getRoot();
            if (root != null && fixturePackage(root.getPackageName())) roots.add(root);
        }
        return roots;
    }

    private static AccessibilityNodeInfo find(UiAutomation ui, String text) {
        ArrayDeque<AccessibilityNodeInfo> pending = new ArrayDeque<>(roots(ui));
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

    // One real manual retry only if the initial background discovery failed.
    // We neither inject metadata/state nor retry an accelerated transfer.
    private static AccessibilityNodeInfo awaitInitialOffer(UiAutomation ui) {
        long deadline = SystemClock.uptimeMillis() + 90_000;
        long nextScroll = 0, retryAt = 0;
        boolean retried = false, direction = true;
        while (SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo accelerated = find(ui, ACCELERATE);
            if (accelerated != null) return accelerated;
            AccessibilityNodeInfo retry = find(ui, "Check for updates");
            long now = SystemClock.uptimeMillis();
            if (retry != null && find(ui, "Could not check for updates. Try again when you are connected.") != null) {
                if (!retried) {
                    retried = true;
                    retryAt = now + 3_000;
                    Log.i(TAG, "Retrying actual synthetic GitHub update discovery once");
                    click(ui, retry);
                } else if (now >= retryAt) {
                    throw new AssertionError("Synthetic release discovery failed after bounded manual retry");
                }
            }
            if (now >= nextScroll) {
                if (!scrollOnce(ui, direction)) direction = !direction;
                nextScroll = now + 1000;
            }
            SystemClock.sleep(250);
        }
        throw new AssertionError("Actual fixture update offer not visible");
    }

    private static AccessibilityNodeInfo awaitVisible(
            UiAutomation ui, String text, long timeoutMs, boolean scroll, boolean forward) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        long nextScroll = 0;
        boolean direction = forward;
        while (SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo node = find(ui, text);
            if (node != null) return node;
            if ("Install update".equals(text) && find(ui, "Retry download") != null) {
                throw new AssertionError("Actual update failed after selecting ARNE");
            }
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
        ArrayDeque<AccessibilityNodeInfo> pending = new ArrayDeque<>(roots(ui));
        int inspected = 0;
        int action = forward ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                             : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
        while (!pending.isEmpty() && inspected++ < NODE_LIMIT) {
            AccessibilityNodeInfo node = pending.remove();
            if (node.isVisibleToUser() && node.isScrollable()
                    && (node.getPackageName() == null || node.getPackageName().length() == 0 || fixturePackage(node.getPackageName()))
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

    private static void logBoundedFixtureTree(UiAutomation ui) {
        // Synthetic fixture app only; no user phone, no other app text.
        AccessibilityNodeInfo active = ui.getRootInActiveWindow();
        Log.i(TAG, "Synthetic fixture active root package=" +
                (active == null ? "none" : active.getPackageName()));
        List<AccessibilityNodeInfo> appRoots = roots(ui);
        ArrayDeque<AccessibilityNodeInfo> pending = new ArrayDeque<>(appRoots);
        int inspected = 0, logged = 0;
        while (!pending.isEmpty() && inspected++ < NODE_LIMIT) {
            AccessibilityNodeInfo node = pending.remove();
            CharSequence text = node.getText();
            if (text == null) text = node.getContentDescription();
            if (text != null && text.length() > 0 && logged++ < 20) {
                String value = text.toString().replace('\n', ' ');
                Log.i(TAG, "Synthetic fixture node visible=" + node.isVisibleToUser()
                        + " text=" + value.substring(0, Math.min(100, value.length())));
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) pending.add(child);
            }
        }
        Log.i(TAG, "Synthetic fixture accessibility appRoots=" + appRoots.size() + " nodes=" + inspected);
    }
}
