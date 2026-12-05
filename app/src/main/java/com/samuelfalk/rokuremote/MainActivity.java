package com.samuelfalk.rokuremote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Roku Remote v1.5 — a full remote for Samuel's TCL Roku TV over home Wi-Fi
 * (Roku ECP, direct to the TV, no cloud). GUI follows the four-tab layout of
 * Samuel's reference app: Remote (touchpad/D-pad, volume, playback),
 * Channels (grid with the TV's own channel artwork), Devices (TV card +
 * status + log), Settings (Touchpad / Haptic Feedback / Keep Wifi Active).
 * Every command's result lands in the timestamped log on the Devices tab.
 * v1.5: the Devices tab finds Roku TVs automatically (SSDP scan when
 * the tab opens), devices are saved by name, and no TV address is built
 * into the app any more — it comes only from discovery or from the
 * manual Add Roku page. (Samuel's direction, Dec 4, 2026.)
 * v1.4: the D-pad was restyled to the dark circular-disc design Samuel
 * approved from the mockup (Dec 4, 2026), and the Remote tab's footer
 * status line was removed at his direction — status lives on Devices.
 * v1.3: status-line power wording fix — the power mode is formatted by
 * powerLabel() everywhere it is displayed, so it can never read
 * "Power PowerOn" again.
 */
public class MainActivity extends Activity {

    private static final String PREFS = "rokuremote";
    private static final String PREF_HOST = "tv_host";
    private static final String PREF_DEVICES = "devices";
    private static final String PREF_TOUCHPAD = "touchpad";
    private static final String PREF_HAPTIC = "haptic";
    private static final String PREF_WIFI = "keep_wifi";

    // Palette (layout reference: purple header, near-black content)
    private static final int PURPLE = 0xFF9C27B0;
    private static final int PURPLE_DARK = 0xFF4E2A63;
    private static final int BG = 0xFF14161A;
    private static final int BAR_BG = 0xFF1B1E24;
    private static final int CARD = 0xFF262A31;
    private static final int TILE = 0xFF22262D;
    private static final int BORDER = 0xFF3A3F47;
    private static final int TEXT2 = 0xFF9AA0A6;
    private static final int GREEN = 0xFF4CAF50;
    private static final int GREY_DOT = 0xFF757575;
    private static final int RED = 0xFFE53935;
    private static final int WHITE = Color.WHITE;

    // A single network thread, on purpose: commands are serialised, so
    // rapid taps reach the TV in the order they were pressed (a volume-up
    // can never overtake the volume-down before it), and the TV is never
    // hit with parallel requests it could answer out of order.
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat tsFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private final StringBuilder logBuf = new StringBuilder();

    // Header
    private LinearLayout searchHeader;
    private TextView titleHeader;
    // Pages
    private View[] pages = new View[4];
    private LinearLayout[] tabBtns = new LinearLayout[4];
    private TextView[] tabGlyphs = new TextView[4];
    private TextView[] tabLabels = new TextView[4];
    private int currentTab = -1;
    // Remote tab
    private View touchpadView;
    private View dpadView;
    // Channels tab
    private GridLayout channelsGrid;
    private TextView channelsStatus;
    private boolean channelsLoaded = false;
    private boolean channelsLoading = false;
    private final Map<String, Bitmap> iconCache = new HashMap<>();
    // Devices tab
    private TextView devName;
    private View devDot;
    private TextView devConn;
    private TextView devHostLine;
    private TextView devDetail;
    private TextView logView;
    private LinearLayout devicesList;
    private TextView scanStatus;
    // Add Roku page (v1.5): a sub-page over the Devices tab rather than a
    // fifth tab, so it lives in the same content frame as the tab pages
    // and borrows the header bar (its own addHeader row) while it is open.
    private LinearLayout addHeader;
    private View addDevicePage;
    private EditText addNameInput;
    private EditText addIpInput;
    private TextView addErrorText;
    // Discovery results, kept as {name, host} pairs — the same shape as
    // the saved-devices list, so a found TV can be saved with one tap and
    // no reshaping in between.
    private final List<String[]> foundDevices = new ArrayList<>();
    private boolean scanning = false;
    // Settings tab
    private TextView settingsHostValue;
    // TV state
    private String lastPowerMode = null;
    private boolean tvReachable = false;
    private WifiManager.WifiLock wifiLock;

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(PURPLE);
        getWindow().setNavigationBarColor(BAR_BG);
        // Migrate v1.4 users: seed Devices page with their existing TV selection
        // so it doesn't disappear while still being selected.
        migrateDevicesIfNeeded();
        buildUi();
        showTab(0);
        // v1.5: empty host means no TV selected yet
        String h = host();
        if (h.isEmpty()) {
            log("app started (v1.5), no TV selected yet");
        } else {
            log("app started (v1.5), TV host = " + h);
        }
        refreshStatus();
    }

    // The Wi-Fi lock is taken only while the app is in the foreground
    // (onResume/onPause) so it can keep the radio awake for low-latency
    // keypresses without draining the battery all day in the background.
    @Override
    protected void onResume() {
        super.onResume();
        updateWifiLock(true);
    }

    @Override
    protected void onPause() {
        updateWifiLock(false);
        super.onPause();
    }

    private void updateWifiLock(boolean foreground) {
        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(WIFI_SERVICE);
            if (wm == null) return;
            if (foreground && prefWifi()) {
                if (wifiLock == null) {
                    wifiLock = wm.createWifiLock(
                            WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "rokuremote:keepwifi");
                    wifiLock.setReferenceCounted(false);
                }
                if (!wifiLock.isHeld()) wifiLock.acquire();
            } else if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Exception ignored) {
            // Wi-Fi lock is a nicety; never crash the remote over it.
        }
    }

    // ------------------------------------------------------------------
    // Prefs
    // ------------------------------------------------------------------

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    /**
     * Returns the stored TV host address, or "" if none is set.
     * An empty string means no TV is currently selected (v1.5 behavior).
     * v1.4 apps will have a default, but v1.5 requires explicit TV selection.
     */
    private String host() {
        return prefs().getString(PREF_HOST, "");
    }

    // ------------------------------------------------------------------
    // Device management (v1.5: persist multiple TV selections)
    // ------------------------------------------------------------------

    /**
     * Load saved devices from prefs. Each line is "name[TAB]host".
     * Skips malformed lines (missing tab, empty host, empty name) instead
     * of crashing - a corrupt pref must not take the remote down.
     * Returns an empty list if the pref is absent or empty.
     */
    private List<String[]> loadDevices() {
        String pref = prefs().getString(PREF_DEVICES, null);
        if (pref == null || pref.isEmpty()) {
            return new ArrayList<>();
        }
        List<String[]> result = new ArrayList<>();
        String[] lines = pref.split("\n");
        for (String line : lines) {
            line = line.trim();
            if (line.isEmpty()) continue;
            int tabPos = line.indexOf('\t');
            if (tabPos <= 0) continue; // missing tab or tab at start
            String name = line.substring(0, tabPos).trim();
            String host = line.substring(tabPos + 1).trim();
            if (name.isEmpty() || host.isEmpty()) continue; // skip malformed
            result.add(new String[] { name, host });
        }
        return result;
    }

    /**
     * Save devices to prefs. Format is newline-joined "name[TAB]host".
     * Strips tabs and newlines from names to avoid corrupting the format.
     * Empty list saves an empty pref.
     */
    private void saveDevices(List<String[]> devices) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < devices.size(); i++) {
            String[] pair = devices.get(i);
            // Strip tabs/newlines from names to preserve format integrity
            String name = pair[0].replaceAll("[\t\r\n]", "").trim();
            String host = pair[1].replaceAll("[\t\r\n]", "").trim();
            if (i > 0) sb.append("\n");
            sb.append(name).append('\t').append(host);
        }
        prefs().edit().putString(PREF_DEVICES, sb.toString()).apply();
    }

    /**
     * Migrate from v1.4: if "devices" pref is absent but "tv_host" has
     * a value, seed one saved device named "Roku TV" with that host.
     * Upgrading apps keep their TV in tv_host; without this seed it would
     * vanish from the new Devices page while still being selected.
     */
    private void migrateDevicesIfNeeded() {
        String existingDevices = prefs().getString(PREF_DEVICES, null);
        if (existingDevices != null && !existingDevices.isEmpty()) {
            // Already have saved devices, nothing to migrate
            return;
        }
        String currentHost = host();
        if (!currentHost.isEmpty()) {
            // Seed the migrated device
            List<String[]> devices = loadDevices();
            devices.add(new String[] { "Roku TV", currentHost });
            saveDevices(devices);
        }
    }

    private boolean prefTouchpad() {
        return prefs().getBoolean(PREF_TOUCHPAD, true);
    }

    private boolean prefHaptic() {
        return prefs().getBoolean(PREF_HAPTIC, true);
    }

    private boolean prefWifi() {
        return prefs().getBoolean(PREF_WIFI, true);
    }

    private RokuClient client() {
        return new RokuClient(host());
    }

    /**
     * Display label for the TV's power-mode value. Roku reports the mode
     * already carrying its own prefix ("PowerOn", "PowerOff", "DisplayOff",
     * "Headless", ...), so when the UI also prefixed "Power " the footer
     * doubled the word and read "Power PowerOn". Return just the state
     * word instead: "PowerOn" -> "On", "PowerOff" -> "Off"; a value with
     * no "Power" prefix is shown as-is, so no state can ever double up.
     * Raw values are still what the power toggle compares against — this
     * helper is for display only.
     */
    private static String powerLabel(String mode) {
        if (mode == null || mode.isEmpty()) return "?";
        if (mode.startsWith("Power") && mode.length() > "Power".length()) {
            return mode.substring("Power".length());
        }
        return mode;
    }

    // ------------------------------------------------------------------
    // UI construction — shell (header, pages, tab bar)
    // ------------------------------------------------------------------

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        // ---- Header (purple) ----
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackgroundColor(PURPLE);
        header.setPadding(dp(14), dp(12), dp(14), dp(12));

        // Search-style header for Remote / Channels tabs
        searchHeader = new LinearLayout(this);
        searchHeader.setOrientation(LinearLayout.HORIZONTAL);
        searchHeader.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(round(WHITE, 26));
        pill.setPadding(dp(16), dp(11), dp(10), dp(11));
        TextView mag = new TextView(this);
        mag.setText("🔍 ");
        mag.setTextSize(15);
        TextView pillText = new TextView(this);
        pillText.setText("Launch keyboard");
        pillText.setTextColor(0xFF424242);
        pillText.setTextSize(16);
        TextView mic = new TextView(this);
        mic.setText(" 🎤");
        mic.setTextSize(16);
        mic.setPadding(dp(8), 0, dp(4), 0);
        pill.addView(mag);
        pill.addView(pillText, weightParams(1));
        pill.addView(mic);
        pill.setOnClickListener(v -> openTypeSearchDialog());
        mic.setOnClickListener(v -> openTypeSearchDialog());
        searchHeader.addView(pill, weightParams(1));

        // Power symbol drawn with Canvas: the ⏻ glyph (U+23FB) is missing
        // from many device fonts and rendered as tofu in testing.
        View powerBtn = new View(this) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

            @Override
            protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                float cx = getWidth() / 2f;
                float cy = getHeight() / 2f;
                float r = Math.min(getWidth(), getHeight()) * 0.25f;
                paint.setColor(RED);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(3));
                paint.setStrokeCap(Paint.Cap.ROUND);
                canvas.drawArc(cx - r, cy - r, cx + r, cy + r, -55, 290, false, paint);
                canvas.drawLine(cx, cy - r - dp(3), cx, cy + dp(2), paint);
            }
        };
        powerBtn.setBackground(circle(WHITE));
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(dp(52), dp(52));
        pp.leftMargin = dp(12);
        powerBtn.setLayoutParams(pp);
        powerBtn.setOnClickListener(v -> {
            // Toggle from the last known power state; explicit On/Off buttons
            // also live on the Devices tab.
            String target = "PowerOn".equals(lastPowerMode) ? "PowerOff" : "PowerOn";
            key(target, "power toggle -> " + target);
        });
        searchHeader.addView(powerBtn);
        header.addView(searchHeader);

        // Title header for Devices / Settings tabs
        titleHeader = new TextView(this);
        titleHeader.setTextColor(WHITE);
        titleHeader.setTextSize(21);
        titleHeader.setGravity(Gravity.CENTER);
        titleHeader.setVisibility(View.GONE);
        header.addView(titleHeader);

        // Back-arrow header for the Add Roku sub-page: shown instead of
        // both headers above while the form is open, so the page reads as
        // a place you go back FROM, matching Samuel's reference design.
        addHeader = new LinearLayout(this);
        addHeader.setOrientation(LinearLayout.HORIZONTAL);
        addHeader.setGravity(Gravity.CENTER_VERTICAL);
        addHeader.setVisibility(View.GONE);
        TextView backArrow = new TextView(this);
        backArrow.setText("←");
        backArrow.setTextColor(WHITE);
        backArrow.setTextSize(24);
        backArrow.setPadding(dp(4), dp(2), dp(14), dp(2));
        backArrow.setOnClickListener(v -> closeAddDevicePage());
        addHeader.addView(backArrow);
        TextView addTitle = new TextView(this);
        addTitle.setText("Add Roku");
        addTitle.setTextColor(WHITE);
        addTitle.setTextSize(21);
        addTitle.setGravity(Gravity.CENTER);
        addHeader.addView(addTitle, weightParams(1));
        // Spacer matching the back arrow's footprint, so the title sits
        // truly centered rather than pushed right by the arrow's width.
        TextView addSpacer = new TextView(this);
        addSpacer.setText("←");
        addSpacer.setTextSize(24);
        addSpacer.setPadding(dp(4), dp(2), dp(14), dp(2));
        addSpacer.setVisibility(View.INVISIBLE);
        addHeader.addView(addSpacer);
        header.addView(addHeader);

        root.addView(header);

        // ---- Pages ----
        FrameLayout content = new FrameLayout(this);
        pages[0] = buildRemotePage();
        pages[1] = buildChannelsPage();
        pages[2] = buildDevicesPage();
        pages[3] = buildSettingsPage();
        for (View p : pages) {
            p.setVisibility(View.GONE);
            content.addView(p, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        // The Add Roku sub-page shares the content frame with the tabs;
        // it starts hidden and openAddDevicePage() swaps it in over the
        // Devices page (the tab bar stays, and showTab() hides it again).
        addDevicePage = buildAddDevicePage();
        addDevicePage.setVisibility(View.GONE);
        content.addView(addDevicePage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- Bottom tab bar ----
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackgroundColor(BAR_BG);
        tabBar.setPadding(0, dp(6), 0, dp(6));
        String[] glyphs = {"🎮", "▦", "🖥", "⚙"};
        String[] labels = {"Remote", "Channels", "Devices", "Settings"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            LinearLayout tab = new LinearLayout(this);
            tab.setOrientation(LinearLayout.VERTICAL);
            tab.setGravity(Gravity.CENTER);
            TextView g = new TextView(this);
            g.setText(glyphs[i]);
            g.setTextSize(21);
            g.setGravity(Gravity.CENTER);
            g.setPadding(dp(16), dp(3), dp(16), dp(3));
            TextView l = new TextView(this);
            l.setText(labels[i]);
            l.setTextSize(12);
            l.setGravity(Gravity.CENTER);
            tab.addView(g);
            tab.addView(l);
            tab.setOnClickListener(v -> showTab(idx));
            tabBtns[i] = tab;
            tabGlyphs[i] = g;
            tabLabels[i] = l;
            tabBar.addView(tab, weightParams(1));
        }
        root.addView(tabBar);

        setContentView(root);
    }

    private void showTab(int idx) {
        if (idx == currentTab) return;
        currentTab = idx;
        // A tab tap always closes the Add Roku sub-page first: the form
        // belongs to the Devices tab, and "take me to that tab" must not
        // leave the form floating over the newly shown page. Its header
        // goes with it; the normal headers are restored just below.
        if (addDevicePage != null) addDevicePage.setVisibility(View.GONE);
        if (addHeader != null) addHeader.setVisibility(View.GONE);
        for (int i = 0; i < 4; i++) {
            pages[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
            boolean sel = i == idx;
            tabGlyphs[i].setTextColor(sel ? PURPLE : TEXT2);
            tabLabels[i].setTextColor(sel ? PURPLE : TEXT2);
            tabGlyphs[i].setBackground(sel ? round(PURPLE_DARK, 18) : null);
        }
        boolean searchStyle = idx == 0 || idx == 1;
        searchHeader.setVisibility(searchStyle ? View.VISIBLE : View.GONE);
        titleHeader.setVisibility(searchStyle ? View.GONE : View.VISIBLE);
        if (idx == 2) titleHeader.setText("Devices");
        if (idx == 3) titleHeader.setText("Settings");
        if (idx == 1 && !channelsLoaded && !channelsLoading) loadChannels();
        if (idx == 2) {
            refreshStatus();
            renderDevices();
            // Opening Devices is what starts discovery — Samuel's rule is
            // that the scan just happens, with no scan button to find.
            startScan();
        }
    }

    // The Android Back button closes the Add Roku form before it exits
    // the app: a user who taps Back mid-form expects the form to close,
    // not the remote to vanish from under them.
    @Override
    public void onBackPressed() {
        if (addDevicePage != null && addDevicePage.getVisibility() == View.VISIBLE) {
            closeAddDevicePage();
            return;
        }
        super.onBackPressed();
    }

    // ------------------------------------------------------------------
    // Remote tab
    // ------------------------------------------------------------------

    private View buildRemotePage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(18), dp(10), dp(18), dp(10));

        // Volume row: mute / down / up
        LinearLayout volRow = new LinearLayout(this);
        volRow.setOrientation(LinearLayout.HORIZONTAL);
        volRow.addView(glyphBtn("🔇", v -> key("VolumeMute", "mute")), weightParams(1));
        volRow.addView(glyphBtn("🔉", v -> key("VolumeDown", "volume down")), weightParams(1));
        volRow.addView(glyphBtn("🔊", v -> key("VolumeUp", "volume up")), weightParams(1));
        page.addView(volRow);

        // Touchpad (Settings toggle swaps this with the D-pad)
        FrameLayout padFrame = new FrameLayout(this);
        TextView padHint = new TextView(this);
        padHint.setText("Swipe to navigate\nTap for \"ok\"");
        padHint.setTextColor(TEXT2);
        padHint.setTextSize(14);
        padHint.setGravity(Gravity.CENTER);
        touchpadView = padHint;
        FrameLayout padBox = new FrameLayout(this);
        padBox.setBackground(roundStroke(0xFF1D2026, BORDER, 28));
        padBox.addView(padHint, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        GestureDetector gd = new GestureDetector(this,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDown(MotionEvent e) {
                        return true;
                    }

                    @Override
                    public boolean onSingleTapUp(MotionEvent e) {
                        key("Select", "touchpad tap (select)");
                        return true;
                    }

                    @Override
                    public boolean onFling(MotionEvent e1, MotionEvent e2,
                                           float vx, float vy) {
                        if (e1 == null || e2 == null) return false;
                        float dx = e2.getX() - e1.getX();
                        float dy = e2.getY() - e1.getY();
                        float adx = Math.abs(dx), ady = Math.abs(dy);
                        // Minimum travel before a gesture counts as a
                        // swipe: below this it is a tap or hand jitter,
                        // and firing a direction for it would move the
                        // TV's cursor when the user meant to press OK.
                        if (Math.max(adx, ady) < dp(36)) return false;
                        if (adx > ady) {
                            key(dx > 0 ? "Right" : "Left", "touchpad swipe");
                        } else {
                            key(dy > 0 ? "Down" : "Up", "touchpad swipe");
                        }
                        return true;
                    }
                });
        padBox.setOnTouchListener((v, e) -> gd.onTouchEvent(e));
        padFrame.addView(padBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams padLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300));
        padLp.topMargin = dp(10);
        page.addView(padFrame, padLp);
        touchpadView = padFrame;

        // D-pad (shown when the Touchpad setting is off)
        dpadView = buildDpad();
        dpadView.setVisibility(View.GONE);
        LinearLayout.LayoutParams dpadLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300));
        dpadLp.topMargin = dp(10);
        // The D-pad replaces the touchpad in the same slot: it is added right
        // after the pad frame and only one of the two is visible. To keep the
        // layout stable it sits in the flow; its height matches the pad.
        page.addView(dpadView, dpadLp);
        applyPadMode();

        // Back / Home / Replay / Options row
        LinearLayout navRow = new LinearLayout(this);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        navRow.addView(iconLabelBtn("←", "Back", v -> key("Back", "back")), weightParams(1));
        navRow.addView(iconLabelBtn("⌂", "Home", v -> key("Home", "home")), weightParams(1));
        navRow.addView(iconLabelBtn("↺", "Replay", v -> key("InstantReplay", "replay")), weightParams(1));
        navRow.addView(iconLabelBtn("✳", "Options", v -> key("Info", "options/info")), weightParams(1));
        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        navLp.topMargin = dp(12);
        page.addView(navRow, navLp);

        // Playback bar: Rev | big Play/Pause | Fwd
        LinearLayout playBar = new LinearLayout(this);
        playBar.setOrientation(LinearLayout.HORIZONTAL);
        playBar.setGravity(Gravity.CENTER_VERTICAL);
        playBar.setBackground(round(0xFF0D0E11, 34));
        playBar.setPadding(dp(18), dp(8), dp(18), dp(8));
        playBar.addView(glyphBtn("⏪", v -> key("Rev", "rewind")), weightParams(1));
        TextView playBtn = new TextView(this);
        playBtn.setText("⏯");
        playBtn.setTextSize(30);
        playBtn.setTextColor(0xFF14161A);
        playBtn.setGravity(Gravity.CENTER);
        playBtn.setBackground(circle(WHITE));
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(dp(68), dp(68));
        playBtn.setLayoutParams(pbLp);
        playBtn.setOnClickListener(v -> key("Play", "play/pause"));
        playBar.addView(playBtn);
        playBar.addView(glyphBtn("⏩", v -> key("Fwd", "fast-forward")), weightParams(1));
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        playLp.topMargin = dp(14);
        page.addView(playBar, playLp);

        // No status line under the playback bar: Samuel asked for the
        // Remote tab's footer line ("TV name • On • app") to be removed
        // (Dec 4, 2026). The same information stays on the Devices tab;
        // the page simply ends with the playback bar now — nothing is
        // added here to fill the space, so no empty gap remains.
        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        return scroll;
    }

    /**
     * The big button D-pad shown in the touchpad's slot when the Touchpad
     * setting is OFF. v1.4 restyle (design mockup approved by Samuel,
     * Dec 4, 2026): the v1.1 white panel with its grey OK ring is gone.
     * The slot now holds a dark charcoal panel — the same treatment as
     * the touchpad box it swaps with, so flipping the setting never
     * changes the slot's footprint or clashes with the dark page — and
     * on it a proper circular D-pad disc: a subtle rim around the disc's
     * edge, a dark groove ring circling the hub, light chevrons on the
     * disc, and a raised center OK button ringed in the app's purple
     * with a soft top sheen, so the pad reads as one physical control
     * instead of a white box pasted onto a dark screen. Still drawn with
     * Canvas (no font-glyph roulette) and tap-zoned exactly as before:
     * center = Select, quadrants = the four directions.
     */
    private class DpadView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        // Zone the finger is currently down on: -1 none, 0 OK, 1..4 =
        // Up/Right/Down/Left. Tracked only so the pressed zone can be
        // shaded while it is touched — a pad you cannot see react feels
        // broken even when the keypress lands. The keypress itself still
        // fires on release, for the zone under the finger at release
        // (see onTouchEvent), so the shading never changes behavior.
        private int pressedZone = -1;

        DpadView(android.content.Context ctx) {
            super(ctx);
            setBackground(roundStroke(0xFF1D2026, BORDER, 28));
            textPaint.setColor(WHITE);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        }

        // Disc and OK-button radii, shared by the drawing and the touch
        // zoning so the zones can never drift away from what is actually
        // on screen. Sized from the smaller dimension: the slot is wider
        // than it is tall, and the disc must fit the height.
        private float discR() {
            return Math.min(getWidth(), getHeight()) * 0.42f;
        }

        private float okR() {
            return discR() * 0.46f;
        }

        // The OK tap zone is the drawn button plus a generous margin:
        // the button is still a smallish target, and a tap just outside
        // it is far more likely to be a missed OK than a deliberate
        // direction press.
        private float okZoneR() {
            return okR() + dp(16);
        }

        private int zoneFor(float x, float y) {
            float dx = x - getWidth() / 2f;
            float dy = y - getHeight() / 2f;
            if (Math.hypot(dx, dy) < okZoneR()) return 0;
            if (Math.abs(dx) > Math.abs(dy)) return dx > 0 ? 2 : 4;
            return dy > 0 ? 3 : 1;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float discR = discR();
            float okR = okR();
            // The groove ring sits midway between the OK button and the
            // chevrons: it is the visual "hub" the button rises from.
            float grooveR = discR * 0.62f;

            // Disc shadow, then the disc itself. The shadow is a plain
            // offset dark circle drawn first: it lifts the disc off the
            // panel without any blur machinery.
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x59000000);
            canvas.drawCircle(cx, cy + dp(3), discR, paint);
            paint.setColor(0xFF232830);
            canvas.drawCircle(cx, cy, discR, paint);

            // Pressed-zone shading, drawn under everything else on the
            // disc: a translucent white wedge of the touched quadrant
            // (or the whole hub for OK). Because the hub, chevrons and
            // button are drawn over it, the wedge reads as the quadrant
            // itself lighting up.
            if (pressedZone > 0) {
                paint.setColor(0x1FFFFFFF);
                // Canvas arc angles run clockwise from 3 o'clock, so the
                // Up wedge (zone 1) starts at 225°, and each following
                // zone (Right, Down, Left) starts 90° further around.
                float start = 225f + (pressedZone - 1) * 90f;
                canvas.drawArc(cx - discR, cy - discR, cx + discR, cy + discR,
                        start, 90, true, paint);
            } else if (pressedZone == 0) {
                paint.setColor(0x1FFFFFFF);
                canvas.drawCircle(cx, cy, grooveR, paint);
            }

            // Rim: a light hairline at the disc's edge, plus a darker
            // groove line just inside it — together they fake the turned
            // metal edge in the mockup with two cheap strokes.
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(0xFF4A525E);
            paint.setStrokeWidth(dp(1));
            canvas.drawCircle(cx, cy, discR - dp(1), paint);
            paint.setColor(0xFF17191D);
            paint.setStrokeWidth(dp(2));
            canvas.drawCircle(cx, cy, discR * 0.93f, paint);

            // Hub disc and its groove: the hub is a hair lighter than
            // the disc, and the groove is a dark ring with a light hair
            // just outside it (the lit lip of a real groove).
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFF22262E);
            canvas.drawCircle(cx, cy, grooveR, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(0xFF58616E);
            paint.setStrokeWidth(dp(1));
            canvas.drawCircle(cx, cy, grooveR + dp(2), paint);
            paint.setColor(0xFF101216);
            paint.setStrokeWidth(dp(3));
            canvas.drawCircle(cx, cy, grooveR, paint);

            // Chevrons: light now (they sit on the dark disc), placed on
            // the ring between the groove and the rim, same rounded
            // stroke style as the old pad for a familiar hand feel.
            paint.setColor(0xFFE8EAED);
            paint.setStrokeWidth(dp(7));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            float s = discR * 0.30f;
            float ring = discR * 0.80f;
            drawChevron(canvas, cx - s, cy - ring + s * 0.7f, cx, cy - ring, cx + s, cy - ring + s * 0.7f);
            drawChevron(canvas, cx - s, cy + ring - s * 0.7f, cx, cy + ring, cx + s, cy + ring - s * 0.7f);
            drawChevron(canvas, cx - ring + s * 0.7f, cy - s, cx - ring, cy, cx - ring + s * 0.7f, cy + s);
            drawChevron(canvas, cx + ring - s * 0.7f, cy - s, cx + ring, cy, cx + ring - s * 0.7f, cy + s);

            // OK button: shadow, raised face, the purple ring (the app's
            // accent color ties the pad to the rest of the UI), a soft
            // sheen arc across the top like light catching the bevel,
            // and the label.
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x59000000);
            canvas.drawCircle(cx, cy + dp(2), okR, paint);
            paint.setColor(0xFF343B45);
            canvas.drawCircle(cx, cy, okR, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(PURPLE);
            paint.setStrokeWidth(dp(2));
            canvas.drawCircle(cx, cy, okR - dp(1), paint);
            paint.setColor(0x55FFFFFF);
            paint.setStrokeWidth(dp(2));
            canvas.drawArc(cx - okR * 0.72f, cy - okR * 0.72f,
                    cx + okR * 0.72f, cy + okR * 0.72f, -160, 140, false, paint);
            textPaint.setTextSize(okR * 0.58f);
            // Center the label on the cap height, not the baseline:
            // baseline-at-center sits visibly low for all-caps text.
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float baseline = cy - (fm.ascent + fm.descent) / 2f;
            canvas.drawText("OK", cx, baseline, textPaint);
        }

        private void drawChevron(Canvas c, float x1, float y1, float x2, float y2,
                                 float x3, float y3) {
            android.graphics.Path p = new android.graphics.Path();
            p.moveTo(x1, y1);
            p.lineTo(x2, y2);
            p.lineTo(x3, y3);
            c.drawPath(p, paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            // Act only on release: acting on ACTION_DOWN or on move
            // events would fire repeatedly/for the wrong zone while the
            // finger is still travelling, so one tap must mean exactly
            // one keypress, decided by where the finger ended up. The
            // down/move events only drive the pressed-zone shading.
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_MOVE:
                    pressedZone = zoneFor(e.getX(), e.getY());
                    invalidate();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    pressedZone = -1;
                    invalidate();
                    return true;
                case MotionEvent.ACTION_UP:
                    int zone = zoneFor(e.getX(), e.getY());
                    pressedZone = -1;
                    invalidate();
                    if (zone == 0) {
                        key("Select", "d-pad OK (select)");
                    } else if (zone == 2) {
                        key("Right", "d-pad");
                    } else if (zone == 4) {
                        key("Left", "d-pad");
                    } else if (zone == 3) {
                        key("Down", "d-pad");
                    } else {
                        key("Up", "d-pad");
                    }
                    return true;
                default:
                    return true;
            }
        }
    }

    private View buildDpad() {
        return new DpadView(this);
    }

    private void applyPadMode() {
        boolean pad = prefTouchpad();
        if (touchpadView != null) touchpadView.setVisibility(pad ? View.VISIBLE : View.GONE);
        if (dpadView != null) dpadView.setVisibility(pad ? View.GONE : View.VISIBLE);
    }

    // ------------------------------------------------------------------
    // Channels tab
    // ------------------------------------------------------------------

    private View buildChannelsPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(12), dp(10), dp(12), dp(10));

        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("Channels on your TV");
        title.setTextColor(WHITE);
        title.setTextSize(16);
        headRow.addView(title, weightParams(1));
        Button refresh = new Button(this);
        refresh.setText("Refresh");
        refresh.setOnClickListener(v -> {
            channelsLoaded = false;
            iconCache.clear();
            loadChannels();
        });
        headRow.addView(refresh);
        page.addView(headRow);

        channelsStatus = new TextView(this);
        channelsStatus.setTextColor(TEXT2);
        channelsStatus.setTextSize(13);
        page.addView(channelsStatus);

        channelsGrid = new GridLayout(this);
        channelsGrid.setColumnCount(2);
        channelsGrid.setAlignmentMode(GridLayout.ALIGN_BOUNDS);
        page.addView(channelsGrid, fullWidth());

        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        return scroll;
    }

    private void loadChannels() {
        // Re-entry guard: tab switches and Refresh can both call this
        // while a load is in flight, and two concurrent loads would
        // interleave tile building and icon fetches into a garbled grid.
        if (channelsLoading) return;
        // No device selected: prevent network call at an empty address.
        if (host().isEmpty()) {
            channelsStatus.setText("No device selected - find your TV on the Devices tab first.");
            return;
        }
        channelsLoading = true;
        channelsStatus.setText("Loading channels from the TV…");
        channelsGrid.removeAllViews();
        net.execute(() -> {
            try {
                List<String[]> apps = client().apps();
                ui.post(() -> buildChannelTiles(apps));
                log("channels -> " + apps.size() + " listed");
                // Fetch each channel's artwork from the TV itself.
                for (String[] a : apps) {
                    final String id = a[0];
                    if (iconCache.containsKey(id)) continue;
                    try {
                        byte[] png = client().icon(id);
                        Bitmap bm = BitmapFactory.decodeByteArray(png, 0, png.length);
                        if (bm != null) {
                            iconCache.put(id, bm);
                            ui.post(() -> applyIcon(id, bm));
                        }
                    } catch (Exception ignored) {
                        // No artwork for this entry (common for TV inputs):
                        // the tile keeps its generic placeholder.
                    }
                }
                ui.post(() -> {
                    channelsStatus.setText(apps.size() + " channels — tap one to launch it on the TV");
                    channelsLoaded = true;
                    channelsLoading = false;
                });
            } catch (Exception e) {
                ui.post(() -> {
                    channelsStatus.setText("Couldn't load channels from " + host()
                            + " — " + shortErr(e) + ". Check the TV address in Settings, then Refresh.");
                    channelsLoading = false;
                });
                log("channels -> FAILED: " + shortErr(e));
            }
        });
    }

    private final Map<String, ImageView> tileImages = new HashMap<>();

    private void buildChannelTiles(List<String[]> apps) {
        channelsGrid.removeAllViews();
        tileImages.clear();
        for (String[] a : apps) {
            final String id = a[0];
            final String name = a[1];
            boolean isInput = id.startsWith("tvinput");

            LinearLayout tile = new LinearLayout(this);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER);
            tile.setBackground(round(TILE, 14));
            tile.setPadding(dp(8), dp(10), dp(8), dp(8));

            FrameLayout imgBox = new FrameLayout(this);
            TextView placeholder = new TextView(this);
            placeholder.setText(isInput ? "📺" : "▶");
            placeholder.setTextSize(34);
            placeholder.setTextColor(TEXT2);
            placeholder.setGravity(Gravity.CENTER);
            imgBox.addView(placeholder, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            ImageView img = new ImageView(this);
            img.setScaleType(ImageView.ScaleType.FIT_CENTER);
            img.setAdjustViewBounds(false);
            imgBox.addView(img, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            tile.addView(imgBox, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(78)));
            tileImages.put(id, img);
            Bitmap cached = iconCache.get(id);
            if (cached != null) img.setImageBitmap(cached);

            TextView label = new TextView(this);
            label.setText(name);
            label.setTextColor(WHITE);
            label.setTextSize(13);
            label.setGravity(Gravity.CENTER);
            label.setMaxLines(2);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            llp.topMargin = dp(6);
            tile.addView(label, llp);

            tile.setOnClickListener(v -> {
                buzz();
                runLogged("launch " + name + " (id " + id + ")", () -> client().launch(id));
            });

            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = 0;
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            lp.setMargins(dp(5), dp(5), dp(5), dp(5));
            channelsGrid.addView(tile, lp);
        }
    }

    private void applyIcon(String id, Bitmap bm) {
        ImageView img = tileImages.get(id);
        if (img != null) img.setImageBitmap(bm);
    }

    // ------------------------------------------------------------------
    // Devices tab
    // ------------------------------------------------------------------

    private View buildDevicesPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(14), dp(16), dp(14));

        // TV card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(roundStroke(CARD, BORDER, 16));
        card.setPadding(dp(16), dp(14), dp(12), dp(14));

        TextView tvGlyph = new TextView(this);
        tvGlyph.setText("🖥");
        tvGlyph.setTextSize(34);
        card.addView(tvGlyph);

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        midLp.leftMargin = dp(14);
        devName = new TextView(this);
        devName.setText("Roku TV");
        devName.setTextColor(WHITE);
        devName.setTextSize(18);
        devName.setTypeface(null, android.graphics.Typeface.BOLD);
        mid.addView(devName);
        LinearLayout connRow = new LinearLayout(this);
        connRow.setOrientation(LinearLayout.HORIZONTAL);
        connRow.setGravity(Gravity.CENTER_VERTICAL);
        devDot = new View(this);
        devDot.setBackground(circle(GREY_DOT));
        connRow.addView(devDot, new LinearLayout.LayoutParams(dp(11), dp(11)));
        devConn = new TextView(this);
        devConn.setText(" Checking…");
        devConn.setTextColor(TEXT2);
        devConn.setTextSize(14);
        connRow.addView(devConn);
        mid.addView(connRow);
        devHostLine = new TextView(this);
        devHostLine.setTextColor(TEXT2);
        devHostLine.setTextSize(12.5f);
        mid.addView(devHostLine);
        card.addView(mid, midLp);

        TextView edit = new TextView(this);
        edit.setText("✎");
        edit.setTextSize(22);
        edit.setTextColor(WHITE);
        edit.setPadding(dp(10), dp(10), dp(10), dp(10));
        edit.setOnClickListener(v -> openDeviceEditor(selectedDeviceName(), host()));
        card.addView(edit);
        page.addView(card);

        // Other saved TVs and TVs found by the network scan render below
        // the selected TV's card as cards of their own. renderDevices()
        // rebuilds this list whenever the saved list, the selection, or
        // the scan results change, so it is a container, not built once.
        devicesList = new LinearLayout(this);
        devicesList.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        listLp.topMargin = dp(12);
        page.addView(devicesList, listLp);
        scanStatus = new TextView(this);
        scanStatus.setTextColor(TEXT2);
        scanStatus.setTextSize(12.5f);
        LinearLayout.LayoutParams scanLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scanLp.topMargin = dp(8);
        page.addView(scanStatus, scanLp);

        devDetail = new TextView(this);
        devDetail.setTextColor(WHITE);
        devDetail.setTextSize(14);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dLp.topMargin = dp(12);
        page.addView(devDetail, dLp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.addView(btn("Refresh status", v -> refreshStatus()), weightParams(1));
        btnRow.addView(btn("Power On", v -> key("PowerOn", "power on")), weightParams(1));
        btnRow.addView(btn("Power Off", v -> key("PowerOff", "power off")), weightParams(1));
        page.addView(btnRow);

        Button add = new Button(this);
        add.setText("Add Device");
        add.setTextColor(WHITE);
        add.setBackground(round(PURPLE, 12));
        add.setOnClickListener(v -> openAddDevicePage());
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54));
        aLp.topMargin = dp(16);
        page.addView(add, aLp);
        TextView addNote = new TextView(this);
        addNote.setText("TVs on this Wi-Fi are found automatically above. Add Device is for typing an address in by hand.");
        addNote.setTextColor(TEXT2);
        addNote.setTextSize(12);
        page.addView(addNote);

        TextView logHead = header("Log");
        page.addView(logHead);
        logView = new TextView(this);
        logView.setTextSize(12);
        logView.setTextColor(0xFFC9CDD2);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        page.addView(logView);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        return scroll;
    }

    // ------------------------------------------------------------------
    // Devices tab — device list, discovery, selection (v1.5)
    // ------------------------------------------------------------------

    /** Name of the currently selected device, for the card's edit pencil. */
    private String selectedDeviceName() {
        String h = host();
        for (String[] d : loadDevices()) {
            if (d[1].equals(h)) return d[0];
        }
        // No saved entry matches (e.g. the host was typed in Settings):
        // fall back to the generic card title rather than inventing one.
        return "Roku TV";
    }

    private boolean containsHost(List<String[]> devices, String h) {
        for (String[] d : devices) {
            if (d[1].equals(h)) return true;
        }
        return false;
    }

    /**
     * Rebuild the list of device cards under the selected TV's card:
     * every saved TV except the selected one, then every TV the scan
     * found that is not saved yet. The selected TV is deliberately not
     * repeated here — its detailed card at the top (driven by
     * refreshStatus()) already shows live status, and listing it twice
     * would invite tapping a dead duplicate.
     */
    private void renderDevices() {
        if (devicesList == null) return;
        devicesList.removeAllViews();
        String selected = host();
        List<String[]> saved = loadDevices();
        boolean anyRow = false;
        for (String[] d : saved) {
            if (d[1].equals(selected)) continue;
            devicesList.addView(otherDeviceCard(d[0], d[1], true));
            anyRow = true;
        }
        for (String[] d : foundDevices) {
            if (containsHost(saved, d[1]) || d[1].equals(selected)) continue;
            devicesList.addView(otherDeviceCard(d[0], d[1], false));
            anyRow = true;
        }
        if (scanStatus != null) {
            if (scanning) {
                scanStatus.setText("Searching this Wi-Fi for Roku TVs…");
            } else if (!anyRow) {
                // Nothing else to show: say so only when a scan has had
                // its chance, so the line never cries wolf mid-search.
                scanStatus.setText(foundDevices.isEmpty()
                        ? "No other Roku TVs found on this Wi-Fi."
                        : "");
            } else {
                scanStatus.setText("");
            }
        }
    }

    /**
     * One card for a non-selected device. A saved TV's card selects it on
     * tap and carries the edit pencil; a freshly found TV's card saves
     * AND selects on tap — discovery that still makes the user retype
     * the address by hand would defeat the point of scanning.
     */
    private View otherDeviceCard(String name, String devHost, boolean saved) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(roundStroke(CARD, BORDER, 16));
        card.setPadding(dp(16), dp(12), dp(12), dp(12));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(10);
        card.setLayoutParams(cardLp);

        TextView glyph = new TextView(this);
        glyph.setText("🖥");
        glyph.setTextSize(28);
        card.addView(glyph);

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        midLp.leftMargin = dp(14);
        TextView nameView = new TextView(this);
        nameView.setText(name);
        nameView.setTextColor(WHITE);
        nameView.setTextSize(16);
        nameView.setTypeface(null, android.graphics.Typeface.BOLD);
        mid.addView(nameView);
        TextView sub = new TextView(this);
        sub.setText(saved ? devHost + ":8060" : devHost + ":8060 — tap to save & connect");
        sub.setTextColor(TEXT2);
        sub.setTextSize(12.5f);
        mid.addView(sub);
        card.addView(mid, midLp);

        if (saved) {
            TextView edit = new TextView(this);
            edit.setText("✎");
            edit.setTextSize(20);
            edit.setTextColor(WHITE);
            edit.setPadding(dp(10), dp(10), dp(10), dp(10));
            edit.setOnClickListener(v -> openDeviceEditor(name, devHost));
            card.addView(edit);
        }
        card.setOnClickListener(v -> {
            if (!saved) {
                List<String[]> devices = loadDevices();
                if (!containsHost(devices, devHost)) {
                    devices.add(new String[]{name, devHost});
                    saveDevices(devices);
                }
            }
            selectDevice(name, devHost);
        });
        return card;
    }

    /**
     * Make a device the one this remote drives. Mirrors the old
     * host-editor save path on purpose: cached channels and artwork
     * belong to the old TV, so they are dropped rather than shown (or
     * launched) against the new one.
     */
    private void selectDevice(String name, String devHost) {
        prefs().edit().putString(PREF_HOST, devHost).apply();
        if (settingsHostValue != null) settingsHostValue.setText(devHost);
        channelsLoaded = false;
        iconCache.clear();
        log("TV selected: " + name + " (" + devHost + ")");
        renderDevices();
        refreshStatus();
        if (currentTab == 1) loadChannels();
    }

    /**
     * Rename / re-address / remove one saved device. Removing the
     * SELECTED device clears the selection too — leaving tv_host
     * pointing at a device the user just deleted would resurrect it on
     * the next launch as a ghost.
     */
    private void openDeviceEditor(String name, String devHost) {
        if (devHost == null || devHost.isEmpty()) {
            // The selected card's pencil with nothing selected yet: the
            // honest move is the manual Add page, not an editor for a
            // device that does not exist.
            openAddDevicePage();
            return;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(4));
        EditText nameInput = new EditText(this);
        nameInput.setSingleLine(true);
        nameInput.setText(name);
        nameInput.setHint("Name eg: Living Room");
        box.addView(nameInput);
        EditText hostInput = new EditText(this);
        hostInput.setSingleLine(true);
        hostInput.setText(devHost);
        hostInput.setHint("IP address");
        box.addView(hostInput);
        new AlertDialog.Builder(this)
                .setTitle("Edit device")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    String newHost = hostInput.getText().toString().trim();
                    if (newHost.isEmpty()) {
                        log("device edit ignored (empty address)");
                        return;
                    }
                    String newName = nameInput.getText().toString().trim();
                    if (newName.isEmpty()) newName = newHost;
                    List<String[]> devices = loadDevices();
                    for (String[] entry : devices) {
                        if (entry[1].equals(devHost)) {
                            entry[0] = newName;
                            entry[1] = newHost;
                        }
                    }
                    saveDevices(devices);
                    if (devHost.equals(host())) {
                        // The selected TV itself was edited: follow the
                        // address change, or the remote keeps driving
                        // the old address under the new name.
                        selectDevice(newName, newHost);
                    } else {
                        renderDevices();
                    }
                    log("device saved: " + newName + " (" + newHost + ")");
                })
                .setNeutralButton("Remove", (d, w) -> {
                    List<String[]> devices = loadDevices();
                    devices.removeIf(e -> e[1].equals(devHost));
                    saveDevices(devices);
                    if (devHost.equals(host())) {
                        prefs().edit().putString(PREF_HOST, "").apply();
                        if (settingsHostValue != null) settingsHostValue.setText("");
                    }
                    log("device removed: " + name + " (" + devHost + ")");
                    renderDevices();
                    refreshStatus();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * SSDP discovery, started automatically when the Devices tab opens
     * (Samuel's rule: the scan just happens — there is no scan button).
     * RokuDiscovery does the network work (multicast lock, M-SEARCH,
     * reply parsing) and returns bare hosts; this thread only turns each
     * host into a named device via ECP device-info, because the scan
     * class deliberately knows nothing about ECP or the UI's {name,
     * host} shape. Runs on its own thread — a scan takes seconds and
     * must never queue behind (or block) keypresses on the serial
     * network executor.
     */
    private void startScan() {
        if (scanning) return;
        scanning = true;
        if (scanStatus != null) scanStatus.setText("Searching this Wi-Fi for Roku TVs…");
        Thread t = new Thread(() -> {
            List<String[]> found = new ArrayList<>();
            List<String> hosts = RokuDiscovery.scanHosts(getApplicationContext());
            for (String h : hosts) {
                String name = null;
                try {
                    name = new RokuClient(h).deviceInfo().friendlyName;
                } catch (Exception ignored) {
                    // A replying address that will not answer ECP is
                    // still shown — by address — rather than dropped.
                }
                if (name == null || name.isEmpty() || "?".equals(name)) name = "Roku TV";
                found.add(new String[]{name, h});
            }
            ui.post(() -> {
                scanning = false;
                foundDevices.clear();
                foundDevices.addAll(found);
                renderDevices();
                log("scan -> " + found.size() + " Roku TV(s) found");
            });
        }, "roku-ssdp-scan");
        t.start();
    }

    // ------------------------------------------------------------------
    // Add Roku page (v1.5) — manual name + address entry
    // ------------------------------------------------------------------

    /**
     * The manual-entry page, modeled on Samuel's reference screenshot: a
     * white rounded card holding Name and IP address fields, with a
     * purple SAVE at the card's lower right. The IP field starts EMPTY —
     * no part of anyone's home network is prefilled or hinted, because
     * removing the built-in address is the whole point of v1.5.
     */
    private View buildAddDevicePage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(BG);
        page.setPadding(dp(16), dp(18), dp(16), dp(14));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(round(WHITE, 16));
        card.setPadding(dp(18), dp(14), dp(18), dp(12));

        addNameInput = new EditText(this);
        addNameInput.setSingleLine(true);
        addNameInput.setHint("Name eg: Living Room");
        addNameInput.setTextColor(0xFF212121);
        addNameInput.setHintTextColor(0xFF8A8A8A);
        addNameInput.setTextSize(16);
        card.addView(addNameInput);

        addIpInput = new EditText(this);
        addIpInput.setSingleLine(true);
        addIpInput.setHint("IP address");
        addIpInput.setTextColor(0xFF212121);
        addIpInput.setHintTextColor(0xFF8A8A8A);
        addIpInput.setTextSize(16);
        // PHONE input type: the keyboard offers digits and dots up front,
        // which is what an IPv4 address is typed with.
        addIpInput.setInputType(android.text.InputType.TYPE_CLASS_PHONE);
        LinearLayout.LayoutParams ipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ipLp.topMargin = dp(10);
        card.addView(addIpInput, ipLp);

        addErrorText = new TextView(this);
        addErrorText.setTextColor(RED);
        addErrorText.setTextSize(13);
        card.addView(addErrorText);

        TextView save = new TextView(this);
        save.setText("SAVE");
        save.setTextColor(PURPLE);
        save.setTextSize(15);
        save.setTypeface(null, android.graphics.Typeface.BOLD);
        save.setGravity(Gravity.END);
        save.setPadding(dp(8), dp(10), dp(2), dp(2));
        save.setOnClickListener(v -> saveAddDevice());
        card.addView(save);

        page.addView(card);

        TextView note = new TextView(this);
        note.setText("For a TV the automatic scan did not find. The address is the TV's IP on this Wi-Fi — on the TV: Settings > Network > About.");
        note.setTextColor(TEXT2);
        note.setTextSize(12);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteLp.topMargin = dp(12);
        page.addView(note, noteLp);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        return scroll;
    }

    /** Swap the Add Roku page in over the Devices tab. */
    private void openAddDevicePage() {
        if (addDevicePage == null) return;
        // Start from a clean form every time: a half-typed address from
        // an earlier visit (or its error) must not greet the next one.
        addNameInput.setText("");
        addIpInput.setText("");
        addErrorText.setText("");
        for (View p : pages) p.setVisibility(View.GONE);
        addDevicePage.setVisibility(View.VISIBLE);
        searchHeader.setVisibility(View.GONE);
        titleHeader.setVisibility(View.GONE);
        addHeader.setVisibility(View.VISIBLE);
    }

    /** Leave the Add Roku page, restoring the current tab exactly. */
    private void closeAddDevicePage() {
        if (addDevicePage == null) return;
        addDevicePage.setVisibility(View.GONE);
        addHeader.setVisibility(View.GONE);
        // showTab() cannot be reused here: it early-returns when the tab
        // is unchanged, and the current tab never changed — so restore
        // the page and header by the same rules showTab() applies.
        pages[currentTab].setVisibility(View.VISIBLE);
        boolean searchStyle = currentTab == 0 || currentTab == 1;
        searchHeader.setVisibility(searchStyle ? View.VISIBLE : View.GONE);
        titleHeader.setVisibility(searchStyle ? View.GONE : View.VISIBLE);
        if (currentTab == 2) titleHeader.setText("Devices");
        if (currentTab == 3) titleHeader.setText("Settings");
    }

    /**
     * SAVE on the Add Roku page. Validation is deliberately plain: an
     * empty address and a malformed one are the two mistakes a person
     * can actually make here, and each gets its own sentence rather than
     * a generic "invalid input".
     */
    private void saveAddDevice() {
        String ip = addIpInput.getText().toString().trim();
        String name = addNameInput.getText().toString().trim();
        if (ip.isEmpty()) {
            addErrorText.setText("Enter the TV's IP address.");
            return;
        }
        if (!looksLikeIpv4(ip)) {
            addErrorText.setText("That doesn't look like an IP address — it should be four numbers with dots, like the one in the TV's Network settings.");
            return;
        }
        if (name.isEmpty()) name = ip;
        List<String[]> devices = loadDevices();
        if (!containsHost(devices, ip)) {
            devices.add(new String[]{name, ip});
            saveDevices(devices);
        }
        closeAddDevicePage();
        selectDevice(name, ip);
        log("device added by hand: " + name + " (" + ip + ")");
    }

    /** Four dot-separated numbers, each 0–255 — nothing cleverer. */
    private static boolean looksLikeIpv4(String s) {
        String[] parts = s.split("\\.");
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return false;
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isDigit(part.charAt(i))) return false;
            }
            try {
                if (Integer.parseInt(part) > 255) return false;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // Settings tab
    // ------------------------------------------------------------------

    private View buildSettingsPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(12), dp(16), dp(12));

        page.addView(sectionLabel("GENERAL"));

        page.addView(toggleRow("👆", 0xFFF57C00, "Touchpad",
                prefTouchpad(), (on) -> {
                    prefs().edit().putBoolean(PREF_TOUCHPAD, on).apply();
                    applyPadMode();
                    log("setting: touchpad " + (on ? "on (D-pad hidden)" : "off (D-pad shown)"));
                }));
        page.addView(toggleRow("📳", 0xFF43A047, "Haptic Feedback",
                prefHaptic(), (on) -> {
                    prefs().edit().putBoolean(PREF_HAPTIC, on).apply();
                    log("setting: haptic feedback " + (on ? "on" : "off"));
                    if (on) buzz();
                }));
        page.addView(toggleRow("📶", 0xFF1E88E5, "Keep Wifi Active",
                prefWifi(), (on) -> {
                    prefs().edit().putBoolean(PREF_WIFI, on).apply();
                    updateWifiLock(on);
                    log("setting: keep wifi active " + (on ? "on" : "off"));
                }));

        page.addView(sectionLabel("MORE"));

        // TV address row
        LinearLayout addrRow = settingRow("🌐", 0xFF5E35B1, "TV address");
        settingsHostValue = new TextView(this);
        // With no TV selected an empty value would look like a glitch;
        // name the state instead (the row leads to the Devices tab,
        // where the TV is picked).
        settingsHostValue.setText(host().isEmpty() ? "None selected" : host());
        settingsHostValue.setTextColor(TEXT2);
        settingsHostValue.setTextSize(14);
        addrRow.addView(settingsHostValue);
        addrRow.setOnClickListener(v -> openHostEditor());
        page.addView(addrRow);

        // About row
        LinearLayout aboutRow = settingRow("ℹ", 0xFF546E7A, "About");
        TextView aboutVal = new TextView(this);
        aboutVal.setText("v1.5");
        aboutVal.setTextColor(TEXT2);
        aboutVal.setTextSize(14);
        aboutRow.addView(aboutVal);
        aboutRow.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("Roku Remote v1.5")
                .setMessage("Controls your Roku TV over your home Wi-Fi using the Roku "
                        + "External Control Protocol (ECP). The app talks directly to the "
                        + "TV at the address above — no account, no cloud, no tracking.\n\n"
                        + "The microphone button and the \"Launch keyboard\" bar open the "
                        + "type / search panel (this app does not do voice input).\n\n"
                        + "Layout follows the reference remote Samuel picked. Built for "
                        + "Samuel Falk.")
                .setPositiveButton("Close", null)
                .show());
        page.addView(aboutRow);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        return scroll;
    }

    private interface ToggleAction {
        void run(boolean on);
    }

    private LinearLayout settingRow(String glyph, int circleColor, String label) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));
        FrameLayout iconBox = new FrameLayout(this);
        View circleView = new View(this);
        circleView.setBackground(circle(circleColor));
        iconBox.addView(circleView, new FrameLayout.LayoutParams(dp(40), dp(40)));
        TextView g = new TextView(this);
        g.setText(glyph);
        g.setTextSize(17);
        g.setGravity(Gravity.CENTER);
        iconBox.addView(g, new FrameLayout.LayoutParams(dp(40), dp(40)));
        row.addView(iconBox);
        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(WHITE);
        l.setTextSize(16);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        llp.leftMargin = dp(14);
        row.addView(l, llp);
        return row;
    }

    private LinearLayout toggleRow(String glyph, int circleColor, String label,
                                   boolean initial, ToggleAction action) {
        LinearLayout row = settingRow(glyph, circleColor, label);
        Switch sw = new Switch(this);
        sw.setChecked(initial);
        sw.setOnCheckedChangeListener((b, on) -> action.run(on));
        row.addView(sw);
        row.setOnClickListener(v -> sw.toggle());
        return row;
    }

    private TextView sectionLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(TEXT2);
        t.setTextSize(12.5f);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        lp.bottomMargin = dp(2);
        t.setLayoutParams(lp);
        return t;
    }

    // ------------------------------------------------------------------
    // Dialogs
    // ------------------------------------------------------------------

    private void openHostEditor() {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(host());
        // Hint names what belongs here without suggesting a value: no
        // address is built into the app any more (v1.5), so there is no
        // honest example to prefill or hint at beyond the field's name.
        input.setHint("IP address");
        new AlertDialog.Builder(this)
                .setTitle("TV address")
                .setMessage("IP address or hostname of your Roku TV on this Wi-Fi network.")
                .setView(input)
                .setPositiveButton("Save", (d, w) -> {
                    String h = input.getText().toString().trim();
                    // Empty input is a no-op, not a save: writing the
                    // empty string here would silently wipe the selected
                    // TV. Keep the current value and say so in the log.
                    if (h.isEmpty()) {
                        log("TV host unchanged (empty input)");
                        return;
                    }
                    prefs().edit().putString(PREF_HOST, h).apply();
                    if (settingsHostValue != null) settingsHostValue.setText(h);
                    if (devHostLine != null) devHostLine.setText("Address: " + h + ":8060");
                    log("TV host set to " + h);
                    // A different address may be a different TV: cached
                    // channel lists and artwork belong to the old set, so
                    // they are dropped rather than shown (or launched)
                    // against the new one.
                    channelsLoaded = false;
                    iconCache.clear();
                    renderDevices();
                    refreshStatus();
                    if (currentTab == 1) loadChannels();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** The "Launch keyboard" / mic panel: typing, Roku search, YouTube. */
    private void openTypeSearchDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(4));

        box.addView(dialogLabel("Type text on the TV"));
        LinearLayout typeRow = new LinearLayout(this);
        typeRow.setOrientation(LinearLayout.HORIZONTAL);
        EditText typeInput = new EditText(this);
        typeInput.setSingleLine(true);
        typeInput.setHint("Text to type");
        typeRow.addView(typeInput, weightParams(1));
        typeRow.addView(btn("Type", v -> {
            String t = typeInput.getText().toString();
            if (t.isEmpty()) {
                log("type: nothing to send");
                return;
            }
            buzz();
            runLogged("type \"" + t + "\"", () -> {
                client().typeText(t);
                return 200;
            });
        }), weightParams(0));
        typeRow.addView(btn("⌫", v -> key("Backspace", "backspace")), weightParams(0));
        box.addView(typeRow);

        box.addView(dialogLabel("Roku search"));
        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        EditText searchInput = new EditText(this);
        searchInput.setSingleLine(true);
        searchInput.setHint("Search the TV");
        searchRow.addView(searchInput, weightParams(1));
        searchRow.addView(btn("Search", v -> {
            String q = searchInput.getText().toString().trim();
            if (q.isEmpty()) {
                log("search: empty query");
                return;
            }
            buzz();
            runLogged("search \"" + q + "\"", () -> client().search(q));
        }), weightParams(0));
        box.addView(searchRow);

        box.addView(dialogLabel("YouTube — play by id or link"));
        LinearLayout ytRow = new LinearLayout(this);
        ytRow.setOrientation(LinearLayout.HORIZONTAL);
        EditText ytInput = new EditText(this);
        ytInput.setSingleLine(true);
        ytInput.setHint("Video id or YouTube URL");
        ytRow.addView(ytInput, weightParams(1));
        ytRow.addView(btn("Play", v -> {
            String raw = ytInput.getText().toString().trim();
            if (raw.isEmpty()) {
                log("youtube: nothing entered");
                return;
            }
            buzz();
            String vid = RokuClient.parseYouTubeId(raw);
            runLogged("youtube " + vid, () -> client().launchWithContent("837", vid));
        }), weightParams(0));
        box.addView(ytRow);

        new AlertDialog.Builder(this)
                .setTitle("Type / Search")
                .setView(box)
                .setNegativeButton("Close", null)
                .show();
    }

    private TextView dialogLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(14);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(2);
        t.setLayoutParams(lp);
        return t;
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private void key(String keyName, String label) {
        buzz();
        runLogged(label + " (" + keyName + ")", () -> client().keypress(keyName));
    }

    private void buzz() {
        if (!prefHaptic()) return;
        // Failures are swallowed (see the catch below): haptic feedback
        // is confirmation garnish — a missing vibrator must never take
        // down the keypress it was confirming.
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null) {
                v.vibrate(VibrationEffect.createOneShot(
                        12, VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (Exception ignored) {
        }
    }

    /** Run a POST-style command on the network thread and log its HTTP result. */
    private void runLogged(String label, Callable<Integer> op) {
        // No device selected: this gate lives here because every command
        // path (keypresses, launches, typing, search, power) funnels through
        // runLogged. One gate covers them all instead of scattering checks.
        if (host().isEmpty()) {
            log(label + " -> not sent: no device selected");
            return;
        }
        net.execute(() -> {
            try {
                int code = op.call();
                log(label + " -> HTTP " + code);
            } catch (Exception e) {
                log(label + " -> FAILED: " + shortErr(e));
            }
        });
    }

    private void refreshStatus() {
        // No device selected: prevent network calls at an empty address.
        // This gate protects the entire status refresh flow from firing
        // at host()="" instead of showing a clear "no device" message.
        if (host().isEmpty()) {
            tvReachable = false;
            lastPowerMode = null;
            ui.post(() -> {
                if (devDot != null) devDot.setBackground(circle(GREY_DOT));
                if (devConn != null) {
                    devConn.setText(" No device selected");
                    devConn.setTextColor(TEXT2);
                }
                if (devHostLine != null) devHostLine.setText("");
                if (devDetail != null) {
                    devDetail.setText("No TV selected yet.\nOpen the Devices tab - your Roku TV is found\nautomatically on this Wi-Fi, or use Add Device to enter its address.");
                }
            });
            log("status -> no device selected");
            return;
        }
        net.execute(() -> {
            try {
                RokuClient c = client();
                RokuClient.DeviceInfo d = c.deviceInfo();
                String[] active = null;
                try {
                    active = c.activeApp();
                } catch (Exception ignored) {
                    // active-app can fail while device-info succeeds
                }
                lastPowerMode = d.powerMode;
                tvReachable = true;
                final String detail = d.friendlyName + " | " + d.modelName
                        + "\nPower: " + powerLabel(d.powerMode) + " | Software: " + d.softwareVersion
                        + "\nActive app: " + (active != null
                                ? active[1] + " (id " + active[0] + ")"
                                : "none / home screen");
                final String name = d.friendlyName;

                ui.post(() -> {
                    if (devName != null) devName.setText(name);
                    if (devDot != null) devDot.setBackground(circle(GREEN));
                    if (devConn != null) {
                        devConn.setText(" Connected");
                        devConn.setTextColor(WHITE);
                    }
                    if (devHostLine != null) {
                        devHostLine.setText("Address: " + host() + ":8060");
                    }
                    if (devDetail != null) devDetail.setText(detail);
                });
                log("status -> " + d.friendlyName + ", power " + powerLabel(d.powerMode)
                        + ", app " + (active != null ? active[1] : "none"));
            } catch (Exception e) {
                tvReachable = false;
                lastPowerMode = null;
                ui.post(() -> {

                    if (devDot != null) devDot.setBackground(circle(GREY_DOT));
                    if (devConn != null) {
                        devConn.setText(" Not reachable");
                        devConn.setTextColor(TEXT2);
                    }
                    if (devHostLine != null) {
                        devHostLine.setText("Address: " + host() + ":8060");
                    }
                    if (devDetail != null) {
                        devDetail.setText("TV unreachable at " + host() + ":8060 — "
                                + shortErr(e)
                                + "\n(Check the address, and that this device is on the home Wi-Fi.)");
                    }
                });
                log("status -> FAILED: " + shortErr(e));
            }
        });
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    private void log(String msg) {
        String line = "[" + tsFmt.format(new Date()) + "] " + msg + "\n";
        ui.post(() -> {
            // Newest first (the fresh result is what the user is looking
            // for), and capped: the log runs for the app's whole session,
            // so without a bound it would grow the buffer and the TextView
            // re-layout without limit. Oldest lines fall off the end.
            logBuf.insert(0, line);
            if (logBuf.length() > 4000) {
                logBuf.setLength(4000);
            }
            if (logView != null) {
                logView.setText(logBuf.toString());
            }
        });
    }

    private static String shortErr(Exception e) {
        String m = e.getMessage();
        return e.getClass().getSimpleName() + (m != null ? ": " + m : "");
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private GradientDrawable roundStroke(int color, int strokeColor, int radiusDp) {
        GradientDrawable g = round(color, radiusDp);
        g.setStroke(dp(1), strokeColor);
        return g;
    }

    private GradientDrawable circle(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    private TextView glyphBtn(String glyph, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(glyph);
        t.setTextSize(29);
        t.setTextColor(WHITE);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(8), 0, dp(8));
        t.setOnClickListener(l);
        return t;
    }

    private LinearLayout iconLabelBtn(String glyph, String label, View.OnClickListener l) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setGravity(Gravity.CENTER);
        TextView g = new TextView(this);
        g.setText(glyph);
        g.setTextSize(25);
        g.setTextColor(WHITE);
        g.setGravity(Gravity.CENTER);
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(11.5f);
        t.setTextColor(TEXT2);
        t.setGravity(Gravity.CENTER);
        b.addView(g);
        b.addView(t);
        b.setOnClickListener(l);
        return b;
    }

    private TextView header(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(16);
        t.setTextColor(WHITE);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        lp.bottomMargin = dp(4);
        t.setLayoutParams(lp);
        return t;
    }

    private Button btn(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout.LayoutParams weightParams(float w) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
        // Weight 0 with width 0 would collapse the view to nothing; for
        // callers that pass 0 they mean "natural size, no share of the
        // leftover space", so restore WRAP_CONTENT for that case.
        if (w == 0) {
            lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
        }
        return lp;
    }

    private LinearLayout.LayoutParams fullWidth() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
