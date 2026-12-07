package com.usb.cam;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;

/**
 * Control screen on the phone: USB + Wi-Fi connection, video codec/clarity settings,
 * and live ISP controls (exposure, zoom, focus lock, torch, stabilization).
 *
 * Also supports remote adb launch extras:
 *   adb shell am start -n com.usb.cam/.MainActivity --ei facing 1 --ei size_index 2
 */
public class MainActivity extends Activity {

    private static final String TAG = "USBCam";
    private static final String PREFS = "usbcam_prefs";

    private static final int[] CODEC_VALUES = {
            StreamConfig.CODEC_H264,
            StreamConfig.CODEC_HEVC,
            StreamConfig.CODEC_JPEG
    };
    private static final String[] CODEC_LABELS = {
            "H.264 (Sharp + Wireless)",
            "HEVC H.265 (Best 4K / Wi-Fi)",
            "JPEG (Legacy)"
    };
    private static final String[] QUALITY_LABELS = {
            "Standard (Low bandwidth)",
            "High (Sharp - Recommended)",
            "Ultra (Studio bitrate)"
    };
    private static final int[] FPS_VALUES = {30, 60};
    private static final String[] FPS_LABELS = {"30 fps", "60 fps (if supported)"};
    private static final String[] CONN_LABELS = {
            "Auto (USB first, then Wi-Fi)",
            "USB only (adb reverse)",
            "Wi-Fi only (LAN)"
    };
    private static final String[] ORIENT_LABELS = {
            "Auto orientation",
            "Lock Landscape (16:9)",
            "Lock Portrait (9:16)",
            "Raw sensor (0 deg)"
    };

    private SharedPreferences prefs;
    private WifiDiscovery discovery;

    // UI widgets
    private TextView statusTitle;
    private TextView statusDetail;
    private TextView phoneIpText;
    private Button toggleButton;
    private Button switchCamButton;
    private CheckBox frontCheck;

    private Spinner connSpinner;
    private EditText wifiIpInput;
    private LinearLayout discoveredContainer;
    private TextView discoveredHint;

    private Spinner sizeSpinner;
    private Spinner codecSpinner;
    private Spinner qualitySpinner;
    private Spinner fpsSpinner;
    private Spinner orientSpinner;
    private CheckBox stabCheck;
    private CheckBox crispCheck;

    private TextView evLabel;
    private SeekBar evSeek;
    private TextView zoomLabel;
    private SeekBar zoomSeek;
    private Button focusButton;
    private Button torchButton;

    private int evMin = -12;
    private int evMax = 12;
    private float maxZoom = 4.0f;
    private boolean suppressUiCallbacks = false;

    private final JpegStreamService.StatusListener serviceStatusListener = status ->
            runOnUiThread(() -> applyServiceStatus(status));

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        buildUi();
        loadPrefsIntoUi();

        boolean explicitSettings = applyIntent(getIntent());

