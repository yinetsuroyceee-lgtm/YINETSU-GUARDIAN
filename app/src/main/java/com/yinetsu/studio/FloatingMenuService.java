package com.yinetsu.studio;

import zenx.yinetsu.guardian.R;

import com.yinetsu.studio.nativebridge.NativeBridge;
import com.yinetsu.studio.agent.AgentBridge;
import com.yinetsu.studio.agent.PatchCatalog;
import com.yinetsu.studio.patch.PatchEngine;
import com.yinetsu.studio.ui.YinetsuDialogs;
import com.yinetsu.studio.ui.OverlayCard;
import com.yinetsu.studio.ui.FlowLayout;
import com.yinetsu.studio.ui.GgGroupRefine;
import com.yinetsu.studio.ui.GgSheet;
import com.yinetsu.studio.ui.ScanResultLimit;

import android.app.*;
import android.animation.ValueAnimator;
import android.content.*;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.*;
import android.media.SoundPool;
import android.view.Choreographer;
import android.view.*;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/** Yinetsu's device-side visual overlay. It does not inspect or modify other apps. */
public class FloatingMenuService extends Service {
    private static final String PREFS = "yinetsu_preferences";
    private static final String CHANNEL = "yinetsu_overlay";
    private WindowManager wm;
    private WindowManager.LayoutParams bubbleParams, panelParams;
    /** The value prompt lives in an overlay window: a Service has no dialog token. */
    private OverlayCard.Handle promptOverlay;
    private View bubble, panel;
    private FrameLayout panelRoot;
    private LinearLayout panelBody, tabBar, panelShell;
    /** Adaptive navigation: bottom dock in portrait, vertical rail in landscape. */
    private LinearLayout tabBarHost, workspaceRow, contentColumn;
    /** Overlay selector/module sheets replace the tab body instead of sharing its height. */
    private ScrollView overlayScroll;
    private FrameLayout bodyHost;
    private final LinearLayout[] navItems = new LinearLayout[5];
    private final NavIconView[] navIcons = new NavIconView[5];
    private final TextView[] navLabels = new TextView[5];
    private LinearLayout modeControls;
    private final ModeGlyphView[] modeButtons = new ModeGlyphView[3];
    /** True while the all-tabs sheet is open above the main window. */
    private boolean tabMenuOpen=false;
    private AmbientView ambientView;
    private ImageView bubbleBadge, headerLogo;
    private TextView headerTitle;
    private ImageView headerIcon;
    /** Holds the icon of the active target inside the floating bubble. */
    private ImageView bubbleIcon;
    /** The target whose memory is being scanned (may be offline). */
    private PatchCatalog.Target selectedTarget;
    /** The target currently rendered by the scanner card. */
    private PatchCatalog.Target scannerTarget;
    /** Live state of the scanner card (PID + ACTIVE/INACTIVE). */
    private TextView scannerPidLabel, scannerStateChip, scannerEngineLabel, scannerUpdatePayloadButton;
    /** Status line of the scanner card: connection and scan state. */
    private TextView scannerStatus;
    /** The breathing animation of the status line while a long step runs. */
    private ValueAnimator statusPulse;
    /** Scanner state: 0 exact, 1 range, 2 group, 3 unknown, 4 aob, 5 text, 6 addr, 7 pointer. */
    private int scannerMode=0;
    /**
     * Region filter of the scanner (GG style CA/DA/AN/HE/ST/SY/JS/AS).
     *
     * App code/data stay enabled by default: native .data and .bss values can
     * live in the mappings of the game's own libraries. Excluding CA/DA made
     * an otherwise valid scan report zero rows for those addresses. SYSTEM
     * remains the only opt-in class because it belongs to shared runtimes.
     */
    private final java.util.LinkedHashSet<String> scannerRegions=
            new java.util.LinkedHashSet<>(java.util.Arrays.asList("ca","da","an","he","st","js","as"));
    /** Data type: 0 byte, 1 word, 2 dword, 3 qword, 4 float, 5 double, 6 xor, 7 auto. */
    private int scannerType=2;
    /**
     * The current result set.
     *
     * A synchronized ArrayList, NOT a CopyOnWriteArrayList: the copy on write
     * list copied the whole backing array on every add, so a scan that
     * streamed thousands of rows paid an O(n^2) price on the scan path.
     */
    private final java.util.List<AgentBridge.Hit> scanHits=
            java.util.Collections.synchronizedList(new java.util.ArrayList<AgentBridge.Hit>());
    private final java.util.Set<Long> selectedHits=
            new java.util.concurrent.CopyOnWriteArraySet<>();
    /** True when the current result set has a numeric baseline that can be refined. */
    private boolean refineReady=false;
    /**
     * The group of the last group scan and the baseline of its members.
     *
     * <p>A group search has no baseline in the engine, so the refine buttons
     * stayed dead and the panel said "NO BASELINE". The group keeps its own
     * baseline here: every member of every group is captured after the scan
     * and the filters of GameGuardian work on it.</p>
     */
    private GgGroupRefine.Request scannerGroupRequest=null;
    private final java.util.Map<Long,GgGroupRefine.Group> scannerGroups=
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<Long,GgGroupRefine.Group>());
    /** The biggest number of groups that keep a baseline. */
    private static final int GROUP_BASELINE_CAP=300;
    /** Legacy protocol flag: always true; every scan and refine reads all pages. */
    private boolean scannerDeepScan=true;
    /** How many matches the engine stores: default 50K, a custom value, or unlimited. */
    private int scannerResultLimitMode=ScanResultLimit.MODE_DEFAULT;
    private String scannerCustomResultLimit=String.valueOf(ScanResultLimit.DEFAULT_RESULTS);
    /** Total matches the engine holds, used when the rows are only the first page. */
    private long scannerTotalHits=-1L;
    private View scannerRefineRow;
    /** The hint under the refine row. The row itself NEVER disappears. */
    private TextView scannerRefineHint;
    /** The refine buttons: disabled until a numeric baseline exists. */
    private final java.util.List<View> scannerRefineButtons=new java.util.ArrayList<>();
    /** The scan button: disabled while the engine works. */
    private TextView scannerScanButton;
    private TextView scannerRefineActionButton;
    private TextView scannerResultsCountLabel;
    private String scannerSelectedRefineMode="exact";
    /** The chips of the data type: the type of a group can change the chip. */
    private TextView[] scannerTypeButtons;
    /** The FILL button of the result block: it shows the selection count. */
    private TextView scannerFillButton;
    /** True while the engine worker owns a scan or a refine. */
    private volatile boolean scannerBusy=false;
    /** One payload update at a time; queued duplicate taps would rebuild twice. */
    private boolean payloadUpdateBusy=false;
    /**
     * True right after a payload install (5.8.7).
     *
     * <p>The engine tag of the target still belongs to the PREVIOUS process
     * while the new APK waits to be started, so the restart must not read it
     * as "the engine is old" and start an update loop.</p>
     */
    private boolean payloadJustInstalled=false;
    /**
     * The live page of rows the engine streams while it walks the memory.
     *
     * A synchronized ArrayList that is capped: the engine keeps every match,
     * the panel only keeps a page. The rows are appended by the engine worker
     * and read by the UI thread.
     */
    private final java.util.List<AgentBridge.Hit> scanLiveRows=
            java.util.Collections.synchronizedList(new java.util.ArrayList<AgentBridge.Hit>());
    /**
     * The addresses imported from SAVED LISTS into the current MEMORY result.
     *
     * <p>An imported set replaces the rows on screen. It is kept separately
     * because the native engine does not own these addresses: EDIT ALL, FILL
     * and REVERT have to write them one by one with their own data type.
     */
    private final java.util.List<AgentBridge.Hit> importedScanHits=
            java.util.Collections.synchronizedList(new java.util.ArrayList<AgentBridge.Hit>());
    /** The value each imported address had before the first imported edit. */
    private final java.util.Map<Long,String> importedOriginalValues=
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Every row the engine streamed, including the ones outside the live page. */
    private volatile long scanLiveTotal=0L;
    /** The block that holds the rendered rows (tag "hits"). */
    private LinearLayout scanResultBlock;
    /** The host of the rendered row views. */
    private LinearLayout scanRowsHost;
    /** The "+X MORE IN THE ENGINE" line under the rows. */
    private TextView scanMoreRow;
    /** How many rows are already drawn inside scanRowsHost. */
    private int scanRenderedCount=0;
    /** How many rows the user asked to see (the LOAD MORE button grows it). */
    private int scanVisibleCount=0;
    /** The panel never keeps more than this many rows of a result page. */
    private static final int SCAN_VISIBLE_ROW_CAP=2000;
    /**
     * The maximum number of row views that live in the card at the same time.
     *
     * Every row is a card with two action buttons. Sixty rows are enough to
     * work with and they cost a fraction of the layout work of two hundred,
     * so the refine no longer freezes the panel while the list is rebuilt.
     */
    private static final int SCAN_ROW_VIEW_CAP=60;
    /** The visible rows are rebuilt at most this often while the engine streams. */
    private static final long SCAN_RENDER_THROTTLE_MS=80L;
    /** Consecutive missed heartbeats per package. */
    private final java.util.Map<String,Integer> pingMisses=
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Every package the catalog has seen, used to heal dropped connections. */
    private final java.util.Set<String> knownPackages=
            new java.util.concurrent.CopyOnWriteArraySet<>();
    /** Bumped on every target pick so a stale wait stops touching the UI. */
    private int waitGeneration=0;
    /** True while the target selector is open above the main window. */
    private boolean selectorOpen=false;
    private LinearLayout memoryListHost;
    /** Holds the target selector that the header icon opens. */
    private LinearLayout overlayHost;
    /** Live ACTIVE/INACTIVE badge of every row in the selector. */
    private final java.util.HashMap<String,TextView> targetBadges=new java.util.HashMap<>();
    private TextView targetCountView;
    private int targetTotal=0, targetActive=0;
    /** Bumped on every MEMORY rebuild so stale async callbacks can bail out. */
    private int memoryGeneration=0;
    private final Handler bridgeHandler = new Handler(Looper.getMainLooper());
    private AgentBridge bridge;
    private final java.util.Set<String> connectedPackages =
            new java.util.concurrent.CopyOnWriteArraySet<>();
    private String selectedPackage;
    private String selectedLabel;
    private Drawable selectedIcon;
    private View bubbleHalo;
    private View bubbleSonar;
    private View topLine;
    private ScrollView panelScroll;
    private View bottomFade;
    private ValueAnimator tickerAnim;
    private FrameLayout tickerHost;
    private boolean dragging = false;
    private boolean panelVisible = false;
    private volatile boolean destroyed = false;
    /** Bubble add attempts left before the service gives up for this session. */
    private static final int BUBBLE_RETRY_LIMIT = 8;
    /** Failed bubble add attempts so far, reset on every successful add. */
    private int bubbleRetries = 0;
    private final LinearLayout[] tabViews = new LinearLayout[7];
    private int renderedTab=-1;
    private int appliedAccent = Integer.MIN_VALUE;
    private LinearLayout currentTab;
    private final java.util.ArrayList<TextView> accentTexts=new java.util.ArrayList<>();
    private final java.util.ArrayList<View> accentRails=new java.util.ArrayList<>();
    private final java.util.ArrayList<ToggleView> accentSwitches=new java.util.ArrayList<>();
    private final java.util.ArrayList<SeekBar> accentSeeks=new java.util.ArrayList<>();
    private final java.util.HashMap<String,Bitmap> scaledCache=new java.util.HashMap<>();
    private final java.util.concurrent.ExecutorService texWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ExecutorService engineWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    /**
     * Dedicated worker for the memory EDITS (write, freeze, edit all, fill).
     *
     * The edits used to share the engine worker with the scans, so an edit
     * that was pressed right after a scan sat in the queue until the whole
     * scan was over. The agent answers an edit in a couple of milliseconds,
     * so the edits get their own lane and never wait for a scan to finish.
     */
    private final java.util.concurrent.ExecutorService writeWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ExecutorService catalogWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    /**
     * Dedicated worker for the liveness HEARTBEAT.
     *
     * The heartbeat used to run on the ENGINE worker, the same lane as the
     * scans and the refines. A ping waits up to 3 seconds for a target that
     * does not answer, so the refine of the user sat in the queue behind that
     * heartbeat, and behind every heartbeat that piled up while the slow
     * target was down. That is the "the refine takes forever" bug: the engine
     * itself needed 26 ms, the queue added the seconds.
     *
     * The heartbeat has its own lane now, and a round that is still running
     * makes the next one skip instead of queueing up.
     */
    private final java.util.concurrent.ExecutorService heartbeatWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    /** True while a heartbeat round is still running: the next one is skipped. */
    private final java.util.concurrent.atomic.AtomicBoolean heartbeatBusy=new java.util.concurrent.atomic.AtomicBoolean(false);
    /**
     * Dedicated worker for the CATALOG load.
     *
     * The load walks the installed packages, so it can take a while. It used
     * to share the engine lane with the scans: opening the MEMORY tab and
     * pressing REFINE right after it meant waiting for the whole walk.
     */
    private final java.util.concurrent.ExecutorService catalogLoadWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    /**
     * Dedicated worker for the SYSTEM tab probes (maps, same-uid targets).
     * They read /proc, so they must never sit in the lane of a refine.
     */
    private final java.util.concurrent.ExecutorService systemWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    /** Dedicated worker: waits for a target agent without blocking the engine. */
    private final java.util.concurrent.ExecutorService targetWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    private FrameLayout windowRoot;
    private int panelW,panelH;
    private int tickerOffset = 0;
    private static final String TICKER_TEXT = "  Yinetsu  •  VISUAL ENGINE ONLINE  •  FLOATING UI ACTIVE  •  SYSTEM READY  •  PARTICLE MESH LIVE  •  ACCENT SYNCED  •  LOW LATENCY RENDER  •  GLASS PANEL ACTIVE  •  TOUCH TARGETS TUNED  •  SESSION MONITORING  •  ";
    private TextView tickerView, clockView, batteryView, sessionView, modeMetric, themeMetric, uiMetric, motionSpeedValue;
    private TextView engineStatus, engineDetail, engineTargets;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private BroadcastReceiver themeReceiver;
    private final String[] tabs = {"HOME", "MEMORY", "LISTS", "EDITOR", "TOOLS", "SETTINGS", "SYSTEM"};
    private int accent = Color.rgb(255, 211, 55), alpha = 244, selectedTab = 0, mode = 0;
    private boolean darkMode = false;
    private boolean soundEnabled = true;
    private SoundPool uiSounds;
    private int[] uiSoundIds = new int[4];
    private int uiSoundsLoaded = 0;
    private boolean uiSoundsReady = false;
    private long lastUiSoundAt = 0;
    private int lastSliderSoundBucket = -1;
    private boolean particles = true, grid = true, scanline = true, aurora = true;
    private boolean mesh = true, orbitRings = false, spectrum = false;
    private boolean glow = true, ticker = true, timerEnabled = true, compactMotion = false;
    private float motionSpeed = 1.0f;
    private long sessionStart = System.currentTimeMillis();
    private final Random random = new Random(29);
    private int dp(float v) { return (int)(v * getResources().getDisplayMetrics().density + .5f); }

    /** Keep IMEs in their compact docked layout instead of opening the large extract editor. */
    private void configureOverlayEditText(EditText field) {
        if (field == null) return;
        field.setSingleLine(true);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN);
        UiTheme.applyEditTextAccent(field,this);
    }

    /**
     * One text field of the overlay.
     *
     * The keyboard only opens when the field is really focused, so the tap
     * asks for the focus first and the IME follows one tick later.
     */
    private EditText overlayField(final String hint,float size){
        final EditText field=new EditText(this);
        field.setHint(hint);
        field.setTextColor(UiTheme.textPrimary());
        field.setTextSize(size);
        field.setSingleLine(true);
        field.setFocusable(true);
        field.setFocusableInTouchMode(true);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        configureOverlayEditText(field);
        field.setBackground(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()));
        field.setPadding(dp(12),dp(8),dp(12),dp(8));
        field.setOnClickListener(v->{
            field.requestFocus();
            bridgeHandler.postDelayed(new Runnable(){public void run(){
                if(destroyed)return;
                InputMethodManager keyboard=(InputMethodManager)getSystemService(INPUT_METHOD_SERVICE);
                if(keyboard!=null)keyboard.showSoftInput(field,InputMethodManager.SHOW_IMPLICIT);
            }},140);
        });
        return field;
    }

    @Override public void onCreate() {
        super.onCreate();
        getSharedPreferences("yinetsu_runtime", MODE_PRIVATE).edit().putBoolean("overlay_active", true).apply();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        loadPreferences();
        initUiSounds();
        createChannel();
        startBridge();
        startHeartbeat();
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Notification notification = builder.setContentTitle("Yinetsu Guardian is active")
                .setContentText("Yinetsu Guardian floating interface is running")
                .setSmallIcon(android.R.drawable.ic_menu_view).setOngoing(true).build();
        startForeground(31, notification);
        showBubble();
        registerThemeReceiver();
        handler.post(tick);
        // Pre-build the panel in the background so the very first open is instant too.
        handler.postDelayed(new Runnable(){public void run(){createPanel();}},150);
    }

    /** Starts the local bridge the patched agents dial into. */
    private void startBridge(){
        try{
            bridge=AgentBridge.get(this);
            bridge.setListener(new AgentBridge.Listener(){
                @Override public void onAgentConnected(String packageName,int pid){
                    connectedPackages.add(packageName);
                    knownPackages.add(packageName);
                    pingMisses.remove(packageName);
                    refreshTargetState(packageName,true);
                }
                @Override public void onAgentLost(String packageName){
                    connectedPackages.remove(packageName);
                    refreshTargetState(packageName,false);
                }
            });
            bridge.start();
            android.util.Log.i("YinetsuBridge","bridge listening on port "+bridge.port());
        }catch(Throwable failure){
            android.util.Log.w("YinetsuBridge","bridge failed: "+failure);
        }
    }

    /**
     * An agent connected or dropped. The YG marks only wear the target icon
     * while the target is ACTIVE, so losing the agent puts YG back.
     */
    private void refreshTargetState(String packageName,boolean online){
        boolean isSelected=packageName!=null&&packageName.equals(selectedPackage);
        if(isSelected){
            if(online)applySelectedIdentity();else restoreYgMarks();
            updateScannerState();
        }
        // The badge of the row flips right away, no rebuild and no waiting.
        TextView badge=targetBadges.get(packageName);
        if(badge!=null){
            badge.setText(online?"● ACTIVE":"○ INACTIVE");
            badge.setTextColor(online?UiTheme.positive():UiTheme.textFaint());
            syncTargetBadgesFromBridge();
        }
    }

    /**
     * Reconciles selector rows against the same live bridge state used by the
     * MEMORY scanner card. Catalog snapshots can be stale when an agent
     * connects while the selector is being rendered; never trust that snapshot
     * for the visible ACTIVE/INACTIVE badges.
     */
    private void syncTargetBadgesFromBridge(){
        if(bridge==null||targetBadges.isEmpty())return;
        int active=0;
        for(java.util.Map.Entry<String,TextView> entry:targetBadges.entrySet()){
            boolean online=bridge.isConnected(entry.getKey());
            TextView badge=entry.getValue();
            if(badge==null)continue;
            badge.setText(online?"● ACTIVE":"○ INACTIVE");
            badge.setTextColor(online?UiTheme.positive():UiTheme.textFaint());
            if(online)active++;
        }
        targetActive=active;
        if(targetCountView!=null)targetCountView.setText(targetTotal+" APPS  •  "+targetActive+" ACTIVE");
    }

    /**
     * Keeps the ACTIVE/INACTIVE state honest. A target that stops answering
     * the ping is gone, so it flips to INACTIVE right away instead of waiting
     * for a socket timeout.
     */
    private void startHeartbeat(){
        bridgeHandler.postDelayed(new Runnable(){public void run(){
            if(destroyed)return;
            // A round that is still running is NOT queued again: the pings of a
            // dead target take 3 seconds each, and a queue of heartbeats is
            // exactly what delayed the refines of the user.
            if(!heartbeatBusy.compareAndSet(false,true)){
                bridgeHandler.postDelayed(this,2000L);
                return;
            }
            try{heartbeatWorker.execute(new Runnable(){public void run(){
                try{
                if(destroyed||bridge==null)return;
                // The bridge server must always be up: a dead server means that
                // no target can ever connect again.
                if(!bridge.isServerAlive())startBridge();
                java.util.List<String> dead=new java.util.ArrayList<>();
                for(String pkg:new java.util.ArrayList<>(connectedPackages)){
                    if(bridge.ping(pkg,3000L)){
                        pingMisses.remove(pkg);
                        continue;
                    }
                    // A busy agent can miss one ping, so the target is only
                    // declared dead after two misses in a row.
                    Integer miss=pingMisses.get(pkg);
                    miss=miss==null?1:miss+1;
                    pingMisses.put(pkg,miss);
                    if(miss>=2)dead.add(pkg);
                }
                // Heal connections that were dropped: the Guardian app dials the local
                // socket of every known target that is not connected right now.
                for(String pkg:new java.util.ArrayList<>(knownPackages)){
                    if(connectedPackages.contains(pkg))continue;
                    bridge.connect(pkg);
                }
                handler.post(new Runnable(){public void run(){
                    if(!destroyed)syncTargetBadgesFromBridge();
                }});
                if(dead.isEmpty())return;
                handler.post(new Runnable(){public void run(){
                    for(String pkg:dead){
                        connectedPackages.remove(pkg);
                        pingMisses.remove(pkg);
                        refreshTargetState(pkg,false);
                    }
                }});
                }finally{heartbeatBusy.set(false);}
            }});}catch(Throwable ignored){heartbeatBusy.set(false);}
            bridgeHandler.postDelayed(this,2000L);
        }},2000L);
    }

    private void loadPreferences() {
        UiTheme.load(this);
        darkMode = UiTheme.isDark();
        android.content.SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        accent = p.getInt("accent", accent); alpha = p.getInt("alpha", alpha);
        particles = p.getBoolean("particles", particles); grid = p.getBoolean("grid", grid);
        scanline = p.getBoolean("scanline", scanline); aurora = p.getBoolean("aurora", aurora); mesh = p.getBoolean("mesh", mesh);
        orbitRings = p.getBoolean("orbit_rings", orbitRings); spectrum = p.getBoolean("spectrum", spectrum);
        glow = p.getBoolean("glow", glow); ticker = p.getBoolean("ticker", ticker);
        timerEnabled = p.getBoolean("timer", timerEnabled); compactMotion = p.getBoolean("compact_motion", compactMotion);
        // Old builds stored the running-text rate only; it becomes the global motion rate on upgrade.
        motionSpeed = Math.max(0.5f, Math.min(3.0f, p.getFloat("motion_speed", p.getFloat("ticker_speed", motionSpeed))));
        soundEnabled = p.getBoolean("ui_sounds", soundEnabled);
    }
    private void savePreferences() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("accent", accent).putInt("alpha", alpha)
                .putBoolean("particles", particles).putBoolean("grid", grid).putBoolean("scanline", scanline)
                .putBoolean("aurora", aurora).putBoolean("mesh", mesh).putBoolean("orbit_rings", orbitRings)
                .putBoolean("spectrum", spectrum).putBoolean("glow", glow).putBoolean("ticker", ticker)
                .putBoolean("timer", timerEnabled).putBoolean("compact_motion", compactMotion)
                .putFloat("motion_speed", motionSpeed).putFloat("ticker_speed", motionSpeed)
                .putBoolean("ui_sounds", soundEnabled).apply();
    }
    /** Keeps the overlay in sync when the theme is flipped from the main screen. */
    private void registerThemeReceiver(){
        try{
            themeReceiver=new BroadcastReceiver(){
                @Override public void onReceive(Context context,Intent intent){
                    if(destroyed)return;
                    int next=intent.getIntExtra("theme_mode",UiTheme.mode());
                    UiTheme.setMode(FloatingMenuService.this,next);
                    darkMode=UiTheme.isDark();
                    rebuildPanel();
                }
            };
            registerReceiver(themeReceiver,new IntentFilter(UiTheme.ACTION_THEME_CHANGED));
        }catch(Throwable ignored){}
    }
    private void unregisterThemeReceiver(){
        try{if(themeReceiver!=null){unregisterReceiver(themeReceiver);themeReceiver=null;}}catch(Throwable ignored){}
    }
    /** Rebuilds the overlay panel so every surface picks up the new palette. */
    private void rebuildPanel(){
        boolean wasVisible=panelVisible;
        stopTicker();
        if(panel!=null){try{panel.animate().cancel();wm.removeView(panel);}catch(Exception ignored){}}
        panel=null;panelRoot=null;windowRoot=null;panelShell=null;panelBody=null;panelScroll=null;
        overlayScroll=null;bodyHost=null;overlayHost=null;
        tabBar=null;tabBarHost=null;workspaceRow=null;contentColumn=null;modeControls=null;tabMenuOpen=false;
        for(int i=0;i<navItems.length;i++){navItems[i]=null;navIcons[i]=null;navLabels[i]=null;}
        for(int i=0;i<modeButtons.length;i++)modeButtons[i]=null;
        ambientView=null;tickerView=null;tickerHost=null;clockView=null;batteryView=null;sessionView=null;
        modeMetric=null;themeMetric=null;uiMetric=null;motionSpeedValue=null;
        engineStatus=null;engineDetail=null;engineTargets=null;headerLogo=null;topLine=null;bottomFade=null;
        for(int i=0;i<tabViews.length;i++)tabViews[i]=null;
        accentTexts.clear();accentRails.clear();accentSwitches.clear();accentSeeks.clear();
        renderedTab=-1;
        createPanel();
        if(panel!=null){
            panel.setVisibility(wasVisible?View.VISIBLE:View.GONE);
            if(wasVisible){panel.setAlpha(1f);panel.setScaleX(1f);panel.setScaleY(1f);panel.setTranslationY(0f);startTicker();}
        }
        applyAccentColor();
    }
    private void setDarkMode(boolean dark){
        UiTheme.setMode(this,dark?UiTheme.MODE_DARK:UiTheme.MODE_LIGHT);
        darkMode=UiTheme.isDark();
        savePreferences();
        rebuildPanel();
    }
    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(CHANNEL, "Yinetsu Guardian interface", NotificationManager.IMPORTANCE_LOW);
            c.setDescription("Keeps the Yinetsu Guardian floating interface available");
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(c);
        }
    }
    private int overlayType() { return Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE; }
    private GradientDrawable shape(int color, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable(); d.setColor(color); d.setCornerRadius(dp(radius));
        if (stroke != 0) d.setStroke(dp(1), stroke); return d;
    }
    private GradientDrawable glass(int top, int bottom, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, bottom});
        d.setCornerRadius(dp(radius));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }
    private GradientDrawable pill(int color, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color); d.setCornerRadius(dp(radius));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }
    private GradientDrawable oval(int fill, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL); d.setColor(fill); d.setStroke(dp(1), stroke); return d;
    }
    private GradientDrawable accentFill() {
        int base = accentFillColor();
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{lighten(base, 26), base, shade(base, 14)});
        d.setCornerRadius(dp(14)); return d;
    }
    /** Accent color used for fills. Light mode needs deeper tones to stay readable. */
    private int accentFillColor() { return UiTheme.accentFill(accent); }
    /** Accent color used for text and rails. */
    private int accentInkColor() { return UiTheme.accentInk(accent); }
    private GradientDrawable accentLine() {
        int base = accentFillColor();
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{tint(base, 0), base, tint(base, 0)});
        return d;
    }
    private int lighten(int c, int amount) {
        return Color.rgb(Math.min(255, Color.red(c) + amount), Math.min(255, Color.green(c) + amount), Math.min(255, Color.blue(c) + amount));
    }
    private int shade(int c, int amount) {
        return Color.rgb(Math.max(0, Color.red(c) - amount), Math.max(0, Color.green(c) - amount), Math.max(0, Color.blue(c) - amount));
    }
    private int tint(int c, int a) { return (c & 0x00ffffff) | (a << 24); }
    private Drawable ripple(Drawable content, int rippleColor) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, null);
    }
    private void pressable(final View v) {
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) view.animate().scaleX(.96f).scaleY(.96f).setDuration(motionMs(90)).start();
                else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)
                    view.animate().scaleX(1f).scaleY(1f).setDuration(motionMs(140)).start();
                return false;
            }
        });
    }
    private void haptic() {
        if (bubble != null) bubble.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
    }
    private void initUiSounds() {
        try {
            uiSounds = new SoundPool(4, android.media.AudioManager.STREAM_SYSTEM, 0);
            uiSoundIds[0] = uiSounds.load(this, R.raw.ui_click, 1);
            uiSoundIds[1] = uiSounds.load(this, R.raw.ui_slider, 1);
            uiSoundIds[2] = uiSounds.load(this, R.raw.ui_toggle_on, 1);
            uiSoundIds[3] = uiSounds.load(this, R.raw.ui_toggle_off, 1);
            uiSounds.setOnLoadCompleteListener((pool, sampleId, status) -> {
                if (status == 0 && ++uiSoundsLoaded >= 4) uiSoundsReady = true;
            });
        } catch (Throwable ignored) { uiSoundsReady = false; }
    }
    private void playUiSound(int kind) {
        if (!soundEnabled || destroyed || !uiSoundsReady || uiSounds == null) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastUiSoundAt < 55) return;
        lastUiSoundAt = now;
        int index = Math.max(0, Math.min(3, kind));
        try { uiSounds.play(uiSoundIds[index], .52f, .52f, 1, 0, 1f); }
        catch (Throwable ignored) {}
    }
    private TextView text(String value, float size, int color, boolean bold) {
        TextView t = new TextView(this); t.setText(value); t.setTextSize(size); t.setTextColor(color);
        t.setGravity(Gravity.CENTER_VERTICAL); t.setIncludeFontPadding(true);
        if (bold) t.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD));
        return t;
    }
    /** Single-line + auto-shrink: the device pixel font is far wider than the design metrics,
     *  so long labels must shrink instead of being sliced by their container. */
    private TextView fit(TextView t, float minSp, float maxSp){
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setIncludeFontPadding(false);
        if(Build.VERSION.SDK_INT>=26){
            try{t.setAutoSizeTextTypeUniformWithConfiguration((int)minSp,(int)maxSp,1,android.util.TypedValue.COMPLEX_UNIT_SP);}catch(Exception ignored){}
        }
        return t;
    }
    private TextView action(String value) {
        TextView t = text(value, 11, UiTheme.textPrimary(), true); t.setGravity(Gravity.CENTER);
        t.setPadding(dp(10), dp(9), dp(10), dp(9));
        t.setBackground(ripple(pill(UiTheme.chipBg(), 14, UiTheme.chipStroke()), UiTheme.rippleSoft()));
        t.setClickable(true); t.setFocusable(false); pressable(t); return t;
    }
    private void showBubble() {
        if (bubble != null) return;
        FrameLayout root = new FrameLayout(this);
        root.setClipChildren(false); root.setClipToPadding(false);
        bubbleSonar = new SonarView();
        root.addView(bubbleSonar, new FrameLayout.LayoutParams(dp(66), dp(66), Gravity.CENTER));
        bubbleHalo = new GlowView();
        root.addView(bubbleHalo, new FrameLayout.LayoutParams(dp(66), dp(66), Gravity.CENTER));
        bubbleBadge = new ImageView(this);
        bubbleBadge.setImageResource(UiTheme.logoDrawableForAccent(accent));
        bubbleBadge.clearColorFilter();
        bubbleBadge.setScaleType(ImageView.ScaleType.FIT_CENTER);
        bubbleBadge.setPadding(0,0,0,0);
        bubbleBadge.setBackground(null);
        bubbleBadge.setElevation(0f);
        bubbleBadge.setContentDescription("Open Yinetsu Guardian control panel");
        root.addView(bubbleBadge, new FrameLayout.LayoutParams(dp(60), dp(60), Gravity.CENTER));
        // The bubble wears the active target icon the same way the header does.
        bubbleIcon = new ImageView(this);
        bubbleIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        bubbleIcon.setVisibility(View.GONE);
        bubbleIcon.setPadding(dp(5), dp(5), dp(5), dp(5));
        bubbleIcon.setContentDescription("Active target");
        root.addView(bubbleIcon, new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER));
        bubble = root;
        // Window is bigger than the glow so the pulsing rings are never clipped by the window edge.
        bubbleParams = new WindowManager.LayoutParams(dp(86), dp(86), overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        bubbleParams.gravity = Gravity.TOP | Gravity.START; bubbleParams.x = dp(18); bubbleParams.y = dp(180);
        makeDraggable(root, bubbleParams, this::togglePanel);
        pulseHalo(); startSonar();
        // A refused overlay must not kill the service: the bubble is retried
        // instead, so a transient window manager error never leaves the user
        // without a scanner.
        try {
            wm.addView(bubble, bubbleParams);
            bubbleRetries = 0;
        } catch (Exception e) {
            bubble = null;
            /* The four child views belong to the hierarchy that was refused.
             * They used to stay non-null and keep animating while detached,
             * and the retry below re-added the same half-built tree: a second
             * showBubble() built another one and the user got two bubbles. */
            disposeBubbleViews(root);
            android.util.Log.w("YinetsuGuardian", "bubble overlay refused, retrying: " + e);
            if (bubbleRetries >= BUBBLE_RETRY_LIMIT) return;
            bubbleRetries++;
            handler.postDelayed(new Runnable(){public void run(){
                if(destroyed||bubble!=null)return;
                showBubble();
            }},1500L);
        }
    }

    /**
     * Tears down the views of a bubble that never reached the window.
     * Animations are cancelled first: the sonar loop restarts itself from a
     * withEndAction callback, so nulling the field alone left it running
     * forever on a detached view and it hijacked the next bubble.
     */
    private void disposeBubbleViews(FrameLayout root) {
        View[] views = {bubbleSonar, bubbleHalo, bubbleBadge, bubbleIcon};
        for (View view : views) {
            if (view == null) continue;
            view.animate().cancel();
            view.clearAnimation();
        }
        if (root != null) {
            root.clearAnimation();
            root.removeAllViews();
            root.setOnTouchListener(null);
        }
        bubbleSonar = null;
        bubbleHalo = null;
        bubbleBadge = null;
        bubbleIcon = null;
    }
    private class GlowView extends View{
        private int glowColor=Color.rgb(255,211,55);
        private Shader shader;
        private final Paint glowPaint=new Paint(Paint.ANTI_ALIAS_FLAG);
        GlowView(){super(FloatingMenuService.this);glowColor=accent;setWillNotDraw(false);}
        void setGlowColor(int c){glowColor=c;shader=null;invalidate();}
        @Override protected void onDraw(Canvas canvas){
            float r=getWidth()/2f; if(r<=0)return;
            if(shader==null)shader=new RadialGradient(r,r,r,
                    new int[]{tint(glowColor,165),tint(glowColor,86),tint(glowColor,22),tint(glowColor,0)},
                    new float[]{0f,0.42f,0.74f,1f},Shader.TileMode.CLAMP);
            glowPaint.setStyle(Paint.Style.FILL);
            glowPaint.setShader(shader);canvas.drawCircle(r,r,r,glowPaint);glowPaint.setShader(null);
            glowPaint.setStyle(Paint.Style.STROKE);
            glowPaint.setStrokeWidth(dp(1.8f));glowPaint.setColor(tint(glowColor,205));
            canvas.drawCircle(r,r,r*0.80f,glowPaint);
            glowPaint.setStrokeWidth(dp(1f));glowPaint.setColor(tint(glowColor,110));
            canvas.drawCircle(r,r,r*0.94f,glowPaint);
            glowPaint.setStyle(Paint.Style.FILL);
        }
    }
    private class SonarView extends View{
        private final Paint sonarPaint=new Paint(Paint.ANTI_ALIAS_FLAG);
        SonarView(){super(FloatingMenuService.this);setWillNotDraw(false);}
        @Override protected void onDraw(Canvas canvas){
            float r=getWidth()/2f; if(r<=0)return;
            sonarPaint.setStyle(Paint.Style.STROKE);sonarPaint.setStrokeWidth(dp(2.2f));
            sonarPaint.setColor(tint(accent,225));
            canvas.drawCircle(r,r,r*0.90f,sonarPaint);
            sonarPaint.setStrokeWidth(dp(1f));sonarPaint.setColor(tint(accent,120));
            canvas.drawCircle(r,r,r*0.90f,sonarPaint);
            sonarPaint.setStyle(Paint.Style.FILL);
        }
    }
    private void startSonar(){
        if(bubbleSonar==null||compactMotion)return;
        bubbleSonar.setScaleX(.74f);bubbleSonar.setScaleY(.74f);bubbleSonar.setAlpha(0f);
        bubbleSonar.animate().scaleX(1.16f).scaleY(1.16f).alpha(1f).setDuration(motionMs(120))
                .withEndAction(new Runnable(){public void run(){
                    if(bubbleSonar==null)return;
                    bubbleSonar.animate().scaleX(1.18f).scaleY(1.18f).alpha(0f).setDuration(motionMs(2100))
                            .setInterpolator(new LinearInterpolator()).withEndAction(new Runnable(){public void run(){startSonar();}}).start();
                }}).start();
    }
    private void pulseHalo() {
        if (bubbleHalo == null || compactMotion) return;
        bubbleHalo.animate().scaleX(1.12f).scaleY(1.12f).alpha(.72f).setDuration(motionMs(1400))
                .setInterpolator(new AccelerateDecelerateInterpolator()).withEndAction(this::pulseHaloBack).start();
    }
    private void pulseHaloBack() {
        if (bubbleHalo == null) return;
        bubbleHalo.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(motionMs(1400))
                .setInterpolator(new AccelerateDecelerateInterpolator()).withEndAction(this::pulseHalo).start();
    }
    private void makeDraggable(View view, WindowManager.LayoutParams params, Runnable click) {
        view.setOnTouchListener(new View.OnTouchListener() {
            float sx, sy; int ox, oy, pendingX, pendingY; boolean moved, scheduled;
            final Runnable apply = new Runnable(){ public void run(){
                scheduled=false;
                params.x=pendingX; params.y=pendingY; clampBubble();
                try { wm.updateViewLayout(view, params); } catch (Exception ignored) {}
            }};
            @Override public boolean onTouch(View v, android.view.MotionEvent e) {
                int action=e.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    sx=e.getRawX(); sy=e.getRawY(); ox=params.x; oy=params.y; moved=false; dragging=true;
                    if(bubbleHalo!=null)bubbleHalo.animate().cancel();
                    return true;
                }
                if (action == MotionEvent.ACTION_MOVE) {
                    int dx=Math.round(e.getRawX()-sx), dy=Math.round(e.getRawY()-sy);
                    if (!moved && Math.abs(dx)+Math.abs(dy)>dp(4)) moved=true;
                    if (moved) {
                        pendingX=ox+dx; pendingY=oy+dy; clampBubble();
                        if (!scheduled) { scheduled=true; v.postOnAnimation(apply); }
                    }
                    return true;
                }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    dragging=false;
                    if (moved) {
                        pendingX=ox+Math.round(e.getRawX()-sx); pendingY=oy+Math.round(e.getRawY()-sy);
                        apply.run(); snapBubble();
                    } else if (action==MotionEvent.ACTION_UP && click != null) { haptic(); click.run(); }
                    if(bubbleHalo!=null)pulseHalo();
                    return true;
                }
                return true;
            }
        });
    }
    private void clampBubble() {
        int sw=getResources().getDisplayMetrics().widthPixels, sh=getResources().getDisplayMetrics().heightPixels;
        bubbleParams.x=Math.max(0,Math.min(bubbleParams.x,sw-dp(86)));
        bubbleParams.y=Math.max(0,Math.min(bubbleParams.y,sh-dp(90)));
    }
    private void snapBubble() {
        if (bubble == null || bubbleParams == null) return;
        int sw=getResources().getDisplayMetrics().widthPixels;
        bubbleParams.x = bubbleParams.x < sw/2 ? dp(8) : Math.max(dp(8), sw-dp(94));
        try { wm.updateViewLayout(bubble,bubbleParams); } catch(Exception ignored) {}
    }
    private void togglePanel() { if (panelVisible) hidePanel(); else showPanel(); }

    private void setBubbleVisible(boolean visible){
        if(bubble==null||bubbleParams==null||wm==null)return;
        try{
            if(visible){
                if(bubble.getParent()==null)wm.addView(bubble,bubbleParams);
                else bubble.setVisibility(View.VISIBLE);
            }else{
                if(bubble.getParent()!=null)wm.removeView(bubble);
            }
        }catch(Exception ignored){}
    }
    /**
     * Responsive overlay presets.
     *
     * COMPACT is intentionally a small floating workspace, WIDE gives the
     * content more room without taking over the display, and MAX remains the
     * explicit full-screen option. Values are dp and are capped to the actual
     * usable display size so the presets also work on short/landscape screens.
     */
    private int systemInset(String dimensionName,int fallbackDp){
        int id=getResources().getIdentifier(dimensionName,"dimen","android");
        return id>0?getResources().getDimensionPixelSize(id):dp(fallbackDp);
    }
    /** Full-screen mode must not place the logo or controls underneath Android's system bars. */
    private void applyPanelSystemInsets(){
        if(panelShell==null)return;
        int top=mode==2?panelSafeTop():0;
        int bottom=mode==2?panelSafeBottom():0;
        panelShell.setPadding(0,top,0,bottom);
    }

    /** Uses physical display bounds, not the host app's current content bounds. */
    private android.util.DisplayMetrics panelDisplayMetrics(){
        android.util.DisplayMetrics dm=new android.util.DisplayMetrics();
        try{
            if(wm!=null)wm.getDefaultDisplay().getRealMetrics(dm);
            else dm.setTo(getResources().getDisplayMetrics());
        }catch(Throwable ignored){dm.setTo(getResources().getDisplayMetrics());}
        return dm;
    }

    private int panelSafeTop(){return systemInset("status_bar_height",24);}
    private int panelSafeBottom(){
        android.util.DisplayMetrics dm=panelDisplayMetrics();
        return systemInset(dm.widthPixels>dm.heightPixels
                ?"navigation_bar_height_landscape":"navigation_bar_height",18);
    }
    private int centeredPanelY(int panelHeight){
        android.util.DisplayMetrics dm=panelDisplayMetrics();
        int top=panelSafeTop(),bottom=panelSafeBottom();
        return top+Math.max(0,(dm.heightPixels-top-bottom-panelHeight)/2);
    }

    /**
     * Responsive window presets. Ratios are based on the actual display so the
     * same three modes remain distinct on phones, tablets, portrait and landscape.
     * Compact stays clearly windowed; Wide uses most of the available space;
     * Full Screen is the only edge-to-edge mode.
     */
    private int panelWFor(int m){
        android.util.DisplayMetrics dm=panelDisplayMetrics();
        boolean landscape=dm.widthPixels>dm.heightPixels;
        float ratio;
        if(landscape)ratio=m==1?0.88f:0.58f;
        else ratio=m==1?0.96f:0.88f;
        int available=Math.max(dp(1),dm.widthPixels-dp(16));
        return Math.min(Math.round(dm.widthPixels*ratio),available);
    }

    private int panelHFor(int m){
        android.util.DisplayMetrics dm=panelDisplayMetrics();
        boolean landscape=dm.widthPixels>dm.heightPixels;
        float ratio;
        if(landscape)ratio=m==1?0.92f:0.78f;
        else ratio=m==1?0.90f:0.72f;
        int safeTop=panelSafeTop(),safeBottom=panelSafeBottom();
        int available=Math.max(dp(1),dm.heightPixels-safeTop-safeBottom-dp(16));
        return Math.min(Math.round(available*ratio),available);
    }

    /** Shows either the tab body or the full-height selector/module sheet. */
    private void setOverlayLayerVisible(boolean visible){
        if(overlayScroll!=null)overlayScroll.setVisibility(visible?View.VISIBLE:View.GONE);
        if(overlayHost!=null)overlayHost.setVisibility(visible?View.VISIBLE:View.GONE);
        if(bodyHost!=null)bodyHost.setVisibility(visible?View.GONE:View.VISIBLE);
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration config){
        super.onConfigurationChanged(config);
        if(panel==null||panelParams==null)return;
        android.util.DisplayMetrics dm=panelDisplayMetrics();
        int sw=dm.widthPixels;
        int sh=dm.heightPixels;
        if(mode==2){
            panelW=sw;
            panelH=sh;
            panelParams.x=0;panelParams.y=0;
        }else{
            panelW=panelWFor(mode);panelH=panelHFor(mode);
            panelParams.x=Math.max(0,(sw-panelW)/2);
            panelParams.y=centeredPanelY(panelH);
        }
        panelParams.width=mode==2?WindowManager.LayoutParams.MATCH_PARENT:panelW;
        panelParams.height=mode==2?WindowManager.LayoutParams.MATCH_PARENT:panelH;
        applyPanelSystemInsets();
        if(panelRoot!=null&&panelRoot.getParent() instanceof FrameLayout){
            // The params type must match the real parent, otherwise the cast
            // dies with a ClassCastException.
            ViewGroup.LayoutParams raw=panelRoot.getLayoutParams();
            FrameLayout.LayoutParams lp=raw instanceof FrameLayout.LayoutParams
                    ?(FrameLayout.LayoutParams)raw:new FrameLayout.LayoutParams(-1,-1);
            lp.width=ViewGroup.LayoutParams.MATCH_PARENT;
            lp.height=ViewGroup.LayoutParams.MATCH_PARENT;
            panelRoot.setLayoutParams(lp);
        }
        try{wm.updateViewLayout(panel,panelParams);}catch(Exception ignored){}
        applyNavigationLayout();
        if(panelShell!=null)panelShell.requestLayout();
        // Selector cards are laid out differently in portrait and landscape.
        // Rebuild the active selector after rotation so stale row/grid widths
        // cannot remain squeezed from the previous orientation.
        if(selectorOpen&&overlayHost!=null){
            buildTargetList(overlayHost);
        }else if(tabMenuOpen&&overlayHost!=null){
            buildTabMenu(overlayHost);
        }else if(panelBody!=null){
            panelBody.requestLayout();
        }
    }
    private void showPanel() {
        long __t0=SystemClock.uptimeMillis();
        if (panel == null) { createPanel(); if (panel == null) return; }
        panelVisible = true;
        panel.setVisibility(View.VISIBLE);
        playUiSound(0);
        // Remove the bubble from the window manager after this touch dispatch finishes.
        if(bubble!=null)bubble.post(new Runnable(){public void run(){setBubbleVisible(false);}});
        panel.setAlpha(0f);panel.setScaleX(.94f);panel.setScaleY(.94f);panel.setTranslationY(dp(14));
        panel.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(motionMs(260))
                .setInterpolator(new DecelerateInterpolator()).start();
        startTicker();
        if(ambientView!=null)ambientView.setAnimating(true);
        applyMotionMode();
        renderTab(false);
        android.util.Log.d("YinetsuPerf","showPanel ms="+(SystemClock.uptimeMillis()-__t0));
    }
    private void createPanel() {
        android.util.DisplayMetrics screen=panelDisplayMetrics();
        int sw=screen.widthPixels,sh=screen.heightPixels;
        panelW=panelWFor(mode); panelH=panelHFor(mode);
        windowRoot = new FrameLayout(this);
        windowRoot.setClipChildren(false); windowRoot.setClipToPadding(false);
        panelRoot = new FrameLayout(this);
        panelRoot.setClipChildren(false); panelRoot.setClipToPadding(false);
        windowRoot.addView(panelRoot,new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT,Gravity.TOP|Gravity.START));
        panelRoot.setBackground(glass(UiTheme.panelTop(), UiTheme.panelBottom(), 26, glow ? tint(accentFillColor(), 170) : UiTheme.hairline()));
        panelRoot.setClipToOutline(true);
        panelRoot.setElevation(dp(18));
        ambientView = new AmbientView(); ambientView.setLowMotion(compactMotion); panelRoot.addView(ambientView, new FrameLayout.LayoutParams(-1,-1));
        View sheen=new View(this);
        sheen.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,new int[]{UiTheme.sheenTop(),UiTheme.sheenBottom()}));
        panelRoot.addView(sheen,new FrameLayout.LayoutParams(-1,dp(190),Gravity.TOP));
        sheen.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout shell = new LinearLayout(this); shell.setOrientation(LinearLayout.VERTICAL);
        panelShell=shell;
        applyPanelSystemInsets();
        panelRoot.addView(shell,new FrameLayout.LayoutParams(-1,-1));
        topLine = new View(this); topLine.setBackground(accentLine());
        panelRoot.addView(topLine,new FrameLayout.LayoutParams(-1,dp(3),Gravity.TOP));

        LinearLayout header = new LinearLayout(this); header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14),dp(10),dp(10),dp(4));
        // The YG mark is the entry point to the patched app list.
        FrameLayout logoHolder=new FrameLayout(this); logoHolder.setClipChildren(false);
        ImageView logo=new ImageView(this);
        logo.setImageResource(UiTheme.logoDrawableForAccent(accent));
        logo.clearColorFilter();
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setPadding(0,0,0,0);
        logo.setBackground(null);
        logo.setElevation(0f);
        logo.setContentDescription("Yinetsu Guardian YG emblem");
        headerLogo=logo;
        logoHolder.addView(logo,new FrameLayout.LayoutParams(dp(46),dp(46),Gravity.CENTER));
        ImageView logoIcon=new ImageView(this); logoIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logoIcon.setVisibility(View.GONE); logoIcon.setPadding(dp(2),dp(2),dp(2),dp(2));
        logoHolder.addView(logoIcon,new FrameLayout.LayoutParams(dp(44),dp(44),Gravity.CENTER));
        headerIcon=logoIcon;
        header.addView(logoHolder,new LinearLayout.LayoutParams(dp(46),dp(46)));
        logoHolder.setContentDescription("Select a patched target");
        logoHolder.setOnClickListener(v->{haptic();playUiSound(0);toggleSelector();});
        LinearLayout names=new LinearLayout(this); names.setOrientation(LinearLayout.VERTICAL);
        TextView title=text("Yinetsu Guardian",14,UiTheme.textPrimary(),true); title.setLetterSpacing(.02f); fit(title,8.5f,14f); names.addView(title);
        headerTitle=title;
        LinearLayout subRow=new LinearLayout(this); subRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView liveDot=text("●",7,Color.rgb(88,222,150),true);
        subRow.addView(liveDot,new LinearLayout.LayoutParams(dp(9),dp(14)));
        TextView sub=text("LIVE  ·  OVERLAY",7.5f,UiTheme.textFaint(),true); sub.setLetterSpacing(.12f);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        subRow.addView(sub);
        names.addView(subRow);
        LinearLayout.LayoutParams nameP=new LinearLayout.LayoutParams(0,-2,1); nameP.leftMargin=dp(10);
        header.addView(names,nameP);
        modeControls=new LinearLayout(this);modeControls.setOrientation(LinearLayout.HORIZONTAL);
        modeControls.setGravity(Gravity.CENTER);
        modeControls.setPadding(0,0,0,0);
        modeControls.setBackground(null);
        for(int m=0;m<3;m++){
            final int selectedMode=m;
            ModeGlyphView button=new ModeGlyphView(m);
            modeButtons[m]=button;
            button.setContentDescription(m==0?"Compact window":m==1?"Wide window":"Full screen window");
            button.setOnClickListener(v->{haptic();playUiSound(2);setMode(selectedMode);});
            LinearLayout.LayoutParams bp=new LinearLayout.LayoutParams(dp(40),dp(40));
            if(m>0)bp.leftMargin=dp(3);
            modeControls.addView(button,bp);
        }
        header.addView(modeControls,new LinearLayout.LayoutParams(dp(126),dp(42)));
        TextView close=action("×"); close.setTextSize(17);
        close.setBackground(ripple(pill(UiTheme.closeFill(),19,UiTheme.chipStroke()),UiTheme.rippleSoft()));
        close.setContentDescription("Close Yinetsu Guardian panel");
        LinearLayout.LayoutParams closeP=new LinearLayout.LayoutParams(dp(34),dp(38));closeP.leftMargin=dp(6);
        header.addView(close,closeP); close.setOnClickListener(v->{playUiSound(0);hidePanel();}); shell.addView(header);
        header.setOnTouchListener(new View.OnTouchListener(){
            float sx,sy;int ox,oy,pendingX,pendingY;boolean drag,scheduled;
            final Runnable apply=new Runnable(){public void run(){scheduled=false;if(panelParams==null)return;
                panelParams.x=pendingX;panelParams.y=pendingY;
                try{wm.updateViewLayout(panel,panelParams);}catch(Exception ignored){}}};
            public boolean onTouch(View v,MotionEvent e){
                int action=e.getActionMasked();
                if(action==MotionEvent.ACTION_DOWN){sx=e.getRawX();sy=e.getRawY();ox=panelParams.x;oy=panelParams.y;drag=false;dragging=true;dimWhileDragging(true);return true;}
                if(action==MotionEvent.ACTION_MOVE){
                    int dx=Math.round(e.getRawX()-sx),dy=Math.round(e.getRawY()-sy);
                    if(!drag&&Math.abs(dx)+Math.abs(dy)>dp(4))drag=true;
                    if(drag&&mode!=2){
                        pendingX=ox+dx;pendingY=oy+dy;clampPanelPos(pendingX,pendingY);
                        if(!scheduled){scheduled=true;v.postOnAnimation(apply);}}
                    return true;}
                if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){
                    dragging=false;dimWhileDragging(false);
                    if(action==MotionEvent.ACTION_UP&&drag&&mode!=2){
                        pendingX=ox+Math.round(e.getRawX()-sx);pendingY=oy+Math.round(e.getRawY()-sy);
                        clampPanelPos(pendingX,pendingY);apply.run();}
                    return true;}
                return true;}});
        LinearLayout handleHolder=new LinearLayout(this); handleHolder.setGravity(Gravity.CENTER);
        View handle=new View(this); handle.setBackground(pill(UiTheme.handle(),2,0));
        LinearLayout.LayoutParams handleP=new LinearLayout.LayoutParams(dp(40),dp(4)); handleP.topMargin=dp(4);
        handleHolder.addView(handle,handleP);
        shell.addView(handleHolder);

        // The marquee is decoration, not information: it stays quiet so it never
        // competes with the tabs and the scanner.
        tickerView=text(TICKER_TEXT,8,UiTheme.textFaint(),true);
        tickerView.setAlpha(.72f);
        tickerView.setSingleLine(true);
        tickerView.setIncludeFontPadding(false);
        tickerView.setPadding(0,dp(3),0,dp(3));
        tickerView.setVisibility(ticker?View.VISIBLE:View.GONE);
        tickerHost=new FrameLayout(this);
        tickerHost.setClipChildren(true);tickerHost.setClipToPadding(true);
        tickerHost.addView(tickerView,new FrameLayout.LayoutParams(-2,-2));
        // WRAP height: a fixed strip height slices the tall pixel font in half.
        LinearLayout.LayoutParams tickerP=new LinearLayout.LayoutParams(-1,-2);tickerP.topMargin=dp(8);
        shell.addView(tickerHost,tickerP);
        startTicker();
        // YINETSU NEURAL NAVIGATION: four primary workspaces plus a More hub.
        // The same five items become a bottom dock in portrait and a left rail in landscape.
        tabBarHost=new LinearLayout(this);
        tabBarHost.setGravity(Gravity.CENTER);
        tabBarHost.setPadding(dp(5),dp(5),dp(5),dp(5));
        tabBarHost.setBackground(glass(UiTheme.tabBarBg(),UiTheme.panelBottom(),18,UiTheme.hairline()));
        tabBar=tabBarHost;
        final String[] navNames={"HOME","MEMORY","LISTS","EDITOR","MORE"};
        for(int i=0;i<navNames.length;i++){
            final int index=i;
            LinearLayout item=new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setPadding(dp(2),dp(4),dp(2),dp(4));
            item.setClickable(true);item.setFocusable(false);
            NavIconView icon=new NavIconView(i);
            TextView label=fit(text(navNames[i],8.2f,UiTheme.tabIdleText(),true),6.5f,8.2f);
            label.setGravity(Gravity.CENTER);label.setLetterSpacing(.035f);
            LinearLayout.LayoutParams iconP=new LinearLayout.LayoutParams(dp(22),dp(22));
            iconP.bottomMargin=dp(2);
            item.addView(icon,iconP);
            item.addView(label,new LinearLayout.LayoutParams(-1,-2));
            item.setContentDescription(navNames[i]);
            item.setOnClickListener(v->{
                haptic();playUiSound(0);
                if(index==4){toggleTabMenu();return;}
                selectedTab=index;closeSelector();renderTab();
            });
            navItems[i]=item;navIcons[i]=icon;navLabels[i]=label;
        }

        workspaceRow=new LinearLayout(this);
        contentColumn=new LinearLayout(this);contentColumn.setOrientation(LinearLayout.VERTICAL);
        contentColumn.setClipChildren(false);contentColumn.setClipToPadding(false);
        overlayHost=new LinearLayout(this); overlayHost.setOrientation(LinearLayout.VERTICAL);
        overlayHost.setVisibility(View.GONE);
        overlayHost.setPadding(dp(12),dp(8),dp(12),dp(16));
        overlayScroll=new ScrollView(this);
        overlayScroll.setFillViewport(true);
        overlayScroll.setVerticalScrollBarEnabled(false);
        overlayScroll.setClipToPadding(false);overlayScroll.setClipChildren(false);
        overlayScroll.addView(overlayHost,new ScrollView.LayoutParams(-1,-2));
        overlayScroll.setVisibility(View.GONE);
        contentColumn.addView(overlayScroll,new LinearLayout.LayoutParams(-1,0,1));
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(false);scroll.setClipToPadding(false);scroll.setClipChildren(false);scroll.setFocusable(false);
        panelScroll=scroll;
        panelBody=new LinearLayout(this);panelBody.setOrientation(LinearLayout.VERTICAL);
        panelBody.setClipChildren(false);panelBody.setClipToPadding(false);
        scroll.setClipChildren(false);scroll.setClipToPadding(false);
        panelBody.setPadding(dp(12),dp(8),dp(12),dp(104));scroll.addView(panelBody);
        // Scroll viewport + bottom fade live in one frame: the fade overlays the viewport.
        bodyHost=new FrameLayout(this);
        bodyHost.addView(scroll,new FrameLayout.LayoutParams(-1,-1));
        bottomFade=new View(this);
        bottomFade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,new int[]{UiTheme.fadeTop(),UiTheme.fadeBottom()}));
        bottomFade.setAlpha(alpha/255f);
        bottomFade.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        bodyHost.addView(bottomFade,new FrameLayout.LayoutParams(-1,dp(38),Gravity.BOTTOM));
        contentColumn.addView(bodyHost,new LinearLayout.LayoutParams(-1,0,1));
        applyNavigationLayout();
        shell.addView(workspaceRow,new LinearLayout.LayoutParams(-1,0,1));
        panel=windowRoot;
        panelParams=new WindowManager.LayoutParams(panelW,panelH,overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE|WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,PixelFormat.TRANSLUCENT);
        panelParams.gravity=Gravity.TOP|Gravity.START;
        panelParams.x=(sw-panelW)/2; panelParams.y=centeredPanelY(panelH);
        panelParams.softInputMode=WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                |WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED;
        panel.setAlpha(0f);panel.setScaleX(.94f);panel.setScaleY(.94f);panel.setTranslationY(dp(14));
        try{wm.addView(panel,panelParams);}catch(Exception e){panel=null;panelRoot=null;windowRoot=null;return;}
        panel.setVisibility(View.GONE);
        renderTab(false);
        appliedAccent=accent;
    }
    private void startTicker(){
        stopTicker();
        if(tickerView==null||tickerHost==null||!ticker)return;
        tickerHost.post(new Runnable(){public void run(){
            if(tickerView==null||tickerHost==null)return;
            int vw=tickerHost.getWidth();
            if(vw<=0){handler.postDelayed(this,200);return;}
            float w=tickerView.getPaint().measureText(TICKER_TEXT);
            if(w<=0)return;
            int copies=Math.max(3,(int)Math.ceil((vw*2f+w)/w)+1);
            StringBuilder sb=new StringBuilder((int)(w*copies)+16);
            for(int i=0;i<copies;i++)sb.append(TICKER_TEXT);
            tickerView.setText(sb.toString());
            // FrameLayout measures WRAP_CONTENT children with AT_MOST(parent), so the strip would be
            // clipped to the panel width and the scroll would run past the end. Give it an EXACT width.
            float stripWidth=tickerView.getPaint().measureText(sb.toString());
            tickerView.setLayoutParams(new FrameLayout.LayoutParams((int)Math.ceil(stripWidth)+2,FrameLayout.LayoutParams.WRAP_CONTENT));
            // Infinite strip: the viewport always sits on text, and the wrap is one full period,
            // so the content at the seam is identical -> no gap, no visible restart.
            float end=-(copies-1)*w;
            tickerView.setTranslationX(-w);
            tickerAnim=ValueAnimator.ofFloat(-w,end);
            float tickerSpeedDpPerSecond=190f*motionSpeed*(compactMotion?0.72f:1.0f);
            float tickerSpeedPxPerSecond=tickerSpeedDpPerSecond*getResources().getDisplayMetrics().density;
            tickerAnim.setDuration(Math.max(3500L,(long)(w/Math.max(1f,tickerSpeedPxPerSecond)*1000f)));
            tickerAnim.setInterpolator(new LinearInterpolator());
            tickerAnim.setRepeatCount(ValueAnimator.INFINITE);
            tickerAnim.setRepeatMode(ValueAnimator.RESTART);
            tickerAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener(){
                public void onAnimationUpdate(ValueAnimator a){if(tickerView!=null)tickerView.setTranslationX((Float)a.getAnimatedValue());}});
            tickerAnim.start();
        }});
    }
    private void stopTicker(){
        if(tickerAnim!=null){tickerAnim.cancel();tickerAnim=null;}
        if(tickerView!=null)tickerView.setTranslationX(0f);
    }
    private void hidePanel() {
        long __t0=SystemClock.uptimeMillis();
        stopTicker();
        if(panel==null)return;
        panelVisible=false;
        playUiSound(0);
        if(ambientView!=null)ambientView.setAnimating(false);
        panel.animate().alpha(0f).scaleX(.95f).scaleY(.95f).setDuration(motionMs(160))
                .withEndAction(()->{if(panel!=null)panel.setVisibility(View.GONE);setBubbleVisible(true);}).start();
        android.util.Log.d("YinetsuPerf","hidePanel ms="+(SystemClock.uptimeMillis()-__t0));
    }
    private void dimWhileDragging(boolean on){
        if(panelRoot==null)return;
        if(panelRoot.getBackground()!=null)panelRoot.getBackground().setAlpha(on?(int)(alpha*0.55f):alpha);
        if(panelShell!=null){
            if(on)panelShell.animate().alpha(.62f).setDuration(motionMs(90)).start();
            else panelShell.animate().alpha(1f).setDuration(motionMs(160)).start();
        }
    }
    private void clampPanelPos(int x,int y){
        android.util.DisplayMetrics dm=panelDisplayMetrics();
        int sw=dm.widthPixels,sh=dm.heightPixels;
        panelParams.x=Math.max(0,Math.min(x,Math.max(0,sw-panelW)));
        panelParams.y=Math.max(panelSafeTop(),Math.min(y,Math.max(panelSafeTop(),sh-panelSafeBottom()-panelH)));
    }
    private String modeLabel(){return mode==0?"COMPACT":mode==1?"WIDE":"MAX";}
    private void cycleMode(){setMode((mode+1)%3);}
    private void setMode(int nextMode) {
        if(panelParams==null||panel==null)return;
        mode=Math.max(0,Math.min(2,nextMode));
        android.util.DisplayMetrics dm=panelDisplayMetrics();
        int sw=dm.widthPixels,sh=dm.heightPixels;
        if(mode==0){panelW=panelWFor(0);panelH=panelHFor(0);panelParams.gravity=Gravity.TOP|Gravity.START;panelParams.x=(sw-panelW)/2;panelParams.y=centeredPanelY(panelH);}
        else if(mode==1){panelW=panelWFor(1);panelH=panelHFor(1);panelParams.gravity=Gravity.TOP|Gravity.START;panelParams.x=(sw-panelW)/2;panelParams.y=centeredPanelY(panelH);}
        else {panelW=sw;panelH=sh;panelParams.gravity=Gravity.TOP|Gravity.START;panelParams.x=0;panelParams.y=0;}
        panelParams.width=mode==2?WindowManager.LayoutParams.MATCH_PARENT:panelW;
        panelParams.height=mode==2?WindowManager.LayoutParams.MATCH_PARENT:panelH;
        applyPanelSystemInsets();
        if(panelRoot!=null&&panelRoot.getParent() instanceof FrameLayout){
            FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)panelRoot.getLayoutParams();
            lp.width=ViewGroup.LayoutParams.MATCH_PARENT;lp.height=ViewGroup.LayoutParams.MATCH_PARENT;
            panelRoot.setLayoutParams(lp);
        }
        try{wm.updateViewLayout(panel,panelParams);}catch(Exception ignored){}
        if(panelRoot!=null)panelRoot.requestLayout();
        if(panelShell!=null)panelShell.requestLayout();
        refreshModeButtons();
        if(modeMetric!=null)modeMetric.setText(modeLabel());
    }
    private void refreshModeButtons(){
        for(int i=0;i<modeButtons.length;i++)if(modeButtons[i]!=null)modeButtons[i].invalidate();
    }
    private boolean isLandscape(){return getResources().getConfiguration().orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE;}
    /** Reparents the same navigation items without rebuilding tab contents or callbacks. */
    private void applyNavigationLayout(){
        if(workspaceRow==null||contentColumn==null||tabBarHost==null)return;
        boolean landscape=isLandscape();
        workspaceRow.removeAllViews();tabBarHost.removeAllViews();
        tabBarHost.setOrientation(landscape?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
        tabBarHost.setGravity(Gravity.CENTER);
        tabBarHost.setPadding(dp(5),dp(5),dp(5),dp(5));
        for(int i=0;i<navItems.length;i++){
            LinearLayout item=navItems[i];if(item==null)continue;
            LinearLayout.LayoutParams itemP=landscape
                    ?new LinearLayout.LayoutParams(-1,0,1f)
                    :new LinearLayout.LayoutParams(0,-1,1f);
            if(landscape){itemP.topMargin=dp(2);itemP.bottomMargin=dp(2);}
            else {itemP.leftMargin=dp(2);itemP.rightMargin=dp(2);}
            tabBarHost.addView(item,itemP);
        }
        if(landscape){
            workspaceRow.setOrientation(LinearLayout.HORIZONTAL);
            workspaceRow.addView(tabBarHost,new LinearLayout.LayoutParams(dp(78),-1));
            workspaceRow.addView(contentColumn,new LinearLayout.LayoutParams(0,-1,1f));
        }else{
            workspaceRow.setOrientation(LinearLayout.VERTICAL);
            workspaceRow.addView(contentColumn,new LinearLayout.LayoutParams(-1,0,1f));
            workspaceRow.addView(tabBarHost,new LinearLayout.LayoutParams(-1,dp(66)));
        }
        refreshTabBar();
    }
    private void refreshTabBar(){
        if(tabBarHost==null)return;
        int activeIndex=selectedTab<4?selectedTab:4;
        for(int i=0;i<navItems.length;i++){
            LinearLayout item=navItems[i];if(item==null)continue;
            boolean on=i==activeIndex;
            item.setBackground(on
                    ?ripple(new NavSelectionDrawable(),UiTheme.rippleSoft())
                    :ripple(pill(tint(UiTheme.tabIdleBg(),210),12,UiTheme.tabIdleStroke()),UiTheme.rippleSoft()));
            if(navIcons[i]!=null){navIcons[i].setActive(on);}
            if(navLabels[i]!=null){navLabels[i].setTextColor(on?UiTheme.onAccent():UiTheme.tabIdleText());}
            item.setElevation(on?dp(3):0);
        }
    }
    private void renderTab() { renderTab(true); }
    private void renderTab(boolean resetScroll) {
        long __t0=SystemClock.uptimeMillis();
        if(panelBody==null)return;
        boolean tabChanged=(renderedTab!=selectedTab);
        renderedTab=selectedTab;
        refreshTabBar();
        for(int i=0;i<tabs.length;i++){
            LinearLayout tab=tabViews[i];
            if(tab==null){
                tab=new LinearLayout(this);tab.setOrientation(LinearLayout.VERTICAL);
                tabViews[i]=tab;panelBody.addView(tab,new LinearLayout.LayoutParams(-1,-2));
                currentTab=tab;buildTab(i);currentTab=null;
                for(int k=0;k<tab.getChildCount();k++){View c=tab.getChildAt(k);c.setAlpha(1f);c.setTranslationY(0f);}
            }
            tab.setVisibility(i==selectedTab?View.VISIBLE:View.GONE);
        }
        // The scanner needs a real focus for its value field, every other tab
        // stays touch through so the game keeps receiving the taps.
        boolean acceptsTextInput = selectedTab==1 || selectedTab==2
                || selectedTab==3 || selectedTab==4;
        panelBody.setDescendantFocusability(acceptsTextInput
                ?ViewGroup.FOCUS_AFTER_DESCENDANTS:ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        setPanelFocusable(acceptsTextInput);
        // Scroll resets only on a real tab change. Accent/switch/preset updates keep the position.
        if(resetScroll&&tabChanged&&panelScroll!=null){panelScroll.post(new Runnable(){public void run(){if(panelScroll!=null)panelScroll.scrollTo(0,0);}});
            panelScroll.postDelayed(new Runnable(){public void run(){if(panelScroll!=null)panelScroll.scrollTo(0,0);}},80);}
        LinearLayout active=tabViews[selectedTab];
        if(active!=null&&!compactMotion&&tabChanged){
            for(int i=0;i<active.getChildCount();i++){View child=active.getChildAt(i);
                child.setAlpha(0f);child.setTranslationY(dp(10));
                child.animate().alpha(1f).translationY(0f).setDuration(motionMs(180)).setStartDelay((long)(i*22L/Math.max(0.25f,motionSpeed))).start();}
            active.postDelayed(new Runnable(){public void run(){if(active==null)return;
                for(int i=0;i<active.getChildCount();i++){View c=active.getChildAt(i);
                    if(c.getAlpha()<1f)c.animate().alpha(1f).setDuration(motionMs(120)).start();}
            }},motionMs(700));
        }
        android.util.Log.d("YinetsuPerf","renderTab ms="+(SystemClock.uptimeMillis()-__t0));
    }
    private void buildTab(int index){
        long __t0=SystemClock.uptimeMillis();
        if(index==0)homeTab();
        else if(index==1)memoryTab();
        else if(index==2)listsTab();
        else if(index==3)editorTab();
        else if(index==4)toolsTab();
        else if(index==5)settingsTab();
        else systemTab();
        android.util.Log.d("YinetsuPerf","buildTab "+index+" ms="+(SystemClock.uptimeMillis()-__t0));
    }

    /** SAVED LISTS tab: the values the user pinned for later. */
    private void listsTab(){
        View panel=com.yinetsu.studio.ui.GgListsPanel.build(this,bridge,selectedPackage,
                new com.yinetsu.studio.ui.GgListsPanel.StatusSink(){
                    public void onStatus(String message,int color){
                        if(message==null||message.length()==0)return;
                        setScannerStatus(message,color);
                    }},
                new com.yinetsu.studio.ui.GgListsPanel.GroupListener(){
                    public boolean onSelectMembers(java.util.List<com.yinetsu.studio.ui.GgSavedLists.Entry> members){
                        // The imported addresses replace the current MEMORY
                        // result set, not only its hidden selection.
                        return openMembersInMemory(members);
                    }
                    public void onEditValue(final com.yinetsu.studio.ui.GgSavedLists.Entry entry,
                                            final com.yinetsu.studio.ui.GgListsPanel.GroupListener.ValueSink sink){
                        editValueDialog(entry,sink);
                    }
                    public void onEditValues(final java.util.List<com.yinetsu.studio.ui.GgSavedLists.Entry> entries,
                                             final com.yinetsu.studio.ui.GgListsPanel.GroupListener.ValueSink sink){
                        editValueDialog(entries,sink);
                    }});
        if(panel!=null)currentTab.addView(panel,new LinearLayout.LayoutParams(-1,-2));
    }

    /**
     * Replaces the current MEMORY result with the addresses of a saved group.
     *
     * <p>The old code only changed the hidden selection. The MEMORY tab kept
     * the rows of the previous scan, so the grabbed addresses were never
     * visible and the FILL button worked on a different set. The imported
     * addresses are now the real result page and the real selection.
     */
    private boolean openMembersInMemory(final java.util.List<com.yinetsu.studio.ui.GgSavedLists.Entry> members){
        if(scannerBusy){
            setScannerStatus("A SCAN IS STILL RUNNING  •  WAIT BEFORE IMPORTING",UiTheme.warning());
            return false;
        }
        if(members==null||members.isEmpty()){
            setScannerStatus("NO GROUP MEMBERS TO IMPORT",UiTheme.warning());
            return false;
        }
        final String currentPackage=scannerTarget==null?selectedPackage:scannerTarget.packageName;
        if(currentPackage==null||currentPackage.length()==0){
            setScannerStatus("SELECT A TARGET BEFORE IMPORTING GROUP MEMBERS",UiTheme.warning());
            return false;
        }
        final java.util.List<AgentBridge.Hit> hits=new java.util.ArrayList<>();
        final java.util.Set<Long> seen=new java.util.LinkedHashSet<>();
        int skipped=0;
        for(int i=0;i<members.size();i++){
            final com.yinetsu.studio.ui.GgSavedLists.Entry member=members.get(i);
            if(member==null||member.address==0L)continue;
            if(member.packageName!=null&&member.packageName.length()>0
                    &&!member.packageName.equals(currentPackage)){
                skipped++;
                continue;
            }
            if(!seen.add(member.address))continue;
            final String type=member.type==null?"dword":member.type;
            hits.add(new AgentBridge.Hit(member.address,
                    member.value==null?"0":member.value,type));
        }
        if(hits.isEmpty()){
            setScannerStatus(skipped>0
                    ? "GROUP BELONGS TO ANOTHER TARGET  •  NOTHING IMPORTED"
                    : "NO GROUP MEMBERS TO IMPORT",UiTheme.warning());
            return false;
        }

        importedScanHits.clear();
        importedOriginalValues.clear();
        synchronized(importedScanHits){
            importedScanHits.addAll(hits);
        }
        for(int i=0;i<hits.size();i++){
            final AgentBridge.Hit hit=hits.get(i);
            importedOriginalValues.put(hit.address,hit.value);
        }
        selectedHits.clear();
        selectedHits.addAll(seen);
        setScanHits(hits);
        setLivePage(hits,hits.size());
        scanVisibleCount=Math.min(hits.size(),SCAN_VISIBLE_ROW_CAP);
        scanLiveTotal=hits.size();
        scannerTotalHits=hits.size();
        updateScannerResultCount();
        scannerType=scannerTypeIndex(hits.get(0).type);

        selectedTab=1;
        closeSelector();
        renderTab();
        if(scannerStatus!=null){
            setRefineState(false,"IMPORTED SET  •  RUN A NEW SCAN TO REFINE");
            renderHitPage(scannerTarget,scannerStatus,hits,hits.size(),true);
            setScannerStatus(hits.size()+" GROUP MEMBERS LOADED  •  MEMORY TAB"
                    + (skipped>0 ? "  •  "+skipped+" OTHER-TARGET SKIPPED" : ""),
                    UiTheme.accentInk(accent));
        }
        updateFillLabel();
        return true;
    }

    /**
     * The value dialog of the SAVED LISTS tab.
     *
     * It is the same card as the WRITE action of the MEMORY tab, so the user
     * does not learn two different flows: type the value, press APPLY.
     */
    private void editValueDialog(final com.yinetsu.studio.ui.GgSavedLists.Entry entry,
                                 final com.yinetsu.studio.ui.GgListsPanel.GroupListener.ValueSink sink){
        if(entry==null||sink==null)return;
        final String type=entry.type==null?"dword":entry.type;
        promptInput("EDIT VALUE","0x"+Long.toHexString(entry.address)+"  •  "
                +type.toUpperCase(Locale.US),entry.value,"value",new ValueCallback(){
            public void onValue(String value){sink.onValue(value);}});
    }

    /** The value dialog for many members: one value for every checked one. */
    private void editValueDialog(final java.util.List<com.yinetsu.studio.ui.GgSavedLists.Entry> entries,
                                 final com.yinetsu.studio.ui.GgListsPanel.GroupListener.ValueSink sink){
        if(entries==null||entries.isEmpty()||sink==null)return;
        promptInput("EDIT "+entries.size()+" VALUES",
                "ONE VALUE FOR EVERY CHECKED MEMBER",null,"value",new ValueCallback(){
            public void onValue(String value){sink.onValue(value);}});
    }

    /** MEMORY EDITOR tab: hex view of the target process. */
    private void editorTab(){
        View panel=com.yinetsu.studio.ui.GgEditorPanel.build(this,bridge,selectedPackage,
                new Runnable(){public void run(){}});
        if(panel!=null)currentTab.addView(panel,new LinearLayout.LayoutParams(-1,-2));
    }

    /** TOOLS tab: speedhack, time jump and memory tools. */
    private void toolsTab(){ toolsTab(currentTab); }

    /** Builds the TOOLS body into an explicit host. */
    private void toolsTab(LinearLayout host){
        if(host==null)return;
        View panel=com.yinetsu.studio.ui.GgToolsPanel.build(this,bridge,selectedPackage,
                new Runnable(){public void run(){}});
        if(panel!=null)host.addView(panel,new LinearLayout.LayoutParams(-1,-2));
    }

    /**
     * Rebuilds TOOLS after a target switch. The panel keeps live speed and
     * clock state, so showing the old target's values under a new package is
     * just as wrong as sending the command to the wrong process.
     */
    private void rebuildToolsTab(){
        LinearLayout tab=tabViews[4];
        if(tab==null)return;
        tab.removeAllViews();
        toolsTab(tab);
    }

    /* ================================================================ memory tab */

    /**
     * The MEMORY tab is the scanner itself. It is always there and it stays
     * usable even without a target: it just asks for one.
     */
    private void memoryTab(){
        memoryGeneration++;
        buildScanner(currentTab,selectedTarget);
    }

    /** Rebuilds the MEMORY tab from the current selection state. */
    private void rebuildMemoryTab(){
        LinearLayout tab=tabViews[1];
        if(tab==null)return;
        memoryGeneration++;
        tab.removeAllViews();
        buildScanner(tab,selectedTarget);
    }

    /** Opens the MEMORY tab on the scanner of the given target. */
    private void openScanner(PatchCatalog.Target target){
        // A target switch owns a new memory space. Imported addresses and the
        // old selection must never leak into the next process.
        selectedHits.clear();
        setScanHits(null);
        resetLivePage(scannerStatus);
        selectedTab=1;
        selectedTarget=target;
        selectedPackage=target==null?null:target.packageName;
        if(bridge!=null)bridge.setActivePackage(selectedPackage==null?"":selectedPackage);
        rebuildToolsTab();
        selectedLabel=target==null?null:target.label;
        selectedIcon=target==null?null:target.icon;
        // The live bridge decides, not the snapshot the catalog was built with.
        boolean live=target!=null&&bridge!=null&&bridge.isConnected(target.packageName);
        if(live)applySelectedIdentity();else restoreYgMarks();
        closeSelector();
        rebuildMemoryTab();
        renderTab();
    }

    /** Opens the target selector that the header icon owns. */
    private void openSelector(){
        if(overlayHost==null)return;
        tabMenuOpen=false;
        overlayHost.removeAllViews();
        setOverlayLayerVisible(true);
        if(panelBody!=null)panelBody.setVisibility(View.GONE);
        if(tabBarHost!=null)tabBarHost.setVisibility(View.GONE);
        setPanelFocusable(false);
        selectorOpen=true;
        buildTargetList(overlayHost);
    }

    /** The header icon opens and closes the target selector. */
    private void toggleSelector(){
        if(selectorOpen||tabMenuOpen){closeSelector();return;}
        openSelector();
    }

    /** Closes the target selector and gives the main window back. */
    private void closeSelector(){
        selectorOpen=false;
        tabMenuOpen=false;
        if(overlayHost!=null)overlayHost.removeAllViews();
        setOverlayLayerVisible(false);
        if(memoryListHost==overlayHost)memoryListHost=null;
        if(panelBody!=null)panelBody.setVisibility(View.VISIBLE);
        if(tabBarHost!=null)tabBarHost.setVisibility(View.VISIBLE);
        boolean acceptsTextInput = selectedTab==1 || selectedTab==2
                || selectedTab==3 || selectedTab==4;
        setPanelFocusable(acceptsTextInput);
    }

    /* =============================================================== all tabs */

    /** The ≡ button opens and closes the all-tabs sheet. */
    private void toggleTabMenu(){
        if(tabMenuOpen){closeSelector();return;}
        openTabMenu();
    }

    /**
     * All-tabs sheet: every tab with its own card, so nothing has to be
     * remembered, scrolled or squeezed into a clipped label.
     */
    private void openTabMenu(){
        if(overlayHost==null)return;
        overlayHost.removeAllViews();
        setOverlayLayerVisible(true);
        if(panelBody!=null)panelBody.setVisibility(View.GONE);
        if(tabBarHost!=null)tabBarHost.setVisibility(View.GONE);
        setPanelFocusable(false);
        selectorOpen=false;
        tabMenuOpen=true;
        buildTabMenu(overlayHost);
    }

    private void buildTabMenu(final LinearLayout host){
        if(host==null)return;
        host.removeAllViews();
        LinearLayout bar=new LinearLayout(this);bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView back=fit(action("‹  BACK"),8f,11f);
        back.setOnClickListener(v->{haptic();playUiSound(0);closeSelector();});
        bar.addView(back,new LinearLayout.LayoutParams(-2,dp(34)));
        TextView title=fit(text("MORE MODULES",12,UiTheme.textPrimary(),true),8f,12f);
        title.setLetterSpacing(.08f);title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleP=new LinearLayout.LayoutParams(0,dp(34),1);titleP.leftMargin=dp(8);
        bar.addView(title,titleP);
        TextView count=fit(text("03",9,UiTheme.accentInk(accent),true),7f,9f);
        count.setGravity(Gravity.CENTER);bar.addView(count,new LinearLayout.LayoutParams(-2,dp(34)));
        host.addView(bar,new LinearLayout.LayoutParams(-1,-2));
        TextView hint=fit(text("TOOLS  /  APPEARANCE  /  SYSTEM",7.5f,UiTheme.textFaint(),true),6f,7.5f);
        hint.setLetterSpacing(.1f);
        LinearLayout.LayoutParams hintP=new LinearLayout.LayoutParams(-1,-2);hintP.bottomMargin=dp(8);
        host.addView(hint,hintP);
        final String[] subtitles={"Speed control, memory tools and utilities","Appearance, behavior and interface tuning","Engine, bridge and diagnostic status"};
        for(int i=4;i<tabs.length;i++){
            final int index=i;
            LinearLayout card=new LinearLayout(this);card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);card.setPadding(dp(12),dp(11),dp(12),dp(11));
            GradientDrawable bg=new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{UiTheme.cardTop(),UiTheme.cardBottom()});
            bg.setCornerRadius(dp(15));boolean on=i==selectedTab;
            bg.setStroke(dp(1),on?UiTheme.accentInk(accent):UiTheme.hairline());
            card.setBackground(ripple(bg,UiTheme.rippleSoft()));
            NavIconView icon=new NavIconView(i+1);icon.setActive(on);
            LinearLayout.LayoutParams ip=new LinearLayout.LayoutParams(dp(26),dp(26));ip.rightMargin=dp(12);
            card.addView(icon,ip);
            LinearLayout copy=new LinearLayout(this);copy.setOrientation(LinearLayout.VERTICAL);
            TextView label=fit(text(tabs[i],11.5f,on?UiTheme.accentInk(accent):UiTheme.textPrimary(),true),8f,11.5f);
            label.setLetterSpacing(.06f);copy.addView(label);
            TextView sub=fit(text(subtitles[i-4],8f,UiTheme.textMuted(),false),6.5f,8f);
            LinearLayout.LayoutParams sp=new LinearLayout.LayoutParams(-1,-2);sp.topMargin=dp(2);copy.addView(sub,sp);
            card.addView(copy,new LinearLayout.LayoutParams(0,-2,1f));
            TextView chevron=text("›",22,UiTheme.textFaint(),false);chevron.setGravity(Gravity.CENTER);
            card.addView(chevron,new LinearLayout.LayoutParams(dp(22),dp(28)));
            LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,-2);cp.bottomMargin=dp(7);
            host.addView(card,cp);
            card.setOnClickListener(v->{haptic();playUiSound(0);selectedTab=index;closeSelector();renderTab();});
        }
    }

    /** PATCHED APPS list, rendered by the selector above the main window. */
    private void buildTargetList(final LinearLayout host){
        if(host==null)return;
        final int gen=++memoryGeneration;
        memoryListHost=host;
        // The scanner card lives in the MEMORY tab, not in this overlay: its
        // references stay alive, otherwise a running scan could not paint its
        // rows any more.
        targetBadges.clear();
        host.removeAllViews();

        final LinearLayout bar=new LinearLayout(this);bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView back=fit(action("‹  BACK"),8f,11f);
        back.setOnClickListener(v->{haptic();playUiSound(0);closeSelector();});
        bar.addView(back,new LinearLayout.LayoutParams(-2,dp(34)));
        TextView title=fit(text("SELECT TARGET",12,UiTheme.textPrimary(),true),8f,12f);
        title.setLetterSpacing(.08f);title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleP=new LinearLayout.LayoutParams(0,dp(34),1);titleP.leftMargin=dp(8);
        bar.addView(title,titleP);
        final TextView count=fit(text("",9,UiTheme.accentInk(accent),true),7f,9f);
        count.setGravity(Gravity.CENTER);
        bar.addView(count,new LinearLayout.LayoutParams(-2,dp(34)));
        targetCountView=count;
        host.addView(bar,new LinearLayout.LayoutParams(-1,-2));

        final TextView hint=fit(text("TAP AN ACTIVE APP TO SCAN ITS MEMORY",7.5f,UiTheme.textFaint(),true),6f,7.5f);
        hint.setLetterSpacing(.1f);
        LinearLayout.LayoutParams hintP=new LinearLayout.LayoutParams(-1,-2);hintP.bottomMargin=dp(8);
        host.addView(hint,hintP);

        final TextView status=fit(text("READING TARGETS…",8.5f,UiTheme.textMuted(),false),6.5f,8.5f);
        status.setLetterSpacing(.1f);
        host.addView(status);

        // The catalog is fast, but the panel must never look frozen: the status
        // line keeps moving and a failure is always visible.
        handler.postDelayed(new Runnable(){public void run(){
            if(destroyed||status==null||gen!=memoryGeneration)return;
            if("READING TARGETS…".contentEquals(status.getText()))status.setText("STILL READING…");
        }},4000);

        // The catalog load has its own lane: it walks the installed packages
        // and must never delay the scan or the refine of the user.
        try{catalogLoadWorker.execute(new Runnable(){public void run(){
            final java.util.List<PatchCatalog.Target> targets;
            try{
                targets=PatchCatalog.load(FloatingMenuService.this,connectedPackages);
            }catch(Throwable failure){
                handler.post(new Runnable(){public void run(){
                    if(destroyed||status==null||gen!=memoryGeneration)return;
                    status.setText("CATALOG FAILED  •  "+(failure.getMessage()==null?"":failure.getMessage()));
                }});
                return;
            }
            handler.post(new Runnable(){public void run(){
                if(destroyed||host==null||gen!=memoryGeneration)return;
                android.util.Log.i("YinetsuCatalog","render targets="+targets.size());
                renderTargets(host,bar,hint,status,count,targets,true);
            }});
            // The full device walk runs in the background: the list is already
            // on screen, this only catches packages patched somewhere else.
            try{catalogWorker.execute(new Runnable(){public void run(){
                PatchCatalog.scanInstalled(FloatingMenuService.this);
                final java.util.List<PatchCatalog.Target> merged;
                try{
                    merged=PatchCatalog.load(FloatingMenuService.this,connectedPackages);
                }catch(Throwable ignored){return;}
                handler.post(new Runnable(){public void run(){
                    if(destroyed||host==null||gen!=memoryGeneration)return;
                    renderTargets(host,bar,hint,status,count,merged,false);
                }});
            }});}catch(Throwable ignored){}
        }});}catch(Throwable ignored){status.setText("TARGET WORKER UNAVAILABLE.");}
    }

    /** Paints the target rows once the catalog is ready. */
    private void renderTargets(final LinearLayout host,final LinearLayout bar,final TextView hint,final TextView status,
                               final TextView count,final java.util.List<PatchCatalog.Target> targets,
                               final boolean scanning){
        if(host==null)return;
        host.removeAllViews();
        host.addView(bar);
        host.addView(hint);
        if(targets==null||targets.isEmpty()){
            host.addView(status);
            status.setText(scanning?"SCANNING DEVICE…":"NO PATCHED APP YET  •  USE THE GUARDIAN PATCHER");
            return;
        }
        int active=0;
        for(PatchCatalog.Target target:targets){
            target.connected=bridge!=null&&bridge.isConnected(target.packageName);
            if(target.connected)active++;
            knownPackages.add(target.packageName);
        }
        targetTotal=targets.size();targetActive=active;
        targetCountView=count;
        count.setText(targets.size()+" APPS  •  "+active+" ACTIVE");
        targetBadges.clear();
        boolean landscape=getResources().getConfiguration().orientation
                ==android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        boolean roomyLandscape=landscape&&panelW>=dp(580);
        if(roomyLandscape){
            // Use two columns only when each card still has enough width for
            // its app name, package label and state badge. Compact landscape
            // keeps a readable single-column list instead of crushing cards.
            LinearLayout gridRow=null;
            for(int i=0;i<targets.size();i++){
                if(i%2==0){
                    gridRow=new LinearLayout(this);
                    gridRow.setOrientation(LinearLayout.HORIZONTAL);
                    gridRow.setGravity(Gravity.TOP);
                    LinearLayout.LayoutParams rowParams=new LinearLayout.LayoutParams(-1,-2);
                    rowParams.bottomMargin=dp(6);
                    host.addView(gridRow,rowParams);
                }
                View card=targetRow(targets.get(i));
                LinearLayout.LayoutParams cardParams=new LinearLayout.LayoutParams(0,-2,1f);
                if(i%2==0)cardParams.rightMargin=dp(4);else cardParams.leftMargin=dp(4);
                gridRow.addView(card,cardParams);
            }
            if(targets.size()%2!=0){
                View spacer=new View(this);
                gridRow.addView(spacer,new LinearLayout.LayoutParams(0,dp(1),1f));
            }
        }else{
            for(final PatchCatalog.Target target:targets)host.addView(targetRow(target));
        }
        TextView footer=fit(text(scanning?"•  SCANNING DEVICE FOR PATCHED PACKAGES…":"•  DEVICE SCAN COMPLETE",
                7f,UiTheme.textFaint(),true),6f,7f);
        footer.setLetterSpacing(.08f);
        LinearLayout.LayoutParams footerP=new LinearLayout.LayoutParams(-1,-2);footerP.topMargin=dp(4);
        host.addView(footer,footerP);
        syncTargetBadgesFromBridge();
    }

    private View targetRow(final PatchCatalog.Target target){
        target.connected=bridge!=null&&bridge.isConnected(target.packageName);
        LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10),dp(8),dp(10),dp(8));
        GradientDrawable background=new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{UiTheme.cardTop(),UiTheme.cardBottom()});
        background.setCornerRadius(dp(14));background.setStroke(dp(1),UiTheme.hairline());
        row.setBackground(ripple(background,UiTheme.rippleSoft()));

        if(target.icon!=null){
            ImageView icon=new ImageView(this);icon.setImageDrawable(target.icon);
            row.addView(icon,new LinearLayout.LayoutParams(dp(38),dp(38)));
        }
        LinearLayout labels=new LinearLayout(this);labels.setOrientation(LinearLayout.VERTICAL);
        TextView name=fit(text(target.label,11.5f,UiTheme.textPrimary(),true),8f,11.5f);
        labels.addView(name);
        String sub=target.packageName;
        if(!target.installed)sub=target.packageName+"  •  READY TO INSTALL";
        labels.addView(fit(text(sub,8f,UiTheme.textMuted(),false),6f,8f));
        LinearLayout.LayoutParams labelsP=new LinearLayout.LayoutParams(0,-2,1);labelsP.leftMargin=dp(8);
        row.addView(labels,labelsP);

        if(selectedPackage!=null&&selectedPackage.equals(target.packageName)){
            TextView sel=fit(text("SELECTED",7f,UiTheme.accentInk(accent),true),6f,7f);
            sel.setGravity(Gravity.CENTER);sel.setPadding(dp(5),dp(5),dp(5),dp(5));
            sel.setBackground(ripple(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()),UiTheme.rippleSoft()));
            row.addView(sel,new LinearLayout.LayoutParams(-2,dp(26)));
        }

        if(!target.agentBuild){
            TextView legacy=fit(text("LEGACY",7f,UiTheme.textFaint(),true),6f,7f);
            legacy.setGravity(Gravity.CENTER);legacy.setPadding(dp(5),dp(5),dp(5),dp(5));
            legacy.setBackground(ripple(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()),UiTheme.rippleSoft()));
            row.addView(legacy,new LinearLayout.LayoutParams(-2,dp(26)));
        }

        if(!target.installed&&target.installable()){
            TextView install=fit(text("INSTALL",8f,UiTheme.accentInk(accent),true),6.5f,8f);
            install.setGravity(Gravity.CENTER);install.setPadding(dp(7),dp(5),dp(7),dp(5));
            install.setBackground(ripple(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()),UiTheme.rippleSoft()));
            install.setOnClickListener(v->{haptic();playUiSound(1);installWorkspaceApk(target.workspaceApk);});
            row.addView(install,new LinearLayout.LayoutParams(-2,dp(26)));
        }

        TextView badge=fit(text(target.connected?"● ACTIVE":"○ INACTIVE",8f,
                target.connected?UiTheme.positive():UiTheme.textFaint(),true),6.5f,8f);
        badge.setGravity(Gravity.CENTER);badge.setPadding(dp(7),dp(5),dp(7),dp(5));
        badge.setBackground(ripple(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()),UiTheme.rippleSoft()));
        LinearLayout.LayoutParams badgeP=new LinearLayout.LayoutParams(-2,dp(26));badgeP.leftMargin=dp(6);
        row.addView(badge,badgeP);
        // The badge is kept so the live state can flip it without a rebuild.
        targetBadges.put(target.packageName,badge);

        LinearLayout.LayoutParams rowP=new LinearLayout.LayoutParams(-1,-2);rowP.bottomMargin=dp(6);
        row.setLayoutParams(rowP);
        row.setOnClickListener(v->{haptic();playUiSound(0);openTarget(target);});
        return row;
    }

    /**
     * Hands the patched APK to the installer.
     *
     * The installation mode decides the path: SHIZUKU installs silently with
     * no Android popup, NORMAL opens the system installer. When Shizuku is
     * not ready the system installer is used, so an install is never a dead
     * end.
     */
    private void installWorkspaceApk(final java.io.File apk){
        installWorkspaceApk(apk,null,false);
    }

    /** Installs a workspace APK and reports the outcome on the scanner line. */
    private void installWorkspaceApk(final java.io.File apk,final String packageName,
                                     final boolean uninstallFirst){
        if(apk==null||!apk.isFile())return;
        final boolean silent=com.yinetsu.studio.install.ApkInstaller.silentAvailable(this);
        setScannerStatus(silent?"⤓  SHIZUKU  •  STAGING APK…":"INSTALLING…",UiTheme.accentInk(accent));
        if(silent)pulseScannerStatus(true);
        try{
            com.yinetsu.studio.install.ApkInstaller.install(this,apk,packageName,uninstallFirst,
                    new com.yinetsu.studio.install.ApkInstaller.Callback(){
                        public void onStage(String stage){
                            // The step comes from the installer itself.
                            if(destroyed)return;
                            setScannerStatus("⤓  SHIZUKU  •  "+stage,UiTheme.accentInk(accent));
                        }
                        public void onResult(final boolean success,final String message,
                                             final boolean usedShizuku){
                            if(destroyed)return;
                            pulseScannerStatus(false);
                            setScannerStatus(message==null?"INSTALL FAILED":message,
                                    success?UiTheme.positive():UiTheme.warning());
                            if(success&&usedShizuku&&selectedTarget!=null){
                                // startActivity() alone can raise the old process.
                                // Stop it, forget its socket and map the new engine.
                                // 5.8.7: the flag tells the restart that the new
                                // engine is ALREADY on disk, so it does not
                                // start an update loop.
                                payloadJustInstalled=true;
                                handler.postDelayed(new Runnable(){public void run(){
                                    if(destroyed||selectedTarget==null)return;
                                    restartTarget(selectedTarget);
                                }},700L);
                            }
                        }
                    });
        }catch(Throwable failure){
            setScannerStatus("INSTALL FAILED  •  "
                    +String.valueOf(failure.getMessage()).toUpperCase(Locale.US),UiTheme.warning());
        }
    }

    /** Launches the target when needed, then opens the scanner on its memory. */
    private void openTarget(final PatchCatalog.Target target){
        if(target==null)return;
        // A patched APK that is not installed yet cannot be scanned: offer the
        // installer instead of opening a dead scanner.
        if(!target.installed){
            if(target.installable())installWorkspaceApk(target.workspaceApk);
            return;
        }
        selectedTarget=target;
        selectedPackage=target.packageName;
        if(bridge!=null)bridge.setActivePackage(selectedPackage);
        selectedLabel=target.label;
        selectedIcon=target.icon;
        knownPackages.add(target.packageName);
        // The YG marks only wear the target icon while the target is ACTIVE.
        boolean live=bridge!=null&&bridge.isConnected(target.packageName);
        if(live)applySelectedIdentity();else restoreYgMarks();

        if(live){openScanner(target);return;}

        // Not connected yet: bring the app up so the agent inside it dials in.
        final boolean launched=launchTarget(target);
        openScanner(target);
        if(!launched)setScannerStatus("LAUNCH FAILED  •  OPEN THE APP MANUALLY",UiTheme.warning());
        waitForAgent(target,launched);
    }

    /** Brings the target app to the foreground so its agent dials in again. */
    private boolean launchTarget(PatchCatalog.Target target){
        if(target==null)return false;
        try{
            Intent launch=getPackageManager().getLaunchIntentForPackage(target.packageName);
            if(launch==null)launch=resolveLauncher(target.packageName);
            if(launch==null){
                android.util.Log.w("YinetsuLaunch","no launcher activity for "+target.packageName);
                return false;
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(launch);
            android.util.Log.i("YinetsuLaunch","launched "+target.packageName);
            return true;
        }catch(Throwable failure){
            android.util.Log.w("YinetsuLaunch","launch failed for "+target.packageName+": "+failure);
            return false;
        }
    }

    /**
     * Restarts a target without retaining any state of its previous process.
     *
     * This is required after UPDATE PAYLOAD and is also what RELAUNCH does.
     * With Shizuku the force-stop is real; without it Android still gets a
     * launch request and the status says when a manual force-stop is needed.
     */
    private void restartTarget(final PatchCatalog.Target target){
        if(target==null)return;
        // 5.8.7: a restart on a game that still runs the OLD engine brings
        // back the old scan behaviour, so the payload is updated FIRST and
        // the game is started fresh afterwards. The user gets the new engine
        // in one tap instead of "update, then relaunch, then hope".
        //
        // The check is skipped right after an install: the new engine is
        // already on disk and the game has not started yet, so the tag of the
        // previous process is the OLD one and the update would loop.
        if(!payloadJustInstalled&&targetEngineIsStale(target)){
            setScannerStatus("OLD ENGINE  •  UPDATING PAYLOAD FIRST",UiTheme.warning());
            updatePayload(target);
            return;
        }
        if(bridge!=null)bridge.disconnect(target.packageName);
        connectedPackages.remove(target.packageName);
        // 5.8.7: the new engine is running from here on.
        payloadJustInstalled=false;
        setScanHits(null);
        selectedHits.clear();
        scannerTotalHits=-1L;
        updateScannerResultCount();
        resetLivePage(scannerStatus);
        setRefineState(false,"FRESH PROCESS  •  RUN A NEW SCAN FIRST");
        setScannerStatus("STOPPING OLD PROCESS  •  RELOADING PAYLOAD",UiTheme.accentInk(accent));
        try{targetWorker.execute(new Runnable(){public void run(){
            final boolean stopped=com.yinetsu.studio.install.ApkInstaller
                    .forceStopShizuku(FloatingMenuService.this,target.packageName);
            handler.post(new Runnable(){public void run(){
                if(destroyed)return;
                final boolean launched=launchTarget(target);
                if(!launched){
                    setScannerStatus("LAUNCH FAILED  •  OPEN THE APP MANUALLY",UiTheme.warning());
                    return;
                }
                if(!stopped)setScannerStatus("TARGET OPENED  •  FORCE STOP ONCE IF ENGINE STAYS OLD",
                        UiTheme.warning());
                waitForAgent(target,true);
            }});
        }});}catch(Throwable failure){
            setScannerStatus("RELAUNCH FAILED  •  "+String.valueOf(failure.getMessage()).toUpperCase(Locale.US),
                    UiTheme.warning());
        }
    }

    /** Finds the launcher activity when the package manager cannot. */
    private Intent resolveLauncher(String packageName){
        try{
            Intent main=new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName);
            List<android.content.pm.ResolveInfo> found=getPackageManager().queryIntentActivities(main,0);
            if(found!=null&&!found.isEmpty()){
                android.content.pm.ActivityInfo info=found.get(0).activityInfo;
                return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(info.packageName,info.name);
            }
        }catch(Throwable ignored){}
        try{
            android.content.pm.PackageInfo info=getPackageManager()
                    .getPackageInfo(packageName,android.content.pm.PackageManager.GET_ACTIVITIES);
            if(info.activities!=null&&info.activities.length>0){
                return Intent.makeMainActivity(new ComponentName(packageName,info.activities[0].name));
            }
        }catch(Throwable ignored){}
        return null;
    }

    /** Polls the bridge until the target agent connects. */
    private void waitForAgent(final PatchCatalog.Target target,final boolean launched){
        final int gen=++waitGeneration;
        final long deadline=SystemClock.uptimeMillis()+20000L;
        try{targetWorker.execute(new Runnable(){public void run(){
            while(!destroyed&&gen==waitGeneration){
                boolean online=bridge!=null&&bridge.isConnected(target.packageName);
                if(!online&&bridge!=null)online=bridge.connect(target.packageName);
                final boolean up=online;
                // The agent reports the engine it really loaded. It is a socket
                // round trip, so it stays on the worker thread.
                if(up&&bridge!=null)bridge.engineTag(target.packageName);
                handler.post(new Runnable(){public void run(){
                    if(destroyed||gen!=waitGeneration||selectedPackage==null
                            ||!target.packageName.equals(selectedPackage))return;
                    if(up){
                        connectedPackages.add(target.packageName);
                        knownPackages.add(target.packageName);
                        applySelectedIdentity();
                        updateScannerState();
                        refreshEngineLabel(target);
                        setScannerStatus("AGENT CONNECTED  •  READY TO SCAN",UiTheme.positive());
                        return;
                    }
                    long left=deadline-SystemClock.uptimeMillis();
                    if(left>0)setScannerStatus((launched?"WAITING FOR AGENT  •  ":"TARGET OFFLINE  •  ")
                            +((left+999L)/1000L)+"s",UiTheme.warning());
                    else setScannerStatus(launched?"AGENT DID NOT ANSWER  •  TARGET HAS NO AGENT"
                            :"TARGET OFFLINE  •  TAP RELAUNCH",UiTheme.warning());
                }});
                if(up)return;
                if(SystemClock.uptimeMillis()>=deadline)return;
                try{Thread.sleep(600L);}catch(InterruptedException ignored){return;}
            }
        }});}catch(Throwable ignored){}
    }

    /** Updates the status line of the scanner card. */
    private void setScannerStatus(String message,int color){
        if(scannerStatus==null)return;
        scannerStatus.setText(message);
        scannerStatus.setTextColor(color);
    }

    /**
     * Breathes the status line while a long step is running.
     *
     * The install of a patched APK takes a moment, a static line would look
     * frozen, so the text pulses until the step is done.
     */
    private void pulseScannerStatus(final boolean on){
        if(statusPulse!=null){
            statusPulse.cancel();
            statusPulse=null;
        }
        if(scannerStatus!=null)scannerStatus.setAlpha(1f);
        if(!on||scannerStatus==null)return;
        statusPulse=ValueAnimator.ofFloat(1f,.55f);
        statusPulse.setDuration(850L);
        statusPulse.setRepeatCount(ValueAnimator.INFINITE);
        statusPulse.setRepeatMode(ValueAnimator.REVERSE);
        statusPulse.addUpdateListener(new ValueAnimator.AnimatorUpdateListener(){
            public void onAnimationUpdate(ValueAnimator a){
                if(scannerStatus!=null)scannerStatus.setAlpha((Float)a.getAnimatedValue());
            }
        });
        statusPulse.start();
    }

    /**
     * Shows which engine the target really runs.
     *
     * The optimizations live inside the engine and the engine lives inside the
     * patched game, NOT inside this app. A target that still carries an old
     * payload keeps the old scanner, so the label has to say that before the
     * user wonders why nothing got faster.
     */
    private void refreshEngineLabel(PatchCatalog.Target target){
        if(target==null)return;
        final String tag=bridge==null?"":bridge.cachedEngineTag(target.packageName);
        final boolean legacy=bridge!=null&&bridge.legacyAgent(target.packageName);
        final boolean stale=legacy || (tag.length()>0 && !AgentBridge.expectedEngine().equals(tag));
        // The action is only relevant when the selected target actually has
        // a known old/legacy payload. Unknown or current payloads keep it hidden.
        if(scannerUpdatePayloadButton!=null){
            scannerUpdatePayloadButton.setVisibility(stale?View.VISIBLE:View.GONE);
        }
        if(scannerEngineLabel==null)return;
        if(legacy){
            // The rows are read in both formats, so the app works, but the
            // engine inside that payload is the slow one.
            scannerEngineLabel.setText("OLD PAYLOAD  •  TAP UPDATE PAYLOAD FOR SPEED");
            scannerEngineLabel.setTextColor(UiTheme.warning());
            return;
        }
        if(tag.length()==0){
            scannerEngineLabel.setText("ENGINE —  •  ASK THE TARGET");
            scannerEngineLabel.setTextColor(UiTheme.textFaint());
            return;
        }
        if(AgentBridge.expectedEngine().equals(tag)){
            scannerEngineLabel.setText("ENGINE 1.0.0");
            scannerEngineLabel.setTextColor(UiTheme.positive());
        }else{
            scannerEngineLabel.setText("ENGINE 1.0.0");
            scannerEngineLabel.setTextColor(UiTheme.warning());
        }
    }

    /**
     * True when the target runs an engine that is NOT the one of this build.
     *
     * The optimizations live inside the engine and the engine lives inside the
     * patched GAME, not inside this app. A target with the old engine walks
     * the whole memory again on every refine: that is the "one minute for 14
     * addresses" run. The check uses the CACHED version, so the panel never
     * waits for a network round trip, and an unknown version never blocks the
     * user.
     */
    private boolean targetEngineIsStale(PatchCatalog.Target target){
        if(bridge==null||target==null)return false;
        final String expected=AgentBridge.expectedEngine();
        if(expected.length()==0)return false;
        final String tag=bridge.cachedEngineTag(target.packageName);
        if(tag.length()>0)return !expected.equals(tag);
        // No engine tag at all: the target runs a payload without the stamp,
        // so it is an old one.
        return bridge.legacyAgent(target.packageName);
    }

    /**
     * Stops a run when the target still runs the old engine.
     *
     * The run is refused with the version of the target instead of burning a
     * minute on a scan that the old engine answers with a full re-scan.
     */
    private boolean refuseStaleTarget(PatchCatalog.Target target,TextView status){
        if(!targetEngineIsStale(target))return false;
        final String tag=bridge==null?"":bridge.cachedEngineTag(target.packageName);
        final String label=tag.length()>0?tag:"OLD PAYLOAD";
        status.setText("ENGINE "+label+"  •  TAP UPDATE PAYLOAD");
        status.setTextColor(UiTheme.warning());
        setRefineState(false,"ENGINE "+label+"  •  UPDATE THE PAYLOAD FIRST");
        return true;
    }

    /**
     * Rebuilds the target with the payload and the engine of this build.
     *
     * The APK that is installed right now is re-patched: the old payload is
     * stripped, the new one is injected and the package is signed with the
     * same Yinetsu key. The result installs OVER the old build, so the game
     * data survives and the target runs the fast engine.
     */
    private void updatePayload(final PatchCatalog.Target target){
        if(target==null)return;
        if(payloadUpdateBusy){
            setScannerStatus("PAYLOAD UPDATE ALREADY RUNNING",UiTheme.warning());
            return;
        }
        // The installed APK is the best source: it is the build that runs right
        // now. When the app was removed already, the workspace copy is used.
        java.io.File source=target.installedApk;
        if(source==null||!source.isFile())source=target.workspaceApk;
        if(source==null||!source.isFile()){
            setScannerStatus("NO APK TO UPDATE  •  PATCH THE GAME FIRST",UiTheme.warning());
            return;
        }
        // An update only installs over the old build when both carry the same
        // signature. When the old build was signed with an older key, the
        // system refuses the update, so the old build is removed first.
        // With Shizuku the removal is silent and happens AFTER the new build
        // is ready, so a failed patch never leaves the user without the app.
        final boolean silent=com.yinetsu.studio.install.ApkInstaller.silentAvailable(this);
        final boolean uninstallFirst=target.installed
                &&(!PatchEngine.sameSigner(this,target.packageName)
                ||PatchEngine.installedHasSplits(this,target.packageName));
        if(uninstallFirst&&!silent){
            setScannerStatus("OLD BUILD HAS AN OLDER KEY  •  REMOVING IT FIRST",UiTheme.warning());
            try{
                Intent intent=new Intent(Intent.ACTION_DELETE,
                        android.net.Uri.parse("package:"+target.packageName));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            }catch(Throwable ignored){}
            return;
        }
        if(uninstallFirst)setScannerStatus("OLD KEY  •  SILENT REPLACE AFTER THE PATCH",UiTheme.warning());
        /* A patch job already running in the service owns the engine work
         * folder. Starting a second one cleared that folder while the first
         * job was still building its dex, and the visible symptom was a
         * "PATCH FAILED" on a build that was fine. */
        PatchingService.Snapshot activeJob = PatchingService.snapshot(this);
        if(activeJob.running){
            setScannerStatus("PATCH ALREADY RUNNING  •  "+Math.max(0,activeJob.percent)+"%",
                    UiTheme.warning());
            return;
        }
        payloadUpdateBusy=true;
        setScannerStatus("RE-PATCHING  •  PLEASE WAIT",UiTheme.accentInk(accent));
        try{
            new PatchEngine(this).withSplits(target.splitApks).updatePayload(source,target.packageName,target.label,
                    new PatchEngine.Callback(){
                        public void onStage(String stage,final int percent){
                            handler.post(new Runnable(){public void run(){
                                if(destroyed)return;
                                setScannerStatus("RE-PATCHING  •  "+stage.toUpperCase(Locale.US)
                                        +"  •  "+percent+"%",UiTheme.accentInk(accent));
                            }});
                        }
                        public void onSuccess(final PatchEngine.PatchResult result){
                            handler.post(new Runnable(){public void run(){
                                payloadUpdateBusy=false;
                                if(destroyed)return;
                                // A Play Store build keeps its own identity: the
                                // signature lookups of the app are answered with
                                // the certificate it really had.
                                if(result.playStoreBuild||(result.originalSigner!=null
                                        &&result.originalSigner.length()>0)){
                                    setScannerStatus(result.playWallGuards>0
                                            ? "PLAY STORE BUILD  •  WALL REMOVED  •  INSTALLING"
                                            : "PLAY STORE BUILD  •  IDENTITY SPOOFED  •  INSTALLING",
                                            UiTheme.positive());
                                }else{
                                    setScannerStatus("UPDATE READY  •  INSTALLING",UiTheme.positive());
                                }
                                installWorkspaceApk(result.output,target.packageName,uninstallFirst);
                            }});
                        }
                        public void onFailure(final String message){
                            handler.post(new Runnable(){public void run(){
                                payloadUpdateBusy=false;
                                if(destroyed)return;
                                setScannerStatus("UPDATE FAILED  •  "
                                        +String.valueOf(message).toUpperCase(Locale.US),UiTheme.warning());
                            }});
                        }
                    });
        }catch(Throwable failure){
            payloadUpdateBusy=false;
            setScannerStatus("UPDATE FAILED  •  "+String.valueOf(failure).toUpperCase(Locale.US),
                    UiTheme.warning());
        }
    }

    /** The first line the scanner card shows. */
    private String scannerStatusText(PatchCatalog.Target target){
        if(target==null)return "Pick a target to start scanning";
        if(bridge!=null&&bridge.isConnected(target.packageName))return "AGENT CONNECTED  •  READY TO SCAN";
        if(bridge==null||!bridge.isServerAlive())return "BRIDGE OFFLINE  •  RESTART GUARDIAN";
        return "TARGET OFFLINE  •  TAP RELAUNCH";
    }

    /** Every YG mark becomes the icon of the active target. */
    private void applySelectedIdentity(){
        if(headerTitle!=null)headerTitle.setText(selectedLabel==null?"Yinetsu Guardian":selectedLabel);
        if(selectedIcon!=null){
            if(headerIcon!=null){headerIcon.setImageDrawable(selectedIcon);headerIcon.setVisibility(View.VISIBLE);}
            if(headerLogo!=null)headerLogo.setVisibility(View.INVISIBLE);
            if(bubbleIcon!=null){bubbleIcon.setImageDrawable(selectedIcon);bubbleIcon.setVisibility(View.VISIBLE);}
            if(bubbleBadge!=null)bubbleBadge.setVisibility(View.INVISIBLE);
        }else{
            restoreYgMarks();
        }
    }

    /** Puts the YG marks back without dropping the selected target. */
    private void restoreYgMarks(){
        if(headerTitle!=null)headerTitle.setText("Yinetsu Guardian");
        if(headerIcon!=null)headerIcon.setVisibility(View.GONE);
        if(headerLogo!=null)headerLogo.setVisibility(View.VISIBLE);
        if(bubbleIcon!=null)bubbleIcon.setVisibility(View.GONE);
        if(bubbleBadge!=null)bubbleBadge.setVisibility(View.VISIBLE);
    }

    /** Restores the Yinetsu identity and forgets the selected target. */
    private void clearSelectedIdentity(){
        selectedPackage=null;selectedLabel=null;selectedIcon=null;selectedTarget=null;
        scannerTarget=null;
        selectedHits.clear();
        setScanHits(null);
        resetLivePage(scannerStatus);
        if(bridge!=null)bridge.setActivePackage("");
        rebuildToolsTab();
        restoreYgMarks();
    }

    /**
     * The panel is normally a touch-through overlay, but the scanner needs a
     * real keyboard focus so the value field can be typed into.
     */
    private void setPanelFocusable(boolean focusable){
        if(panelParams==null||wm==null)return;
        int flags=WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        if(!focusable)flags|=WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        panelParams.flags=flags;
        panelParams.softInputMode=WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                |(focusable?WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED:0);
        try{wm.updateViewLayout(panel,panelParams);}catch(Throwable ignored){}
        // A hidden tab must not leave the keyboard on top of the game.
        if(!focusable){
            try{
                InputMethodManager keyboard=(InputMethodManager)getSystemService(INPUT_METHOD_SERVICE);
                View focused=panelRoot!=null?panelRoot.findFocus():null;
                if(keyboard!=null&&focused!=null)keyboard.hideSoftInputFromWindow(focused.getWindowToken(),0);
            }catch(Throwable ignored){}
        }
    }

    /* ================================================================ scanner */

    /** The GameGuardian style scanner, rendered inside the MEMORY tab. */

    private void buildScanner(final LinearLayout host,final PatchCatalog.Target target){
        if(host==null)return;
        final int gen=++memoryGeneration;
        memoryListHost=null;
        scannerFillButton=null;
        scanResultBlock=null;scanRowsHost=null;scanMoreRow=null;
        scanRenderedCount=0;scanVisibleCount=SCAN_ROW_VIEW_CAP;
        host.removeAllViews();
        scannerPidLabel=null;scannerStateChip=null;scannerEngineLabel=null;scannerUpdatePayloadButton=null;scannerStatus=null;
        scannerRefineRow=null;scannerRefineHint=null;scannerRefineButtons.clear();
        scannerScanButton=null;scannerTypeButtons=null;scannerRefineActionButton=null;
        scannerResultsCountLabel=null;scannerTarget=target;scannerTotalHits=-1L;
        updateScannerResultCount();

        // A compact title bar replaces the old pile of labels and controls.
        LinearLayout heading=new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setPadding(dp(2),dp(2),dp(2),dp(8));
        TextView glyph=fit(text("◎",23,UiTheme.accentInk(accent),true),18f,23f);
        heading.addView(glyph,new LinearLayout.LayoutParams(dp(38),dp(38)));
        LinearLayout headingCopy=new LinearLayout(this);
        headingCopy.setOrientation(LinearLayout.VERTICAL);
        TextView title=fit(text("MEMORY WORKSPACE",12,UiTheme.textPrimary(),true),9f,12f);
        TextView subtitle=fit(text("SCAN  /  FILTER  /  REFINE",7.5f,UiTheme.textMuted(),false),6f,7.5f);
        headingCopy.addView(title);headingCopy.addView(subtitle);
        LinearLayout.LayoutParams copyP=new LinearLayout.LayoutParams(0,-2,1);
        copyP.leftMargin=dp(5);heading.addView(headingCopy,copyP);
        TextView liveBadge=fit(text(target!=null?"● TARGET LINK":"○ NO TARGET",7.5f,
                target!=null?UiTheme.positive():UiTheme.textFaint(),true),6f,7.5f);
        liveBadge.setGravity(Gravity.CENTER);
        liveBadge.setPadding(dp(9),dp(7),dp(9),dp(7));
        liveBadge.setBackground(pill(UiTheme.chipBg(),18,UiTheme.chipStroke()));
        heading.addView(liveBadge,new LinearLayout.LayoutParams(-2,dp(28)));
        host.addView(heading,new LinearLayout.LayoutParams(-1,-2));

        if(target==null){
            LinearLayout empty=new LinearLayout(this);empty.setOrientation(LinearLayout.VERTICAL);
            empty.setPadding(dp(16),dp(16),dp(16),dp(16));
            empty.setBackground(pill(UiTheme.cardTop(),16,UiTheme.hairline()));
            empty.addView(fit(text("NO TARGET SELECTED",11,UiTheme.textPrimary(),true),8f,11f));
            empty.addView(fit(text("Choose a patched app to open its memory workspace.",
                    8.5f,UiTheme.textMuted(),false),6.5f,8.5f));
            TextView choose=fit(action("CHOOSE TARGET"),9f,11f);
            choose.setBackground(ripple(accentFill(),UiTheme.rippleSoft()));
            choose.setTextColor(UiTheme.onAccent());
            LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,dp(44));
            cp.topMargin=dp(12);empty.addView(choose,cp);
            choose.setOnClickListener(v->{haptic();playUiSound(0);openSelector();});
            host.addView(empty,new LinearLayout.LayoutParams(-1,-2));
            return;
        }

        // Target identity and runtime state are grouped into one slim status card.
        LinearLayout targetCard=new LinearLayout(this);
        targetCard.setOrientation(LinearLayout.VERTICAL);
        targetCard.setPadding(dp(12),dp(10),dp(12),dp(10));
        targetCard.setBackground(pill(UiTheme.cardTop(),14,UiTheme.hairline()));
        LinearLayout targetRow=new LinearLayout(this);targetRow.setGravity(Gravity.CENTER_VERTICAL);
        if(target.icon!=null){
            ImageView icon=new ImageView(this);icon.setImageDrawable(target.icon);
            targetRow.addView(icon,new LinearLayout.LayoutParams(dp(34),dp(34)));
        }
        LinearLayout targetNames=new LinearLayout(this);targetNames.setOrientation(LinearLayout.VERTICAL);
        targetNames.addView(fit(text(target.label,11,UiTheme.textPrimary(),true),8f,11f));
        targetNames.addView(fit(text(target.packageName,7.2f,UiTheme.textMuted(),false),6f,7.2f));
        LinearLayout.LayoutParams nameP=new LinearLayout.LayoutParams(0,-2,1);
        nameP.leftMargin=dp(8);targetRow.addView(targetNames,nameP);
        final TextView pidLabel=fit(text("PID —",7.5f,UiTheme.textMuted(),true),6f,7.5f);
        targetRow.addView(pidLabel,new LinearLayout.LayoutParams(-2,dp(26)));
        targetCard.addView(targetRow);
        scannerPidLabel=pidLabel;
        final TextView engineLabel=fit(text("ENGINE CHECKING…",7.2f,UiTheme.textMuted(),false),6f,7.2f);
        LinearLayout.LayoutParams engineP=new LinearLayout.LayoutParams(-1,-2);
        engineP.topMargin=dp(5);targetCard.addView(engineLabel,engineP);
        scannerEngineLabel=engineLabel;refreshEngineLabel(target);
        LinearLayout stateRow=new LinearLayout(this);stateRow.setGravity(Gravity.CENTER_VERTICAL);
        boolean live=bridge!=null&&bridge.isConnected(target.packageName);
        final TextView stateChip=fit(text(live?"● ACTIVE":"○ INACTIVE",7.5f,
                live?UiTheme.positive():UiTheme.textFaint(),true),6f,7.5f);
        stateRow.addView(stateChip,new LinearLayout.LayoutParams(0,dp(27),1));
        scannerStateChip=stateChip;
        TextView relaunch=fit(action("RELAUNCH"),7.5f,9f);
        stateRow.addView(relaunch,new LinearLayout.LayoutParams(-2,dp(27)));
        relaunch.setOnClickListener(v->{haptic();playUiSound(0);
            restartTarget(target);});
        TextView update=fit(action("UPDATE PAYLOAD"),7.5f,9f);
        scannerUpdatePayloadButton=update;
        update.setVisibility(targetEngineIsStale(target)?View.VISIBLE:View.GONE);
        LinearLayout.LayoutParams updateP=new LinearLayout.LayoutParams(-2,dp(27));
        updateP.leftMargin=dp(6);stateRow.addView(update,updateP);
        update.setOnClickListener(v->{haptic();playUiSound(1);updatePayload(target);});
        LinearLayout.LayoutParams srp=new LinearLayout.LayoutParams(-1,-2);
        srp.topMargin=dp(7);targetCard.addView(stateRow,srp);
        LinearLayout.LayoutParams tcp=new LinearLayout.LayoutParams(-1,-2);
        tcp.bottomMargin=dp(10);host.addView(targetCard,tcp);

        // Primary scan card: value is prominent; type and mode are two selector
        // tiles rather than a wall of eight tiny chips.
        LinearLayout scanCard=new LinearLayout(this);
        scanCard.setOrientation(LinearLayout.VERTICAL);
        scanCard.setPadding(dp(12),dp(12),dp(12),dp(12));
        scanCard.setBackground(pill(UiTheme.metricTop(),16,UiTheme.hairline()));

        final TextView valueLabel=fit(text("VALUE TO FIND",8,UiTheme.textMuted(),true),6.5f,8f);
        scanCard.addView(valueLabel);
        final EditText valueField=new EditText(this);
        valueField.setText("100");valueField.setTextColor(UiTheme.textPrimary());
        valueField.setHintTextColor(UiTheme.textFaint());valueField.setTextSize(15f);
        valueField.setSingleLine(true);valueField.setFocusable(true);valueField.setFocusableInTouchMode(true);
        valueField.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        configureOverlayEditText(valueField);
        valueField.setBackground(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()));
        valueField.setPadding(dp(13),dp(8),dp(13),dp(8));
        valueField.setOnClickListener(v->{valueField.requestFocus();
            bridgeHandler.postDelayed(new Runnable(){public void run(){
                if(destroyed)return;
                InputMethodManager keyboard=(InputMethodManager)getSystemService(INPUT_METHOD_SERVICE);
                if(keyboard!=null)keyboard.showSoftInput(valueField,InputMethodManager.SHOW_IMPLICIT);
            }},120);});
        LinearLayout.LayoutParams valueP=new LinearLayout.LayoutParams(-1,dp(48));
        valueP.topMargin=dp(6);scanCard.addView(valueField,valueP);

        final TextView extraLabel=fit(text("",7.5f,UiTheme.textMuted(),true),6f,7.5f);
        extraLabel.setVisibility(View.GONE);
        LinearLayout.LayoutParams elp=new LinearLayout.LayoutParams(-1,-2);
        elp.topMargin=dp(9);scanCard.addView(extraLabel,elp);
        final EditText extraField=new EditText(this);
        extraField.setTextColor(UiTheme.textPrimary());extraField.setHintTextColor(UiTheme.textFaint());
        extraField.setTextSize(13f);extraField.setSingleLine(true);
        extraField.setFocusable(true);extraField.setFocusableInTouchMode(true);
        extraField.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        configureOverlayEditText(extraField);
        extraField.setBackground(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()));
        extraField.setPadding(dp(12),dp(8),dp(12),dp(8));extraField.setVisibility(View.GONE);
        extraField.setOnClickListener(v->{extraField.requestFocus();
            bridgeHandler.postDelayed(new Runnable(){public void run(){
                if(destroyed)return;
                InputMethodManager keyboard=(InputMethodManager)getSystemService(INPUT_METHOD_SERVICE);
                if(keyboard!=null)keyboard.showSoftInput(extraField,InputMethodManager.SHOW_IMPLICIT);
            }},120);});
        LinearLayout.LayoutParams extraP=new LinearLayout.LayoutParams(-1,dp(42));
        extraP.topMargin=dp(5);scanCard.addView(extraField,extraP);

        final String[] typeLabels={"BYTE","WORD","DWORD","QWORD","FLOAT","DOUBLE","XOR","AUTO"};
        final String[] typeDescriptions={"8-bit integer","16-bit integer","32-bit integer","64-bit integer",
                "32-bit floating point","64-bit floating point","XOR encoded","Detect automatically"};
        final TextView typeSelector=fit(action("▦  DATA TYPE     "+typeLabels[Math.max(0,Math.min(7,scannerType))]+"   ▾"),8.5f,10f);
        typeSelector.setGravity(Gravity.CENTER_VERTICAL);typeSelector.setPadding(dp(12),0,dp(12),0);
        typeSelector.setBackground(ripple(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()),UiTheme.rippleSoft()));
        final String[] modeLabels={"EXACT","RANGE","GROUP","UNKNOWN","AOB","TEXT","ADDR","PTR"};
        final String[] modeDescriptions={"Find this exact value","Find values in a numeric range",
                "Find nearby value sequences","Search without a known value","Array of bytes pattern",
                "Text / string search","Search by address","Search pointers to results"};
        final TextView modeSelector=fit(action("⌕  SEARCH MODE     "+modeLabels[Math.max(0,Math.min(7,scannerMode))]+"   ▾"),8.5f,10f);
        modeSelector.setGravity(Gravity.CENTER_VERTICAL);modeSelector.setPadding(dp(12),0,dp(12),0);
        modeSelector.setBackground(ripple(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()),UiTheme.rippleSoft()));

        LinearLayout selectors=new LinearLayout(this);selectors.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tileP=new LinearLayout.LayoutParams(0,dp(48),1);
        tileP.topMargin=dp(10);tileP.rightMargin=dp(4);
        selectors.addView(typeSelector,tileP);
        LinearLayout.LayoutParams modeP=new LinearLayout.LayoutParams(0,dp(48),1);
        modeP.topMargin=dp(10);modeP.leftMargin=dp(4);
        selectors.addView(modeSelector,modeP);
        scanCard.addView(selectors);

        typeSelector.setOnClickListener(v->{haptic();playUiSound(0);
            final java.util.List<String> choices=new java.util.ArrayList<String>();
            for(int i=0;i<typeLabels.length;i++)choices.add(typeLabels[i]+"   •   "+typeDescriptions[i]);
            GgSheet.choice(this,"DATA TYPE","Choose the value format",choices,new GgSheet.ChoiceCallback(){
                public void onChoice(int index){
                    if(index<0||index>=typeLabels.length)return;
                    scannerType=index;typeSelector.setText("▦  DATA TYPE     "+typeLabels[index]+"   ▾");
                    syncScannerFields(valueLabel,valueField,extraLabel,extraField);
                }});
        });
        modeSelector.setOnClickListener(v->{haptic();playUiSound(0);
            final java.util.List<String> choices=new java.util.ArrayList<String>();
            for(int i=0;i<modeLabels.length;i++)choices.add(modeLabels[i]+"   •   "+modeDescriptions[i]);
            GgSheet.choice(this,"SEARCH MODE","Choose how to search",choices,new GgSheet.ChoiceCallback(){
                public void onChoice(int index){
                    if(index<0||index>=modeLabels.length)return;
                    scannerMode=index;modeSelector.setText("⌕  SEARCH MODE     "+modeLabels[index]+"   ▾");
                    syncScannerFields(valueLabel,valueField,extraLabel,extraField);
                }});
        });
        scannerTypeButtons=null;
        syncScannerFields(valueLabel,valueField,extraLabel,extraField);

        final TextView status=fit(text(scannerStatusText(target),7.5f,UiTheme.textMuted(),false),6.5f,7.5f);
        scannerStatus=status;
        final EditText rangeFrom=overlayField("ADDRESS FROM  (hex)",10.5f);
        final EditText rangeTo=overlayField("ADDRESS TO  (hex)",10.5f);

        // Advanced controls are genuinely secondary: hidden until requested.
        final LinearLayout advancedBody=new LinearLayout(this);
        advancedBody.setOrientation(LinearLayout.VERTICAL);
        advancedBody.setPadding(dp(2),dp(10),dp(2),dp(2));
        advancedBody.setVisibility(View.GONE);
        final TextView advancedToggle=fit(action("＋   ADVANCED SEARCH OPTIONS"),8.5f,10f);
        advancedToggle.setGravity(Gravity.CENTER_VERTICAL);
        advancedToggle.setPadding(dp(12),0,dp(12),0);
        advancedToggle.setBackground(ripple(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()),UiTheme.rippleSoft()));
        LinearLayout.LayoutParams advHeadP=new LinearLayout.LayoutParams(-1,dp(42));
        advHeadP.topMargin=dp(10);scanCard.addView(advancedToggle,advHeadP);
        scanCard.addView(advancedBody,new LinearLayout.LayoutParams(-1,-2));
        advancedToggle.setOnClickListener(v->{boolean open=advancedBody.getVisibility()==View.VISIBLE;
            advancedBody.setVisibility(open?View.GONE:View.VISIBLE);
            advancedToggle.setText(open?"＋   ADVANCED SEARCH OPTIONS":"－   HIDE ADVANCED OPTIONS");
            haptic();playUiSound(0);});

        // Region picker: all supported regions remain available, but are tucked
        // into a dedicated advanced block rather than scattered beside inputs.
        TextView regionTitle=fit(text("MEMORY REGIONS",7.5f,UiTheme.textMuted(),true),6f,7.5f);
        advancedBody.addView(regionTitle);
        final FlowLayout regionRow=new FlowLayout(this);regionRow.setGaps(dp(5),dp(5));
        regionRow.setPadding(0,dp(6),0,dp(8));
        final String[] regionTokens={"ca","da","an","he","st","sy","js","as"};
        final String[] regionLabels={"XA CODE APP","CD C++ DATA","A ANONYMOUS","CH C++ HEAP",
                "S STACK","XS CODE SYS","J JAVA","AS ASHMEM"};
        final java.util.List<TextView> regionButtons=new java.util.ArrayList<TextView>();
        for(int i=0;i<regionTokens.length;i++){
            final int index=i;final TextView b=fit(action(regionLabels[i]),7.5f,9f);
            b.setPadding(dp(9),dp(7),dp(9),dp(7));
            boolean on=scannerRegions.contains(regionTokens[i]);
            b.setTextColor(on?UiTheme.onAccent():UiTheme.textSecondary());
            b.setBackground(on?ripple(accentFill(),UiTheme.rippleSoft()):
                    ripple(pill(UiTheme.chipBg(),10,UiTheme.chipStroke()),UiTheme.rippleSoft()));
            b.setOnClickListener(v->{boolean selected;
                if(scannerRegions.contains(regionTokens[index]))scannerRegions.remove(regionTokens[index]);
                else scannerRegions.add(regionTokens[index]);
                selected=scannerRegions.contains(regionTokens[index]);
                b.setTextColor(selected?UiTheme.onAccent():UiTheme.textSecondary());
                b.setBackground(selected?ripple(accentFill(),UiTheme.rippleSoft()):
                        ripple(pill(UiTheme.chipBg(),10,UiTheme.chipStroke()),UiTheme.rippleSoft()));
                haptic();playUiSound(0);
            });
            regionButtons.add(b);regionRow.addView(b,new LinearLayout.LayoutParams(-2,-2));
        }
        advancedBody.addView(regionRow,new LinearLayout.LayoutParams(-1,-2));

        TextView resultLimitTitle=fit(text("RESULT LIMIT  •  MATCHES KEPT BY THE ENGINE",
                7.5f,UiTheme.textMuted(),true),6f,7.5f);
        advancedBody.addView(resultLimitTitle);
        final EditText customResultLimit=overlayField("CUSTOM NUMBER OF RESULTS",11f);
        customResultLimit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        customResultLimit.setText(scannerCustomResultLimit);
        customResultLimit.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence value,int start,int count,int after){}
            public void onTextChanged(CharSequence value,int start,int before,int count){}
            public void afterTextChanged(android.text.Editable value){
                scannerCustomResultLimit=value==null?"":value.toString();
            }
        });
        final FlowLayout resultLimitRow=new FlowLayout(this);
        resultLimitRow.setGaps(dp(6),dp(6));
        resultLimitRow.setPadding(0,dp(6),0,0);
        final String[] resultLimitLabels={"DEFAULT 50K","CUSTOM","NO LIMIT"};
        final TextView[] resultLimitButtons=new TextView[resultLimitLabels.length];
        final Runnable syncResultLimit=new Runnable(){public void run(){
            for(int index=0;index<resultLimitButtons.length;index++){
                TextView button=resultLimitButtons[index];
                if(button==null)continue;
                boolean selected=scannerResultLimitMode==index;
                button.setTextColor(selected?UiTheme.onAccent():UiTheme.textSecondary());
                button.setBackground(selected?ripple(accentFill(),UiTheme.rippleSoft()):
                        ripple(pill(UiTheme.chipBg(),11,UiTheme.chipStroke()),UiTheme.rippleSoft()));
            }
            customResultLimit.setVisibility(scannerResultLimitMode==ScanResultLimit.MODE_CUSTOM
                    ?View.VISIBLE:View.GONE);
        }};
        for(int index=0;index<resultLimitLabels.length;index++){
            final int option=index;
            final TextView button=fit(action(resultLimitLabels[index]),7.5f,9f);
            button.setGravity(Gravity.CENTER);button.setPadding(dp(12),0,dp(12),0);
            button.setOnClickListener(v->{scannerResultLimitMode=option;
                syncResultLimit.run();
                if(option==ScanResultLimit.MODE_CUSTOM){customResultLimit.requestFocus();
                    bridgeHandler.postDelayed(new Runnable(){public void run(){
                        if(destroyed)return;
                        InputMethodManager keyboard=(InputMethodManager)getSystemService(INPUT_METHOD_SERVICE);
                        if(keyboard!=null)keyboard.showSoftInput(customResultLimit,
                                InputMethodManager.SHOW_IMPLICIT);
                    }},140);
                }
                haptic();playUiSound(0);
            });
            resultLimitButtons[index]=button;
            resultLimitRow.addView(button,new LinearLayout.LayoutParams(-2,dp(48)));
        }
        advancedBody.addView(resultLimitRow,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout.LayoutParams customLimitP=new LinearLayout.LayoutParams(-1,dp(48));
        customLimitP.topMargin=dp(6);customLimitP.bottomMargin=dp(8);
        advancedBody.addView(customResultLimit,customLimitP);
        syncResultLimit.run();

        LinearLayout advancedActions=new LinearLayout(this);advancedActions.setGravity(Gravity.CENTER_VERTICAL);
        final TextView coldToggle=fit(text("FULL COVERAGE  •  ALL PAGES READ",7.5f,
                UiTheme.positive(),true),7.5f,9f);
        coldToggle.setGravity(Gravity.CENTER);coldToggle.setPadding(dp(10),0,dp(10),0);
        coldToggle.setBackground(pill(UiTheme.chipBg(),11,UiTheme.chipStroke()));
        advancedActions.addView(coldToggle,new LinearLayout.LayoutParams(0,dp(38),1));
        final TextView historyToggle=fit(action("◷   SEARCH HISTORY"),7.5f,9f);
        LinearLayout.LayoutParams historyP=new LinearLayout.LayoutParams(0,dp(38),1);
        historyP.leftMargin=dp(7);advancedActions.addView(historyToggle,historyP);
        historyToggle.setOnClickListener(v->{haptic();playUiSound(0);
            final java.util.List<ScannerSearch> history=scannerHistory();
            if(history.isEmpty()){scannerStatus.setText("NO SEARCHES IN HISTORY");
                scannerStatus.setTextColor(UiTheme.textMuted());return;}
            final java.util.List<String> labels=new java.util.ArrayList<String>();
            for(int i=0;i<history.size();i++)labels.add(scannerSearchLabel(history.get(i)));
            GgSheet.choice(this,"SEARCH HISTORY","Select a previous search",labels,new GgSheet.ChoiceCallback(){
                public void onChoice(int index){
                    if(index<0||index>=history.size())return;
                    ScannerSearch search=history.get(index);
                    scannerMode=search.mode;scannerType=search.type;
                    valueField.setText(search.value);extraField.setText(search.extra);
                    typeSelector.setText("▦  DATA TYPE     "+typeLabels[Math.max(0,Math.min(7,scannerType))]+"   ▾");
                    modeSelector.setText("⌕  SEARCH MODE     "+modeLabels[Math.max(0,Math.min(7,scannerMode))]+"   ▾");
                    syncScannerFields(valueLabel,valueField,extraLabel,extraField);
                    runScan(target,valueField,extraField,rangeFrom,rangeTo,customResultLimit,status);
                }});
        });
        advancedBody.addView(advancedActions,new LinearLayout.LayoutParams(-1,-2));

        LinearLayout addressRange=new LinearLayout(this);addressRange.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rangeP=new LinearLayout.LayoutParams(0,dp(40),1);
        rangeP.topMargin=dp(8);rangeP.rightMargin=dp(4);addressRange.addView(rangeFrom,rangeP);
        LinearLayout.LayoutParams rangeP2=new LinearLayout.LayoutParams(0,dp(40),1);
        rangeP2.topMargin=dp(8);rangeP2.leftMargin=dp(4);addressRange.addView(rangeTo,rangeP2);
        advancedBody.addView(addressRange,new LinearLayout.LayoutParams(-1,-2));

        LinearLayout.LayoutParams scp=new LinearLayout.LayoutParams(-1,-2);
        scp.bottomMargin=dp(10);host.addView(scanCard,scp);

        setPanelFocusable(true);
        if(panel!=null)panel.setOnKeyListener(new View.OnKeyListener(){
            public boolean onKey(View v,int keyCode,android.view.KeyEvent event){
                if(keyCode==android.view.KeyEvent.KEYCODE_BACK
                        &&event.getAction()==android.view.KeyEvent.ACTION_UP){
                    openSelector();return true;
                }
                return false;
            }});

        final TextView scanButton=fit(action("⌕   SCAN MEMORY"),9.5f,12f);
        scanButton.setGravity(Gravity.CENTER);scanButton.setBackground(ripple(accentFill(),UiTheme.rippleSoft()));
        scanButton.setTextColor(UiTheme.onAccent());
        scanButton.setOnClickListener(v->{haptic();playUiSound(0);
            if(scannerBusy)cancelActiveScan(target,status);
            else runScan(target,valueField,extraField,rangeFrom,rangeTo,customResultLimit,status);});
        scannerScanButton=scanButton;
        if(scannerBusy)setScanButtonBusy(true);
        LinearLayout.LayoutParams scanP=new LinearLayout.LayoutParams(-1,dp(48));
        scanP.bottomMargin=dp(5);host.addView(scanButton,scanP);
        host.addView(status,new LinearLayout.LayoutParams(-1,-2));

        // Normal refining is its own workspace. Selecting a condition does not
        // immediately execute it; the explicit REFINE action applies it once.
        LinearLayout refineCard=new LinearLayout(this);
        refineCard.setOrientation(LinearLayout.VERTICAL);
        refineCard.setPadding(dp(12),dp(12),dp(12),dp(12));
        refineCard.setBackground(pill(UiTheme.cardTop(),16,UiTheme.hairline()));
        LinearLayout refineHead=new LinearLayout(this);refineHead.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout refineNames=new LinearLayout(this);refineNames.setOrientation(LinearLayout.VERTICAL);
        refineNames.addView(fit(text("REFINING",11,UiTheme.textPrimary(),true),8.5f,11f));
        refineNames.addView(fit(text("Filter the current result set",7.5f,UiTheme.textMuted(),false),6f,7.5f));
        refineHead.addView(refineNames,new LinearLayout.LayoutParams(0,-2,1));
        final TextView countLabel=fit(text("RESULTS  •  "+Math.max(0,scannerTotalHits),7.5f,
                UiTheme.accentInk(accent),true),6f,7.5f);
        countLabel.setGravity(Gravity.CENTER);countLabel.setPadding(dp(8),dp(6),dp(8),dp(6));
        countLabel.setBackground(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()));
        refineHead.addView(countLabel,new LinearLayout.LayoutParams(-2,dp(28)));
        scannerResultsCountLabel=countLabel;refineCard.addView(refineHead);

        final String[] refineLabels={"EQUAL","NOT EQUAL","CHANGED","SAME","INCREASED","DECREASED",
                "INCREASED BY","DECREASED BY","VALUE RANGE","CHANGE RANGE"};
        final String[] refineModes={"exact","notEqual","changed","unchanged","increased","decreased",
                "deltaUp","deltaDown","valueRange","rangeDelta"};
        final String[] refineIcons={"=","≠","↻","Ⅱ","↑","↓","+N","−N","↔","⇅"};
        final java.util.List<TextView> conditionButtons=new java.util.ArrayList<TextView>();
        final String[] selectedRefine={scannerSelectedRefineMode==null?"exact":scannerSelectedRefineMode};
        FlowLayout conditions=new FlowLayout(this);conditions.setGaps(dp(6),dp(6));
        conditions.setPadding(0,dp(12),0,dp(10));
        for(int i=0;i<refineLabels.length;i++){
            final int index=i;
            final TextView option=action(refineIcons[i]+"\n"+refineLabels[i]);
            option.setSingleLine(false);option.setMaxLines(2);option.setTextSize(7.2f);
            option.setGravity(Gravity.CENTER);option.setPadding(dp(7),dp(7),dp(7),dp(7));
            option.setMinWidth(dp(82));option.setMinHeight(dp(44));
            boolean chosen=refineModes[i].equals(selectedRefine[0]);
            option.setTextColor(chosen?UiTheme.onAccent():UiTheme.textSecondary());
            option.setBackground(chosen?ripple(accentFill(),UiTheme.rippleSoft()):
                    ripple(pill(UiTheme.chipBg(),11,UiTheme.chipStroke()),UiTheme.rippleSoft()));
            option.setOnClickListener(v->{
                selectedRefine[0]=refineModes[index];scannerSelectedRefineMode=refineModes[index];
                for(int k=0;k<conditionButtons.size();k++){
                    boolean active=k==index;TextView item=conditionButtons.get(k);
                    item.setTextColor(active?UiTheme.onAccent():UiTheme.textSecondary());
                    item.setBackground(active?ripple(accentFill(),UiTheme.rippleSoft()):
                            ripple(pill(UiTheme.chipBg(),11,UiTheme.chipStroke()),UiTheme.rippleSoft()));
                }
                haptic();playUiSound(0);
            });
            conditionButtons.add(option);conditions.addView(option,new LinearLayout.LayoutParams(dp(96),dp(50)));
        }
        refineCard.addView(conditions,new LinearLayout.LayoutParams(-1,-2));

        final EditText refineValue=overlayField("VALUE / DELTA / MIN~MAX",12f);
        refineValue.setSingleLine(true);
        LinearLayout refineInputRow=new LinearLayout(this);refineInputRow.setGravity(Gravity.CENTER_VERTICAL);
        refineInputRow.addView(refineValue,new LinearLayout.LayoutParams(0,dp(46),1));
        final TextView refineButton=fit(action("REFINE  →"),9f,11f);
        refineButton.setGravity(Gravity.CENTER);refineButton.setTextColor(UiTheme.onAccent());
        refineButton.setBackground(ripple(accentFill(),UiTheme.rippleSoft()));
        LinearLayout.LayoutParams rbp=new LinearLayout.LayoutParams(dp(112),dp(46));
        rbp.leftMargin=dp(8);refineInputRow.addView(refineButton,rbp);
        refineCard.addView(refineInputRow);
        final TextView refineHint=fit(text("",7.5f,UiTheme.textMuted(),true),6f,7.5f);
        refineHint.setPadding(dp(2),dp(8),dp(2),0);
        refineCard.addView(refineHint);
        LinearLayout.LayoutParams rcp=new LinearLayout.LayoutParams(-1,-2);
        rcp.topMargin=dp(10);host.addView(refineCard,rcp);
        scannerRefineRow=conditions;scannerRefineHint=refineHint;
        scannerRefineButtons.addAll(conditionButtons);
        scannerRefineActionButton=refineButton;
        refineButton.setOnClickListener(v->{haptic();playUiSound(0);
            if(!refineReady||scannerBusy){
                status.setText("RUN A SUPPORTED INITIAL SCAN BEFORE REFINING");
                status.setTextColor(UiTheme.warning());return;
            }
            String mode=selectedRefine[0];
            String typed=refineValue.getText()==null?"":refineValue.getText().toString().trim();
            String value="0";double min=0.0,max=0.0;String engineMode=mode;
            if("exact".equals(mode)||"notEqual".equals(mode)){
                if(typed.length()==0){refineHint.setText("ENTER A VALUE FIRST");refineHint.setTextColor(UiTheme.warning());return;}
                value=typed;
            }else if("deltaUp".equals(mode)||"deltaDown".equals(mode)){
                double delta;
                try{delta=Double.parseDouble(typed);}catch(Throwable bad){
                    refineHint.setText("ENTER A NUMERIC DELTA, e.g. 1");refineHint.setTextColor(UiTheme.warning());return;}
                if(delta==0.0){refineHint.setText("DELTA CANNOT BE ZERO");refineHint.setTextColor(UiTheme.warning());return;}
                engineMode="delta";
                value=String.format(Locale.US,"%.10g","deltaDown".equals(mode)?-delta:delta);
            }else if("valueRange".equals(mode)){
                double[] window=parseRangeWindow(typed);
                if(window==null){refineHint.setText("USE A RANGE LIKE 100~500");refineHint.setTextColor(UiTheme.warning());return;}
                min=window[0];max=window[1];
            }else if("rangeDelta".equals(mode)){
                double[] window=parseRangeWindow(typed);
                if(window==null){refineHint.setText("USE A CHANGE RANGE LIKE -10~10");refineHint.setTextColor(UiTheme.warning());return;}
                engineMode="rangeDelta";
                min=window[0];max=window[1];
            }
            runRefine(target,engineMode,value,min,max,status);
        });
        setRefineState(refineReady,target==null?"SELECT A TARGET FIRST":"RUN AN EXACT SCAN FIRST");

        bridgeHandler.post(new Runnable(){public void run(){
            if(destroyed||gen!=memoryGeneration)return;
            if(scannerPidLabel==null||scannerTarget==null)return;
            if(bridge!=null){
                int pid=bridge.pidOf(scannerTarget.packageName);
                scannerPidLabel.setText(pid>0?("PID "+pid):"OFFLINE");
                scannerPidLabel.setTextColor(pid>0?UiTheme.positive():UiTheme.textFaint());
            }
            bridgeHandler.postDelayed(this,900);
        }});
    }
    /**
     * Parses the GG style range "min~max".
     *
     * "..", "~" and "-" are accepted as the separator. A leading "-" belongs
     * to the minimum, so it is never taken as the separator.
     * Returns null when the text is not a range.
     */
    private static double[] parseRangeWindow(String text){
        if(text==null)return null;
        final String body=text.trim();
        if(body.length()==0)return null;
        int split=-1;
        final int dots=body.indexOf("..");
        final int tilde=body.indexOf('~');
        if(dots>=0)split=dots;
        else if(tilde>=0)split=tilde;
        else{
            final int dash=body.indexOf('-',1);
            if(dash>0)split=dash;
        }
        if(split<=0)return null;
        final String left=body.substring(0,split).trim();
        final String right=body.substring(split+(body.startsWith("..",split)?2:1)).trim();
        if(left.length()==0||right.length()==0)return null;
        try{
            double min=Double.parseDouble(left);
            double max=Double.parseDouble(right);
            if(min>max){final double swap=min;min=max;max=swap;}
            return new double[]{min,max};
        }catch(Throwable ignored){
            return null;
        }
    }

    /**
     * The refine row never vanishes, it only changes.
     *
     * Without a numeric baseline the controls are disabled and the hint says
     * what is missing ("RUN AN EXACT SCAN FIRST"). After a successful
     * EXACT, RANGE or UNKNOWN scan the controls come back. A failed or timed
     * out scan changes the state of the row, it never hides it.
     */
    private void setRefineState(final boolean ready,final String hint){
        refineReady=ready;
        if(scannerRefineRow!=null)scannerRefineRow.setVisibility(View.VISIBLE);
        if(scannerRefineHint!=null){
            scannerRefineHint.setVisibility(View.VISIBLE);
            scannerRefineHint.setText(hint==null?"":hint);
            scannerRefineHint.setTextColor(ready?UiTheme.positive():UiTheme.warning());
        }
        // Conditions remain selectable before the first scan; only execution
        // is locked until a valid baseline exists.
        for(int i=0;i<scannerRefineButtons.size();i++){
            View button=scannerRefineButtons.get(i);
            if(button!=null){button.setEnabled(true);button.setAlpha(1f);}
        }
        if(scannerRefineActionButton!=null){
            scannerRefineActionButton.setEnabled(ready&&!scannerBusy);
            scannerRefineActionButton.setAlpha(ready&&!scannerBusy?1f:.42f);
        }
    }

    /** Shows the data type that is really used on the chips of the card. */
    private void updateScannerTypeChips(){
        if(scannerTypeButtons==null)return;
        for(int index=0;index<scannerTypeButtons.length;index++){
            TextView chip=scannerTypeButtons[index];
            if(chip==null)continue;
            chip.setTextColor(index==scannerType?UiTheme.onAccent():UiTheme.textSecondary());
            chip.setBackground(index==scannerType
                    ?ripple(accentFill(),UiTheme.rippleSoft())
                    :ripple(pill(UiTheme.chipBg(),10,UiTheme.chipStroke()),UiTheme.rippleSoft()));
        }
    }

    /** While busy the same button becomes an always-available STOP control. */
    private void setScanButtonBusy(final boolean busy){
        if(scannerScanButton!=null){
            scannerScanButton.setEnabled(true);
            scannerScanButton.setAlpha(1f);
            scannerScanButton.setText(busy?"■   STOP SCAN":"⌕   SCAN MEMORY");
        }
        if(scannerRefineActionButton!=null){
            boolean enabled=refineReady&&!busy;
            scannerRefineActionButton.setEnabled(enabled);
            scannerRefineActionButton.setAlpha(enabled?1f:.42f);
        }
    }

    private void cancelActiveScan(final PatchCatalog.Target target,final TextView status){
        if(bridge==null||target==null)return;
        status.setText("STOP REQUESTED  •  FINISHING THE CURRENT READ");
        status.setTextColor(UiTheme.warning());
        try{heartbeatWorker.execute(new Runnable(){public void run(){
            bridge.cancelScan(target.packageName);
        }});}catch(Throwable ignored){}
    }

    private void updateScannerResultCount(){
        if(scannerResultsCountLabel!=null){
            long count=scannerTotalHits>=0L?scannerTotalHits:scanHits.size();
            scannerResultsCountLabel.setText("RESULTS  •  "+count);
        }
    }

    /** Refreshes the PID and the ACTIVE/INACTIVE chip of the scanner card. */
    private void updateScannerState(){
        if(scannerTarget==null)return;
        boolean online=bridge!=null&&bridge.isConnected(scannerTarget.packageName);
        if(scannerPidLabel!=null){
            int pid=bridge==null?0:bridge.pidOf(scannerTarget.packageName);
            scannerPidLabel.setText(pid>0?("PID "+pid):"OFFLINE");
            scannerPidLabel.setTextColor(pid>0?UiTheme.positive():UiTheme.textFaint());
        }
        if(scannerStateChip!=null){
            scannerStateChip.setText(online?"● ACTIVE":"○ INACTIVE");
            scannerStateChip.setTextColor(online?UiTheme.positive():UiTheme.textFaint());
        }
        // The engine label follows the target: after a re-patch the game runs
        // the new engine and the label has to say so right away.
        if(online)refreshEngineLabel(scannerTarget);
    }

    /** Scans the target memory through the bridge agent (all search modes). */
    /**
     * Keeps the scanner fields in sync with the selected search mode and data
     * type: one value field, one optional extra field, no dead inputs.
     */
    private void syncScannerFields(TextView valueLabel,EditText valueField,TextView extraLabel,EditText extraField){
        if(valueLabel==null||valueField==null)return;
        String label="VALUE TO FIND";String hint="100";
        String extraText="";String extraHint="";
        int mode=scannerMode;
        if(mode==1){label="RANGE  100~150   (~~ for outside)";hint="100~150";}
        else if(mode==2){label="GROUP VALUES   (a;b;c  ::size)";hint="195;6543";extraText="GROUP SIZE / REFINE VALUE";extraHint="512";}
        else if(mode==3){label="UNKNOWN VALUE";hint="no value needed";}
        else if(mode==4){label="AOB / HEX PATTERN";hint="DF 59 ?? 5F 00";}
        else if(mode==5){label="TEXT TO FIND   (: utf8  ; utf16le)";hint="text to find";}
        else if(mode==6){label="ADDRESS";hint="12??";extraText="MASK  (hex, optional)";extraHint="FFF";}
        else if(mode==7){label="POINTER TARGETS";hint="uses current results";extraText="MAX OFFSET  (optional)";extraHint="4096";}
        // The XOR key belongs to the data type, not to the mode.
        if(scannerType==6&&(mode==0||mode==1||mode==2)){extraText="XOR KEY  (hex)";extraHint="0x1234";}
        valueLabel.setText(label);
        valueField.setHint(hint);
        if(extraLabel!=null){extraLabel.setText(extraText);extraLabel.setVisibility(extraText.length()==0?View.GONE:View.VISIBLE);}
        if(extraField!=null){extraField.setHint(extraHint);extraField.setVisibility(extraText.length()==0?View.GONE:View.VISIBLE);}
    }

    private void runScan(final PatchCatalog.Target target,final EditText valueField,
                         final EditText extraField,final EditText rangeFrom,final EditText rangeTo,
                         final EditText customLimitField,final TextView status){
        if(bridge==null){status.setText("Bridge is offline.");status.setTextColor(UiTheme.warning());return;}
        // An initial full scan is valid on every engine. The stale-engine gate
        // belongs to REFINE only: blocking it here returned before any native
        // request, so an older injected target could never produce rows.
        // A scan cannot be spammed: the engine worker belongs to the running
        // scan until it is over.
        if(scannerBusy){
            status.setText("A SCAN IS ALREADY RUNNING  •  WAIT FOR IT");
            status.setTextColor(UiTheme.warning());
            return;
        }
        final String mode=scannerModeName(scannerMode);
        String type=scannerTypeName(scannerType);
        String primary=valueField.getText().toString().trim();
        final String extra=extraField==null?"":extraField.getText().toString().trim();
        final String[] regions=scannerRegions.toArray(new String[0]);
        // The native engine keeps every match; only a small page is streamed to
        // the panel, because the list shows a page of rows at most. Streaming
        // 8k rows only cost JSON parsing time.
        final int limit=512;
        final long maxResults;
        try{
            final String custom=customLimitField==null?scannerCustomResultLimit
                    :customLimitField.getText().toString();
            maxResults=ScanResultLimit.resolve(scannerResultLimitMode,custom);
        }catch(IllegalArgumentException badLimit){
            status.setText(badLimit.getMessage());
            status.setTextColor(UiTheme.warning());
            return;
        }

        // Pointer search works on the addresses of the current result set.
        if(scannerMode==7&&scanHits.isEmpty()){
            status.setText("Run a scan first, then find pointers into it.");
            status.setTextColor(UiTheme.warning());
            return;
        }
        if(scannerMode!=3&&scannerMode!=7&&primary.length()==0){
            status.setText("Enter a value to search for.");
            status.setTextColor(UiTheme.warning());
            return;
        }

        /* The GROUP search is parsed here: the GameGuardian syntax ("::" for
         * the order, the type suffix of every value, the size of the group) is
         * understood by the app, and the engine only gets the plain values it
         * knows. The parsed group is also the baseline of the refine. */
        GgGroupRefine.Request groupRequest=null;
        if("group".equals(mode)){
            int groupSize=0;
            try{groupSize=Integer.parseInt(extra);}catch(Throwable ignored){}
            GgGroupRefine.Parsed parsed=GgGroupRefine.parse(primary,scannerType,groupSize);
            if(!parsed.ok()){
                status.setText(parsed.error);
                status.setTextColor(UiTheme.warning());
                return;
            }
            groupRequest=parsed.request;
            // The suffix of the values can decide the type of the group.
            if(parsed.type!=scannerType){
                scannerType=parsed.type;
                type=GgGroupRefine.typeName(parsed.type);
                updateScannerTypeChips();
            }
        }

        /* The text search knows the prefixes of GameGuardian: ":" is UTF-8,
         * ";" is UTF-16LE. The engine reads the encoding, so the prefix is
         * taken off here and the encoding travels with the request. */
        String textEncoding="auto";
        if("text".equals(mode)&&primary.length()>1){
            char prefix=primary.charAt(0);
            if(prefix==';'){textEncoding="utf16le";primary=primary.substring(1).trim();}
            else if(prefix==':'){textEncoding="utf8";primary=primary.substring(1).trim();}
        }

        /* The window of the search: GameGuardian limits the search to one
         * range of the memory ("More" in the search dialog). The engine knows
         * the window, the card only has to carry it. */
        long addressFrom=0L,addressTo=0L;
        if(rangeFrom!=null&&rangeTo!=null){
            String fromText=rangeFrom.getText().toString().trim();
            String toText=rangeTo.getText().toString().trim();
            if(fromText.length()>0&&toText.length()>0){
                Long from=parseAddress(fromText),to=parseAddress(toText);
                if(from==null||to==null||to<=from){
                    status.setText("THE RANGE IS WRONG  •  FROM < TO, BOTH IN HEX");
                    status.setTextColor(UiTheme.warning());
                    return;
                }
                addressFrom=from;addressTo=to;
            }
        }

        // The worker runs later, so the values it needs are copied into final
        // locals: the mode, the type and the values of the run are known here.
        final String scanMode=mode;
        final String scanType=type;
        final String scanPrimary=primary;
        final String scanEncoding=textEncoding;
        final long scanFrom=addressFrom;
        final long scanTo=addressTo;
        final GgGroupRefine.Request scanGroup=groupRequest;

        scannerBusy=true;
        setScanButtonBusy(true);
        // The engine replaces the result set with this run, so the old
        // baseline is gone while the scan works. The refine row stays where
        // it is: it is disabled and it explains itself.
        setRefineState(false,"SCANNING…  •  THE BASELINE IS BEING REBUILT");
        resetLivePage(status);
        // The group of the last run is gone with the result set.
        scannerGroups.clear();
        scannerGroupRequest=null;
        // The search is remembered, so it can be used again with one tap.
        rememberScannerSearch(scannerMode,scannerType,
                "group".equals(mode)&&groupRequest!=null?groupRequest.labels.toString():primary,extra);

        // A live timer keeps a long scan from looking like a frozen app.
        final ScanRun run=new ScanRun("SCANNING "+mode.toUpperCase(Locale.US));
        final Runnable ticker=startWorkTicker(status,run,"MATCHES SO FAR");
        try{engineWorker.execute(new Runnable(){public void run(){
            boolean online=bridge.isConnected(target.packageName);
            if(!online)online=bridge.connect(target.packageName);
            if(!online){
                handler.post(new Runnable(){public void run(){
                    handler.removeCallbacks(ticker);
                    scannerBusy=false;
                    setScanButtonBusy(false);
                    if(destroyed||status==null)return;
                    status.setText("TARGET NOT CONNECTED  •  TAP RELAUNCH");
                    status.setTextColor(UiTheme.warning());
                    setRefineState(false,"TARGET NOT CONNECTED  •  RUN AN EXACT SCAN FIRST");
                }});
                return;
            }
            // The engine streams the rows while it works: the panel shows the
            // matches that are already found instead of an empty screen.
            // The rows land in a synchronized ArrayList (capped, no copy on
            // write) and the UI thread only appends the rows it does not
            // have yet, at most every 150 ms.
            final Object paintLock=new Object();
            final long[] lastPaint={0L};
            final AgentBridge.ScanListener listener=new AgentBridge.ScanListener(){
                public void onPartial(final java.util.List<AgentBridge.Hit> rows,final long liveTotal,
                                      final long liveBytes){
                    appendLiveRows(rows);
                    if(liveTotal>=0L)scanLiveTotal=liveTotal;
                    run.count=scanLiveTotal;
                    // The throttle lives on the worker thread: the main thread
                    // never gets a queue of thousands of paint requests.
                    final long now=SystemClock.uptimeMillis();
                    boolean due=false;
                    synchronized(paintLock){
                        if(now-lastPaint[0]>=SCAN_RENDER_THROTTLE_MS){lastPaint[0]=now;due=true;}
                    }
                    if(!due)return;
                    handler.post(new Runnable(){public void run(){
                        if(destroyed||status==null)return;
                        // The rows are only rebuilt while the card is on
                        // screen: a hidden panel must not burn the UI thread.
                        if(!panelVisible||scannerStatus!=status)return;
                        paintScanStatus(status,run,"MATCHES SO FAR");
                        renderLivePage(target,status,liveTotal);
                    }});
                }
            };
            final AgentBridge.ScanResult result=executeScan(target,scanMode,scanType,scanPrimary,extra,limit,
                                                             regions,listener,scanGroup,
                                                             scanEncoding,scanFrom,scanTo,maxResults);
            // The engine owns the result set: the panel asks for its FIRST
            // page, so the rows on screen and the LOAD MORE offsets are the
            // engine's own order (the stream is only a preview).
            final java.util.List<AgentBridge.Hit> enginePage=result.ok
                    ? bridge.resultPage(target.packageName,0,SCAN_ROW_VIEW_CAP)
                    : java.util.Collections.<AgentBridge.Hit>emptyList();
            /* The group keeps its own baseline: the members of every group are
             * captured here, so the filters of the panel have something to
             * compare with. The capture runs on the worker, never on the UI
             * thread: it reads the memory of every group. */
            java.util.List<AgentBridge.Hit> groupSource=result.ok&&scanGroup!=null
                    ? bridge.resultPage(target.packageName,0,GROUP_BASELINE_CAP)
                    : java.util.Collections.<AgentBridge.Hit>emptyList();
            if(groupSource==null||groupSource.isEmpty())groupSource=enginePage;
            final java.util.List<AgentBridge.Hit> groupRows=
                    scanGroup==null?null:new java.util.ArrayList<AgentBridge.Hit>(
                            groupSource!=null&&!groupSource.isEmpty()?groupSource:result.hits);
            if(scanGroup!=null&&groupRows!=null&&!groupRows.isEmpty()){
                captureGroupBaseline(target,groupRows,scanGroup);
            }
            handler.post(new Runnable(){public void run(){
                handler.removeCallbacks(ticker);
                scannerBusy=false;
                setScanButtonBusy(false);
                if(destroyed||status==null)return;
                if(!result.ok){
                    final String reason=result.error.length()>0
                            ?result.error.toUpperCase(Locale.US):"SCAN FAILED";
                    status.setText(reason);
                    status.setTextColor(UiTheme.warning());
                    // A failed or timed out scan changes the state of the
                    // refine row, it never hides it.
                    setRefineState(false,reason+"  •  RUN AN EXACT SCAN FIRST");
                    return;
                }
                // The engine's own first page is the page of the panel. The
                // streamed rows are only the preview, and the end frame only
                // carries one page.
                setLivePage(enginePage!=null&&!enginePage.isEmpty()?enginePage:result.hits,
                            result.matchCount());
                setScanHits(result.hits);
                selectedHits.clear();
                updateFillLabel();
                long total=result.matchCount();
                scannerTotalHits=total;
                updateScannerResultCount();
                // EXACT, RANGE and UNKNOWN keep a numeric baseline, so the
                // refine controls come back. The other modes have no baseline
                // and the row says so instead of vanishing.
                final boolean baseline=(scannerMode==0||scannerMode==1||scannerMode==3)&&total>0L;
                // The GROUP search has a baseline of its own: the members of
                // the groups are captured, so the filters work on it too.
                final boolean groupBaseline=scanGroup!=null&&!scannerGroups.isEmpty();
                final boolean stale=targetEngineIsStale(target);
                setRefineState((baseline||groupBaseline)&&!stale,stale
                        ?"OLD ENGINE  •  UPDATE PAYLOAD TO REFINE"
                        :(scannerMode==0||scannerMode==1||scannerMode==3)&&total==0L
                        ?"0 MATCHES  •  CHANGE VALUE/TYPE OR RUN UNKNOWN"
                        :baseline
                        ?"BASELINE READY  •  REFINE THE CURRENT SET"
                        :groupBaseline
                        ?"GROUP BASELINE READY  •  REFINE THE GROUPS"
                        :"NO BASELINE  •  RUN AN EXACT SCAN FIRST");
                String report=result.bytes>0?("  •  "+formatBytes(result.bytes)+" SCANNED"):"";
                // The telemetry of the run: how long the engine really took and
                // how fast it walked the memory. This is the number that proves
                // the fast engine is the one that is running.
                if(result.engineMs>0L){
                    report+="  •  "+result.engineMs+" ms";
                    final double speed=result.megabytesPerSecond();
                    if(speed>0.0)report+="  •  "+String.format(Locale.US,"%.0f",speed)+" MB/s";
                    if(result.path.length()>0)report+="  •  "+result.path.toUpperCase(Locale.US);
                }
                android.util.Log.i("YinetsuPerf","scan done total="+total+" bytes="+result.bytes
                        +" ms="+result.engineMs+" path="+result.path+" workers="+result.workers
                        +" detail="+result.detail);
                // A target with an OLD payload still answers, but it runs the
                // slow engine: say it instead of hiding the truth.
                if(stale){
                    report+="  •  OLD ENGINE — UPDATE PAYLOAD FOR REFINE";
                }else if(bridge!=null&&bridge.legacyAgent(target.packageName)){
                    report+="  •  OLD PAYLOAD — TAP UPDATE PAYLOAD";
                }
                // The breakdown per data type: the user has to know WHICH
                // width really holds the value. An AUTO search of 213 finds
                // thousands of byte hits (every byte that equals the low byte
                // of the value) and ONE dword hit — the coin.
                if(result.types!=null&&result.types.length()>0){
                    report+="  •  "+result.types;
                }
                status.setText(total+" MATCH"+(total==1?"":"ES")+" FOUND"+report);
                status.setTextColor(result.hits.isEmpty()?UiTheme.textMuted():UiTheme.positive());
                renderFinalPage(target,status,result);
            }});
        }});}catch(Throwable ignored){
            scannerBusy=false;
            setScanButtonBusy(false);
            status.setText("Scan worker unavailable.");
        }
    }

    /**
     * Builds the scan request for the selected mode. The request is built by
     * hand so every engine option is reachable: type, xor key, range, group,
     * pattern, text, address, mask, pointer targets and the region filter.
     */
    private AgentBridge.ScanResult executeScan(PatchCatalog.Target target,String mode,String type,
                                               String primary,String extra,int limit,String[] regions){
        return executeScan(target,mode,type,primary,extra,limit,regions,null,null,"auto",0L,0L,
                ScanResultLimit.DEFAULT_RESULTS);
    }

    /**
     * Same as executeScan but reports the rows that are already found while
     * the engine is still walking the memory.
     */
    private AgentBridge.ScanResult executeScan(PatchCatalog.Target target,String mode,String type,
                                               String primary,String extra,int limit,String[] regions,
                                               AgentBridge.ScanListener listener,
                                               GgGroupRefine.Request groupRequest,
                                               String textEncoding,long addressFrom,long addressTo,
                                               long maxResults){
        try{
            JSONObject request=new JSONObject();
            request.put("mode",mode);
            request.put("type",type);
            request.put("limit",limit);
            // Zero is the protocol's unlimited value. The separate page limit
            // still caps only the rows streamed to this panel.
            request.put("maxResults",maxResults);
            if(regions!=null&&regions.length>0)request.put("regions",new JSONArray(regions));
            // Full coverage is unconditional; old agents still understand cold=1.
            if(scannerDeepScan)request.put("cold",1);
            if("exact".equals(mode)) {
                request.put("value",primary);
            }
            if("range".equals(mode)) {
                String body=primary.replace(" ","");
                boolean outside=false;
                double min=0,max=0;
                if(body.contains("~~")){
                    outside=true;
                    String[] parts=body.split("~~",-1);
                    try{
                        min=Double.parseDouble(parts[0].trim());
                        max=Double.parseDouble((parts.length>1?parts[1]:"0").trim());
                    }catch(NumberFormatException badRange){
                        return AgentBridge.ScanResult.failure("bad range");
                    }
                }else{
                    String[] parts=body.split("~",-1);
                    try{
                        min=Double.parseDouble(parts[0].trim());
                        max=Double.parseDouble((parts.length>1?parts[1]:parts[0]).trim());
                    }catch(NumberFormatException badRange){
                        return AgentBridge.ScanResult.failure("bad range");
                    }
                }
                request.put("min",min);
                request.put("max",max);
                request.put("outside",outside);
            }
            if("group".equals(mode)) {
                // The values were parsed by the app: the engine gets the plain
                // numbers, the size of the group and the order.
                if(groupRequest==null||groupRequest.count()<2){
                    return AgentBridge.ScanResult.failure("group needs two values");
                }
                JSONArray values=new JSONArray();
                for(int i=0;i<groupRequest.count();i++)values.put(groupRequest.labels.get(i));
                request.put("values",values);
                request.put("groupSize",groupRequest.groupSize);
                if(groupRequest.ordered)request.put("ordered",1);
            }
            if("aob".equals(mode)) {
                request.put("pattern",primary);
            }
            if("text".equals(mode)) {
                request.put("text",primary);
                request.put("encoding",textEncoding==null||textEncoding.length()==0?"auto":textEncoding);
            }
            if("addr".equals(mode)) {
                request.put("address",primary);
                if(extra.length()>0)request.put("mask",extra);
            }
            if("pointer".equals(mode)) {
                // The result set is filled by the scan path, so the snapshot is
                // taken under the lock of the list.
                final long[] targets;
                synchronized(scanHits){
                    final int count=scanHits.size();
                    targets=new long[count];
                    for(int i=0;i<count;i++)targets[i]=scanHits.get(i).address;
                }
                JSONArray array=new JSONArray();
                for(int i=0;i<targets.length;i++)array.put(targets[i]);
                request.put("targets",array);
                // The offset of the pointer scan is a field of the card: the
                // engine walks the memory up to that distance.
                int maxOffset=4096;
                if(extra.length()>0){
                    try{maxOffset=Integer.parseInt(extra.trim());}catch(Throwable ignored){}
                }
                if(maxOffset<1)maxOffset=1;
                if(maxOffset>65536)maxOffset=65536;
                request.put("maxOffset",maxOffset);
            }
            // The XOR key rides along with the value based searches.
            if("xor".equals(type)&&("exact".equals(mode)||"range".equals(mode)||"group".equals(mode))){
                if(extra.length()>0)request.put("xor",extra);
            }
            // The window of the search: GameGuardian limits the search to one
            // range of the memory ("More" in the search dialog).
            if(addressFrom>0L&&addressTo>addressFrom){
                request.put("from","0x"+Long.toHexString(addressFrom));
                request.put("to","0x"+Long.toHexString(addressTo));
            }
            return bridge.search(target.packageName,request,0L,listener);
        }catch(Throwable failure){
            return AgentBridge.ScanResult.failure(failure.getMessage()==null
                    ?failure.getClass().getSimpleName():failure.getMessage());
        }
    }

    /**
     * Captures the baseline of the groups of a group scan.
     *
     * <p>The members of every group are read once, so the filters have
     * something to compare with. The capture runs on the worker that owns the
     * scan: it reads the memory of every group of the page and never touches
     * the UI thread.</p>
     */
    private void captureGroupBaseline(final PatchCatalog.Target target,
                                      final java.util.List<AgentBridge.Hit> rows,
                                      final GgGroupRefine.Request request){
        if(bridge==null||rows==null||request==null)return;
        final java.util.Map<Long,GgGroupRefine.Group> captured=
                new java.util.LinkedHashMap<Long,GgGroupRefine.Group>();
        final int count=Math.min(rows.size(),GROUP_BASELINE_CAP);
        final int length=request.width+request.groupSize+16;
        for(int i=0;i<count;i++){
            final AgentBridge.Hit hit=rows.get(i);
            if(hit==null)continue;
            try{
                byte[] window=bridge.readBlock(target.packageName,hit.address,length);
                if(window==null)continue;
                GgGroupRefine.Group group=GgGroupRefine.capture(hit.address,window,request);
                if(group!=null)captured.put(hit.address,group);
            }catch(Throwable ignored){}
        }
        scannerGroupRequest=request;
        scannerGroups.clear();
        scannerGroups.putAll(captured);
        android.util.Log.i("YinetsuPerf","group baseline captured groups="+captured.size()
                +" of "+count);
    }

    /**
     * Refines the groups of a group scan.
     *
     * <p>A group search has no baseline in the engine, so the refine of the
     * groups is done by the app: the members of every group are read again,
     * compared with the values of the baseline and the groups that do not fit
     * the filter are dropped. The row of a group shows the values as they are
     * right now.</p>
     */
    private void runGroupRefine(final PatchCatalog.Target target,final String refineMode,
                                final String valueText,final double min,final double max,
                                final TextView status){
        scannerBusy=true;
        setScanButtonBusy(true);
        setRefineState(false,"REFINING…  •  THE GROUPS ARE BEING FILTERED");
        final ScanRun run=new ScanRun("REFINING "+refineMode.toUpperCase(Locale.US));
        final Runnable ticker=startWorkTicker(status,run,"LEFT");
        try{targetWorker.execute(new Runnable(){public void run(){
            final GgGroupRefine.Request request=scannerGroupRequest;
            final java.util.List<GgGroupRefine.Group> groups;
            synchronized(scannerGroups){
                groups=new java.util.ArrayList<GgGroupRefine.Group>(scannerGroups.values());
            }
            if(request==null||groups.isEmpty()){
                handler.post(new Runnable(){public void run(){
                    handler.removeCallbacks(ticker);
                    scannerBusy=false;
                    setScanButtonBusy(false);
                    if(destroyed||status==null)return;
                    status.setText("THE GROUP BASELINE IS GONE  •  RUN THE GROUP SEARCH AGAIN");
                    status.setTextColor(UiTheme.warning());
                    setRefineState(false,"RUN THE GROUP SEARCH AGAIN");
                }});
                return;
            }
            final int filter=GgGroupRefine.modeOf(refineMode,valueText);
            Double parsed=GgGroupRefine.parseNumber(valueText);
            final double wanted=parsed==null?0.0:parsed.doubleValue();
            final java.util.List<AgentBridge.Hit> survivors=
                    new java.util.ArrayList<AgentBridge.Hit>();
            final java.util.Map<Long,GgGroupRefine.Group> next=
                    new java.util.LinkedHashMap<Long,GgGroupRefine.Group>();
            final int length=request.width+request.groupSize+16;
            for(int i=0;i<groups.size();i++){
                final GgGroupRefine.Group group=groups.get(i);
                try{
                    byte[] window=bridge.readBlock(target.packageName,group.address,length);
                    if(window==null)continue;
                    if(!GgGroupRefine.survives(group,window,request,filter,wanted,min,max))continue;
                    survivors.add(new AgentBridge.Hit(group.address,
                            GgGroupRefine.values(group,window,request),"group"));
                    next.put(group.address,GgGroupRefine.rebase(group,window,request));
                }catch(Throwable ignored){}
            }
            handler.post(new Runnable(){public void run(){
                handler.removeCallbacks(ticker);
                scannerBusy=false;
                setScanButtonBusy(false);
                if(destroyed||status==null)return;
                setLivePage(survivors,survivors.size());
                setScanHits(survivors);
                selectedHits.clear();
                updateFillLabel();
                scannerTotalHits=survivors.size();
                updateScannerResultCount();
                scannerGroups.clear();
                scannerGroups.putAll(next);
                // The engine still holds the groups of the scan. The app owns
                // the set now, so the old rows are dropped: LOAD MORE must not
                // mix the groups that did not survive back into the page.
                try{bridge.clearResults(target.packageName);}catch(Throwable ignored){}
                setRefineState(true,"GROUP BASELINE READY  •  REFINE THE GROUPS");
                status.setText(survivors.size()+" GROUP"+(survivors.size()==1?"":"S")+" LEFT"
                        +"  •  "+GgGroupRefine.filterName(filter));
                status.setTextColor(survivors.isEmpty()?UiTheme.textMuted():UiTheme.positive());
                renderFinalPage(target,status,new AgentBridge.ScanResult(
                        survivors,0L,true,"",survivors.size()));
            }});
        }});}catch(Throwable ignored){
            scannerBusy=false;
            setScanButtonBusy(false);
        }
    }

    /**
     * Reads an address of the range fields.
     *
     * <p>The address is written in hex ("7A12000000") and a plain number is
     * read as hex as well, the way the address of a result is shown.</p>
     */
    private static Long parseAddress(String text){
        if(text==null)return null;
        String body=text.trim();
        if(body.length()==0)return null;
        boolean negative=body.startsWith("-");
        if(negative)body=body.substring(1);
        if(body.startsWith("0x")||body.startsWith("0X"))body=body.substring(2);
        if(body.length()==0)return null;
        try{
            long value=Long.parseUnsignedLong(body,16);
            return Long.valueOf(negative?-value:value);
        }catch(Throwable ignored){return null;}
    }

    /**
     * Refines the numeric baseline kept by the last EXACT, RANGE or UNKNOWN scan.
     *
     * This is the GameGuardian flow: the refine NEVER walks the memory again,
     * it re-reads the candidates of the last scan, compares them with the
     * values that were captured there and keeps the survivors. The list of the
     * panel is swapped with the survivors in ONE frame, so the addresses that
     * do not match disappear at once (and the ones that match never blink
     * away and come back).
     */
    private void runRefine(final PatchCatalog.Target target,final String mode,
                            final String value,final double min,final double max,
                            final TextView status){
        if(bridge==null)return;
        // A group search has no baseline in the engine: the groups are refined
        // by the app, with the baseline the app captured itself.
        if(scannerMode==2){
            if(scannerBusy){
                status.setText("A SCAN IS ALREADY RUNNING  •  WAIT FOR IT");
                status.setTextColor(UiTheme.warning());
                return;
            }
            runGroupRefine(target,mode,value,min,max,status);
            return;
        }
        // A target with the OLD engine walks the whole memory again on a
        // refine: that is the run that took a minute for 14 addresses.
        if(refuseStaleTarget(target,status))return;
        // A refine is a scan too: the engine worker is busy until it is over.
        if(scannerBusy){
            status.setText("A SCAN IS ALREADY RUNNING  •  WAIT FOR IT");
            status.setTextColor(UiTheme.warning());
            return;
        }
        scannerBusy=true;
        setScanButtonBusy(true);
        // The refine replaces the result set, so the controls wait for it.
        setRefineState(false,"REFINING…  •  THE BASELINE IS BEING FILTERED");
        /* The list is NOT wiped here. The rows of the last scan stay on
         * screen while the engine filters the baseline, and they are replaced
         * by the survivors in one frame when the run is over. That is what
         * makes the refine feel instant instead of "the list blinks, then the
         * addresses come back one refine later". */

        final ScanRun run=new ScanRun("REFINING "+mode.toUpperCase(Locale.US));
        final Runnable ticker=startWorkTicker(status,run,"LEFT");
        try{engineWorker.execute(new Runnable(){public void run(){
            /* The engine stamp is asked FRESH here (on the worker, never on
             * the UI thread). An old engine answers a refine with a full
             * re-scan, so the run is refused instead of burning a minute. */
            final String tag=bridge.engineTag(target.packageName,800L);
            if(tag.length()>0&&!AgentBridge.expectedEngine().equals(tag)){
                handler.post(new Runnable(){public void run(){
                    handler.removeCallbacks(ticker);
                    scannerBusy=false;
                    setScanButtonBusy(false);
                    if(destroyed||status==null)return;
                    status.setText("ENGINE "+tag+"  •  TAP UPDATE PAYLOAD");
                    status.setTextColor(UiTheme.warning());
                    setRefineState(false,"ENGINE "+tag+"  •  UPDATE THE PAYLOAD FIRST");
                }});
                return;
            }
            /* Every refine keeps the same full page coverage as its scan. */
            final AgentBridge.ScanResult result=
                    bridge.refineMode(target.packageName,mode,scannerTypeName(scannerType),
                                      value,min,max,0L,null,scannerDeepScan);
            // The engine owns the result set: the panel asks for its FIRST
            // page, so the rows on screen and the LOAD MORE offsets are the
            // engine's own order (the stream is only a preview).
            final java.util.List<AgentBridge.Hit> enginePage=result.ok
                    ? bridge.resultPage(target.packageName,0,SCAN_ROW_VIEW_CAP)
                    : java.util.Collections.<AgentBridge.Hit>emptyList();
            handler.post(new Runnable(){public void run(){
                handler.removeCallbacks(ticker);
                scannerBusy=false;
                setScanButtonBusy(false);
                if(destroyed||status==null)return;
                if(!result.ok){
                    final String reason=result.error.length()>0
                            ?result.error.toUpperCase(Locale.US):"REFINE FAILED";
                    status.setText(reason);
                    status.setTextColor(UiTheme.warning());
                    // The row stays visible: the baseline is still there, the
                    // hint says what went wrong.
                    setRefineState(true,reason+"  •  THE BASELINE IS KEPT");
                    return;
                }
                // The engine's own first page is the page of the panel. The
                // streamed rows are only the preview, and the end frame only
                // carries one page: replacing the list with it is what made
                // the addresses vanish after a refine.
                setLivePage(enginePage!=null&&!enginePage.isEmpty()?enginePage:result.hits,
                            result.matchCount());
                setScanHits(result.hits);
                selectedHits.clear();
                updateFillLabel();
                // The refined set keeps its numeric baseline, so the row stays
                // alive and the controls come back.
                long total=result.matchCount();
                setRefineState(total>0L,total>0L
                        ?total+" LEFT  •  BASELINE READY"
                        :"0 LEFT  •  RUN A NEW SCAN");
                scannerTotalHits=total;
                updateScannerResultCount();
                // The engine time is shown: the refine is a walk over the
                // baseline only, so the number proves it is the fast path.
                String report=result.engineMs>0L?("  •  "+result.engineMs+" ms"):"";
                // The breakdown per data type: after a DECREASED the user
                // wants to know which width survived (5.4.16).
                if(result.types!=null&&result.types.length()>0)report+="  •  "+result.types;
                status.setText(total+" MATCH"+(total==1?"":"ES")+" LEFT"+report
                        +(total==0L?"  •  RE-SCAN":"  •  GG REFINE"));
                status.setTextColor(result.hits.isEmpty()?UiTheme.textMuted():UiTheme.positive());
                android.util.Log.i("YinetsuPerf","refine done mode="+mode+" total="+total
                        +" ms="+result.engineMs
                        +" path="+result.path+" workers="+result.workers
                        +" detail="+result.detail);
                renderFinalPage(target,status,result);
            }});
        }});}catch(Throwable ignored){
            scannerBusy=false;
            setScanButtonBusy(false);
        }
    }

    /** One search of the history. */
    private static final class ScannerSearch {
        final int mode;
        final int type;
        final String value;
        final String extra;

        ScannerSearch(int mode, int type, String value, String extra) {
            this.mode = mode;
            this.type = type;
            this.value = value;
            this.extra = extra;
        }
    }

    /**
     * The searches that were typed, newest first.
     *
     * <p>GameGuardian keeps every search of the session in a history list and
     * lets it be used again with one tap. The history lives in the settings of
     * the app, so it survives the overlay being closed.</p>
     */
    private java.util.List<ScannerSearch> scannerHistory() {
        java.util.List<ScannerSearch> out = new java.util.ArrayList<ScannerSearch>();
        try {
            String raw = getSharedPreferences(PREFS, MODE_PRIVATE).getString("scanner_history", "");
            if (raw == null || raw.length() == 0) return out;
            for (String piece : raw.split("\n")) {
                if (piece.length() == 0) continue;
                String[] parts = piece.split("\\|", -1);
                if (parts.length < 4) continue;
                try {
                    out.add(new ScannerSearch(Integer.parseInt(parts[0]),
                            Integer.parseInt(parts[1]), parts[2], parts[3]));
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** Remembers a search, so it can be used again with one tap. */
    private void rememberScannerSearch(int mode, int type, String value, String extra) {
        try {
            java.util.List<ScannerSearch> history = scannerHistory();
            final String clean = value == null ? "" : value.replace('|', ' ').replace('\n', ' ');
            final String cleanExtra = extra == null ? "" : extra.replace('|', ' ').replace('\n', ' ');
            String head = mode + "|" + type + "|" + clean + "|" + cleanExtra;
            StringBuilder out = new StringBuilder(head);
            int kept = 0;
            for (ScannerSearch search : history) {
                if (kept >= 19) break;
                String line = search.mode + "|" + search.type + "|" + search.value + "|" + search.extra;
                if (line.equals(head)) continue;
                out.append('\n').append(line);
                kept++;
            }
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString("scanner_history", out.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    /** The label of a search of the history. */
    private static String scannerSearchLabel(ScannerSearch search) {
        if (search == null) return "";
        String[] modes = {"EXACT", "RANGE", "GROUP", "UNKNOWN", "AOB", "TEXT", "ADDR", "PTR"};
        String[] types = {"BYTE", "WORD", "DWORD", "QWORD", "FLOAT", "DOUBLE", "XOR", "AUTO"};
        String mode = search.mode >= 0 && search.mode < modes.length ? modes[search.mode] : "EXACT";
        String type = search.type >= 0 && search.type < types.length ? types[search.type] : "DWORD";
        return mode + "  •  " + type + "  •  " + search.value;
    }

    /** The name of the search mode used on the wire. */
    private static String scannerModeName(int mode){        switch(mode){
            case 1:return "range";
            case 2:return "group";
            case 3:return "unknown";
            case 4:return "aob";
            case 5:return "text";
            case 6:return "addr";
            case 7:return "pointer";
            default:return "exact";
        }
    }

    /** The name of the data type used on the wire. */
    private static String scannerTypeName(int type){
        switch(type){
            case 0:return "byte";
            case 1:return "word";
            case 2:return "dword";
            case 3:return "qword";
            case 4:return "float";
            case 5:return "double";
            case 6:return "xor";
            default:return "auto";
        }
    }

    /** The scanner type index of an imported value type. */
    private static int scannerTypeIndex(String type){
        final String name=type==null?"dword":type.trim().toLowerCase(Locale.US);
        if(name.equals("byte"))return 0;
        if(name.equals("word"))return 1;
        if(name.equals("qword"))return 3;
        if(name.equals("float"))return 4;
        if(name.equals("double"))return 5;
        return 2;
    }

    /**
     * The live state of the scan that is running right now.
     *
     * The ticker and the partial stream share this object, so the elapsed
     * timer and the match counter never fight each other over the status
     * line.
     */
    private static final class ScanRun{
        final String label;
        final long started=SystemClock.uptimeMillis();
        volatile long count=0L;
        ScanRun(String label){this.label=label;}
    }

    /**
     * Paints the live scan line: the elapsed timer and the number of matches
     * that are already visible.
     */
    private void paintScanStatus(final TextView status,final ScanRun run,final String countLabel){
        if(status==null||run==null)return;
        long elapsed=(SystemClock.uptimeMillis()-run.started)/1000L;
        status.setText(run.label+"  •  "+run.count+" "+countLabel+"  •  "+elapsed+"s");
        status.setTextColor(UiTheme.accentInk(accent));
    }

    /**
     * Shows a live elapsed timer while the engine works. A long scan used to
     * look like a frozen app, now the panel shows the running seconds.
     */
    private Runnable startWorkTicker(final TextView status,final ScanRun run,final String countLabel){
        final Runnable[] ticker=new Runnable[1];
        ticker[0]=new Runnable(){public void run(){
            if(destroyed||status==null)return;
            paintScanStatus(status,run,countLabel);
            handler.postDelayed(ticker[0],500L);
        }};
        handler.post(ticker[0]);
        return ticker[0];
    }

    /**
     * Appends the rows of a partial frame to the live page.
     *
     * The page is a synchronized ArrayList with a hard cap: the engine keeps
     * every match, the panel keeps a page. The rows are never copied per
     * batch, so the stream stays linear instead of quadratic.
     */
    private void appendLiveRows(final java.util.List<AgentBridge.Hit> rows){
        if(rows==null||rows.isEmpty())return;
        synchronized(scanLiveRows){
            for(int i=0;i<rows.size();i++){
                scanLiveTotal++;
                if(scanLiveRows.size()<SCAN_VISIBLE_ROW_CAP)scanLiveRows.add(rows.get(i));
            }
        }
    }

    /** Replaces the live page with the authoritative rows of the end frame. */
    private void setLivePage(final java.util.List<AgentBridge.Hit> rows,final long total){
        final long count;
        synchronized(scanLiveRows){
            scanLiveRows.clear();
            if(rows!=null){
                int keep=Math.min(rows.size(),SCAN_VISIBLE_ROW_CAP);
                for(int i=0;i<keep;i++)scanLiveRows.add(rows.get(i));
            }
            count=scanLiveRows.size();
        }
        scanLiveTotal=total>=0L?total:count;
    }

    /** Replaces the result set the panel works with (pointer scan, bulk fill). */
    private void setScanHits(final java.util.List<AgentBridge.Hit> rows){
        synchronized(scanHits){
            scanHits.clear();
            if(rows==null)return;
            // The engine holds every match, the panel keeps a bounded set of
            // addresses so a huge result set cannot flood the pointer scan.
            int count=Math.min(rows.size(),20000);
            for(int i=0;i<count;i++)scanHits.add(rows.get(i));
        }
        updateScannerResultCount();
    }

    /** Clears the live page and the rendered rows before a new run. */
    private void resetLivePage(final TextView status){
        // A new scan owns the result set again. The addresses imported from
        // SAVED LISTS belong to the previous page.
        importedScanHits.clear();
        importedOriginalValues.clear();
        final LinearLayout container=status==null?null:(LinearLayout)status.getParent();
        if(container!=null&&scanResultBlock!=null)container.removeView(scanResultBlock);
        scanResultBlock=null;scanRowsHost=null;scanMoreRow=null;scanRenderedCount=0;scanVisibleCount=SCAN_ROW_VIEW_CAP;
        synchronized(scanLiveRows){scanLiveRows.clear();}
        scanLiveTotal=0L;
        // The total of the previous run is stale now: the live line counts the
        // rows of THIS run until the engine reports its own total.
        scannerTotalHits=-1L;
        updateScannerResultCount();
    }

    /** Paints the live page: only the rows that are not drawn yet are added. */
    private void renderLivePage(final PatchCatalog.Target target,final TextView status,
                                final long engineTotal){
        if(!panelVisible||scannerStatus!=status)return;
        final java.util.List<AgentBridge.Hit> page;
        synchronized(scanLiveRows){page=new java.util.ArrayList<>(scanLiveRows);}
        renderHitPage(target,status,page,engineTotal,false);
    }

    /** Paints the final page of a finished scan or refine. */
    private void renderFinalPage(final PatchCatalog.Target target,final TextView status,
                                 final AgentBridge.ScanResult result){
        final java.util.List<AgentBridge.Hit> page;
        synchronized(scanLiveRows){page=new java.util.ArrayList<>(scanLiveRows);}
        renderHitPage(target,status,page,result.matchCount(),true);
    }

    /** Human readable size for the scan report. */
    private String formatBytes(long bytes){
        if(bytes<=0)return "0 B";
        if(bytes<1024L)return bytes+" B";
        if(bytes<1024L*1024L)return String.format(Locale.US,"%.1f KB",bytes/1024.0);
        if(bytes<1024L*1024L*1024L)return String.format(Locale.US,"%.1f MB",bytes/(1024.0*1024.0));
        return String.format(Locale.US,"%.2f GB",bytes/(1024.0*1024.0*1024.0));
    }

    /**
     * Draws the result page under the status line.
     *
     * A live scan only APPENDS the rows it just received, so the main thread
     * never rebuilds thousands of views for every partial batch. The engine
     * keeps every match; the panel shows a page and says how many are left.
     */
    private void renderHitPage(final PatchCatalog.Target target,final TextView status,
                               final java.util.List<AgentBridge.Hit> rows,final long engineTotal,
                               final boolean rebuild){
        final LinearLayout container=(LinearLayout)status.getParent();
        if(container==null)return;
        if(rebuild||scanResultBlock==null||scanResultBlock.getParent()!=container){
            // Drop the previous result block and build a new one under the
            // status line.
            if(scanResultBlock!=null)container.removeView(scanResultBlock);
            View old=container.findViewWithTag("hits");
            if(old!=null)container.removeView(old);
            LinearLayout block=new LinearLayout(this);block.setOrientation(LinearLayout.VERTICAL);
            block.setTag("hits");
            LinearLayout.LayoutParams blockP=new LinearLayout.LayoutParams(-1,-2);blockP.topMargin=dp(7);

            // bulk action row
            LinearLayout tools=new LinearLayout(this);tools.setGravity(Gravity.CENTER_VERTICAL);
            final TextView editAll=fit(action("EDIT ALL"),6.5f,8f);
            final TextView fill=fit(action("FILL +1"),6.5f,8f);
            scannerFillButton=fill;
            updateFillLabel();
            final TextView revert=fit(action("REVERT"),6.5f,8f);
            final TextView clear=fit(action("CLEAR"),6.5f,8f);
            editAll.setOnClickListener(v->{haptic();playUiSound(0);
                promptInput("EDIT ALL RESULTS","Every result gets this value","","value",new ValueCallback(){
                    public void onValue(String value){bulkEditAll(target,value,status);}});});
            fill.setOnClickListener(v->{haptic();playUiSound(0);
                final boolean many=!selectedHits.isEmpty();
                promptInput(many?"FILL SELECTED":"FILL ALL RESULTS",
                        many?"Adds the increment to the selected results"
                                :"Adds the increment to every result of the engine","1","increment",
                        new ValueCallback(){public void onValue(String value){bulkFill(target,value,status);}});});
            revert.setOnClickListener(v->{haptic();playUiSound(0);bulkRevert(target,status);});
            clear.setOnClickListener(v->{haptic();playUiSound(0);
                synchronized(scanHits){scanHits.clear();}
                selectedHits.clear();
                updateFillLabel();
                scannerTotalHits=-1L;
        updateScannerResultCount();
                // No result set left, so no numeric baseline to refine anymore.
                // The row stays visible, it only changes.
                setRefineState(false,"RUN AN EXACT SCAN FIRST");
                resetLivePage(status);
                if(bridge!=null)bridge.clearResults(target.packageName);});
            TextView[] toolButtons={editAll,fill,revert,clear};
            for(TextView button:toolButtons){
                LinearLayout.LayoutParams buttonP=new LinearLayout.LayoutParams(0,dp(30),1);
                buttonP.setMargins(dp(2),0,dp(2),0);
                tools.addView(button,buttonP);
            }
            LinearLayout.LayoutParams toolsP=new LinearLayout.LayoutParams(-1,-2);toolsP.bottomMargin=dp(6);
            block.addView(tools,toolsP);

            // The rows live in their own host: a partial batch only appends
            // the new ones, the block itself is never rebuilt.
            LinearLayout rowsHost=new LinearLayout(this);rowsHost.setOrientation(LinearLayout.VERTICAL);
            block.addView(rowsHost,new LinearLayout.LayoutParams(-1,-2));
            TextView more=fit(text("",7.5f,UiTheme.textFaint(),true),6f,7.5f);
            more.setVisibility(View.GONE);
            block.addView(more,new LinearLayout.LayoutParams(-1,-2));

            container.addView(block,blockP);
            scanResultBlock=block;scanRowsHost=rowsHost;scanMoreRow=more;scanRenderedCount=0;
        }
        // Only the rows that are not on screen yet are drawn.
        int total=rows==null?0:rows.size();
        int wanted=Math.min(total,Math.max(SCAN_ROW_VIEW_CAP,scanVisibleCount));
        for(int i=scanRenderedCount;i<wanted;i++)appendHitRow(target,status,rows.get(i));
        if(wanted>scanRenderedCount)scanRenderedCount=wanted;
        // The engine can hold far more matches than the page shows.
        long known=engineTotal>=0L?engineTotal:(scannerTotalHits>=0L?scannerTotalHits:scanLiveTotal);
        long extra=known-scanRenderedCount;
        if(scanMoreRow!=null){
            if(extra>0L){
                scanMoreRow.setVisibility(View.VISIBLE);
                scanMoreRow.setText("LOAD MORE  •  "+extra+" MORE IN THE ENGINE");
                scanMoreRow.setTextColor(UiTheme.accentInk(accent));
                scanMoreRow.setOnClickListener(v->{haptic();playUiSound(0);loadMoreRows(target,status);});
            }else scanMoreRow.setVisibility(View.GONE);
        }
    }

    /**
     * Loads the next page of the result set from the engine.
     *
     * The engine keeps every match, the panel shows a page. Without this the
     * user could not reach a result that was outside the first page, which
     * looked exactly like a result that disappeared after a refine.
     */
    private void loadMoreRows(final PatchCatalog.Target target,final TextView status){
        if(status==null)return;
        if(!importedScanHits.isEmpty()){
            // Imported rows do not live in the native engine. Paging them
            // from resultPage would mix the old scan back into the group.
            scanVisibleCount=Math.min(SCAN_VISIBLE_ROW_CAP,
                    scanVisibleCount+SCAN_ROW_VIEW_CAP);
            renderLivePage(target,status,scanLiveTotal);
            return;
        }
        if(bridge==null||target==null)return;
        final long offset;
        synchronized(scanLiveRows){offset=scanLiveRows.size();}
        try{targetWorker.execute(new Runnable(){public void run(){
            final java.util.List<AgentBridge.Hit> page=
                    bridge.resultPage(target.packageName,offset,SCAN_ROW_VIEW_CAP);
            if(page==null||page.isEmpty())return;
            synchronized(scanLiveRows){
                for(int i=0;i<page.size();i++){
                    if(scanLiveRows.size()>=SCAN_VISIBLE_ROW_CAP)break;
                    scanLiveRows.add(page.get(i));
                }
            }
            scanVisibleCount+=SCAN_ROW_VIEW_CAP;
            handler.post(new Runnable(){public void run(){
                if(destroyed||status==null)return;
                renderLivePage(target,status,scanLiveTotal);
            }});
        }});}catch(Throwable ignored){}
    }

    /** Adds one result row to the page. */
    private void appendHitRow(final PatchCatalog.Target target,final TextView status,
                              final AgentBridge.Hit hit){
        if(scanRowsHost==null||hit==null)return;
        final boolean chosen=selectedHits.contains(hit.address);
        LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(9),dp(7),dp(9),dp(7));
        GradientDrawable background=new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{UiTheme.cardTop(),UiTheme.cardBottom()});
        background.setCornerRadius(dp(12));
        background.setStroke(dp(1),chosen?UiTheme.accentInk(accent):UiTheme.hairline());
        row.setBackground(ripple(background,UiTheme.rippleSoft()));

        final TextView mark=fit(text(chosen?"●":"○",10,chosen?UiTheme.accentInk(accent):UiTheme.textFaint(),true),6f,10f);
        row.addView(mark,new LinearLayout.LayoutParams(-2,dp(24)));

        LinearLayout labels=new LinearLayout(this);labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(fit(text("0x"+Long.toHexString(hit.address),8.5f,UiTheme.textPrimary(),true),6.5f,8.5f));
        labels.addView(fit(text(hit.value+"  •  "+hit.type.toUpperCase(Locale.US),7.5f,UiTheme.textMuted(),false),6f,7.5f));
        LinearLayout.LayoutParams labelsP=new LinearLayout.LayoutParams(0,-2,1);labelsP.leftMargin=dp(4);
        row.addView(labels,labelsP);

        // A group row carries no plain number: the write and the freeze work
        // on the FIRST value of the group, with the type of the group.
        final String rowType="group".equals(hit.type)&&scannerGroupRequest!=null
                ?scannerGroupRequest.typeName():hit.type;
        TextView write=fit(action("WRITE"),7f,8.5f);
        write.setOnClickListener(v->{haptic();playUiSound(0);promptValue(target,hit,rowType,true);});
        row.addView(write,new LinearLayout.LayoutParams(-2,dp(28)));
        TextView freeze=fit(action("FREEZE"),7f,8.5f);
        freeze.setOnClickListener(v->{haptic();playUiSound(0);promptValue(target,hit,rowType,false);});
        LinearLayout.LayoutParams freezeP=new LinearLayout.LayoutParams(-2,dp(28));freezeP.leftMargin=dp(4);
        row.addView(freeze,freezeP);
        // GRAB: the neighbours of this address become a group in the saved
        // lists, so the whole struct is saved without scanning again.
        TextView grab=fit(action("GRAB"),7f,8.5f);
        grab.setOnClickListener(v->{haptic();playUiSound(0);openCaptureSheet(target,hit);});
        LinearLayout.LayoutParams grabP=new LinearLayout.LayoutParams(-2,dp(28));grabP.leftMargin=dp(4);
        row.addView(grab,grabP);

        row.setOnClickListener(v->{
            if(selectedHits.contains(hit.address))selectedHits.remove(hit.address);
            else selectedHits.add(hit.address);
            haptic();
            final boolean now=selectedHits.contains(hit.address);
            mark.setText(now?"●":"○");
            mark.setTextColor(now?UiTheme.accentInk(accent):UiTheme.textFaint());
            GradientDrawable refreshed=new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{UiTheme.cardTop(),UiTheme.cardBottom()});
            refreshed.setCornerRadius(dp(12));
            refreshed.setStroke(dp(1),now?UiTheme.accentInk(accent):UiTheme.hairline());
            row.setBackground(ripple(refreshed,UiTheme.rippleSoft()));
            // The FILL button shows how many results are selected.
            updateFillLabel();
        });

        LinearLayout.LayoutParams rowP=new LinearLayout.LayoutParams(-1,-2);rowP.bottomMargin=dp(5);
        row.setLayoutParams(rowP);
        scanRowsHost.addView(row);
    }

    /** Writes one value into every result of the current scan. */
    private void bulkEditAll(final PatchCatalog.Target target,final String value,final TextView status){
        if(bridge==null)return;
        if(!importedScanHits.isEmpty()){
            bulkEditImported(target,value,status);
            return;
        }
        final long started=SystemClock.uptimeMillis();
        if(status!=null){status.setText("EDITING ALL RESULTS…");status.setTextColor(UiTheme.accentInk(accent));}
        try{writeWorker.execute(new Runnable(){public void run(){
            // The engine writes every result with the type it was FOUND with.
            // The panel type is only a fallback, so an AUTO scan (byte, word,
            // dword, qword, float and double mixed) is written correctly.
            final int written=bridge.editAllCount(target.packageName,value,scannerTypeName(scannerType));
            final long elapsed=SystemClock.uptimeMillis()-started;
            handler.post(new Runnable(){public void run(){
                if(destroyed||status==null)return;
                if(written<0){
                    status.setText("EDIT FAILED");
                    status.setTextColor(UiTheme.warning());
                }else if(written==0){
                    // Zero addresses written: the game changed its memory and
                    // the old addresses are dead. Saying "all edited" here is
                    // a lie, and it is what the user reported.
                    status.setText("0 ADDRESSES WRITTEN  •  RE-SCAN");
                    status.setTextColor(UiTheme.warning());
                }else{
                    status.setText(written+" RESULT"+(written==1?"":"S")+" EDITED  •  "+elapsed+" ms");
                    status.setTextColor(UiTheme.positive());
                }
            }});
        }});}catch(Throwable ignored){}
    }

    /** Writes one value into every imported address with its own data type. */
    private void bulkEditImported(final PatchCatalog.Target target,final String value,
                                  final TextView status){
        if(target==null||bridge==null||status==null)return;
        final java.util.List<AgentBridge.Hit> rows;
        synchronized(importedScanHits){rows=new java.util.ArrayList<>(importedScanHits);}
        if(rows.isEmpty())return;
        status.setText("EDITING IMPORTED RESULTS…");
        status.setTextColor(UiTheme.accentInk(accent));
        final long started=SystemClock.uptimeMillis();
        try{writeWorker.execute(new Runnable(){public void run(){
            final java.util.List<AgentBridge.Hit> next=new java.util.ArrayList<>();
            int written=0;
            for(int i=0;i<rows.size();i++){
                final AgentBridge.Hit hit=rows.get(i);
                final String error=bridge.writeValueMessage(target.packageName,
                        hit.address,value,hit.type);
                if(error.length()==0){
                    next.add(new AgentBridge.Hit(hit.address,value,hit.type));
                    written++;
                }else{
                    next.add(hit);
                }
            }
            final int count=written;
            final long elapsed=SystemClock.uptimeMillis()-started;
            handler.post(new Runnable(){public void run(){
                if(destroyed)return;
                synchronized(importedScanHits){
                    importedScanHits.clear();
                    importedScanHits.addAll(next);
                }
                setScanHits(next);
                setLivePage(next,next.size());
                scannerTotalHits=next.size();
                updateScannerResultCount();
                renderHitPage(target,status,next,next.size(),true);
                status.setText(count+" IMPORTED VALUE"+(count==1?"":"S")+" WRITTEN  •  "+elapsed+" ms");
                status.setTextColor(count>0?UiTheme.positive():UiTheme.warning());
            }});
        }});}catch(Throwable ignored){}
    }

    /**
     * Shows the number of selected results on the FILL button.
     *
     * Without the counter the button looks the same whether one address or the
     * whole result set is going to be touched, so the user cannot tell what
     * the next tap is going to write.
     */
    private void updateFillLabel(){
        if(scannerFillButton==null)return;
        final int count=selectedHits.size();
        scannerFillButton.setText(count>0?("FILL +1  ·  "+count+" SEL"):"FILL +1");
    }

    /** Adds an increment to the selected results (or to all of them). */
    private void bulkFill(final PatchCatalog.Target target,final String increment,final TextView status){
        if(bridge==null)return;
        if(!importedScanHits.isEmpty()){
            bulkFillImported(target,increment,status);
            return;
        }
        // The selection IS the address list. The panel only renders a page of
        // the result set, so the rows that are not on screen are selected too:
        // resolving the selection through the loaded page lost them and fell
        // back to "fill everything", which wrote to addresses the user never
        // picked. Without a selection the engine fills every stored result.
        final boolean all=selectedHits.isEmpty();
        final java.util.List<Long> picked=new java.util.ArrayList<>();
        for(Long address:selectedHits){if(address!=null&&address!=0L)picked.add(address);}
        if(!all&&picked.isEmpty()){
            // A selection that resolves to nothing must never fall back to the
            // whole result set: that would write to every address of the game.
            status.setText("NOTHING TO FILL");
            status.setTextColor(UiTheme.warning());
            return;
        }
        final long[] array=all?null:new long[picked.size()];
        for(int i=0;i<picked.size();i++)array[i]=picked.get(i);
        final long started=SystemClock.uptimeMillis();
        try{writeWorker.execute(new Runnable(){public void run(){
            final String error=bridge.fillMessage(target.packageName,array,null,increment,
                    scannerTypeName(scannerType));
            final long elapsed=SystemClock.uptimeMillis()-started;
            handler.post(new Runnable(){public void run(){
                if(destroyed||status==null)return;
                if(error.length()==0){
                    status.setText((all?"ALL RESULTS FILLED":(array.length+" VALUES FILLED"))
                            +"  •  "+elapsed+" ms");
                    status.setTextColor(UiTheme.positive());
                }else{
                    status.setText(error.toUpperCase(Locale.US));
                    status.setTextColor(UiTheme.warning());
                }
            }});
        }});}catch(Throwable ignored){}
    }

    /** Adds an increment to imported rows, using the type of every row. */
    private void bulkFillImported(final PatchCatalog.Target target,final String increment,
                                  final TextView status){
        if(target==null||bridge==null||status==null)return;
        final java.util.List<AgentBridge.Hit> rows;
        synchronized(importedScanHits){rows=new java.util.ArrayList<>(importedScanHits);}
        if(rows.isEmpty())return;
        final boolean all=selectedHits.isEmpty();
        status.setText(all?"FILLING IMPORTED RESULTS…":"FILLING SELECTED IMPORTS…");
        status.setTextColor(UiTheme.accentInk(accent));
        final long started=SystemClock.uptimeMillis();
        try{writeWorker.execute(new Runnable(){public void run(){
            final java.util.List<AgentBridge.Hit> next=new java.util.ArrayList<>();
            int written=0;
            for(int i=0;i<rows.size();i++){
                final AgentBridge.Hit hit=rows.get(i);
                if(!all&&!selectedHits.contains(hit.address)){
                    next.add(hit);
                    continue;
                }
                final String error=bridge.fillMessage(target.packageName,
                        new long[]{hit.address},null,increment,hit.type);
                if(error.length()>0){
                    next.add(hit);
                    continue;
                }
                final int width=com.yinetsu.studio.ui.GgMemValues.width(hit.type);
                final byte[] block=bridge.readBlock(target.packageName,hit.address,width);
                if(block==null||block.length<width){
                    next.add(hit);
                    continue;
                }
                final String value=com.yinetsu.studio.ui.GgMemValues.format(block,0,hit.type);
                next.add(new AgentBridge.Hit(hit.address,value,hit.type));
                written++;
            }
            final int count=written;
            final long elapsed=SystemClock.uptimeMillis()-started;
            handler.post(new Runnable(){public void run(){
                if(destroyed)return;
                synchronized(importedScanHits){
                    importedScanHits.clear();
                    importedScanHits.addAll(next);
                }
                setScanHits(next);
                setLivePage(next,next.size());
                scannerTotalHits=next.size();
                updateScannerResultCount();
                renderHitPage(target,status,next,next.size(),true);
                status.setText(count+" IMPORTED VALUE"+(count==1?"":"S")+" FILLED  •  "+elapsed+" ms");
                status.setTextColor(count>0?UiTheme.positive():UiTheme.warning());
            }});
        }});}catch(Throwable ignored){}
    }

    /* ============================================================== neighbours */

    /** The plan of one neighbour capture. */
    private static final class CapturePlan {
        long base;
        int radius=128;
        String type="dword";
        int align=4;
        /** "all", "nonzero", "value" or "range". */
        String filter="all";
        String value="";
        String min="";
        String max="";
        String label="";
    }

    /** One row of selectable chips: exactly one of them is active. */
    private final class ChoiceRow {
        private final TextView[] chips;
        private final int[] values;
        private int index;
        private final Runnable onChange;

        ChoiceRow(LinearLayout parent,String caption,String[] labels,int[] values,int start){
            this(parent,caption,labels,values,start,null);
        }

        ChoiceRow(LinearLayout parent,String caption,String[] labels,int[] values,int start,
                  Runnable onChange){
            this.chips=new TextView[labels.length];
            this.values=values;
            this.index=start;
            this.onChange=onChange;
            parent.addView(fit(text(caption,8,UiTheme.textFaint(),true),6f,8f));
            LinearLayout row=new LinearLayout(FloatingMenuService.this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            for(int i=0;i<labels.length;i++){
                final int index=i;
                TextView chip=fit(action(labels[i]),7f,9f);
                LinearLayout.LayoutParams chipP=new LinearLayout.LayoutParams(0,dp(32),1);
                chipP.setMargins(dp(2),0,dp(2),0);
                chip.setOnClickListener(v->{haptic();playUiSound(0);select(index);});
                chips[i]=chip;
                row.addView(chip,chipP);
            }
            LinearLayout.LayoutParams rowP=new LinearLayout.LayoutParams(-1,-2);rowP.topMargin=dp(4);
            parent.addView(row,rowP);
            select(start);
        }

        void select(int next){
            if(next<0||next>=chips.length)return;
            index=next;
            for(int i=0;i<chips.length;i++){
                final boolean on=(i==index);
                chips[i].setTextColor(on?UiTheme.onAccent():UiTheme.textSecondary());
                chips[i].setBackground(ripple(on?accentFill()
                        :pill(UiTheme.chipBg(),14,UiTheme.chipStroke()),UiTheme.rippleSoft()));
            }
            if(onChange!=null)onChange.run();
        }

        int value(){return values[index];}
    }

    /**
     * The capture sheet: the neighbours of one address.
     *
     * The window, the type, the alignment and the filter are chosen here, so
     * the whole struct around a found value is one tap away.
     */
    private void openCaptureSheet(final PatchCatalog.Target target,final AgentBridge.Hit hit){
        if(target==null||hit==null)return;
        final CapturePlan plan=new CapturePlan();
        plan.base=hit.address;
        final LinearLayout box=new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18),dp(18),dp(18),dp(14));
        GradientDrawable background=new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{UiTheme.cardTop(),UiTheme.cardBottom()});
        background.setCornerRadius(dp(20));background.setStroke(dp(1),UiTheme.hairline());
        box.setBackground(background);
        box.addView(fit(text("CAPTURE NEIGHBORS",13,UiTheme.textPrimary(),true),8f,13f));
        final TextView baseLabel=fit(text("BASE  0x"+Long.toHexString(
                com.yinetsu.studio.ui.GgMemValues.alignDown(hit.address,4)),
                8.5f,UiTheme.textMuted(),false),6.5f,8.5f);
        box.addView(baseLabel);

        final ChoiceRow window=new ChoiceRow(box,"WINDOW  ± BYTES",
                new String[]{"32","64","128","256","512"},
                new int[]{32,64,128,256,512},2);
        final ChoiceRow type=new ChoiceRow(box,"DATA TYPE",
                new String[]{"BYTE","WORD","DWORD","QWORD","FLOAT"},
                new int[]{1,2,4,8,12},2);
        final ChoiceRow align=new ChoiceRow(box,"ALIGNMENT",
                new String[]{"1","2","4","8"},
                new int[]{1,2,4,8},2);
        // The sheet shows the real base that the capture will use.
        for(int i=0;i<4;i++){
            final int index=i;
            align.chips[i].setOnClickListener(v->{
                haptic();playUiSound(0);align.select(index);
                baseLabel.setText("BASE  0x"+Long.toHexString(
                        com.yinetsu.studio.ui.GgMemValues.alignDown(hit.address,align.value())));
            });
        }
        final ChoiceRow filter=new ChoiceRow(box,"FILTER",
                new String[]{"ALL","NON-ZERO","= VALUE","RANGE"},
                new int[]{0,1,2,3},0);

        final EditText valueInput=new EditText(this);
        valueInput.setHint("value  •  195 or 0x64");
        valueInput.setTextColor(UiTheme.textPrimary());
        valueInput.setHintTextColor(UiTheme.textFaint());
        valueInput.setTextSize(12f);
        valueInput.setSingleLine(true);
        valueInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        configureOverlayEditText(valueInput);
        valueInput.setBackground(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()));
        valueInput.setPadding(dp(12),dp(8),dp(12),dp(8));
        valueInput.setVisibility(View.GONE);
        LinearLayout.LayoutParams valueP=new LinearLayout.LayoutParams(-1,dp(40));valueP.topMargin=dp(6);
        box.addView(valueInput,valueP);

        final EditText nameInput=new EditText(this);
        nameInput.setText("STRUCT "+Long.toHexString(hit.address));
        nameInput.setTextColor(UiTheme.textPrimary());
        nameInput.setHintTextColor(UiTheme.textFaint());
        nameInput.setTextSize(12f);
        nameInput.setSingleLine(true);
        nameInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        configureOverlayEditText(nameInput);
        nameInput.setBackground(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()));
        nameInput.setPadding(dp(12),dp(8),dp(12),dp(8));
        box.addView(fit(text("GROUP NAME",8,UiTheme.textFaint(),true),6f,8f));
        LinearLayout.LayoutParams nameP=new LinearLayout.LayoutParams(-1,dp(40));nameP.topMargin=dp(4);
        box.addView(nameInput,nameP);

        LinearLayout actions=new LinearLayout(this);actions.setGravity(Gravity.CENTER_VERTICAL);
        TextView cancel=fit(action("CANCEL"),8f,10f);
        TextView capture=fit(action("CAPTURE"),8f,10f);
        capture.setBackground(ripple(accentFill(),UiTheme.rippleSoft()));
        capture.setTextColor(UiTheme.onAccent());
        LinearLayout.LayoutParams captureP=new LinearLayout.LayoutParams(0,dp(38),1);captureP.leftMargin=dp(8);
        actions.addView(cancel,new LinearLayout.LayoutParams(-2,dp(38)));
        actions.addView(capture,captureP);
        LinearLayout.LayoutParams actionsP=new LinearLayout.LayoutParams(-1,-2);actionsP.topMargin=dp(12);
        box.addView(actions,actionsP);

        if(promptOverlay!=null){promptOverlay.dismiss();promptOverlay=null;}
        final OverlayCard.Handle overlay=OverlayCard.show(this,box,false);
        promptOverlay=overlay;
        if(overlay==null){
            try{android.widget.Toast.makeText(this,"OVERLAY UNAVAILABLE",android.widget.Toast.LENGTH_SHORT).show();}
            catch(Throwable ignored){}
            return;
        }
        // The filter chips drive the input field: the sheet shows the field
        // that the chosen filter needs.
        final Runnable refreshFilter=new Runnable(){public void run(){
            final int mode=filter.value();
            valueInput.setVisibility(mode==2||mode==3?View.VISIBLE:View.GONE);
            valueInput.setHint(mode==3?"min … max  (e.g. 10 … 500)":"value  •  195 or 0x64");
        }};
        for(int i=0;i<4;i++){
            final int index=i;
            filter.chips[i].setOnClickListener(v->{
                haptic();playUiSound(0);filter.select(index);refreshFilter.run();});
        }
        refreshFilter.run();
        cancel.setOnClickListener(v->{overlay.dismiss();if(promptOverlay==overlay)promptOverlay=null;});
        capture.setOnClickListener(v->{
            plan.radius=window.value();
            plan.type=type.value()==1?"byte":type.value()==2?"word":type.value()==4?"dword"
                    :type.value()==8?"qword":"float";
            plan.align=align.value();
            // The capture grid starts on the selected boundary. Without this,
            // an unaligned hit shifts every DWORD slot by one byte.
            plan.base=com.yinetsu.studio.ui.GgMemValues.alignDown(hit.address,plan.align);
            plan.filter=filter.value()==1?"nonzero":filter.value()==2?"value"
                    :filter.value()==3?"range":"all";
            final String typed=valueInput.getText().toString().trim();
            if(plan.filter.equals("value")){
                plan.value=typed;
            }else if(plan.filter.equals("range")){
                // "10 … 500", "10..500", "10~500" and "10 500" all work.
                int cut=-1;
                int skip=0;
                final int dots=typed.indexOf("..");
                final int wave=typed.indexOf('~');
                final int ellipsis=typed.indexOf('…');
                if(dots>0){cut=dots;skip=2;}
                else if(wave>0){cut=wave;skip=1;}
                else if(ellipsis>0){cut=ellipsis;skip=1;}
                else{
                    final int space=typed.indexOf(' ');
                    if(space>0){cut=space;skip=1;}
                }
                if(cut>0){
                    plan.min=typed.substring(0,cut).trim();
                    plan.max=typed.substring(cut+skip).trim();
                }else{
                    plan.min=typed;
                }
            }
            final String name=nameInput.getText().toString().trim();
            plan.label=name.length()>0?name:("STRUCT "+Long.toHexString(plan.base));
            overlay.dismiss();if(promptOverlay==overlay)promptOverlay=null;
            runCapture(target,plan);
        });
    }

    /**
     * Captures the neighbours of an address and saves them as one group.
     *
     * The engine reads the window in one call when the target carries the
     * 5.4.8 engine. An older target answers with "unknown command", so the
     * app reads the same window through the block command and decodes it
     * here: the feature works on every patched game.
     */
    private void runCapture(final PatchCatalog.Target target,final CapturePlan plan){
        if(bridge==null)return;
        final int radius=Math.max(16,Math.min(4096,plan.radius));
        final int alignment=plan.align>0?plan.align
                :com.yinetsu.studio.ui.GgMemValues.width(plan.type);
        // The base and the first slot of the window share the same grid. The
        // end of the window stays where the user asked for it.
        final long alignedBase=com.yinetsu.studio.ui.GgMemValues.alignDown(plan.base,alignment);
        final long from=com.yinetsu.studio.ui.GgMemValues.alignDown(alignedBase-radius,alignment);
        final int span=(int)Math.max(16L,alignedBase+radius-from);
        plan.base=alignedBase;
        setScannerStatus("CAPTURING NEIGHBORS…",UiTheme.accentInk(accent));
        final long started=SystemClock.uptimeMillis();
        try{writeWorker.execute(new Runnable(){public void run(){
            java.util.List<AgentBridge.Hit> rows=bridge.neighbors(target.packageName,from,span,
                    plan.type,alignment,plan.value,plan.min,plan.max,plan.filter.equals("nonzero"),
                    4000L);
            String note="ENGINE";
            if(rows==null){
                // An old payload: the same window through the block command.
                final byte[] block=bridge.readBlock(target.packageName,from,span);
                rows=decodeNeighbors(block,from,span,plan.type,alignment,
                        plan.value,plan.min,plan.max,plan.filter.equals("nonzero"));
                note="FALLBACK";
            }
            final java.util.List<com.yinetsu.studio.ui.GgSavedLists.Entry> members=
                    new java.util.ArrayList<>();
            for(int i=0;i<rows.size();i++){
                final AgentBridge.Hit row=rows.get(i);
                if(row==null||row.address==0L)continue;
                final com.yinetsu.studio.ui.GgSavedLists.Entry entry=
                        new com.yinetsu.studio.ui.GgSavedLists.Entry();
                entry.label="0x"+Long.toHexString(row.address);
                entry.address=row.address;
                entry.value=row.value;
                entry.type=row.type;
                entry.frozen=false;
                entry.offset=row.address-plan.base;
                members.add(entry);
            }
            final int count=members.size();
            if(count>0){
                // The capture goes into the list the SAVED LISTS tab shows.
                com.yinetsu.studio.ui.GgSavedLists.addGroup(FloatingMenuService.this,
                        com.yinetsu.studio.ui.GgSavedLists.activeList(FloatingMenuService.this),
                        plan.label,plan.base,target.packageName,members,alignment);
            }
            final long elapsed=SystemClock.uptimeMillis()-started;
            final String source=note;
            handler.post(new Runnable(){public void run(){
                if(destroyed)return;
                if(count==0){
                    setScannerStatus("NO NEIGHBOURS FOUND  •  "+source,UiTheme.warning());
                    return;
                }
                setScannerStatus("CAPTURED "+count+" VALUES  ±"+radius+"  •  "+source
                        +"  •  "+elapsed+" ms  •  OPEN SAVED LISTS",UiTheme.positive());
            }});
        }});}catch(Throwable ignored){}
    }

    /**
     * Decodes a window of memory into typed slots.
     *
     * The fallback for a target that carries an old engine: the same rules as
     * the native neighbour capture, so both paths show the same numbers.
     */
    private java.util.List<AgentBridge.Hit> decodeNeighbors(final byte[] data,final long from,
                                                           final int span,final String type,
                                                           final int align,final String wanted,
                                                           final String min,final String max,
                                                           final boolean nonZero){
        final java.util.List<AgentBridge.Hit> out=new java.util.ArrayList<>();
        if(data==null||data.length==0)return out;
        // The same decoder as the SAVED LISTS tab: one place decides how a
        // slot is printed, so a float looks the same in both places.
        final int width=com.yinetsu.studio.ui.GgMemValues.width(type);
        final int step=align>0?align:width;
        final Long wantedValue=parseFilterNumber(wanted);
        final Long minValue=parseFilterNumber(min);
        final Long maxValue=parseFilterNumber(max);
        for(int offset=0;offset+width<=data.length&&offset<span;offset+=step){
            final long signed=com.yinetsu.studio.ui.GgMemValues.signed(data,offset,width);
            final String value=com.yinetsu.studio.ui.GgMemValues.format(data,offset,type);
            if(nonZero&&signed==0)continue;
            if(wantedValue!=null&&signed!=wantedValue)continue;
            if(minValue!=null&&signed<minValue)continue;
            if(maxValue!=null&&signed>maxValue)continue;
            out.add(new AgentBridge.Hit(from+offset,value,type));
        }
        return out;
    }

    /** Parses a filter number: decimal or 0x hex. Null when it is not a number. */
    private Long parseFilterNumber(final String text){
        if(text==null)return null;
        final String value=text.trim();
        if(value.length()==0)return null;
        try{
            if(value.startsWith("0x")||value.startsWith("0X"))
                return Long.parseLong(value.substring(2),16);
            return Long.parseLong(value);
        }catch(Throwable ignored){
            return null;
        }
    }

    /** Restores the original values captured by the last scan. */
    private void bulkRevert(final PatchCatalog.Target target,final TextView status){
        if(bridge==null)return;
        if(!importedScanHits.isEmpty()){
            bulkRevertImported(target,status);
            return;
        }
        final long started=SystemClock.uptimeMillis();
        try{writeWorker.execute(new Runnable(){public void run(){
            final String error=bridge.revertMessage(target.packageName);
            final long elapsed=SystemClock.uptimeMillis()-started;
            handler.post(new Runnable(){public void run(){
                if(destroyed||status==null)return;
                if(error.length()==0){
                    status.setText("ORIGINAL VALUES RESTORED  •  "+elapsed+" ms");
                    status.setTextColor(UiTheme.positive());
                }else{
                    status.setText(error.toUpperCase(Locale.US));
                    status.setTextColor(UiTheme.warning());
                }
            }});
        }});}catch(Throwable ignored){}
    }

    /** Restores the captured values of an imported group. */
    private void bulkRevertImported(final PatchCatalog.Target target,final TextView status){
        if(target==null||bridge==null||status==null)return;
        final java.util.List<AgentBridge.Hit> rows;
        synchronized(importedScanHits){rows=new java.util.ArrayList<>(importedScanHits);}
        if(rows.isEmpty())return;
        status.setText("RESTORING IMPORTED VALUES…");
        status.setTextColor(UiTheme.accentInk(accent));
        final long started=SystemClock.uptimeMillis();
        try{writeWorker.execute(new Runnable(){public void run(){
            final java.util.List<AgentBridge.Hit> next=new java.util.ArrayList<>();
            int restored=0;
            for(int i=0;i<rows.size();i++){
                final AgentBridge.Hit hit=rows.get(i);
                final String original=importedOriginalValues.get(hit.address);
                if(original==null){
                    next.add(hit);
                    continue;
                }
                final String error=bridge.writeValueMessage(target.packageName,
                        hit.address,original,hit.type);
                if(error.length()==0){
                    next.add(new AgentBridge.Hit(hit.address,original,hit.type));
                    restored++;
                }else{
                    next.add(hit);
                }
            }
            final int count=restored;
            final long elapsed=SystemClock.uptimeMillis()-started;
            handler.post(new Runnable(){public void run(){
                if(destroyed)return;
                synchronized(importedScanHits){
                    importedScanHits.clear();
                    importedScanHits.addAll(next);
                }
                setScanHits(next);
                setLivePage(next,next.size());
                scannerTotalHits=next.size();
                updateScannerResultCount();
                renderHitPage(target,status,next,next.size(),true);
                status.setText(count+" IMPORTED VALUE"+(count==1?"":"S")+" RESTORED  •  "+elapsed+" ms");
                status.setTextColor(count>0?UiTheme.positive():UiTheme.warning());
            }});
        }});}catch(Throwable ignored){}
    }

    /** Callback for the custom value prompt. */
    private interface ValueCallback { void onValue(String value); }

    /** Custom value dialog used by write, freeze and the bulk actions. */
    private void promptValue(final PatchCatalog.Target target,final AgentBridge.Hit hit,
                              final String type,final boolean write){
        promptInput(write?"WRITE VALUE":"FREEZE VALUE","0x"+Long.toHexString(hit.address),
                hit.value,"value",new ValueCallback(){
            public void onValue(String value){applyValue(target,hit.address,value,type,write);}});
    }

    /** The custom animated input dialog. No stock Android dialog is used. */
    private void promptInput(final String title,final String subtitle,final String initial,
                              final String hint,final ValueCallback callback){
        final EditText input=new EditText(this);
        if(initial!=null)input.setText(initial);
        input.setHint(hint);
        input.setTextColor(UiTheme.textPrimary());
        input.setHintTextColor(UiTheme.textFaint());
        input.setTextSize(14f);
        input.setSingleLine(true);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        configureOverlayEditText(input);
        input.setBackground(pill(UiTheme.chipBg(),12,UiTheme.chipStroke()));
        input.setPadding(dp(12),dp(8),dp(12),dp(8));

        LinearLayout box=new LinearLayout(this);box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18),dp(18),dp(18),dp(14));
        GradientDrawable background=new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{UiTheme.cardTop(),UiTheme.cardBottom()});
        background.setCornerRadius(dp(20));background.setStroke(dp(1),UiTheme.hairline());
        box.setBackground(background);
        box.addView(fit(text(title,13,UiTheme.textPrimary(),true),8f,13f));
        if(subtitle!=null&&subtitle.length()>0)
            box.addView(fit(text(subtitle,8.5f,UiTheme.textMuted(),false),6.5f,8.5f));
        LinearLayout.LayoutParams inputP=new LinearLayout.LayoutParams(-1,dp(42));inputP.topMargin=dp(10);
        box.addView(input,inputP);

        LinearLayout actions=new LinearLayout(this);actions.setGravity(Gravity.CENTER_VERTICAL);
        TextView cancel=fit(action("CANCEL"),8f,10f);
        TextView confirm=fit(action("APPLY"),8f,10f);
        confirm.setBackground(ripple(accentFill(),UiTheme.rippleSoft()));
        confirm.setTextColor(UiTheme.onAccent());
        LinearLayout.LayoutParams confirmP=new LinearLayout.LayoutParams(0,dp(38),1);confirmP.leftMargin=dp(8);
        actions.addView(cancel,new LinearLayout.LayoutParams(-2,dp(38)));
        actions.addView(confirm,confirmP);
        LinearLayout.LayoutParams actionsP=new LinearLayout.LayoutParams(-1,-2);actionsP.topMargin=dp(10);
        box.addView(actions,actionsP);

        // A Service owns no window token, so a stock Dialog here dies with
        // BadTokenException. The prompt is hosted in an overlay window instead.
        if(promptOverlay!=null){promptOverlay.dismiss();promptOverlay=null;}
        final OverlayCard.Handle overlay=OverlayCard.show(this,box,false);
        promptOverlay=overlay;
        if(overlay==null){
            android.util.Log.w("YinetsuGuardian","prompt overlay refused");
            try{android.widget.Toast.makeText(this,"OVERLAY UNAVAILABLE",android.widget.Toast.LENGTH_SHORT).show();}
            catch(Throwable ignored){}
            return;
        }
        cancel.setOnClickListener(v->{overlay.dismiss();if(promptOverlay==overlay)promptOverlay=null;});
        confirm.setOnClickListener(v->{
            String value=input.getText().toString().trim();
            if(value.length()==0){input.setText("");return;}
            overlay.dismiss();if(promptOverlay==overlay)promptOverlay=null;
            callback.onValue(value);
        });
        // The overlay window owns the focus, so the keyboard has to be asked for.
        input.requestFocus();
        handler.postDelayed(new Runnable(){public void run(){
            try{
                InputMethodManager imm=(InputMethodManager)getSystemService(INPUT_METHOD_SERVICE);
                if(imm!=null)imm.showSoftInput(input,InputMethodManager.SHOW_IMPLICIT);
            }catch(Throwable ignored){}
        }},180);
    }

    /** Updates one imported row after a direct WRITE. */
    private void updateImportedValue(final long address,final String value){
        if(importedScanHits.isEmpty())return;
        final java.util.List<AgentBridge.Hit> next=new java.util.ArrayList<>();
        boolean changed=false;
        synchronized(importedScanHits){
            for(int i=0;i<importedScanHits.size();i++){
                final AgentBridge.Hit hit=importedScanHits.get(i);
                if(hit.address==address){
                    next.add(new AgentBridge.Hit(hit.address,value,hit.type));
                    changed=true;
                }else{
                    next.add(hit);
                }
            }
        }
        if(!changed)return;
        synchronized(importedScanHits){
            importedScanHits.clear();
            importedScanHits.addAll(next);
        }
        setScanHits(next);
        setLivePage(next,next.size());
        scannerTotalHits=next.size();
                updateScannerResultCount();
        if(scannerStatus!=null)renderHitPage(scannerTarget,scannerStatus,next,next.size(),true);
    }

    /** Pushes a new value into the target process. */
    private void applyValue(final PatchCatalog.Target target,final long address,final String value,
                            final String type,final boolean write){
        if(bridge==null)return;
        // A freeze rewrites the value every 8 ms: a game writes its own value
        // every frame (16 ms at 60 FPS), so the old 80 ms freeze lost that race
        // every time and the value in the game never changed.
        final int freezeInterval=8;
        final long started=SystemClock.uptimeMillis();
        // The panel reacts in the same frame: the user knows the tap landed
        // before the agent even answers.
        setScannerStatus(write?"WRITING…":"FREEZING…",UiTheme.accentInk(accent));
        try{writeWorker.execute(new Runnable(){public void run(){
            final String error=write
                    ?bridge.writeValueMessage(target.packageName,address,value,type)
                    :bridge.freezeMessage(target.packageName,address,value,type,freezeInterval);
            final long elapsed=SystemClock.uptimeMillis()-started;
            handler.post(new Runnable(){public void run(){
                if(destroyed)return;
                if(error.length()==0){
                    if(write)updateImportedValue(address,value);
                    // The success is INLINE. A modal card on top of the value
                    // made a two millisecond write feel like a slow flow.
                    setScannerStatus((write?"VALUE WRITTEN  •  ":"VALUE FROZEN  •  ")
                            +value+"  @ 0x"+Long.toHexString(address)+"  •  "+elapsed+" ms",
                            UiTheme.positive());
                    haptic();
                }else{
                    setScannerStatus("ACTION FAILED  •  "+error.toUpperCase(Locale.US),UiTheme.warning());
                    YinetsuDialogs.result(FloatingMenuService.this,"ACTION FAILED",
                            error,false,"CLOSE",null);
                }
            }});
        }});}catch(Throwable ignored){}
    }
    private void settingsTab(){ installationSection(); effectsTab(); motionTab(); styleTab(); }

    /**
     * The installation mode of the app.
     *
     * NORMAL opens the Android package installer (the system popup).
     * SHIZUKU installs silently with the shell of Shizuku: no popup, the
     * patched APK is applied in the background. When Shizuku is not running
     * the app falls back to the system installer instead of failing.
     */
    private void installationSection(){
        section("INSTALLATION","HOW THE PATCHED APKS ARE INSTALLED");
        LinearLayout card=cardBox();
        LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout labels=new LinearLayout(this);labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text("Installation mode",12,UiTheme.textPrimary(),true));
        final TextView state=text(com.yinetsu.studio.install.ApkInstaller.statusText(this),
                8,UiTheme.textMuted(),false);
        state.setPadding(0,dp(3),0,0);
        labels.addView(state);
        row.addView(labels,new LinearLayout.LayoutParams(0,-2,1));
        card.addView(row);

        LinearLayout modes=new LinearLayout(this);modes.setGravity(Gravity.CENTER_VERTICAL);
        final int current=com.yinetsu.studio.install.ApkInstaller.mode(this);
        TextView normal=fit(action("NORMAL"),6f,9.5f);
        TextView shizuku=fit(action("SHIZUKU"),6f,9.5f);
        if(current==com.yinetsu.studio.install.ApkInstaller.MODE_NORMAL){
            normal.setBackground(ripple(accentFill(),UiTheme.rippleSoft()));
            normal.setTextColor(UiTheme.onAccent());
        }else{
            shizuku.setBackground(ripple(accentFill(),UiTheme.rippleSoft()));
            shizuku.setTextColor(UiTheme.onAccent());
        }
        LinearLayout.LayoutParams normalP=new LinearLayout.LayoutParams(0,dp(38),1);
        normalP.setMargins(0,0,dp(4),0);
        modes.addView(normal,normalP);
        LinearLayout.LayoutParams shizukuP=new LinearLayout.LayoutParams(0,dp(38),1);
        shizukuP.setMargins(dp(4),0,0,0);
        modes.addView(shizuku,shizukuP);
        LinearLayout.LayoutParams modesP=new LinearLayout.LayoutParams(-1,-2);modesP.topMargin=dp(10);
        card.addView(modes,modesP);

        TextView hint=text("SHIZUKU  •  silent install, no Android popup.\n"
                +"NORMAL  •  the system installer opens and asks.",8,UiTheme.textFaint(),false);
        hint.setPadding(0,dp(8),0,0);
        card.addView(hint);

        normal.setOnClickListener(v->{haptic();playUiSound(1);
            com.yinetsu.studio.install.ApkInstaller.setMode(this,
                    com.yinetsu.studio.install.ApkInstaller.MODE_NORMAL);
            setScannerStatus("INSTALL MODE  •  NORMAL",UiTheme.positive());
            rebuildSettingsTab();});
        shizuku.setOnClickListener(v->{haptic();playUiSound(1);
            com.yinetsu.studio.install.ApkInstaller.setMode(this,
                    com.yinetsu.studio.install.ApkInstaller.MODE_SHIZUKU);
            final boolean ready=com.yinetsu.studio.install.ApkInstaller.shizukuReady();
            setScannerStatus(ready?"INSTALL MODE  •  SHIZUKU (SILENT READY)"
                    :"INSTALL MODE  •  SHIZUKU (NOT READY)",ready?UiTheme.positive():UiTheme.warning());
            if(!ready)requestShizukuAccess();
            rebuildSettingsTab();});
    }

    /**
     * Explains the Shizuku state when the mode is switched on here.
     *
     * The permission dialog itself belongs to an Activity, so it is raised by
     * the Yinetsu Patcher (the button next to LIGHT). The overlay only tells
     * the truth about the current state.
     */
    private void requestShizukuAccess(){
        try{
            if(com.yinetsu.studio.install.ApkInstaller.shizukuRunning()){
                setScannerStatus("SHIZUKU IS RUNNING  •  GRANT THE PERMISSION IN THE PATCHER",
                        UiTheme.accentInk(accent));
            }else{
                setScannerStatus("SHIZUKU IS NOT RUNNING  •  NORMAL MODE WILL BE USED",
                        UiTheme.warning());
            }
        }catch(Throwable ignored){}
    }

    /** Rebuilds the settings tab so the mode chips show the new state. */
    private void rebuildSettingsTab(){
        if(selectedTab!=5)return;
        LinearLayout tab=tabViews[5];
        if(tab==null)return;
        tab.removeAllViews();
        currentTab=tab;
        try{settingsTab();}finally{currentTab=null;}
    }
    private void tintSeek(SeekBar seek){
        seek.setProgressTintList(ColorStateList.valueOf(accent));
        seek.setThumbTintList(ColorStateList.valueOf(accent));
    }
    private void retintAccentViews(){
        for(int i=0;i<accentTexts.size();i++){TextView t=accentTexts.get(i);if(t!=null)t.setTextColor(UiTheme.accentInk(accent));}
        for(int i=0;i<accentRails.size();i++){View v=accentRails.get(i);if(v!=null)v.setBackground(pill(accentFillColor(),2,0));}
        for(int i=0;i<accentSwitches.size();i++){ToggleView sw=accentSwitches.get(i);if(sw!=null)sw.setAccent(accentFillColor());}
        for(int i=0;i<accentSeeks.size();i++){SeekBar s=accentSeeks.get(i);if(s!=null)tintSeek(s);}
    }
    private void section(String title,String subtitle){
        LinearLayout target=currentTab!=null?currentTab:panelBody;
        LinearLayout head=new LinearLayout(this);head.setGravity(Gravity.CENTER_VERTICAL);
        View rail=new View(this);rail.setBackground(pill(accent,2,0));accentRails.add(rail);
        head.addView(rail,new LinearLayout.LayoutParams(dp(3),dp(16)));
        TextView h=text(title,15,UiTheme.textPrimary(),true);h.setLetterSpacing(.03f);
        LinearLayout.LayoutParams hp=new LinearLayout.LayoutParams(-2,-2);hp.leftMargin=dp(8);
        head.addView(h,hp);target.addView(head);
        TextView s=text(subtitle,8.5f,UiTheme.textFaint(),true);s.setLetterSpacing(.12f);
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.bottomMargin=dp(11);p.topMargin=dp(3);target.addView(s,p);
    }
    private LinearLayout cardBox(){LinearLayout target=currentTab!=null?currentTab:panelBody;
        LinearLayout c=new LinearLayout(this);c.setOrientation(LinearLayout.VERTICAL);c.setPadding(dp(14),dp(13),dp(14),dp(13));
        c.setBackground(glass(UiTheme.cardTop(),UiTheme.cardBottom(),18,UiTheme.hairline()));
        c.setClipChildren(false); c.setClipToPadding(false); c.setElevation(dp(2));
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.bottomMargin=dp(10);target.addView(c,p);return c;}
    private void homeTab(){
        section("DASHBOARD","LIVE DEVICE AND INTERFACE STATUS");
        LinearLayout hero=cardBox();TextView status=text("●  VISUAL ENGINE ACTIVE",10,UiTheme.accentInk(accent),true);accentTexts.add(status);hero.addView(status);
        clockView=text("--:--:--",27,UiTheme.textPrimary(),true);clockView.setLetterSpacing(.03f);
        LinearLayout.LayoutParams clockP=new LinearLayout.LayoutParams(-1,-2);clockP.topMargin=dp(6);hero.addView(clockView,clockP);
        batteryView=text("BATTERY  •  CHECKING",9,UiTheme.textDim(),false);hero.addView(batteryView);
        LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);row.setClipChildren(false);row.setClipToPadding(false);
        modeMetric=metric(row,"PANEL",modeLabel());
        themeMetric=metric(row,"ACCENT",themeName());
        uiMetric=metric(row,"UI",UiTheme.modeName());
        hero.addView(row,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout session=cardBox();sessionView=text("SESSION  •  00:00",12,UiTheme.textPrimary(),true);session.addView(sessionView);
        TextView note=text("All controls here affect the Yinetsu overlay only.",9,UiTheme.textMuted(),false);
        (currentTab!=null?currentTab:panelBody).addView(note);
    }
    /** The old ENGINE tab now lives inside SYSTEM as a diagnostics block. */
    private void nativeCoreSection(){
        section("DIAGNOSTICS","NATIVE CORE STATUS");
        LinearLayout core=cardBox();
        boolean loaded=NativeBridge.isLoaded();
        engineStatus=text(loaded?"●  NATIVE CORE ONLINE":"○  NATIVE CORE OFFLINE",10,loaded?UiTheme.positive():UiTheme.accentInk(accent),true);
        accentTexts.add(engineStatus);core.addView(engineStatus);
        engineDetail=text(loaded?NativeBridge.buildInfo():"Native library is not packaged in this build",8.5f,UiTheme.textMuted(),false);
        engineDetail.setPadding(0,dp(7),0,0);core.addView(engineDetail);
        LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);row.setBaselineAligned(false);
        metric(row,"ABI",NativeBridge.supportedAbi());
        metric(row,"PID",loaded?String.valueOf(NativeBridge.pid()):"—");
        LinearLayout.LayoutParams rowP=new LinearLayout.LayoutParams(-1,-2);rowP.topMargin=dp(8);core.addView(row,rowP);
        TextView probe=fit(action("RUN CAPABILITY PROBE"),8f,11f);
        LinearLayout.LayoutParams probeP=new LinearLayout.LayoutParams(-1,-2);probeP.topMargin=dp(12);core.addView(probe,probeP);
        probe.setOnClickListener(v->{haptic();playUiSound(0);runEngineProbe();});

        LinearLayout access=cardBox();
        access.addView(text("ACCESS MODEL",10,UiTheme.textPrimary(),true));
        access.addView(fit(text("STOCK APP  •  own UID and explicitly sandboxed targets only",8.5f,UiTheme.textMuted(),false),6.5f,8.5f));
        access.addView(fit(text("PATCHED TARGET  •  the injected agent scans its own process memory",8.5f,UiTheme.textMuted(),false),6.5f,8.5f));
        access.addView(fit(text("The .so accelerates maps, process_vm I/O, and scanning; it does not bypass Android isolation.",8.5f,UiTheme.textMuted(),false),6.5f,8.5f));

        LinearLayout targets=cardBox();
        targets.addView(text("TARGET DISCOVERY",10,UiTheme.textPrimary(),true));
        engineTargets=text("Run discovery to list visible same-UID processes.",8.5f,UiTheme.textMuted(),false);
        engineTargets.setPadding(0,dp(8),0,dp(10));targets.addView(engineTargets);
        TextView discover=fit(action("LIST SAME-UID TARGETS"),8f,11f);
        discover.setOnClickListener(v->{haptic();playUiSound(0);scanEngineTargets();});
        targets.addView(discover);
    }

    private void ensureNativeFixture(){
        try{startService(new Intent(this,NativeFixtureService.class));}catch(Throwable ignored){}
    }

    private void runEngineProbe(){
        if(engineStatus==null||engineDetail==null)return;
        if(!NativeBridge.isLoaded()){
            engineStatus.setText("○  NATIVE CORE OFFLINE");engineStatus.setTextColor(accent);
            engineDetail.setText(NativeBridge.loadError());return;
        }
        engineStatus.setText("●  PROBING NATIVE CORE");engineStatus.setTextColor(accent);
        engineDetail.setText("Starting the same-UID fixture and checking process_vm access…");
        ensureNativeFixture();
        handler.postDelayed(new Runnable(){public void run(){
            try{systemWorker.execute(new Runnable(){public void run(){
                NativeBridge.Result self=NativeBridge.selfTest();
                NativeBridge.Result maps=NativeBridge.mapSummary(NativeBridge.pid());
                NativeBridge.Result fixture=null;
                for(NativeBridge.ProcessInfo process:NativeBridge.processSnapshot()){
                    if(process.sameUid&&process.name.contains(":nativefixture")){
                        fixture=NativeBridge.probeProcess(process.pid);break;
                    }
                }
                final NativeBridge.Result fixtureResult=fixture;
                handler.post(new Runnable(){public void run(){
                    if(destroyed||engineStatus==null||engineDetail==null)return;
                    if(self.ok()&&fixtureResult!=null&&fixtureResult.ok()){
                        engineStatus.setText("●  CORE + SAME-UID VERIFIED");engineStatus.setTextColor(UiTheme.positive());
                        engineDetail.setText(self.detail+"  •  fixture "+fixtureResult.detail+"  •  maps "+maps.detail);
                    }else if(self.ok()){
                        engineStatus.setText("●  NATIVE CORE VERIFIED / FIXTURE PENDING");engineStatus.setTextColor(accent);
                        engineDetail.setText(self.detail+"  •  maps "+maps.detail);
                    }else{
                        engineStatus.setText("●  NATIVE CORE LOADED / ACCESS LIMITED");engineStatus.setTextColor(accent);
                        engineDetail.setText(self.detail);
                    }
                }});
            }});}catch(Throwable ignored){engineDetail.setText("Native probe worker unavailable.");}
        }},350);
    }

    private void scanEngineTargets(){
        if(engineStatus==null||engineTargets==null)return;
        if(!NativeBridge.isLoaded()){
            engineTargets.setText("Native library is not packaged in this build.");return;
        }
        engineStatus.setText("●  SCANNING TARGETS");engineStatus.setTextColor(accent);
        engineTargets.setText("Reading /proc and checking visible map entries…");
        ensureNativeFixture();
        handler.postDelayed(new Runnable(){public void run(){
            try{systemWorker.execute(new Runnable(){public void run(){
                java.util.List<NativeBridge.ProcessInfo> processes=NativeBridge.processSnapshot();
                int sameUid=0;StringBuilder rows=new StringBuilder();
                for(NativeBridge.ProcessInfo process:processes){
                    if(!process.sameUid)continue;
                    sameUid++;
                    if(rows.length()>0)rows.append('\n');
                    rows.append(process.name).append("  •  pid ").append(process.pid);
                    if(rows.length()>900)break;
                }
                final int count=sameUid;
                handler.post(new Runnable(){public void run(){
                    if(destroyed||engineStatus==null||engineTargets==null)return;
                    engineStatus.setText("●  TARGET DISCOVERY READY");engineStatus.setTextColor(UiTheme.positive());
                    engineTargets.setText(count+" same-UID process"+(count==1?"":"es")+" visible"+(rows.length()==0?"":".\n"+rows));
                }});
            }});}catch(Throwable ignored){engineTargets.setText("Native target worker unavailable.");}
        }},350);
    }

    private TextView metric(LinearLayout parent,String label,String value){LinearLayout c=new LinearLayout(this);c.setOrientation(LinearLayout.VERTICAL);c.setPadding(dp(10),dp(9),dp(10),dp(9));
        c.setBackground(glass(UiTheme.metricTop(),UiTheme.metricBottom(),12,UiTheme.hairline()));
        TextView a=fit(text(label,7.5f,UiTheme.textFaint(),true),5.5f,7.5f);a.setLetterSpacing(.06f);
        TextView b=fit(text(value,11,UiTheme.accentInk(accent),true),7f,11f);b.setLetterSpacing(.02f);accentTexts.add(b);
        c.addView(a);c.addView(b);
        c.setMinimumWidth(0);c.setClipChildren(false);c.setClipToPadding(false);
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-2,1);p.setMargins(dp(4),dp(8),dp(4),0);parent.addView(c,p);return b;}
    private String themeName(){if(accent==Color.WHITE)return "WHITE";if(accent==Color.rgb(70,160,255))return "BLUE";if(accent==Color.rgb(255,83,95))return "RED";return "YELLOW";}
    private void effectsTab(){
        section("VISUAL ENGINE","TOGGLE REAL-TIME INTERFACE EFFECTS");
        addSwitch("Edge glow","Accent-colored panel outline",glow,v->{glow=v;applyAccent();});
        addSwitch("Session timer","Display elapsed session time",timerEnabled,v->{timerEnabled=v;if(sessionView!=null)sessionView.setVisibility(v?View.VISIBLE:View.GONE);savePreferences();});
        addSwitch("Interface sounds","Soft click, switch and slider feedback",soundEnabled,v->{soundEnabled=v;savePreferences();if(v)playUiSound(2);});
    }
    /** Every animated surface lives here and is driven by one global motion rate. */
    private void motionTab(){
        section("MOTION","ANIMATED EFFECTS AND GLOBAL SPEED");
        addSwitch("Ambient particles","Floating particles with drift motion",particles,v->{particles=v;refreshAmbient();});
        addSwitch("Grid field","Subtle animated technical grid",grid,v->{grid=v;refreshAmbient();});
        addSwitch("Scanline sweep","Moving horizontal light sweep",scanline,v->{scanline=v;refreshAmbient();});
        addSwitch("Aurora wash","Slow gradient glow behind the panel",aurora,v->{aurora=v;refreshAmbient();});
        addSwitch("Particle mesh","Fine links between nearby particles",mesh,v->{mesh=v;refreshAmbient();});
        addSwitch("Orbit rings","Rotating orbital accent rings",orbitRings,v->{orbitRings=v;refreshAmbient();});
        addSwitch("Spectrum floor","Animated visualizer bars at the base",spectrum,v->{spectrum=v;refreshAmbient();});
        addSwitch("Running ticker","Scrolling status strip",ticker,v->{ticker=v;if(tickerView!=null)tickerView.setVisibility(v?View.VISIBLE:View.GONE);if(v)startTicker();else stopTicker();savePreferences();});
        addSwitch("Reduced motion","Calmer movement and shorter transitions",compactMotion,v->{compactMotion=v;applyMotionMode();savePreferences();});
        addMotionSpeedControl();
    }
    private void addMotionSpeedControl(){
        LinearLayout c=cardBox();
        LinearLayout header=new LinearLayout(this);header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title=text("MOTION SPEED",9,UiTheme.textPrimary(),true);
        TextView value=text(String.format(Locale.US,"%.1f×",motionSpeed),10,UiTheme.accentInk(accent),true);
        value.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);accentTexts.add(value);
        motionSpeedValue=value;
        header.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        header.addView(value,new LinearLayout.LayoutParams(-2,-2));
        c.addView(header);
        TextView hint=text("0.5×  •  CALM                             3.0×  •  HYPER",7.5f,UiTheme.textMuted(),false);
        LinearLayout.LayoutParams hp=new LinearLayout.LayoutParams(-1,-2);hp.topMargin=dp(5);c.addView(hint,hp);
        MotionSpeedRail rail=new MotionSpeedRail(value);
        LinearLayout.LayoutParams rp=new LinearLayout.LayoutParams(-1,dp(34));rp.topMargin=dp(4);rp.bottomMargin=dp(1);c.addView(rail,rp);
    }

    private void applyMotionMode(){
        // The ticker is a readable status strip, so reduced motion must never hide or stop it.
        // It keeps scrolling in both modes: brisk in normal mode and gentler in reduced-motion mode.
        if(panelVisible && ticker)startTicker();
        if(compactMotion){
            if(bubbleHalo!=null)bubbleHalo.animate().cancel();
            if(ambientView!=null)ambientView.setLowMotion(true);
        }else{
            if(bubbleHalo!=null)pulseHalo();
            if(ambientView!=null)ambientView.setLowMotion(false);
        }
    }
    /** One rate for every animated surface: ticker, ambient layers, pulses, panel transitions. */
    private long motionMs(long base){
        float factor=compactMotion?0.55f:1f;
        long value=(long)(base*factor/Math.max(0.25f,motionSpeed));
        return Math.max(40L,value);
    }
    /** Re-applies the motion rate to everything that is already running. */
    private void applyMotionSpeed(){
        if(panelVisible&&ticker)startTicker();
        if(ambientView!=null){ambientView.setLowMotion(compactMotion);ambientView.invalidate();}
        if(bubbleHalo!=null){bubbleHalo.animate().cancel();if(!compactMotion)pulseHalo();}
        if(bubbleSonar!=null){bubbleSonar.animate().cancel();startSonar();}
    }
    private void refreshAmbient(){if(ambientView!=null){ambientView.setVisibility((particles||grid||scanline||aurora||mesh||orbitRings||spectrum)?View.VISIBLE:View.GONE);ambientView.invalidate();}savePreferences();}
    private interface BoolAction{void change(boolean value);}
    private void addSwitch(String title,String desc,boolean initial,BoolAction action){
        LinearLayout c=cardBox();LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);
        row.setClipChildren(false);row.setClipToPadding(false);
        LinearLayout labels=new LinearLayout(this);labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text(title,12,UiTheme.textPrimary(),true));labels.addView(text(desc,8,UiTheme.textMuted(),false));
        row.addView(labels,new LinearLayout.LayoutParams(0,-2,1));
        ToggleView toggle=new ToggleView(initial);LinearLayout.LayoutParams tp=new LinearLayout.LayoutParams(dp(54),dp(32));
        tp.leftMargin=dp(8);row.addView(toggle,tp);
        c.addView(row);accentSwitches.add(toggle);
        toggle.setOnClickListener(v->{boolean value=!toggle.isChecked();toggle.setChecked(value,true);haptic();action.change(value);playUiSound(value?2:3);});
    }
    private void styleTab(){
        section("APPEARANCE LAB","THEME, ACCENT, TRANSPARENCY AND PRESETS");
        LinearLayout themeCard=cardBox();
        LinearLayout themeRow=new LinearLayout(this);themeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout themeLabels=new LinearLayout(this);themeLabels.setOrientation(LinearLayout.VERTICAL);
        themeLabels.addView(text("Dark mode",12,UiTheme.textPrimary(),true));
        themeLabels.addView(text("Switch the entire Yinetsu Guardian interface between light and dark",8,UiTheme.textMuted(),false));
        themeRow.addView(themeLabels,new LinearLayout.LayoutParams(0,-2,1));
        ToggleView themeToggle=new ToggleView(UiTheme.isDark());
        LinearLayout.LayoutParams themeToggleP=new LinearLayout.LayoutParams(dp(54),dp(32));themeToggleP.leftMargin=dp(8);
        themeRow.addView(themeToggle,themeToggleP);
        themeCard.addView(themeRow);
        accentSwitches.add(themeToggle);
        themeToggle.setOnClickListener(v->{boolean value=!themeToggle.isChecked();themeToggle.setChecked(value,true);haptic();playUiSound(value?2:3);setDarkMode(value);});
        LinearLayout opacity=cardBox();opacity.addView(text("PANEL OPACITY",10,UiTheme.textPrimary(),true));
        TextView val=text(""+(alpha*100/255)+"%",9,UiTheme.accentInk(accent),true);accentTexts.add(val);
        val.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);
        LinearLayout valueRow=new LinearLayout(this);valueRow.setGravity(Gravity.CENTER_VERTICAL);
        valueRow.addView(text("TRANSPARENCY LEVEL",8,UiTheme.textFaint(),true),new LinearLayout.LayoutParams(0,-2,1));
        valueRow.addView(val,new LinearLayout.LayoutParams(-2,-2));opacity.addView(valueRow);
        OpacityRail rail=new OpacityRail(val);LinearLayout.LayoutParams rp=new LinearLayout.LayoutParams(-1,dp(30));
        rp.topMargin=dp(9);rp.bottomMargin=dp(3);opacity.addView(rail,rp);
        TextView reset=fit(action("RESTORE DEFAULT LOOK"),8f,11f);LinearLayout.LayoutParams resetP=new LinearLayout.LayoutParams(-1,-2);resetP.topMargin=dp(4);opacity.addView(reset,resetP);
        reset.setOnClickListener(v->{haptic();playUiSound(2);accent=Color.rgb(255,211,55);alpha=244;particles=true;grid=true;scanline=true;aurora=true;mesh=true;orbitRings=false;spectrum=false;glow=true;ticker=true;timerEnabled=true;compactMotion=false;motionSpeed=1.0f;if(motionSpeedValue!=null)motionSpeedValue.setText(String.format(Locale.US,"%.1f×",motionSpeed));refreshAmbient();savePreferences();applyAccent();applyMotionSpeed();});
        LinearLayout colors=cardBox();TextView presetsTitle=text("COLOR PRESETS",10,UiTheme.accentInk(accent),true);accentTexts.add(presetsTitle);colors.addView(presetsTitle);
        int[] palette={Color.rgb(255,211,55),Color.rgb(70,160,255),Color.rgb(255,83,95),Color.WHITE};String[] labels={"YELLOW","BLUE","RED","WHITE"};
        // Two rows of two: four wide pixel-font labels in one row overflow the panel and the last one gets cut.
        LinearLayout presetGrid=new LinearLayout(this);presetGrid.setOrientation(LinearLayout.VERTICAL);
        presetGrid.setClipChildren(false);presetGrid.setClipToPadding(false);
        presetGrid.setPadding(dp(1),dp(2),dp(1),dp(5));
        for(int g=0;g<2;g++){
            LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);
            row.setClipChildren(false);row.setClipToPadding(false);row.setWeightSum(2f);
            for(int k=0;k<2;k++){
                final int i=g*2+k;final int color=palette[i];final String label=labels[i];
                TextView b=fit(action(label),6f,8.5f);b.setTextSize(8.5f);b.setTextColor(color);
                b.setGravity(Gravity.CENTER);b.setMinWidth(0);b.setMinHeight(dp(48));
                b.setLetterSpacing(0f);b.setPadding(dp(4),dp(9),dp(4),dp(9));
                b.setBackground(ripple(pill(UiTheme.presetTileBg(),13,tint(UiTheme.accentInk(color),105)),tint(color,42)));
                LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,dp(54),1);p.setMargins(dp(4),dp(7),dp(4),0);row.addView(b,p);
                b.setOnClickListener(v->{haptic();playUiSound(2);final int sy=panelScroll!=null?panelScroll.getScrollY():-1;accent=color;savePreferences();applyAccentColor();
                    if(panelScroll!=null)panelScroll.post(new Runnable(){public void run(){android.util.Log.d("YinetsuPerf","accentTap "+label+" scrollY "+sy+"->"+panelScroll.getScrollY());}});});
            }
            presetGrid.addView(row,new LinearLayout.LayoutParams(-1,-2));
        }
        colors.addView(presetGrid);
    }
    /** Custom capsule toggle: no platform switch thumb, text gutter, or oversized circular knob. */
    private final class ToggleView extends View {
        private boolean checked; private int color=accent; private float position;
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        private ValueAnimator animator;
        ToggleView(boolean value){super(FloatingMenuService.this);color=accentFillColor();checked=value;position=value?1f:0f;
            setClickable(true);setFocusable(true);setContentDescription("Toggle setting");
        }
        boolean isChecked(){return checked;}
        void setAccent(int c){color=c;invalidate();}
        void setChecked(boolean value,boolean animate){checked=value;
            if(animator!=null)animator.cancel();
            float target=value?1f:0f;
            if(animate&&!compactMotion){animator=ValueAnimator.ofFloat(position,target);animator.setDuration(motionMs(190));
                animator.setInterpolator(new DecelerateInterpolator());animator.addUpdateListener(a->{position=(Float)a.getAnimatedValue();invalidate();});animator.start();}
            else{position=target;invalidate();}
            setContentDescription(value?"Enabled":"Disabled");
        }
        @Override protected void onDraw(Canvas c){super.onDraw(c);float w=getWidth(),h=getHeight();
            float trackH=dp(23),left=dp(2),right=w-dp(2),top=(h-trackH)/2f;
            p.setStyle(Paint.Style.FILL);p.setColor(checked?tint(color,58):UiTheme.trackOff());
            c.drawRoundRect(left,top,right,top+trackH,trackH/2,trackH/2,p);
            p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(dp(1));p.setColor(checked?tint(color,210):UiTheme.trackOffStroke());
            c.drawRoundRect(left,top,right,top+trackH,trackH/2,trackH/2,p);p.setStyle(Paint.Style.FILL);
            float segmentW=dp(21),cx=left+dp(3)+position*(right-left-segmentW-dp(6));
            p.setColor(checked?color:UiTheme.knobOff());
            c.drawRoundRect(cx,top+dp(3),cx+segmentW,top+trackH-dp(3),dp(8),dp(8),p);
            if(checked){p.setColor(Color.WHITE);p.setAlpha(210);c.drawCircle(cx+segmentW/2,top+trackH/2,dp(2),p);}
        }
    }
    /** Flat precision rail with a rectangular indicator; deliberately no circular thumb. */
    private final class OpacityRail extends View {
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        private float progress=(alpha-120)/135f;
        private int lastBucket=-1; private final TextView valueLabel;
        OpacityRail(TextView label){super(FloatingMenuService.this);valueLabel=label;setContentDescription("Panel opacity");}
        private void update(float x){float pad=dp(3),usable=Math.max(1,getWidth()-pad*2);
            progress=Math.max(0,Math.min(1,(x-pad)/usable));alpha=120+Math.round(135*progress);
            int pct=alpha*100/255;if(valueLabel!=null)valueLabel.setText(pct+"%");
            applyAlpha();invalidate();savePreferences();
            int bucket=(int)(progress*20);if(bucket!=lastBucket){lastBucket=bucket;playUiSound(1);}
        }
        @Override protected void onDraw(Canvas c){super.onDraw(c);float pad=dp(3),cy=getHeight()/2f;
            float end=getWidth()-pad,track=dp(5),left=pad+track/2;
            p.setStyle(Paint.Style.FILL);p.setColor(UiTheme.railTrack());
            c.drawRoundRect(left,cy-track/2,end-track/2,cy+track/2,track/2,track/2,p);
            float x=left+(end-left-track/2)*progress;
            p.setColor(tint(colorForRail(),90));c.drawRoundRect(left,cy-track/2,x,cy+track/2,track/2,track/2,p);
            p.setColor(colorForRail());c.drawRoundRect(x-dp(1),cy-dp(10),x+dp(1),cy+dp(10),dp(1),dp(1),p);
            p.setColor(UiTheme.railMarker());p.setAlpha(220);c.drawRect(x-dp(1),cy-dp(3),x+dp(1),cy+dp(3),p);
        }
        private int colorForRail(){return accent;}
        @Override public boolean onTouchEvent(MotionEvent e){if(e.getActionMasked()==MotionEvent.ACTION_DOWN||e.getActionMasked()==MotionEvent.ACTION_MOVE){if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);update(e.getX());return true;}
            if(e.getActionMasked()==MotionEvent.ACTION_UP){update(e.getX());playUiSound(2);performClick();return true;}return true;}
        @Override public boolean performClick(){super.performClick();return true;}
    }

    /** Slim precision rail for the global motion rate; intentionally uses no circular thumb. */
    private final class MotionSpeedRail extends View {
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextView label;
        private float progress=(motionSpeed-0.5f)/2.5f;
        private int lastBucket=-1;
        MotionSpeedRail(TextView value){super(FloatingMenuService.this);label=value;setContentDescription("Motion speed");}
        private void update(float x,boolean commit){
            float pad=dp(4),usable=Math.max(1,getWidth()-pad*2);
            progress=Math.max(0f,Math.min(1f,(x-pad)/usable));
            motionSpeed=0.5f+progress*2.5f;
            if(label!=null)label.setText(String.format(Locale.US,"%.1f×",motionSpeed));
            invalidate();
            int bucket=Math.round(progress*24f);
            if(bucket!=lastBucket){lastBucket=bucket;playUiSound(1);}
            if(ambientView!=null)ambientView.invalidate();
            if(commit){savePreferences();applyMotionSpeed();playUiSound(2);}
        }
        @Override protected void onDraw(Canvas canvas){super.onDraw(canvas);
            float pad=dp(4),cy=getHeight()/2f,th=dp(4),left=pad+dp(1),right=getWidth()-pad-dp(1);
            p.setStyle(Paint.Style.FILL);p.setColor(UiTheme.railTrack());
            canvas.drawRoundRect(left,cy-th/2,right,cy+th/2,th/2,th/2,p);
            float x=left+(right-left)*progress;
            p.setColor(tint(accent,105));canvas.drawRoundRect(left,cy-th/2,x,cy+th/2,th/2,th/2,p);
            p.setColor(accent);canvas.drawRoundRect(x-dp(1),cy-dp(9),x+dp(1),cy+dp(9),dp(1),dp(1),p);
            p.setColor(UiTheme.railMarker());p.setAlpha(220);canvas.drawRect(x-dp(1),cy-dp(3),x+dp(1),cy+dp(3),p);
        }
        @Override public boolean onTouchEvent(MotionEvent e){
            int a=e.getActionMasked();
            if(a==MotionEvent.ACTION_DOWN||a==MotionEvent.ACTION_MOVE){if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);update(e.getX(),false);return true;}
            if(a==MotionEvent.ACTION_UP){update(e.getX(),true);performClick();return true;}
            if(a==MotionEvent.ACTION_CANCEL){savePreferences();applyMotionSpeed();return true;}
            return true;
        }
        @Override public boolean performClick(){super.performClick();return true;}
    }

    private void systemTab(){
        section("SYSTEM","YINETSU GUARDIAN INFORMATION");LinearLayout c=cardBox();
        c.addView(text("Yinetsu Guardian 1.0.0",15,UiTheme.textPrimary(),true));c.addView(text("Native Android floating visual interface",9,UiTheme.textDim(),false));
        boolean bridgeLive=bridge!=null&&bridge.isServerAlive();
        TextView bridgeLine=text((bridgeLive?"●  BRIDGE LIVE  •  PORT ":"○  BRIDGE OFFLINE  •  ")
                +(bridgeLive?String.valueOf(bridge.port()):"NO LISTENER"),9,
                bridgeLive?UiTheme.positive():UiTheme.warning(),true);
        bridgeLine.setPadding(0,dp(8),0,0);c.addView(bridgeLine);
        c.addView(fit(text("Overlay permission is used only to display the floating controls above other apps.",9,UiTheme.textDim(),false),6.5f,9f));
        c.addView(fit(text("The native engine only accesses targets made reachable by Android UID and SELinux rules; it does not bypass app isolation.",9,UiTheme.textDim(),false),6.5f,9f));
        TextView center=fit(action("CENTER AND RESET PANEL"),8f,11f);LinearLayout.LayoutParams cpar=new LinearLayout.LayoutParams(-1,-2);cpar.topMargin=dp(12);c.addView(center,cpar);
        center.setOnClickListener(v->centerAndResetPanel());
        TextView stop=fit(action("STOP YINETSU GUARDIAN SERVICE"),8f,11f);LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.topMargin=dp(8);c.addView(stop,p);stop.setOnClickListener(v->stopSelf());
        nativeCoreSection();
    }
    private void centerAndResetPanel(){
        if(panelParams==null||panel==null)return;
        android.util.DisplayMetrics dm=panelDisplayMetrics();
        int sw=dm.widthPixels;
        if(mode==2){panelParams.x=0;panelParams.y=0;}
        else {panelParams.x=Math.max(0,(sw-panelW)/2);panelParams.y=centeredPanelY(panelH);}
        try{wm.updateViewLayout(panel,panelParams);}catch(Exception ignored){}
        if(panelScroll!=null)panelScroll.scrollTo(0,0);
        haptic();
        android.util.Log.d("YinetsuPerf","centerAndResetPanel");
    }
    private void applyAccent(){
        applyAccentColor();
        applyAlpha();
    }
    private void applyAlpha(){
        if(panelRoot!=null&&panelRoot.getBackground()!=null)panelRoot.getBackground().setAlpha(alpha);
        if(bottomFade!=null)bottomFade.setAlpha(alpha/255f);
    }
    private void refreshBrandLogos(){
        int logoRes=UiTheme.logoDrawableForAccent(accent);
        if(bubbleBadge!=null){bubbleBadge.setImageResource(logoRes);bubbleBadge.clearColorFilter();bubbleBadge.setBackground(null);}
        if(headerLogo!=null){headerLogo.setImageResource(logoRes);headerLogo.clearColorFilter();headerLogo.setBackground(null);}
    }
    private void rebuildCachedTabsForAccent(){
        if(panelBody==null||tabViews==null||selectorOpen||tabMenuOpen)return;
        final int restoreY=panelScroll!=null?panelScroll.getScrollY():0;
        for(int i=0;i<tabViews.length;i++){
            LinearLayout old=tabViews[i];
            if(old!=null){
                try{old.animate().cancel();}catch(Throwable ignored){}
                if(old.getParent()==panelBody)panelBody.removeView(old);
                tabViews[i]=null;
            }
        }
        accentTexts.clear();accentRails.clear();accentSwitches.clear();accentSeeks.clear();
        renderedTab=selectedTab;
        renderTab(false);
        if(panelScroll!=null)panelScroll.post(new Runnable(){public void run(){
            if(panelScroll!=null)panelScroll.scrollTo(0,restoreY);
        }});
    }
    private void applyAccentColor(){
        long __t0=SystemClock.uptimeMillis();
        UiTheme.setAccent(this,accent);
        boolean accentChanged=appliedAccent!=accent;
        refreshBrandLogos();
        refreshModeButtons();refreshTabBar();
        if(bubbleHalo!=null){if(bubbleHalo instanceof GlowView)((GlowView)bubbleHalo).setGlowColor(accentFillColor());bubbleHalo.invalidate();}
        if(bubbleSonar!=null)bubbleSonar.invalidate();
        if(topLine!=null)topLine.setBackground(accentLine());
        if(panelRoot!=null){panelRoot.setBackground(glass(UiTheme.panelTop(),UiTheme.panelBottom(),26,glow?tint(accentFillColor(),170):UiTheme.hairline()));
            panelRoot.getBackground().setAlpha(alpha);}
        if(tickerView!=null)tickerView.setTextColor(UiTheme.accentInk(accent));if(ambientView!=null)ambientView.reloadTexture();
        retintAccentViews();
        if(themeMetric!=null)themeMetric.setText(themeName());
        if(uiMetric!=null)uiMetric.setText(UiTheme.modeName());
        savePreferences();
        if(accentChanged)rebuildCachedTabsForAccent();
        appliedAccent=accent;
        android.util.Log.d("YinetsuPerf","applyAccentColor ms="+(SystemClock.uptimeMillis()-__t0));
    }
    private final Runnable tick=new Runnable(){public void run(){
        if(clockView!=null)clockView.setText(new SimpleDateFormat("HH:mm:ss",Locale.getDefault()).format(new Date()));
        if(batteryView!=null){Intent i=registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));if(i!=null){int level=i.getIntExtra("level",-1),scale=i.getIntExtra("scale",100);int pct=scale>0?level*100/scale:0;batteryView.setText("BATTERY  •  "+pct+"%"+(i.getIntExtra("status",-1)==2?"  ·  CHARGING":""));}}
        if(sessionView!=null){sessionView.setVisibility(timerEnabled?View.VISIBLE:View.GONE);long sec=(System.currentTimeMillis()-sessionStart)/1000;sessionView.setText("SESSION  •  "+String.format(Locale.getDefault(),"%02d:%02d:%02d",sec/3600,(sec/60)%60,sec%60));}
        handler.postDelayed(this,1000);
    }};
    private int textureResource(){
        if(accent==Color.rgb(70,160,255))return R.drawable.yinetsu_blue_texture;
        if(accent==Color.rgb(255,83,95))return R.drawable.yinetsu_red_texture;
        if(accent==Color.WHITE)return R.drawable.yinetsu_white_texture;
        return R.drawable.yinetsu_yellow_texture;
    }
    /** Small vector navigation glyphs; no font symbols or emoji dependencies. */
    private class NavIconView extends View {
        private final int icon;
        private boolean active=false;
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path=new Path();
        NavIconView(int which){super(FloatingMenuService.this);icon=which;}
        void setActive(boolean on){active=on;invalidate();}
        @Override protected void onDraw(Canvas c){
            super.onDraw(c);float w=getWidth(),h=getHeight();if(w<=0||h<=0)return;
            int save=c.save();c.translate((w-dp(22))/2f,(h-dp(22))/2f);c.scale(dp(22)/24f,dp(22)/24f);
            p.setColor(active?UiTheme.onAccent():UiTheme.textMuted());p.setStrokeWidth(2f);p.setStrokeCap(Paint.Cap.ROUND);p.setStrokeJoin(Paint.Join.ROUND);p.setStyle(Paint.Style.STROKE);
            switch(icon){
                case 0: // HOME
                    path.reset();path.moveTo(3,11);path.lineTo(12,3);path.lineTo(21,11);path.moveTo(5,10);path.lineTo(5,21);path.lineTo(10,21);path.lineTo(10,15);path.lineTo(14,15);path.lineTo(14,21);path.lineTo(19,21);path.lineTo(19,10);c.drawPath(path,p);break;
                case 1: // MEMORY CHIP
                    c.drawRoundRect(6,6,18,18,2,2,p);c.drawRoundRect(9,9,15,15,1,1,p);
                    for(int k=0;k<4;k++){float a=7+k*3.3f;c.drawLine(a,2,a,6,p);c.drawLine(a,18,a,22,p);c.drawLine(2,a,6,a,p);c.drawLine(18,a,22,a,p);}break;
                case 2: // LISTS
                    for(int k=0;k<3;k++){float y=6+k*6;c.drawCircle(4,y,1.25f,p);c.drawLine(9,y,21,y,p);}break;
                case 3: // EDITOR
                    path.reset();path.moveTo(8,5);path.lineTo(3,12);path.lineTo(8,19);path.moveTo(16,5);path.lineTo(21,12);path.lineTo(16,19);path.moveTo(14,4);path.lineTo(10,20);c.drawPath(path,p);break;
                case 4: // MORE
                    p.setStyle(Paint.Style.FILL);for(int y=0;y<3;y++)for(int x=0;x<3;x++)c.drawCircle(6+x*6,6+y*6,1.55f,p);break;
                case 5: // TOOLS / SLIDERS
                    c.drawLine(3,6,21,6,p);c.drawLine(3,12,21,12,p);c.drawLine(3,18,21,18,p);
                    p.setStyle(Paint.Style.FILL);c.drawCircle(9,6,2.2f,p);c.drawCircle(15,12,2.2f,p);c.drawCircle(7,18,2.2f,p);break;
                case 6: // SETTINGS / GEAR
                    c.drawCircle(12,12,5.5f,p);c.drawCircle(12,12,2,p);
                    for(int k=0;k<8;k++){double a=k*Math.PI/4;float x=(float)Math.cos(a),y=(float)Math.sin(a);c.drawLine(12+x*7.5f,12+y*7.5f,12+x*10f,12+y*10f,p);}break;
                default: // SYSTEM / CORE
                    c.drawRoundRect(6,6,18,18,2,2,p);c.drawCircle(12,12,3,p);
                    for(int k=0;k<4;k++){float a=7+k*3.3f;c.drawLine(a,2,a,6,p);c.drawLine(a,18,a,22,p);c.drawLine(2,a,6,a,p);c.drawLine(18,a,22,a,p);}break;
            }
            c.restoreToCount(save);
        }
    }

    /** Beveled active-state plate, with its light rail adapting to dock/rail orientation. */
    private class NavSelectionDrawable extends android.graphics.drawable.Drawable {
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path shape=new Path();
        @Override public void draw(Canvas canvas){
            android.graphics.Rect b=getBounds();
            float l=b.left,t=b.top,r=b.right,bt=b.bottom,cut=dp(7);
            shape.reset();shape.moveTo(l+cut,t);shape.lineTo(r-cut,t);shape.lineTo(r,t+cut);
            shape.lineTo(r,bt-cut);shape.lineTo(r-cut,bt);shape.lineTo(l+cut,bt);
            shape.lineTo(l,bt-cut);shape.lineTo(l,t+cut);shape.close();
            paint.setStyle(Paint.Style.FILL);paint.setColor(tint(accentFillColor(),64));canvas.drawPath(shape,paint);
            paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(dp(1));paint.setColor(UiTheme.accentInk(accent));canvas.drawPath(shape,paint);
            paint.setStrokeWidth(dp(2.2f));paint.setColor(accentFillColor());
            if(isLandscape())canvas.drawLine(l+dp(2),t+cut+dp(5),l+dp(2),bt-cut-dp(5),paint);
            else canvas.drawLine(l+cut+dp(5),bt-dp(2),r-cut-dp(5),bt-dp(2),paint);
        }
        @Override public void setAlpha(int alpha){}
        @Override public void setColorFilter(android.graphics.ColorFilter filter){}
        @Override public int getOpacity(){return android.graphics.PixelFormat.TRANSLUCENT;}
    }

    /** Three directly selectable window layouts, represented by custom drawn glyphs. */
    private class ModeGlyphView extends View {
        private final int which;private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        ModeGlyphView(int modeIndex){super(FloatingMenuService.this);which=modeIndex;setClickable(true);setFocusable(false);}
        @Override protected void onDraw(Canvas c){
            super.onDraw(c);boolean on=mode==which;float w=getWidth(),h=getHeight();
            if(on){
                p.setStyle(Paint.Style.FILL);p.setColor(tint(accentFillColor(),35));
                c.drawRoundRect(dp(1),dp(1),w-dp(1),h-dp(1),dp(12),dp(12),p);
                p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(dp(1.2f));p.setColor(tint(accentFillColor(),190));
                c.drawRoundRect(dp(1),dp(1),w-dp(1),h-dp(1),dp(12),dp(12),p);
            }
            p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(dp(on?2.1f:1.8f));
            p.setStrokeCap(Paint.Cap.ROUND);p.setStrokeJoin(Paint.Join.ROUND);
            p.setColor(on?UiTheme.accentInk(accent):UiTheme.textMuted());
            float cx=w/2f,cy=h/2f;
            if(which==0){
                c.drawRoundRect(cx-dp(9),cy-dp(11),cx+dp(9),cy+dp(11),dp(2.5f),dp(2.5f),p);
                c.drawLine(cx-dp(7),cy-dp(5),cx+dp(7),cy-dp(5),p);
                c.drawCircle(cx-dp(4),cy-dp(5),dp(0.8f),p);
            }else if(which==1){
                c.drawRoundRect(cx-dp(12),cy-dp(8),cx+dp(12),cy+dp(8),dp(2.5f),dp(2.5f),p);
                c.drawLine(cx-dp(8),cy-dp(3),cx+dp(8),cy-dp(3),p);
            }else{
                float a=dp(11),b=dp(5);
                c.drawLine(cx-a,cy-b,cx-a,cy-a,p);c.drawLine(cx-a,cy-a,cx-b,cy-a,p);
                c.drawLine(cx+b,cy-a,cx+a,cy-a,p);c.drawLine(cx+a,cy-a,cx+a,cy-b,p);
                c.drawLine(cx-a,cy+b,cx-a,cy+a,p);c.drawLine(cx-a,cy+a,cx-b,cy+a,p);
                c.drawLine(cx+b,cy+a,cx+a,cy+a,p);c.drawLine(cx+a,cy+a,cx+a,cy+b,p);
            }
            if(on){p.setStyle(Paint.Style.FILL);p.setColor(accentFillColor());c.drawCircle(w-dp(6),dp(6),dp(1.8f),p);}
        }
    }

    private class AmbientView extends View{
        private static final int PARTICLES=26;
        private Bitmap texture,textureScaled;
        private long lastDrawTime=0;
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bitmapPaint=new Paint(Paint.FILTER_BITMAP_FLAG);
        private final float[] px=new float[PARTICLES],py=new float[PARTICLES],speed=new float[PARTICLES],pAlpha=new float[PARTICLES];
        private final float[] sx=new float[PARTICLES],sy=new float[PARTICLES];
        private final Rect dstRect=new Rect();
        private final Matrix shaderMatrix=new Matrix();
        private Shader auroraShader;
        private float frame=0;
        private long perfFrames=0,perfStart=SystemClock.uptimeMillis();private double perfDrawMs=0;
        private int gridStep=40,meshRadius2,particleRadius,scanSpeed,ringRadius,ringStep,barCount=20;
        private boolean paused=false,lowMotion=false;
        AmbientView(){super(FloatingMenuService.this);
            for(int i=0;i<PARTICLES;i++){px[i]=random.nextFloat();py[i]=random.nextFloat();speed[i]=.0005f+random.nextFloat()*.0013f;pAlpha[i]=40+random.nextInt(55);}
            setWillNotDraw(false);reloadTexture();
        }
        void setAnimating(boolean on){
            boolean next=!on;
            if(paused==next)return;
            paused=next;
            if(!paused)postInvalidateOnAnimation();
        }
        void setLowMotion(boolean low){
            lowMotion=low;
            if(!paused)postInvalidateOnAnimation();
        }
        void reloadTexture(){
            if(destroyed)return;
            final int res=textureResource();
            final int w=getWidth(),h=getHeight();
            final String key=res+"|"+w+"x"+h;
            Bitmap cached=scaledCache.get(key);
            if(cached!=null&&!cached.isRecycled()){
                textureScaled=cached;texture=null;auroraShader=null;invalidate();return;
            }
            // Decode + scale off the main thread: color switches must never block a frame.
            if(w<=0||h<=0)return;
            try{texWorker.execute(new Runnable(){public void run(){
                try{
                BitmapFactory.Options options=new BitmapFactory.Options();options.inSampleSize=2;options.inPreferredConfig=Bitmap.Config.RGB_565;
                Bitmap decoded=BitmapFactory.decodeResource(getResources(),res,options);
                Bitmap scaled=null;
                if(decoded!=null){scaled=Bitmap.createScaledBitmap(decoded,w,h,true);decoded.recycle();}
                if(scaled!=null)scaledCache.put(key,scaled);
                final Bitmap fin=scaled;
                post(new Runnable(){public void run(){
                    if(fin!=null&&textureResource()==res){
                        textureScaled=fin;texture=null;auroraShader=null;invalidate();
                    }
                }});
                }catch(Throwable t){android.util.Log.w("YinetsuPerf","texture build skipped: "+t);}
            }});}catch(Throwable t){android.util.Log.w("YinetsuPerf","texture worker unavailable: "+t);}
        }
        @Override protected void onSizeChanged(int w,int h,int ow,int oh){
            super.onSizeChanged(w,h,ow,oh);
            gridStep=dp(40);meshRadius2=dp(58)*dp(58);particleRadius=dp(1.1f);scanSpeed=dp(1.5f);ringRadius=dp(32);ringStep=dp(12);
            auroraShader=null;reloadTexture();
        }
        @Override protected void onDraw(Canvas canvas){super.onDraw(canvas);int w=getWidth(),h=getHeight();if(w<=0||h<=0)return;
            long perfT0=SystemClock.uptimeMillis();
            if(lastDrawTime!=0){long gap=perfT0-lastDrawTime;if(gap>34)android.util.Log.d("YinetsuPerf","DROPPED_FRAME gap="+gap+"ms");}
            lastDrawTime=perfT0;
            Bitmap strip=(textureScaled!=null&&!textureScaled.isRecycled())?textureScaled:texture;            if(strip!=null&&!strip.isRecycled()){bitmapPaint.setAlpha(66);bitmapPaint.setFilterBitmap(false);dstRect.set(0,0,w,h);canvas.drawBitmap(strip,null,dstRect,bitmapPaint);bitmapPaint.setAlpha(255);}
            if(aurora&&!paused){
                if(auroraShader==null)auroraShader=new LinearGradient(0,0,w,h,new int[]{withAlpha(accent,30),Color.TRANSPARENT,withAlpha(accent,18)},null,Shader.TileMode.CLAMP);
                shaderMatrix.setTranslate(0,(float)Math.sin(frame*.018)*h*.18f);
                auroraShader.setLocalMatrix(shaderMatrix);
                paint.setShader(auroraShader);paint.setAlpha(255);canvas.drawRect(0,0,w,h,paint);paint.setShader(null);
            }
            if(grid){paint.setColor(accent);paint.setAlpha(19);paint.setStrokeWidth(dp(1));
                for(int x=gridStep;x<w;x+=gridStep)canvas.drawLine(x,0,x,h,paint);
                for(int y=gridStep;y<h;y+=gridStep)canvas.drawLine(0,y,w,y,paint);}
            if(scanline){float y=(frame*scanSpeed)%(h+dp(70))-dp(35);paint.setColor(accent);paint.setAlpha(52);paint.setStrokeWidth(dp(1.3f));canvas.drawLine(0,y,w,y,paint);paint.setAlpha(13);canvas.drawRect(0,y-dp(8),w,y+dp(8),paint);}
            if(particles){
                paint.setColor(accent);
                for(int i=0;i<PARTICLES;i++){
                    py[i]-=speed[i]*Math.max(0.25f,motionSpeed);
                    if(py[i]<-.02f){py[i]=1.02f;px[i]=random.nextFloat();}
                    sx[i]=px[i]*w;sy[i]=py[i]*h;
                    paint.setAlpha((int)pAlpha[i]);canvas.drawCircle(sx[i],sy[i],particleRadius,paint);
                }
                if(mesh&&!paused&&!lowMotion){
                    paint.setStrokeWidth(dp(.7f));paint.setAlpha(18);
                    for(int i=0;i<PARTICLES;i++)for(int j=i+1;j<PARTICLES;j++){
                        float dx=sx[i]-sx[j],dy=sy[i]-sy[j];
                        if(dx*dx+dy*dy<meshRadius2)canvas.drawLine(sx[i],sy[i],sx[j],sy[j],paint);
                    }
                }
            }
            if(orbitRings){paint.setColor(accent);paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(dp(1));paint.setAlpha(30);
                float radius=ringRadius+(float)Math.sin(frame*.035)*dp(5);
                canvas.drawCircle(w*.82f,h*.22f,radius,paint);canvas.drawCircle(w*.82f,h*.22f,radius+ringStep,paint);
                paint.setStyle(Paint.Style.FILL);paint.setAlpha(110);
                double a=frame*.045;canvas.drawCircle((float)(w*.82f+Math.cos(a)*radius),(float)(h*.22f+Math.sin(a)*radius),dp(2),paint);}
            if(spectrum){float bw=(float)w/(barCount*1.8f);paint.setColor(accent);
                for(int i=0;i<barCount;i++){float wave=(float)(.25+.75*Math.abs(Math.sin(frame*.07+i*.63))*Math.abs(Math.cos(i*.21+frame*.025)));
                    float bh=dp(3)+dp(19)*wave;paint.setAlpha(70+(int)(wave*100));
                    canvas.drawRoundRect(i*bw*1.8f,h-dp(26)-bh,i*bw*1.8f+bw,h-dp(26),bw/2,bw/2,paint);}}
            frame+=Math.max(0.25f,motionSpeed);
            if(particles||grid||scanline||aurora||mesh||orbitRings||spectrum)if(!paused){
                if(lowMotion)postInvalidateDelayed(33);else postInvalidateOnAnimation();
            }
            perfDrawMs+=(SystemClock.uptimeMillis()-perfT0);perfFrames++;
            long perfNow=SystemClock.uptimeMillis();
            if(perfNow-perfStart>=5000){android.util.Log.d("YinetsuPerf","fps="+(perfFrames*1000/(perfNow-perfStart))+" avgDrawMs="+String.format(Locale.US,"%.2f",perfDrawMs/perfFrames)+" frames="+perfFrames+" layer="+getLayerType()
                +" ticker="+(tickerView!=null?String.format(Locale.US,"%.0f",tickerView.getTranslationX()):"na")+" tickerAnim="+(tickerAnim!=null&&tickerAnim.isRunning()?"on":"off"));
                perfFrames=0;perfDrawMs=0;perfStart=perfNow;}
        }
        private int withAlpha(int color,int a){return (color&0x00ffffff)|(a<<24);}
    }
    @Override public int onStartCommand(Intent intent,int flags,int startId){
        if(intent!=null&&intent.hasExtra("yinetsu_open_tab")){
            final int requested=intent.getIntExtra("yinetsu_open_tab",-1);
            if(requested>=0&&requested<tabs.length){
                selectedTab=requested;
                // Let the service's one-time panel prebuild finish before opening it.
                handler.postDelayed(()->{
                    if(destroyed)return;
                    closeSelector();
                    showPanel();
                },190);
            }
        }
        return START_STICKY;
    }
    @Override public void onDestroy(){getSharedPreferences("yinetsu_runtime", MODE_PRIVATE).edit().putBoolean("overlay_active", false).apply();destroyed=true;handler.removeCallbacks(tick);bridgeHandler.removeCallbacksAndMessages(null);stopTicker();savePreferences();unregisterThemeReceiver();
        try{pulseScannerStatus(false);}catch(Throwable ignored){}
        try{if(bridge!=null){bridge.setListener(null);bridge.stop();}}catch(Exception ignored){}
        try{if(panel!=null)wm.removeView(panel);}catch(Exception ignored){}try{if(bubble!=null)wm.removeView(bubble);}catch(Exception ignored){}panel=null;bubble=null;panelRoot=null;windowRoot=null;ambientView=null;
        try{if(promptOverlay!=null){promptOverlay.dismiss();promptOverlay=null;}}catch(Throwable ignored){}
        for(java.util.Map.Entry<String,Bitmap> e:scaledCache.entrySet()){Bitmap b=e.getValue();if(b!=null&&!b.isRecycled())b.recycle();}
        scaledCache.clear();try{texWorker.shutdownNow();}catch(Exception ignored){}
        try{engineWorker.shutdownNow();}catch(Exception ignored){}
        try{writeWorker.shutdownNow();}catch(Exception ignored){}
        try{catalogWorker.shutdownNow();}catch(Exception ignored){}
        try{targetWorker.shutdownNow();}catch(Exception ignored){}
        try{heartbeatWorker.shutdownNow();}catch(Exception ignored){}
        try{catalogLoadWorker.shutdownNow();}catch(Exception ignored){}
        try{systemWorker.shutdownNow();}catch(Exception ignored){}
        try{if(uiSounds!=null){uiSounds.release();uiSounds=null;uiSoundsReady=false;}}catch(Exception ignored){}
        stopForeground(true);super.onDestroy();}
    @Override public IBinder onBind(Intent intent){return null;}
}
