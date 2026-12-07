package com.glasskeys;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

public class MainActivity extends Activity {

    private static final int REQ_PERMS = 1;
    private WebView web;
    private Vibrator vibrator;
    private HidKeyboard hid;
    private volatile boolean haptics = true;
    private boolean pageReady;
    private String pendingState;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_MUSIC); // volume buttons control the key sounds
        vibrator = getSystemService(Vibrator.class);
        getWindow().getAttributes().layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;

        web = new WebView(this);
        web.setBackgroundColor(0xFF05060A);
        web.setHapticFeedbackEnabled(true);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                pageReady = true;
                if (pendingState != null) { pushState(pendingState); pendingState = null; }
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        hideSystemBars();
        web.loadUrl("file:///android_asset/index.html");

        hid = new HidKeyboard(this, this::pushState);
        if (hasPermissions()) hid.start(); else askPermissions();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    @Override protected void onResume() {
        super.onResume();
        if (hid != null && hasPermissions()) hid.start();
    }

    @Override protected void onPause() {
        super.onPause();
        if (hid != null) hid.releaseAll();
    }

    @Override protected void onDestroy() {
        if (hid != null) hid.stop();
        if (web != null) web.destroy();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
    }

    // ---------- permissions ----------

    private boolean hasPermissions() {
        if (Build.VERSION.SDK_INT < 31)
            return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
    }

    private void askPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_SCAN}, REQ_PERMS);
        } else {
            // Android 10 and older need Location permission to search for Bluetooth devices.
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (hasPermissions()) hid.start();
        else pushState("{\"status\":\"noperm\",\"paired\":[]}");
    }

    // ---------- talking to the page ----------

    private void pushState(String json) {
        runOnUiThread(() -> {
            if (!pageReady) { pendingState = json; return; }
            web.evaluateJavascript("window.onBt && window.onBt(" + json + ")", null);
        });
    }

    private void buzz() {
        try {
            if (Build.VERSION.SDK_INT >= 29 && vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK));
            } else {
                web.post(() -> web.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP,
                        HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING));
            }
        } catch (Exception ignored) { }
    }

    private class Bridge {
        @JavascriptInterface public void keyDown(String code) {
            hid.keyDown(code);
            if (haptics) buzz();
        }
        @JavascriptInterface public void keyUp(String code) { hid.keyUp(code); }
        @JavascriptInterface public void releaseAll() { hid.releaseAll(); }
        @JavascriptInterface public String state() {
            return hasPermissions() ? hid.state() : "{\"status\":\"noperm\",\"paired\":[]}";
        }
        @JavascriptInterface public void connect(String address) { hid.connect(address); }
        @JavascriptInterface public void disconnect() { hid.disconnect(); }
        @JavascriptInterface public void scan() { hid.scan(); }
        @JavascriptInterface public void pair(String address) { hid.pair(address); }
        @JavascriptInterface public void setHaptics(boolean on) { haptics = on; }

        @JavascriptInterface public void makeVisible() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
                    i.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 180);
                    startActivity(i);
                } catch (Exception ignored) { }
            });
        }

        @JavascriptInterface public void enableBluetooth() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); }
                catch (Exception e) { startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); }
            });
        }

        @JavascriptInterface public void askPermissions() {
            runOnUiThread(MainActivity.this::askPermissions);
        }

        @JavascriptInterface public void openAppSettings() {
            runOnUiThread(() -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()))));
        }

        @JavascriptInterface public void openBluetoothSettings() {
            runOnUiThread(() -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        }
    }
}