        discovery = new WifiDiscovery();
        discovery.setListener(peers -> runOnUiThread(() -> renderDiscoveredPeers(peers)));

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.CAMERA,
                    Manifest.permission.POST_NOTIFICATIONS
            }, 1);
        } else if (explicitSettings) {
            startOrUpdateService(true);
        } else if (getIntent() == null || getIntent().getBooleanExtra("autostart", true)) {
            if (!JpegStreamService.isServiceRunning()) {
                startOrUpdateService(true);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        JpegStreamService.setStatusListener(serviceStatusListener);
        if (discovery != null) {
            discovery.start();
            discovery.triggerProbeNow();
        }
        String ip = WifiDiscovery.getLocalIpAddress(this);
        phoneIpText.setText(ip != null ? ("Phone Wi-Fi IP: " + ip) : "Phone Wi-Fi: not connected");
        JpegStreamService.StreamStatus st = JpegStreamService.getLatestStatus();
        if (st != null) applyServiceStatus(st);
        else updateStoppedStatus();
    }

    @Override
    protected void onPause() {
        JpegStreamService.setStatusListener(null);
        if (discovery != null) discovery.stop();
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (applyIntent(intent)
                && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startOrUpdateService(true);
        }
    }

    // ---------- UI construction ----------

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF101318);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(24));
        scroll.addView(root);

        // Status card
        LinearLayout statusCard = makeCard(0xFF181E27);
        statusTitle = new TextView(this);
        statusTitle.setTextColor(0xFFFFFFFF);
        statusTitle.setTextSize(17);
        statusTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        statusCard.addView(statusTitle);

        statusDetail = new TextView(this);
        statusDetail.setTextColor(0xFFA8B3C4);
        statusDetail.setTextSize(13);
        statusDetail.setPadding(0, dp(4), 0, 0);
        statusCard.addView(statusDetail);

        phoneIpText = new TextView(this);
        phoneIpText.setTextColor(0xFF7FA6D6);
        phoneIpText.setTextSize(12);
        phoneIpText.setPadding(0, dp(6), 0, 0);
        statusCard.addView(phoneIpText);
        root.addView(statusCard, cardLp());

        // Primary action row
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleButton = makeActionButton("Start streaming", 0xFF2563EB);
        toggleButton.setOnClickListener(v -> toggleStreaming());
        LinearLayout.LayoutParams lpLeft = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lpLeft.rightMargin = dp(8);
        actionRow.addView(toggleButton, lpLeft);

        switchCamButton = makeActionButton("Switch camera", 0xFF2B3442);
        switchCamButton.setOnClickListener(v -> {
            frontCheck.toggle();
        });
        LinearLayout.LayoutParams lpRight = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        actionRow.addView(switchCamButton, lpRight);
        root.addView(actionRow, cardLp());

        // Wireless & USB connection card
        LinearLayout netCard = makeCard(0xFF181E27);
        netCard.addView(makeSectionTitle("Connection (USB & Wireless)"));

        netCard.addView(makeFieldLabel("Transport mode"));
        connSpinner = makeSpinner(CONN_LABELS);
        connSpinner.setOnItemSelectedListener(onSelect(() -> {
            savePrefs();
            if (JpegStreamService.isServiceRunning()) startOrUpdateService(false);
        }));
        netCard.addView(connSpinner);

        netCard.addView(makeFieldLabel("PC Wi-Fi IP Address"));
        LinearLayout ipRow = new LinearLayout(this);
        ipRow.setOrientation(LinearLayout.HORIZONTAL);
        wifiIpInput = new EditText(this);
        wifiIpInput.setHint("e.g. 192.168.1.15");
        wifiIpInput.setHintTextColor(0xFF6B7788);
        wifiIpInput.setTextColor(0xFFFFFFFF);
        wifiIpInput.setBackgroundColor(0xFF232B38);
        wifiIpInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        wifiIpInput.setSingleLine(true);
        wifiIpInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        LinearLayout.LayoutParams ipLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ipLp.rightMargin = dp(8);
        ipRow.addView(wifiIpInput, ipLp);

        Button applyIpBtn = makeActionButton("Apply", 0xFF1F7A5A);
        applyIpBtn.setOnClickListener(v -> {
            savePrefs();
            if (JpegStreamService.isServiceRunning()) {
                startOrUpdateService(false);
            } else {
                startOrUpdateService(true);
            }
            Toast.makeText(this, "Target IP saved", Toast.LENGTH_SHORT).show();
        });
        ipRow.addView(applyIpBtn);
        netCard.addView(ipRow);

        discoveredHint = new TextView(this);
        discoveredHint.setText("Scanning LAN for USBCam PC...");
        discoveredHint.setTextColor(0xFF8C98AA);
        discoveredHint.setTextSize(12);
        discoveredHint.setPadding(0, dp(10), 0, dp(4));
        netCard.addView(discoveredHint);

        discoveredContainer = new LinearLayout(this);
        discoveredContainer.setOrientation(LinearLayout.VERTICAL);
        netCard.addView(discoveredContainer);
        root.addView(netCard, cardLp());

        // Video Clarity & Codec card
        LinearLayout videoCard = makeCard(0xFF181E27);
        videoCard.addView(makeSectionTitle("Video Quality & Clarity"));

        frontCheck = new CheckBox(this);
        frontCheck.setText("Use front camera");
        frontCheck.setTextColor(0xFFE5EAF2);
        frontCheck.setOnCheckedChangeListener((b, checked) -> {
            if (suppressUiCallbacks) return;
            savePrefs();
            if (JpegStreamService.isServiceRunning()) startOrUpdateService(false);
        });
        videoCard.addView(frontCheck);

        videoCard.addView(makeFieldLabel("Resolution"));
        sizeSpinner = makeSpinner(StreamConfig.SIZE_LABELS);
        sizeSpinner.setOnItemSelectedListener(onSelect(() -> {
            savePrefs();
            if (JpegStreamService.isServiceRunning()) startOrUpdateService(false);
        }));
        videoCard.addView(sizeSpinner);

        videoCard.addView(makeFieldLabel("Codec"));
        codecSpinner = makeSpinner(CODEC_LABELS);
        codecSpinner.setOnItemSelectedListener(onSelect(() -> {
            savePrefs();
            if (JpegStreamService.isServiceRunning()) startOrUpdateService(false);
        }));
        videoCard.addView(codecSpinner);

        videoCard.addView(makeFieldLabel("Bitrate / Sharpness Preset"));
        qualitySpinner = makeSpinner(QUALITY_LABELS);
        qualitySpinner.setOnItemSelectedListener(onSelect(() -> {
            savePrefs();
            if (JpegStreamService.isServiceRunning()) startOrUpdateService(false);
        }));
        videoCard.addView(qualitySpinner);

        videoCard.addView(makeFieldLabel("Frame Rate"));
        fpsSpinner = makeSpinner(FPS_LABELS);
        fpsSpinner.setOnItemSelectedListener(onSelect(() -> {
            savePrefs();
            if (JpegStreamService.isServiceRunning()) startOrUpdateService(false);
        }));
        videoCard.addView(fpsSpinner);

        videoCard.addView(makeFieldLabel("Orientation"));
        orientSpinner = makeSpinner(ORIENT_LABELS);
        orientSpinner.setOnItemSelectedListener(onSelect(() -> {
            savePrefs();
            if (JpegStreamService.isServiceRunning()) startOrUpdateService(false);
        }));
        videoCard.addView(orientSpinner);

        stabCheck = new CheckBox(this);
        stabCheck.setText("EIS stabilization (OIS is always on; EIS adds slight delay)");
        stabCheck.setTextColor(0xFFE5EAF2);
        stabCheck.setOnCheckedChangeListener((b, c) -> {
            if (suppressUiCallbacks) return;
            savePrefs();
            if (JpegStreamService.isServiceRunning()) startOrUpdateService(false);
        });
        videoCard.addView(stabCheck);

        crispCheck = new CheckBox(this);
        crispCheck.setText("Crisp edge enhancement");
        crispCheck.setTextColor(0xFFE5EAF2);
        crispCheck.setOnCheckedChangeListener((b, c) -> {
            if (suppressUiCallbacks) return;
            savePrefs();
            if (JpegStreamService.isServiceRunning()) startOrUpdateService(false);
        });
        videoCard.addView(crispCheck);

        root.addView(videoCard, cardLp());

        // Live ISP controls card
        LinearLayout ispCard = makeCard(0xFF181E27);
        ispCard.addView(makeSectionTitle("Live Camera Controls"));

        evLabel = makeFieldLabel("Exposure (EV): 0");
        ispCard.addView(evLabel);
        evSeek = new SeekBar(this);
        evSeek.setMax(24);
        evSeek.setProgress(12);
        evSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                int ev = evMin + prog;
                evLabel.setText("Exposure (EV): " + (ev > 0 ? ("+" + ev) : String.valueOf(ev)));
                if (fromUser && JpegStreamService.isServiceRunning()) {
                    sendLiveExtra(JpegStreamService.EXTRA_EV, ev);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        ispCard.addView(evSeek);

        zoomLabel = makeFieldLabel("Zoom: 1.0x");
        ispCard.addView(zoomLabel);
        zoomSeek = new SeekBar(this);
        zoomSeek.setMax(30); // 1.0x .. 4.0x in 0.1 steps
        zoomSeek.setProgress(0);
        zoomSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                float z = 1.0f + prog * 0.1f;
                zoomLabel.setText(String.format(Locale.US, "Zoom: %.1fx", z));
                if (fromUser && JpegStreamService.isServiceRunning()) {
                    Intent i = new Intent(MainActivity.this, JpegStreamService.class);
                    i.putExtra(JpegStreamService.EXTRA_ZOOM, z);
                    startServiceCompat(i);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        ispCard.addView(zoomSeek);

        LinearLayout ispBtnRow = new LinearLayout(this);
        ispBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        ispBtnRow.setPadding(0, dp(10), 0, 0);

        focusButton = makeActionButton("Focus & Lock", 0xFF2B3442);
        focusButton.setOnClickListener(v -> {
            if (!JpegStreamService.isServiceRunning()) return;
            JpegStreamService.StreamStatus st = JpegStreamService.getLatestStatus();
            Intent i = new Intent(this, JpegStreamService.class);
            if (st != null && st.focusLocked) {
                i.putExtra(JpegStreamService.EXTRA_FOCUS_LOCK, false);
            } else {
                i.putExtra(JpegStreamService.EXTRA_TRIGGER_AF, true);
            }
            startServiceCompat(i);
        });
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        fLp.rightMargin = dp(8);
        ispBtnRow.addView(focusButton, fLp);

        torchButton = makeActionButton("Torch: OFF", 0xFF2B3442);
        torchButton.setOnClickListener(v -> {
            if (!JpegStreamService.isServiceRunning()) return;
            JpegStreamService.StreamStatus st = JpegStreamService.getLatestStatus();
            boolean nextTorch = st == null || !st.torch;
            Intent i = new Intent(this, JpegStreamService.class);
            i.putExtra(JpegStreamService.EXTRA_TORCH, nextTorch);
            startServiceCompat(i);
        });
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ispBtnRow.addView(torchButton, tLp);
        ispCard.addView(ispBtnRow);
        root.addView(ispCard, cardLp());

        TextView help = new TextView(this);
        help.setText("USB: Connect cable + USB debugging, then run USBCam on PC.\n"
                + "Wi-Fi: Connect PC & phone to same Wi-Fi, run USBCam on PC, tap the discovered PC above.");
        help.setTextColor(0xFF8C98AA);
        help.setTextSize(12);
        help.setPadding(dp(4), dp(4), dp(4), dp(8));
        root.addView(help);

        setContentView(scroll);
    }

    private LinearLayout makeCard(int bgColor) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(12));
        card.setBackground(bg);
        return card;
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        return lp;
    }

    private TextView makeSectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFFFFFFFF);
        tv.setTextSize(15);
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setPadding(0, 0, 0, dp(6));
        return tv;
    }

    private TextView makeFieldLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFFA8B3C4);
        tv.setTextSize(12);
        tv.setPadding(0, dp(8), 0, dp(2));
        return tv;
    }

    private Spinner makeSpinner(String[] items) {
        Spinner s = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, items) {
            @Override
            public View getView(int pos, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(pos, convertView, parent);
                tv.setTextColor(0xFFFFFFFF);
                tv.setTextSize(14);
                tv.setPadding(dp(8), dp(8), dp(8), dp(8));
                return tv;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(adapter);
        s.setBackgroundColor(0xFF232B38);
        return s;
    }

    private Button makeActionButton(String text, int color) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(0xFFFFFFFF);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(8));
        b.setBackground(bg);
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        return b;
    }

    private AdapterView.OnItemSelectedListener onSelect(Runnable action) {
        return new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (!suppressUiCallbacks) action.run();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        };
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---------- state & prefs ----------

    private void loadPrefsIntoUi() {
        suppressUiCallbacks = true;
        try {
            frontCheck.setChecked(prefs.getInt("facing", StreamConfig.FACING_BACK) == StreamConfig.FACING_FRONT);
            sizeSpinner.setSelection(clampIdx(prefs.getInt("size_index", StreamConfig.DEFAULT_SIZE_INDEX),
                    StreamConfig.SIZES.length));
            codecSpinner.setSelection(codecToIdx(prefs.getInt("codec", StreamConfig.DEFAULT_CODEC)));
            qualitySpinner.setSelection(clampIdx(prefs.getInt("quality", StreamConfig.DEFAULT_QUALITY),
                    QUALITY_LABELS.length));
            fpsSpinner.setSelection(prefs.getInt("fps", 30) >= 55 ? 1 : 0);
            connSpinner.setSelection(clampIdx(prefs.getInt("conn_mode", StreamConfig.DEFAULT_CONN_MODE),
                    CONN_LABELS.length));
            orientSpinner.setSelection(clampIdx(prefs.getInt("orient", StreamConfig.DEFAULT_ORIENT),
                    ORIENT_LABELS.length));
            stabCheck.setChecked(prefs.getBoolean("eis_stab", false));
            crispCheck.setChecked(prefs.getInt("sharp", StreamConfig.DEFAULT_SHARP) == StreamConfig.SHARP_CRISP);
            wifiIpInput.setText(prefs.getString("wifi_host", ""));
        } finally {
            suppressUiCallbacks = false;
        }
    }

    private void savePrefs() {
        prefs.edit()
                .putInt("facing", frontCheck.isChecked() ? StreamConfig.FACING_FRONT : StreamConfig.FACING_BACK)
                .putInt("size_index", sizeSpinner.getSelectedItemPosition())
                .putInt("codec", CODEC_VALUES[codecSpinner.getSelectedItemPosition()])
                .putInt("quality", qualitySpinner.getSelectedItemPosition())
                .putInt("fps", FPS_VALUES[fpsSpinner.getSelectedItemPosition()])
                .putInt("conn_mode", connSpinner.getSelectedItemPosition())
                .putInt("orient", orientSpinner.getSelectedItemPosition())
                .putBoolean("eis_stab", stabCheck.isChecked())
                .putInt("sharp", crispCheck.isChecked() ? StreamConfig.SHARP_CRISP : StreamConfig.SHARP_NATURAL)
                .putString("wifi_host", wifiIpInput.getText().toString().trim())
                .apply();
    }

    private static int clampIdx(int i, int len) {
        return Math.max(0, Math.min(len - 1, i));
    }

    private static int codecToIdx(int codec) {
        for (int i = 0; i < CODEC_VALUES.length; i++) {
            if (CODEC_VALUES[i] == codec) return i;
        }
        return 0;
    }

    private boolean applyIntent(Intent in) {
        if (in == null) return false;
        suppressUiCallbacks = true;
        try {
            int facing = in.getIntExtra("facing", -1);
            int sizeIdx = in.getIntExtra("size_index", -1);
            if (facing == StreamConfig.FACING_FRONT) frontCheck.setChecked(true);
            else if (facing == StreamConfig.FACING_BACK) frontCheck.setChecked(false);
            if (sizeIdx >= 0) sizeSpinner.setSelection(clampIdx(sizeIdx, StreamConfig.SIZES.length));
        } finally {
            suppressUiCallbacks = false;
        }
        savePrefs();
        return in.hasExtra("facing") || in.hasExtra("size_index");
    }

    // ---------- service control ----------

    private void startOrUpdateService(boolean firstStart) {
        savePrefs();
        Intent i = new Intent(this, JpegStreamService.class);
        i.putExtra(JpegStreamService.EXTRA_FACING,
                frontCheck.isChecked() ? StreamConfig.FACING_FRONT : StreamConfig.FACING_BACK);
        i.putExtra(JpegStreamService.EXTRA_SIZE_INDEX, sizeSpinner.getSelectedItemPosition());
        i.putExtra(JpegStreamService.EXTRA_CODEC, CODEC_VALUES[codecSpinner.getSelectedItemPosition()]);
        i.putExtra(JpegStreamService.EXTRA_QUALITY, qualitySpinner.getSelectedItemPosition());
        i.putExtra(JpegStreamService.EXTRA_FPS, FPS_VALUES[fpsSpinner.getSelectedItemPosition()]);
        i.putExtra(JpegStreamService.EXTRA_CONN_MODE, connSpinner.getSelectedItemPosition());
        i.putExtra(JpegStreamService.EXTRA_WIFI_HOST, wifiIpInput.getText().toString().trim());
        i.putExtra(JpegStreamService.EXTRA_WIFI_PORT, StreamConfig.PORT);
        i.putExtra(JpegStreamService.EXTRA_ORIENT, orientSpinner.getSelectedItemPosition());
        i.putExtra(JpegStreamService.EXTRA_STABILIZATION, stabCheck.isChecked());
        i.putExtra(JpegStreamService.EXTRA_SHARPNESS,
                crispCheck.isChecked() ? StreamConfig.SHARP_CRISP : StreamConfig.SHARP_NATURAL);
        i.putExtra(JpegStreamService.EXTRA_FIRST_START, firstStart);
        startServiceCompat(i);
    }

    private void sendLiveExtra(String key, int val) {
        Intent i = new Intent(this, JpegStreamService.class);
        i.putExtra(key, val);
        startServiceCompat(i);
    }

    private void startServiceCompat(Intent i) {
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(i);
        } else {
            startService(i);
        }
    }

    private void stopStreaming() {
        Intent stop = new Intent(this, JpegStreamService.class);
        stop.putExtra("stop", true);
        startService(stop);
        updateStoppedStatus();
    }

    private void toggleStreaming() {
        if (JpegStreamService.isServiceRunning()) {
            stopStreaming();
        } else {
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.CAMERA}, 2);
                Toast.makeText(this, "Grant camera permission first", Toast.LENGTH_LONG).show();
                return;
            }
            startOrUpdateService(true);
        }
    }

    private void renderDiscoveredPeers(List<WifiDiscovery.PcEndpoint> peers) {
        discoveredContainer.removeAllViews();
        if (peers == null || peers.isEmpty()) {
            discoveredHint.setText("No PC discovered yet on Wi-Fi (ensure PC USBCam is open on same Wi-Fi)");
            return;
        }
        discoveredHint.setText("Discovered PC on Wi-Fi (tap to connect):");
        String curIp = wifiIpInput.getText().toString().trim();
        for (WifiDiscovery.PcEndpoint p : peers) {
            boolean selected = p.ip.equals(curIp);
            Button b = makeActionButton(
                    (selected ? "✓ " : "Connect: ") + p.name + " (" + p.ip + ")",
                    selected ? 0xFF1F7A5A : 0xFF2B3442);
            b.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(6);
            b.setOnClickListener(v -> {
                wifiIpInput.setText(p.ip);
                if (connSpinner.getSelectedItemPosition() == StreamConfig.CONN_USB) {
                    suppressUiCallbacks = true;
                    connSpinner.setSelection(StreamConfig.CONN_AUTO);
                    suppressUiCallbacks = false;
                }
                savePrefs();
                startOrUpdateService(false);
                Toast.makeText(this, "Connecting to " + p.name + " (" + p.ip + ")", Toast.LENGTH_SHORT).show();
            });
            discoveredContainer.addView(b, lp);
        }
    }

    private void updateStoppedStatus() {
        toggleButton.setText("Start streaming");
        statusTitle.setText("Stopped");
        statusDetail.setText("Tap Start streaming to activate camera");
    }

    private void applyServiceStatus(JpegStreamService.StreamStatus st) {
        if (!st.running) {
            updateStoppedStatus();
            return;
        }
        toggleButton.setText("Stop streaming");
        if (st.connected) {
            statusTitle.setText("Connected via " + st.transport);
            String rate = st.bitrateMbps > 0 ? (" • " + st.bitrateMbps + " Mbps") : "";
            statusDetail.setText(StreamConfig.codecName(st.codec) + " • "
                    + st.actualWidth + "x" + st.actualHeight + " @ " + st.targetFps + " fps" + rate
                    + (st.target != null ? ("\nTarget: " + st.target) : ""));
        } else {
            statusTitle.setText("Streaming (waiting for PC...)");
            statusDetail.setText(StreamConfig.codecName(st.codec) + " • "
                    + st.actualWidth + "x" + st.actualHeight + " @ " + st.targetFps + " fps");
        }

        // Sync controls quietly (handles remote changes from PC too)
        suppressUiCallbacks = true;
        try {
            frontCheck.setChecked(st.facing == StreamConfig.FACING_FRONT);
            sizeSpinner.setSelection(clampIdx(st.sizeIndex, StreamConfig.SIZES.length));
            orientSpinner.setSelection(clampIdx(st.orientMode, ORIENT_LABELS.length));
            stabCheck.setChecked(st.stabilization);
            crispCheck.setChecked(st.sharpness == StreamConfig.SHARP_CRISP);

            evMin = st.evMin;
            evMax = st.evMax;
            int evSpan = Math.max(1, evMax - evMin);
            evSeek.setEnabled(evMax > evMin);
            if (evSeek.getMax() != evSpan) evSeek.setMax(evSpan);
            evSeek.setProgress(Math.max(0, Math.min(evSpan, st.evIndex - evMin)));

            maxZoom = Math.max(1.0f, st.maxZoom);
            int zoomSteps = Math.max(1, Math.round((maxZoom - 1.0f) * 10f));
            zoomSeek.setEnabled(maxZoom > 1.05f);
            if (zoomSeek.getMax() != zoomSteps) zoomSeek.setMax(zoomSteps);
            zoomSeek.setProgress(Math.max(0, Math.min(zoomSteps, Math.round((st.zoom - 1.0f) * 10f))));

            focusButton.setText(st.focusLocked ? "Focus: LOCKED (tap unlock)" : "Focus & Lock");
            torchButton.setEnabled(st.hasTorch);
            torchButton.setText(st.hasTorch ? (st.torch ? "Torch: ON" : "Torch: OFF") : "Torch: N/A");
        } finally {
            suppressUiCallbacks = false;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (getIntent() == null || getIntent().getBooleanExtra("autostart", true)) {
                startOrUpdateService(true);
            }
        } else {
            Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show();
        }
    }
}
