package com.yinetsu.studio;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.EditText;
import android.text.TextWatcher;
import android.text.Editable;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.yinetsu.studio.patch.AxmlReader;
import com.yinetsu.studio.patch.PatchProgressReporter;
import com.yinetsu.studio.patch.PatchEngine;
import com.yinetsu.studio.ui.YinetsuDialogs;
import com.yinetsu.studio.workspace.Workspace;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Yinetsu patcher.
 *
 * Everything happens on the phone: pick a user app, a system app or any APK in
 * device storage, then the in-app engine injects the bridge agent, rebuilds and
 * signs the package and stores it in the YINETSU WORKSPACE on the main storage.
 *
 * Every dialog in this flow is the custom Yinetsu kit, never a stock
 * AlertDialog.
 */
public class PatchActivity extends Activity {
    private static final String PREFS = "yinetsu_patched";
    private static final String[] TABS = {"USER APPS", "SYSTEM APPS", "STORAGE", "WORKSPACE"};
    private static final int PERMISSION_REQUEST = 4711;

    private LinearLayout content;
    private LinearLayout activeContainer;
    private TextView pathView;
    /** The installation mode pill that sits next to the LIGHT appearance button. */
    private TextView installModeButton;
    /** The one line that tells the truth about the installer right now. */
    private TextView installStatusView;
    /** The live indicator of the silent install: no toast, no popup. */
    private LinearLayout installStrip;
    /** The animated YINETSU core mark that shows the install is alive. */
    private com.yinetsu.studio.ui.PatchGlyphView installLoader;
    /** The label of the live indicator. */
    private TextView installLabel;
    /** The sweeping bar under the label. */
    private com.yinetsu.studio.ui.ShimmerBar installBar;
    /** The breathing animation of the install label. */
    private ObjectAnimator installPulse;
    /** True while the silent install is running. */
    private boolean installBusy;
    private final Handler main = new Handler(Looper.getMainLooper());
    private int selectedTab = 0;
    private File currentDirectory;
    private final List<File> discoveredApks = new ArrayList<>();
    private boolean deepScanRunning;
    private File pendingInstall;
    private String pendingPackage;
    /** Extra note about the origin of the target, shown with the conflict dialog. */
    private String pendingProvenanceNote = "";
    /** The split container written next to the APK, when the patch produced one. */
    private File pendingContainer;
    /** What the patch did, shown with the install dialog. */
    private String pendingPatchNote = "";
    /** True while the "install unknown apps" switch of this app is missing. */
    private boolean waitingForInstallPermission;
    private boolean waitingForUninstall;
    private YinetsuDialogs.PatchProgress patchProgress;
    private android.content.BroadcastReceiver patchReceiver;
    private boolean patchReceiverRegistered;
    private String currentPatchJobId;
    /** Completion UI is delayed briefly for the final HUD animation; keep it rotation-safe. */
    private String presentingPatchJobId;
    private Runnable patchFinishRunnable;
    private int renderedAccent = Integer.MIN_VALUE;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        UiTheme.load(this);
        if (state != null) {
            String savedPath = state.getString("pending_install_path");
            if (savedPath != null) pendingInstall = new File(savedPath);
            pendingPackage = state.getString("pending_install_package");
            waitingForUninstall = state.getBoolean("waiting_for_uninstall", false);
            waitingForInstallPermission = state.getBoolean("waiting_for_install_permission", false);
        }
        if (state == null) {
            int requestedTab=getIntent().getIntExtra("initial_tab",0);
            selectedTab=(requestedTab>=0&&requestedTab<TABS.length)?requestedTab:0;
        }
        build();
        showTab(selectedTab);
        ensureStorageAccess();
    }

    @Override protected void onResume() {
        super.onResume();
        UiTheme.selectedAccent(this);
        if (renderedAccent != UiTheme.currentAccent()) {
            build();
            showTab(selectedTab);
        }
        updateInstallUi();
        registerPatchReceiver();
        refreshPatchUiFromService();

        // Returning from Android's install-unknown-apps settings page is not
        // an install confirmation. Ask again before opening the installer.
        if (waitingForInstallPermission && pendingInstall != null
                && com.yinetsu.studio.install.ApkInstaller.unknownSourcesGranted(this)) {
            waitingForInstallPermission = false;
            showInstallConfirmation(pendingInstall, pendingPackage);
            return;
        }

        // ACTION_DELETE may have been cancelled. Continue only when Android
        // confirms that the old package is actually gone.
        if (waitingForUninstall && pendingInstall != null) {
            waitingForUninstall = false;
            if (pendingPackage != null && !isInstalled(pendingPackage)) {
                showInstallConfirmation(pendingInstall, pendingPackage);
            } else {
                YinetsuDialogs.result(this, "UNINSTALL NOT COMPLETED",
                        "The existing app is still installed. No replacement was started.",
                        false, "CLOSE", null);
            }
        }
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        if (pendingInstall != null) outState.putString("pending_install_path", pendingInstall.getAbsolutePath());
        outState.putString("pending_install_package", pendingPackage);
        outState.putBoolean("waiting_for_uninstall", waitingForUninstall);
        outState.putBoolean("waiting_for_install_permission", waitingForInstallPermission);
        super.onSaveInstanceState(outState);
    }

    @Override protected void onPause() {
        unregisterPatchReceiver();
        // Do not let a completion callback owned by a destroyed Activity lose
        // the install/failure prompt. The next Activity instance will reattach
        // to the persisted finished state and present it again.
        if (patchFinishRunnable != null) {
            main.removeCallbacks(patchFinishRunnable);
            patchFinishRunnable = null;
            presentingPatchJobId = null;
            if (patchProgress != null) {
                patchProgress.dismiss();
                patchProgress = null;
            }
        }
        super.onPause();
    }

    private void registerPatchReceiver() {
        if (patchReceiverRegistered) return;
        if (patchReceiver == null) {
            patchReceiver = new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    refreshPatchUiFromService();
                }
            };
        }
        android.content.IntentFilter filter = new android.content.IntentFilter();
        filter.addAction(PatchingService.ACTION_PROGRESS);
        filter.addAction(PatchingService.ACTION_FINISHED);
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(patchReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(patchReceiver, filter);
            }
            patchReceiverRegistered = true;
        } catch (Throwable ignored) {
            patchReceiverRegistered = false;
        }
    }

    private void unregisterPatchReceiver() {
        if (!patchReceiverRegistered || patchReceiver == null) return;
        try { unregisterReceiver(patchReceiver); } catch (Throwable ignored) { }
        patchReceiverRegistered = false;
    }

    /** Reattaches the visual progress HUD to the service-owned patch job. */
    private void refreshPatchUiFromService() {
        final PatchingService.Snapshot state = PatchingService.snapshot(this);
        if (state.running) {
            if (patchProgress == null || (currentPatchJobId != null
                    && !currentPatchJobId.equals(state.jobId))) {
                if (patchProgress != null) patchProgress.dismiss();
                patchProgress = YinetsuDialogs.showPatching(this, state.target, state.startedAt,
                        state.packageName, state.sourceName);
                currentPatchJobId = state.jobId;
            }
            currentPatchJobId = state.jobId;
            patchProgress.update(new PatchProgressReporter.Snap(
                    state.stageKey, state.stage, state.operation, state.percent,
                    state.measurable, state.filesDone, state.filesTotal,
                    state.bytesDone, state.bytesTotal, state.cancelling));
            return;
        }
        if (state.finished && state.jobId != null && state.jobId.length() > 0) {
            handleFinishedPatch(state);
        }
    }

    private void handleFinishedPatch(final PatchingService.Snapshot state) {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String handled = prefs.getString("handled_patch_job", "");
        if (state.jobId.equals(handled) || state.jobId.equals(presentingPatchJobId)) return;
        presentingPatchJobId = state.jobId;
        if (patchProgress == null || (currentPatchJobId != null
                && !currentPatchJobId.equals(state.jobId))) {
            if (patchProgress != null) patchProgress.dismiss();
            patchProgress = YinetsuDialogs.showPatching(this, state.target, state.startedAt,
                    state.packageName, state.sourceName);
            currentPatchJobId = state.jobId;
        }
        if (state.success && state.outputPath != null) {
            patchProgress.update(new PatchProgressReporter.Snap(
                    PatchProgressReporter.COMPLETE, "Completing", "Patched APK ready",
                    100, true, 0, 0, 0L, 0L, false));
            patchProgress.finish("PATCH COMPLETE", state.outputPath, true);
            rememberPatched(state.packageName, state.target);
            patchFinishRunnable = () -> {
                patchFinishRunnable = null;
                presentingPatchJobId = null;
                if (isFinishing() || isDestroyed()) return;
                prefs.edit().putString("handled_patch_job", state.jobId).apply();
                if (patchProgress != null) {
                    patchProgress.dismiss();
                    patchProgress = null;
                }
                File output = new File(state.outputPath);
                if (output.isFile()) {
                    /* Rebuild the whole result from the persisted state. The
                     * four-argument constructor would report a plain local
                     * package: the Play Store origin, the spoofed identity and
                     * the anti-split facts would all come back empty and the
                     * origin notice would never be shown. */
                    File container = state.containerPath == null
                            ? null : new File(state.containerPath);
                    PatchEngine.PatchResult result = new PatchEngine.PatchResult(
                            output, state.packageName, state.launcherActivity,
                            state.sizeBytes > 0 ? state.sizeBytes : output.length(),
                            state.playStoreBuild, state.originalSigner,
                            state.installerPackage, state.spoofedLookups,
                            state.splitCount, state.antiSplit, state.mergedLibraries,
                            container, state.splitApkCount, state.identityArmed,
                            state.manifestPatched, state.manifestNote,
                            state.playWallGuards, state.playWallNote,
                            state.adsRemoved, state.adsNote);
                    afterPatch(result);
                } else {
                    YinetsuDialogs.result(PatchActivity.this, "PATCH OUTPUT MISSING",
                            "The patch engine reported success, but the saved APK could not be found.",
                            false, "CLOSE", null);
                }
            };
        } else {
            String message = state.error == null ? "Patch failed" : state.error;
            String detail = state.detail == null || state.detail.length() == 0
                    ? message : state.detail;
            if (isBankingProtectionError(message, detail)) {
                detail = nextBankingProtectionMessage();
                message = detail;
            }
            final String displayMessage = message;
            final String displayDetail = detail;
            patchProgress.finish("PATCH FAILED", displayMessage, false);
            patchFinishRunnable = () -> {
                patchFinishRunnable = null;
                presentingPatchJobId = null;
                if (isFinishing() || isDestroyed()) return;
                prefs.edit().putString("handled_patch_job", state.jobId).apply();
                if (patchProgress != null) {
                    patchProgress.dismiss();
                    patchProgress = null;
                }
                YinetsuDialogs.result(PatchActivity.this, "PATCH FAILED", displayDetail,
                        false, "CLOSE", null);
            };
        }
        main.postDelayed(patchFinishRunnable, 650L);
    }

    /** Keeps the system bars in the palette of the current appearance. */
    private void applySystemBars(){
        try{
            getWindow().setStatusBarColor(UiTheme.statusBar());
            getWindow().setNavigationBarColor(UiTheme.navBar());
            int flags=View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
            if(!UiTheme.isDark()){
                flags|=View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if(android.os.Build.VERSION.SDK_INT>=26)flags|=View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }catch(Throwable ignored){}
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + .5f);
    }

    private void build() {
        renderedAccent = UiTheme.selectedAccent(this);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(UiTheme.pageMid());

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), dp(12), dp(14), dp(8));
        TextView back = text("‹", 26, UiTheme.textPrimary(), false);
        back.setGravity(Gravity.CENTER);
        back.setBackground(ripple(UiTheme.chipBg(), UiTheme.chipStroke()));
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(42), dp(42)));
        TextView title = text("YINETSU PATCHER", 15, UiTheme.textPrimary(), true);
        title.setLetterSpacing(.06f);
        LinearLayout.LayoutParams titleP = new LinearLayout.LayoutParams(0, -2, 1);
        titleP.leftMargin = dp(10);
        header.addView(title, titleP);
        TextView theme = text(UiTheme.modeName(), 9, UiTheme.accentInk(UiTheme.selectedAccent(this)), true);
        theme.setGravity(Gravity.CENTER);
        theme.setPadding(dp(10), dp(8), dp(10), dp(8));
        theme.setBackground(ripple(UiTheme.chipBg(), UiTheme.chipStroke()));
        theme.setContentDescription("Switch the appearance between light and dark");
        theme.setOnClickListener(v -> toggleAppearance());
        header.addView(theme, new LinearLayout.LayoutParams(-2, dp(38)));

        // The installation mode sits RIGHT NEXT to the LIGHT appearance button:
        // NORMAL opens the Android package installer, SHIZUKU installs silently.
        installModeButton = text("INSTALL", 9, UiTheme.textPrimary(), true);
        installModeButton.setGravity(Gravity.CENTER);
        installModeButton.setPadding(dp(10), dp(8), dp(10), dp(8));
        installModeButton.setBackground(ripple(UiTheme.chipBg(), UiTheme.chipStroke()));
        installModeButton.setContentDescription("Switch the installation mode between normal and Shizuku");
        installModeButton.setOnClickListener(v -> toggleInstallMode());
        LinearLayout.LayoutParams installP = new LinearLayout.LayoutParams(-2, dp(38));
        installP.leftMargin = dp(6);
        header.addView(installModeButton, installP);

        page.addView(header, new LinearLayout.LayoutParams(-1, dp(58)));

        // Intentionally no installation-mode status row beneath the header.
        // NORMAL/SHIZUKU is communicated only by the mode switch itself.
        installStatusView = null;

        // The silent install has no popup of its own, so the patcher shows the
        // work itself: a turning ring, a breathing label and a sweeping bar.
        installStrip = new LinearLayout(this);
        installStrip.setOrientation(LinearLayout.HORIZONTAL);
        installStrip.setGravity(Gravity.CENTER_VERTICAL);
        installStrip.setPadding(dp(14), dp(8), dp(14), dp(8));
        installStrip.setVisibility(View.GONE);
        installLoader = new com.yinetsu.studio.ui.PatchGlyphView(this);
        installStrip.addView(installLoader, new LinearLayout.LayoutParams(dp(22), dp(22)));
        installLabel = text("", 10, UiTheme.textPrimary(), true);
        installLabel.setPadding(dp(10), 0, 0, 0);
        installStrip.addView(installLabel, new LinearLayout.LayoutParams(0, -2, 1));
        page.addView(installStrip, new LinearLayout.LayoutParams(-1, -2));

        installBar = new com.yinetsu.studio.ui.ShimmerBar(this);
        installBar.setIndeterminate(true);
        installBar.setVisibility(View.GONE);
        page.addView(installBar, new LinearLayout.LayoutParams(-1, dp(3)));

        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setPadding(dp(8), dp(6), dp(8), dp(6));
        for (int index = 0; index < TABS.length; index++) {
            final int tabIndex = index;
            TextView tab = text(TABS[index], 9, UiTheme.textPrimary(), true);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(dp(4), dp(9), dp(4), dp(9));
            tab.setBackground(ripple(UiTheme.chipBg(), UiTheme.chipStroke()));
            tab.setOnClickListener(v -> {
                selectedTab = tabIndex;
                showTab(tabIndex);
            });
            LinearLayout.LayoutParams tabP = new LinearLayout.LayoutParams(0, dp(38), 1);
            tabP.setMargins(dp(3), 0, dp(3), 0);
            tabBar.addView(tab, tabP);
        }
        page.addView(tabBar, new LinearLayout.LayoutParams(-1, dp(50)));

        pathView = text("", 8.5f, UiTheme.textMuted(), true);
        pathView.setSingleLine(true);
        pathView.setEllipsize(android.text.TextUtils.TruncateAt.START);
        pathView.setPadding(dp(14), dp(6), dp(14), dp(6));
        page.addView(pathView);

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(12), dp(6), dp(12), dp(24));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        setContentView(page);
        updateInstallUi();
    }

    /* ------------------------------------------------------- appearance + mode */

    /** Flips the light/dark appearance of the whole app. */
    private void toggleAppearance(){
        UiTheme.setMode(this,UiTheme.isDark()?UiTheme.MODE_LIGHT:UiTheme.MODE_DARK);
        build();
        showTab(selectedTab);
        applySystemBars();
    }

    /**
     * The installation mode switch.
     *
     * NORMAL hands the APK to the Android package installer (the popup).
     * SHIZUKU uses the shell of Shizuku: the APK is installed silently, with
     * no popup. When Shizuku is not running the app says so and keeps the
     * system installer as the fallback, so the switch can never dead end.
     */
    private void toggleInstallMode(){
        final int current=com.yinetsu.studio.install.ApkInstaller.mode(this);
        final int next=current==com.yinetsu.studio.install.ApkInstaller.MODE_SHIZUKU
                ?com.yinetsu.studio.install.ApkInstaller.MODE_NORMAL
                :com.yinetsu.studio.install.ApkInstaller.MODE_SHIZUKU;
        com.yinetsu.studio.install.ApkInstaller.setMode(this,next);
        haptic();
        updateInstallUi();
        if(next==com.yinetsu.studio.install.ApkInstaller.MODE_SHIZUKU
                &&!com.yinetsu.studio.install.ApkInstaller.shizukuReady()){
            explainShizuku();
        }
    }

    /** Repaints the mode pill and the status line with the real state. */
    private void updateInstallUi(){
        if(installModeButton==null)return;
        final int mode=com.yinetsu.studio.install.ApkInstaller.mode(this);
        final boolean shizukuMode=mode==com.yinetsu.studio.install.ApkInstaller.MODE_SHIZUKU;
        final boolean ready=com.yinetsu.studio.install.ApkInstaller.shizukuReady();
        installModeButton.setText(shizukuMode?"⤓ SHIZUKU":"⤓ NORMAL");
        installModeButton.setTextColor(shizukuMode&&ready
                ?UiTheme.accentInk(UiTheme.selectedAccent(this))
                :UiTheme.textSecondary());
        installModeButton.setBackground(ripple(UiTheme.chipBg(),UiTheme.chipStroke()));
        if(installStatusView!=null&&!installBusy){
            installStatusView.setText(com.yinetsu.studio.install.ApkInstaller.statusText(this));
            installStatusView.setTextColor(shizukuMode&&ready?UiTheme.positive():UiTheme.textMuted());
        }
    }

    /**
     * The anti-split switch of the inject dialog.
     *
     * ONE APK merges the native libraries of the split APKs into the patched
     * base and takes the split requirement out of the manifest, so the package
     * installs on its own: a monolithic package can never update a split
     * install. SPLIT PACKAGE keeps the container and re-signs the splits with
     * the same key, for the installers that handle a set.
     *
     * <p>The switch itself lives in the inject dialog: it belongs to the patch
     * that is about to run and not to the header of the patcher.</p>
     */
    private final YinetsuDialogs.AntiSplit antiSplitSwitch = new YinetsuDialogs.AntiSplit() {
        @Override public boolean enabled() {
            return PatchEngine.antiSplit(PatchActivity.this);
        }
        @Override public void setEnabled(boolean value) {
            PatchEngine.setAntiSplit(PatchActivity.this, value);
            haptic();
        }
    };

    /**
     * The REMOVE ADS switch of the inject dialog.
     *
     * <p>It sits right under the ANTI SPLIT card. The option belongs to the
     * patch that is about to run, so it lives in the dialog and not in the
     * header of the patcher.</p>
     */
    private final YinetsuDialogs.RemoveAds removeAdsSwitch = new YinetsuDialogs.RemoveAds() {
        @Override public boolean enabled() {
            return PatchEngine.removeAds(PatchActivity.this);
        }
        @Override public void setEnabled(boolean value) {
            PatchEngine.setRemoveAds(PatchActivity.this, value);
            haptic();
        }
    };

    /* --------------------------------------------------------- install motion */

    /**
     * Shows the live indicator of the silent install.
     *
     * The Shizuku path has no popup of its own, so the patcher shows the work
     * itself: a turning ring, a breathing label and a sweeping bar. The step
     * comes from the installer, so the text is never a guess.
     */
    private void showInstallProgress(String step){
        installBusy=true;
        if(installStrip==null)return;
        installStrip.animate().cancel();
        installStrip.setVisibility(View.VISIBLE);
        installStrip.setAlpha(1f);
        if(installLoader!=null)installLoader.start();
        if(installBar!=null){
            installBar.setVisibility(View.VISIBLE);
            installBar.setIndeterminate(true);
        }
        final String text=step==null||step.length()==0?"INSTALLING…":step;
        if(installLabel!=null){
            installLabel.setText(text);
            installLabel.setTextColor(UiTheme.textPrimary());
        }
        pulseInstallLabel();
        if(installStatusView!=null){
            installStatusView.setText("SHIZUKU  •  " + text);
            installStatusView.setTextColor(UiTheme.accentInk(UiTheme.selectedAccent(this)));
        }
    }

    /**
     * Leaves the outcome of the silent install on the strip.
     *
     * No toast and no dialog: the result stays in the patcher for a few
     * seconds and then the strip fades away on its own.
     */
    private void showInstallResult(final boolean ok,final String message){
        showInstallResult(ok,message,ok?"SHIZUKU  •  INSTALLED":"SHIZUKU  •  INSTALL FAILED");
    }

    /**
     * Leaves the outcome of the silent install on the strip.
     *
     * No toast and no dialog: the result stays in the patcher for a few
     * seconds and then the strip fades away on its own.
     */
    private void showInstallResult(final boolean ok,final String message,final String statusLine){
        installBusy=false;
        if(installStrip==null)return;
        if(installLoader!=null)installLoader.stop();
        if(installBar!=null)installBar.setVisibility(View.GONE);
        cancelInstallPulse();
        if(installLabel!=null){
            installLabel.setText((ok?"✓   ":"✕   ")+(message==null
                    ?(ok?"INSTALLED SILENTLY":"INSTALL FAILED"):message));
            installLabel.setTextColor(ok?UiTheme.positive():UiTheme.warning());
        }
        if(installStatusView!=null){
            installStatusView.setText(statusLine);
            installStatusView.setTextColor(ok?UiTheme.positive():UiTheme.warning());
        }
        main.postDelayed(new Runnable(){public void run(){
            if(installStrip==null)return;
            installStrip.animate().alpha(0f).setDuration(320L).withEndAction(new Runnable(){
                public void run(){
                    if(installStrip==null)return;
                    installStrip.setVisibility(View.GONE);
                    installStrip.setAlpha(1f);
                    updateInstallUi();
                }
            }).start();
        }},3200L);
    }

    /** Hides the indicator without a result line. */
    private void hideInstallProgress(){
        installBusy=false;
        cancelInstallPulse();
        if(installLoader!=null)installLoader.stop();
        if(installBar!=null)installBar.setVisibility(View.GONE);
        if(installStrip!=null){
            installStrip.animate().cancel();
            installStrip.setVisibility(View.GONE);
            installStrip.setAlpha(1f);
        }
        updateInstallUi();
    }

    /** The label breathes while the installer works, it shows the work is alive. */
    private void pulseInstallLabel(){
        cancelInstallPulse();
        if(installLabel==null)return;
        installPulse=ObjectAnimator.ofFloat(installLabel,View.ALPHA,1f,.55f);
        installPulse.setDuration(850L);
        installPulse.setRepeatCount(ObjectAnimator.INFINITE);
        installPulse.setRepeatMode(ObjectAnimator.REVERSE);
        installPulse.start();
    }

    /** Stops the breathing of the install label. */
    private void cancelInstallPulse(){
        if(installPulse!=null){
            installPulse.cancel();
            installPulse=null;
        }
        if(installLabel!=null)installLabel.setAlpha(1f);
    }

    /**
     * Explains the Shizuku state and offers the two real ways out: ask for
     * the permission (the service is already running) or open the Shizuku app
     * (the service is not running yet).
     */
    private void explainShizuku(){
        final boolean running=com.yinetsu.studio.install.ApkInstaller.shizukuRunning();
        final String message=running
                ?"Shizuku is running, but Yinetsu Guardian still needs its permission.\n\n"
                +"Tap ALLOW to grant it. After that every patched APK is installed "
                +"silently: no Android popup, no extra tap."
                :"Shizuku is not running, so a silent install is not possible yet.\n\n"
                +"Start Shizuku (or Sui) on the phone, grant Yinetsu Guardian the "
                +"permission once, and every patched APK is installed silently.\n\n"
                +"Until then the normal system installer is used.";
        YinetsuDialogs.result(this,"SHIZUKU INSTALL MODE",message,true,
                running?"ALLOW":"OPEN SHIZUKU",()->{
                    if(running){
                        try{
                            com.yinetsu.studio.install.ApkInstaller.requestShizukuPermission(this);
                            toast("Shizuku permission requested");
                        }catch(Throwable ignored){}
                    }else{
                        openShizukuApp();
                    }
                });
    }

    /** Opens the Shizuku app when it is installed on the device. */
    private void openShizukuApp(){
        try{
            Intent intent=getPackageManager().getLaunchIntentForPackage("mo.shizuku.privileged.api");
            if(intent!=null){
                startActivity(intent);
                return;
            }
        }catch(Throwable ignored){}
        toast("Shizuku is not installed on this device");
    }

    /** A short haptic tick for the mode switch. */
    private void haptic(){
        try{
            android.os.Vibrator vibrator=(android.os.Vibrator)getSystemService(Context.VIBRATOR_SERVICE);
            if(vibrator!=null&&vibrator.hasVibrator())vibrator.vibrate(12);
        }catch(Throwable ignored){}
    }

    /* ----------------------------------------------------------------- tabs */

    private void showTab(int index) {
        content.removeAllViews();
        if (index == 0) showApps(false);
        else if (index == 1) showApps(true);
        else if (index == 2) showStorage();
        else showWorkspace();
    }

    private void showApps(final boolean system) {
        pathView.setText(system ? "INSTALLED SYSTEM APPS" : "INSTALLED USER APPS");
        content.removeAllViews();
        final EditText search = searchField("Search app name or package…");
        content.addView(search, new LinearLayout.LayoutParams(-1, dp(46)));
        final TextView countLabel = text("READING INSTALLED PACKAGES…", 8.5f,
                UiTheme.textMuted(), true);
        content.addView(countLabel);
        new Thread(() -> {
            final List<AppEntry> apps = new ArrayList<>();
            try {
                PackageManager packages = getPackageManager();
                List<ApplicationInfo> installed = packages.getInstalledApplications(0);
                for (ApplicationInfo info : installed) {
                    boolean isSystem = (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                    if (isSystem != system) continue;
                    AppEntry entry = new AppEntry();
                    entry.packageName = info.packageName;
                    entry.label = packages.getApplicationLabel(info).toString();
                    entry.path = info.sourceDir;
                    entry.icon = packages.getApplicationIcon(info);
                    entry.system = isSystem;
                    apps.add(entry);
                }
                Collections.sort(apps, (a, b) -> a.label.compareToIgnoreCase(b.label));
            } catch (Throwable ignored) { }
            main.post(() -> {
                if (isFinishing() || content == null) return;
                Runnable[] render = new Runnable[1];
                render[0] = () -> {
                    String q = search.getText().toString().trim().toLowerCase(Locale.US);
                    if (content.getChildCount() > 2) content.removeViews(2, content.getChildCount()-2);
                    int shown = 0;
                    for (AppEntry entry : apps) {
                        if (!q.isEmpty() && !entry.label.toLowerCase(Locale.US).contains(q)
                                && !entry.packageName.toLowerCase(Locale.US).contains(q)) continue;
                        content.addView(appRow(entry)); shown++;
                    }
                    countLabel.setText(shown + (system ? " SYSTEM APPS" : " USER APPS") + "  •  TAP TO PATCH");
                    if (shown == 0) content.addView(text("No matching applications.", 10, UiTheme.textMuted(), false));
                };
                render[0].run();
                search.addTextChangedListener(new TextWatcher() {
                    public void beforeTextChanged(CharSequence s,int st,int c,int a){}
                    public void onTextChanged(CharSequence s,int st,int before,int count){render[0].run();}
                    public void afterTextChanged(Editable e){}
                });
            });
        }).start();
    }

    private View appRow(final AppEntry entry) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(9), dp(10), dp(9));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
        background.setCornerRadius(dp(14));
        background.setStroke(dp(1), UiTheme.hairline());
        row.setBackground(ripple(background, UiTheme.rippleSoft()));

        ImageView icon = new ImageView(this);
        if (entry.icon != null) icon.setImageDrawable(entry.icon);
        row.addView(icon, new LinearLayout.LayoutParams(dp(42), dp(42)));

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(entry.label, 12, UiTheme.textPrimary(), true);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        labels.addView(name);
        labels.addView(text(entry.packageName, 8.5f, UiTheme.textMuted(), false));
        LinearLayout.LayoutParams labelsP = new LinearLayout.LayoutParams(0, -2, 1);
        labelsP.leftMargin = dp(10);
        row.addView(labels, labelsP);

        TextView badge = text(entry.system ? "SYSTEM" : "USER",
                8, UiTheme.textFaint(), true);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(dp(8), dp(6), dp(8), dp(6));
        badge.setBackground(ripple(UiTheme.chipBg(), UiTheme.chipStroke()));
        row.addView(badge, new LinearLayout.LayoutParams(-2, dp(28)));

        LinearLayout.LayoutParams rowP = new LinearLayout.LayoutParams(-1, -2);
        rowP.bottomMargin = dp(8);
        row.setLayoutParams(rowP);
        row.setOnClickListener(v -> {
            confirmPatch(entry.path, entry.packageName, entry.label, true, entry.icon);
        });
        return row;
    }

    /* -------------------------------------------------------------- storage */

    private void showStorage() {
        if (currentDirectory == null) currentDirectory = Environment.getExternalStorageDirectory();
        listDirectory(currentDirectory);
    }

    private EditText searchField(String hint) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setTextSize(12);
        field.setTextColor(UiTheme.textPrimary());
        field.setHintTextColor(UiTheme.textMuted());
        field.setHint(hint);
        field.setPadding(dp(13), 0, dp(13), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(UiTheme.cardTop()); bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), UiTheme.hairline()); field.setBackground(bg);
        return field;
    }

    private boolean isApkContainer(File f) {
        String n=f.getName().toLowerCase(Locale.US);
        return n.endsWith(".apk") || n.endsWith(".xapk") || n.endsWith(".apks")
                || n.endsWith(".apkm") || n.endsWith(".apks.zip");
    }

    private void listDirectory(final File directory) {
        currentDirectory = directory;
        pathView.setText(directory.getAbsolutePath());
        content.removeAllViews();
        EditText search = searchField("Search APK filename…");
        content.addView(search, new LinearLayout.LayoutParams(-1, dp(46)));
        TextView scan = text(deepScanRunning ? "SCANNING STORAGE…" : "⌕  DEEP SCAN ALL ACCESSIBLE SUBFOLDERS", 9,
                UiTheme.accentInk(UiTheme.selectedAccent(this)), true);
        scan.setGravity(Gravity.CENTER_VERTICAL); scan.setPadding(dp(10),dp(10),dp(10),dp(10));
        scan.setBackground(ripple(UiTheme.chipBg(),UiTheme.chipStroke()));
        LinearLayout.LayoutParams scanP=new LinearLayout.LayoutParams(-1,-2); scanP.topMargin=dp(6); scanP.bottomMargin=dp(8);
        content.addView(scan,scanP);
        scan.setOnClickListener(v -> scanStorageRecursively(directory, scan, search));
        if (directory.getParentFile()!=null) {
            TextView up=text("‹  UP ONE LEVEL",10,UiTheme.textPrimary(),true);
            up.setPadding(dp(10),dp(10),dp(10),dp(10));
            up.setBackground(ripple(UiTheme.chipBg(),UiTheme.chipStroke()));
            content.addView(up); up.setOnClickListener(v->listDirectory(directory.getParentFile()));
        }
        content.addView(text("DEVICE STORAGE  •  APK / XAPK / APKS / APKM",8.5f,
                UiTheme.accentInk(UiTheme.selectedAccent(this)),true));
        File[] children=directory.listFiles();
        if(children==null){content.addView(text("Cannot read this folder. Android may restrict this location.",10,UiTheme.textMuted(),false));return;}
        List<File> folders=new ArrayList<>(), apks=new ArrayList<>();
        for(File child:children){if(child.isDirectory())folders.add(child);else if(isApkContainer(child))apks.add(child);}
        Collections.sort(folders); Collections.sort(apks);
        for(File folder:folders)content.addView(folderRow(folder));
        for(File apk:apks)content.addView(apkRow(apk));
        search.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int st,int c,int a){}
            public void onTextChanged(CharSequence s,int st,int before,int count){
                String q=s.toString().toLowerCase(Locale.US);
                for(int i=0;i<content.getChildCount();i++){
                    View child=content.getChildAt(i);
                    if(child==search||child==scan)continue;
                    Object tag=child.getTag();
                    if(tag instanceof String){String value=(String)tag;child.setVisibility(q.isEmpty()||value.contains(q)?View.VISIBLE:View.GONE);}
                }
            }
            public void afterTextChanged(Editable e){}
        });
    }

    private void scanStorageRecursively(final File root, final TextView status, final EditText search) {
        if(deepScanRunning)return;
        deepScanRunning=true; status.setText("SCANNING ACCESSIBLE STORAGE…");
        new Thread(() -> {
            final List<File> found=new ArrayList<>();
            java.util.ArrayDeque<File> stack=new java.util.ArrayDeque<>();
            java.util.HashSet<String> visited=new java.util.HashSet<>(); stack.push(root);
            int visitedCount=0;
            while(!stack.isEmpty() && visitedCount<50000){
                File dir=stack.pop();
                try{
                    String canonical=dir.getCanonicalPath(); if(!visited.add(canonical))continue;
                    File[] entries=dir.listFiles(); if(entries==null)continue; visitedCount++;
                    for(File f:entries){
                        if(f.isDirectory()){String n=f.getName(); if(!".".equals(n)&&!"..".equals(n))stack.push(f);}
                        else if(isApkContainer(f))found.add(f);
                    }
                }catch(Throwable ignored){}
            }
            Collections.sort(found,(a,b)->a.getAbsolutePath().compareToIgnoreCase(b.getAbsolutePath()));
            main.post(() -> {
                deepScanRunning=false; discoveredApks.clear(); discoveredApks.addAll(found);
                content.removeAllViews(); content.addView(search,new LinearLayout.LayoutParams(-1,dp(46)));
                status.setText("DEEP SCAN COMPLETE  •  "+found.size()+" APK CONTAINERS FOUND");
                content.addView(status); status.setOnClickListener(null);
                TextView note=text("Search results include nested accessible folders. Restricted Android directories may not be visible.",8.5f,UiTheme.textMuted(),false);
                content.addView(note);
                Runnable[] filter=new Runnable[1]; filter[0]=()->{
                    String q=search.getText().toString().toLowerCase(Locale.US);
                    while(content.getChildCount()>3)content.removeViewAt(3);
                    int shown=0;
                    for(File f:discoveredApks){String full=f.getAbsolutePath().toLowerCase(Locale.US);
                        if(!q.isEmpty()&&!full.contains(q))continue;
                        content.addView(apkRow(f)); shown++;
                    }
                    if(shown==0)content.addView(text("No matching APK files found.",10,UiTheme.textMuted(),false));
                }; filter[0].run();
                search.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int st,int c,int a){} public void onTextChanged(CharSequence s,int st,int b,int c){filter[0].run();} public void afterTextChanged(Editable e){}});
            });
        }).start();
    }

    private View folderRow(final File folder) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(9), dp(10), dp(9));
        GradientDrawable background = new GradientDrawable();
        background.setColor(UiTheme.cardTop());
        background.setCornerRadius(dp(14));
        background.setStroke(dp(1), UiTheme.hairline());
        row.setBackground(ripple(background, UiTheme.rippleSoft()));
        row.addView(text("▣", 13, UiTheme.accentInk(UiTheme.selectedAccent(this)), true),
                new LinearLayout.LayoutParams(dp(30), dp(28)));
        TextView name = text(folder.getName(), 11.5f, UiTheme.textPrimary(), true);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams nameP = new LinearLayout.LayoutParams(0, -2, 1);
        nameP.leftMargin = dp(8);
        row.addView(name, nameP);
        LinearLayout.LayoutParams rowP = new LinearLayout.LayoutParams(-1, -2);
        rowP.bottomMargin = dp(6);
        row.setLayoutParams(rowP);
        row.setTag(folder.getName().toLowerCase(Locale.US));
        row.setOnClickListener(v -> listDirectory(folder));
        return row;
    }

    private View apkRow(final File apk) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(9), dp(10), dp(9));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
        background.setCornerRadius(dp(14));
        background.setStroke(dp(1), UiTheme.hairline());
        row.setBackground(ripple(background, UiTheme.rippleSoft()));
        row.addView(text("⬢", 13, UiTheme.accentInk(UiTheme.selectedAccent(this)), true),
                new LinearLayout.LayoutParams(dp(30), dp(28)));
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(apk.getName(), 11.5f, UiTheme.textPrimary(), true);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        labels.addView(name);
        labels.addView(text(size(apk.length()), 8.5f, UiTheme.textMuted(), false));
        LinearLayout.LayoutParams labelsP = new LinearLayout.LayoutParams(0, -2, 1);
        labelsP.leftMargin = dp(8);
        row.addView(labels, labelsP);
        TextView badge = text("APK", 8, UiTheme.textFaint(), true);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(dp(8), dp(6), dp(8), dp(6));
        badge.setBackground(ripple(UiTheme.chipBg(), UiTheme.chipStroke()));
        row.addView(badge, new LinearLayout.LayoutParams(-2, dp(28)));
        LinearLayout.LayoutParams rowP = new LinearLayout.LayoutParams(-1, -2);
        rowP.bottomMargin = dp(6);
        row.setLayoutParams(rowP);
        row.setTag(apk.getAbsolutePath().toLowerCase(Locale.US));
        row.setOnClickListener(v -> confirmPatch(apk.getAbsolutePath(), null, apk.getName(), false, null));
        return row;
    }

    /* ------------------------------------------------------------- workspace */

    private void showWorkspace() {
        pathView.setText(Workspace.root().getAbsolutePath());
        content.removeAllViews();
        Workspace.ensureReady();

        content.addView(workspaceHeader());

        LinearLayout folders = new LinearLayout(this);
        folders.setOrientation(LinearLayout.HORIZONTAL);
        String[] names = {Workspace.PATCHED, Workspace.LOGS, Workspace.BACKUPS};
        for (final String name : names) {
            final File folder = new File(Workspace.root(), name);
            LinearLayout tile = new LinearLayout(this);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER);
            tile.setPadding(dp(8), dp(12), dp(8), dp(12));
            GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
            background.setCornerRadius(dp(14));
            background.setStroke(dp(1), UiTheme.hairline());
            tile.setBackground(ripple(background, UiTheme.rippleSoft()));
            tile.addView(text("▣", 16, UiTheme.accentInk(UiTheme.selectedAccent(this)), true));
            TextView label = text(name, 8.5f, UiTheme.textSecondary(), true);
            label.setPadding(0, dp(4), 0, 0);
            tile.addView(label);
            tile.setOnClickListener(v -> {
                currentDirectory = folder;
                selectedTab = 2;
                showTab(2);
            });
            LinearLayout.LayoutParams tileP = new LinearLayout.LayoutParams(0, -2, 1);
            tileP.setMargins(dp(3), 0, dp(3), 0);
            folders.addView(tile, tileP);
        }
        content.addView(folders, new LinearLayout.LayoutParams(-1, -2));

        content.addView(text("PATCHED APKS IN THE WORKSPACE", 8.5f,
                UiTheme.accentInk(UiTheme.selectedAccent(this)), true));

        final List<File> patched = Workspace.listPatchedApks();
        if (patched.isEmpty()) {
            content.addView(text("No patched APK yet. Patch an app and it lands here automatically.",
                    10, UiTheme.textMuted(), false));
        } else {
            for (final File apk : patched) content.addView(workspaceApkRow(apk));
        }

        content.addView(text("ACTIVE / INACTIVE  •  INSTALLED YINETSU APPS", 8.5f,
                UiTheme.accentInk(UiTheme.selectedAccent(this)), true));
        activeContainer = new LinearLayout(this);
        activeContainer.setOrientation(LinearLayout.VERTICAL);
        content.addView(activeContainer);
        activeContainer.addView(text("Scanning installed packages for the bridge agent…", 9,
                UiTheme.textMuted(), false));

        new Thread(() -> {
            final List<ActiveEntry> active = scanActive();
            main.post(() -> {
                if (activeContainer == null) return;
                activeContainer.removeAllViews();
                if (active.isEmpty()) {
                    activeContainer.addView(text("No installed app carries the Yinetsu agent yet.",
                            10, UiTheme.textMuted(), false));
                    return;
                }
                for (ActiveEntry entry : active) activeContainer.addView(activeRow(entry));
            });
        }).start();
    }

    private View workspaceHeader() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
        background.setCornerRadius(dp(16));
        background.setStroke(dp(1), UiTheme.hairline());
        card.setBackground(background);
        card.addView(text("YINETSU WORKSPACE", 13, UiTheme.textPrimary(), true));
        TextView path = text(Workspace.root().getAbsolutePath(), 9, UiTheme.textMuted(), false);
        path.setPadding(0, dp(5), 0, 0);
        card.addView(path);
        TextView note = text("Main storage  •  every patched APK is stored here", 9,
                UiTheme.accentInk(UiTheme.selectedAccent(this)), true);
        note.setPadding(0, dp(6), 0, 0);
        card.addView(note);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(10);
        card.setLayoutParams(params);
        return card;
    }

    private View workspaceApkRow(final File apk) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(9), dp(10), dp(9));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
        background.setCornerRadius(dp(14));
        background.setStroke(dp(1), UiTheme.hairline());
        row.setBackground(ripple(background, UiTheme.rippleSoft()));

        row.addView(text("⬢", 13, UiTheme.accentInk(UiTheme.selectedAccent(this)), true),
                new LinearLayout.LayoutParams(dp(30), dp(28)));

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(apk.getName(), 11.5f, UiTheme.textPrimary(), true);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        labels.addView(name);
        labels.addView(text(size(apk.length()) + "  •  " + stamp(apk.lastModified()), 8.5f,
                UiTheme.textMuted(), false));
        LinearLayout.LayoutParams labelsP = new LinearLayout.LayoutParams(0, -2, 1);
        labelsP.leftMargin = dp(8);
        row.addView(labels, labelsP);

        TextView badge = text(isContainer(apk) ? "SHARE" : "INSTALL", 8,
                UiTheme.accentInk(UiTheme.selectedAccent(this)), true);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(dp(8), dp(6), dp(8), dp(6));
        badge.setBackground(ripple(UiTheme.chipBg(), UiTheme.chipStroke()));
        row.addView(badge, new LinearLayout.LayoutParams(-2, dp(28)));

        LinearLayout.LayoutParams rowP = new LinearLayout.LayoutParams(-1, -2);
        rowP.bottomMargin = dp(6);
        row.setLayoutParams(rowP);
        row.setOnClickListener(v -> installFromWorkspace(apk));
        return row;
    }

    private View activeRow(final ActiveEntry entry) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(9), dp(10), dp(9));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
        background.setCornerRadius(dp(14));
        background.setStroke(dp(1), UiTheme.hairline());
        row.setBackground(ripple(background, UiTheme.rippleSoft()));

        if (entry.icon != null) {
            ImageView icon = new ImageView(this);
            icon.setImageDrawable(entry.icon);
            row.addView(icon, new LinearLayout.LayoutParams(dp(40), dp(40)));
        }

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text(entry.label, 12, UiTheme.textPrimary(), true));
        labels.addView(text(entry.packageName, 8.5f, UiTheme.textMuted(), false));
        LinearLayout.LayoutParams labelsP = new LinearLayout.LayoutParams(0, -2, 1);
        labelsP.leftMargin = dp(10);
        row.addView(labels, labelsP);

        TextView badge = text("● ACTIVE", 8.5f, UiTheme.positive(), true);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(dp(8), dp(6), dp(8), dp(6));
        badge.setBackground(ripple(UiTheme.chipBg(), UiTheme.chipStroke()));
        row.addView(badge, new LinearLayout.LayoutParams(-2, dp(28)));

        LinearLayout.LayoutParams rowP = new LinearLayout.LayoutParams(-1, -2);
        rowP.bottomMargin = dp(8);
        row.setLayoutParams(rowP);
        row.setOnClickListener(v -> {
            Intent intent = getPackageManager().getLaunchIntentForPackage(entry.packageName);
            if (intent != null) startActivity(intent);
        });
        return row;
    }

    /** Finds the installed apps that already carry the injected agent. */
    private List<ActiveEntry> scanActive() {
        List<ActiveEntry> result = new ArrayList<>();
        try {
            PackageManager manager = getPackageManager();
            List<ApplicationInfo> installed = manager.getInstalledApplications(0);
            for (ApplicationInfo info : installed) {
                if (!isPatched(manager, info.packageName)) continue;
                ActiveEntry entry = new ActiveEntry();
                entry.packageName = info.packageName;
                entry.label = manager.getApplicationLabel(info).toString();
                entry.icon = manager.getApplicationIcon(info);
                result.add(entry);
            }
            Collections.sort(result, (left, right) -> left.label.compareToIgnoreCase(right.label));
        } catch (Throwable ignored) {
        }
        return result;
    }

    private void installFromWorkspace(final File apk) {
        pendingInstall = apk;
        pendingPackage = null;
        pendingContainer = null;
        // A split container is not installable by the APK installer: it holds
        // the base and the splits as separate entries. It used to be written
        // and then never mentioned again, so the set nobody could reach was
        // dead weight in the workspace.
        if (isContainer(apk)) {
            showContainerDialog(apk);
            return;
        }
        try {
            pendingPackage = com.yinetsu.studio.patch.AxmlReader.read(apk).packageName();
        } catch (Throwable ignored) { }
        showInstallConfirmation(apk, pendingPackage);
    }

    /** True for the split containers the engine writes (XAPK / APKS / APKM). */
    private static boolean isContainer(File file) {
        if (file == null) return false;
        String name = file.getName().toLowerCase(java.util.Locale.US);
        return name.endsWith(".xapk") || name.endsWith(".apks") || name.endsWith(".apkm");
    }

    /**
     * Explains a split container and offers it to another app.
     *
     * <p>The container is the whole set: the patched base plus every split
     * signed with the same key. Only a split-aware installer can take it,
     * which is why it is shared instead of handed to the APK installer.</p>
     */
    private void showContainerDialog(final File container) {
        String body = "SPLIT CONTAINER READY\n\n"
                + "File: " + container.getName() + "\n"
                + "Size: " + size(container.length()) + "\n\n"
                + "This file is the whole split set: the patched base APK plus the "
                + "split APKs, all signed with the Yinetsu key. Android's package "
                + "installer cannot open it, so it is sent to a split installer "
                + "(or to the device that needs it) instead.\n\n"
                + "The single APK next to it installs on its own.";
        YinetsuDialogs.result(this, "SPLIT CONTAINER", body, true, "SHARE CONTAINER", () -> {
            File staged = com.yinetsu.studio.ApkProvider.setPending(this, container,
                    container.getName());
            if (staged == null) {
                YinetsuDialogs.result(this, "SHARE UNAVAILABLE",
                        "The container stays in the workspace: "
                                + container.getAbsolutePath(), false, "CLOSE", null);
                return;
            }
            try {
                Intent share = new Intent(Intent.ACTION_SEND);
                share.setType("application/octet-stream");
                share.putExtra(Intent.EXTRA_STREAM, com.yinetsu.studio.ApkProvider.uri());
                share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(share, "Send split container"));
            } catch (Throwable failure) {
                YinetsuDialogs.result(this, "SHARE UNAVAILABLE",
                        "The container stays in the workspace: "
                                + container.getAbsolutePath(), false, "CLOSE", null);
            }
        });
    }

    /** Looks for the injected payload inside the installed package. */
    private boolean isPatched(PackageManager manager, String packageName) {
        try {
            ApplicationInfo info = manager.getApplicationInfo(packageName, 0);
            return com.yinetsu.studio.agent.AgentProbe.carriesAgent(new File(info.sourceDir));
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static byte[] readAll(java.io.InputStream input) throws java.io.IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[16384];
        int read;
        while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
        return output.toByteArray();
    }

    /* ----------------------------------------------------------------- patch */

    private void confirmPatch(String path, String packageName, String label, boolean installed,
                              android.graphics.drawable.Drawable icon) {
        final File apk = new File(path);
        if (!apk.isFile()) {
            toast("APK not found: " + path);
            return;
        }

        // Every package can be patched: the patcher does not refuse a target
        // because of its name. The manifest of the target is read by the
        // patch engine itself.
        if (!Workspace.hasStoragePermission(this)) {
            requestStorage();
            return;
        }
        String detail = "The Yinetsu bridge agent is injected into " + label + ".\n\n"
                + "The patched app keeps the original icon and the original name. No menu is added "
                + "inside it: the agent runs headless in the target process and the scanner stays "
                + "inside the Yinetsu floating overlay.\n\n"
                + (installed
                ? "Installing the patched build replaces the current app and clears its data."
                : "The patched build is signed with the Yinetsu key and can be installed right after.");
        YinetsuDialogs.confirmPatch(this, icon, label,
                packageName == null ? apk.getName() : packageName, detail,
                Workspace.patchedDir().getAbsolutePath() + File.separator,
                antiSplitSwitch,
                removeAdsSwitch,
                () -> runPatch(apk, packageName, label));
    }

    private void runPatch(File apk, String packageName, String label) {
        // The package of the target is read from the APK when the row came
        // from storage. Every package can be patched: the name of the app
        // never decides anything here.
        String targetPackage = packageName;
        if (targetPackage == null || targetPackage.length() == 0) {
            try {
                targetPackage = AxmlReader.read(apk).packageName();
            } catch (Throwable ignored) {
            }
        }
        PatchingService.Snapshot active = PatchingService.snapshot(this);
        if (active.running) {
            toast("A patch job is already running");
            refreshPatchUiFromService();
            return;
        }
        try {
            patchProgress = YinetsuDialogs.showPatching(this, label, System.currentTimeMillis(),
                    packageName, apk.getName());
            patchProgress.update(new PatchProgressReporter.Snap(
                    PatchProgressReporter.PREPARE, "Preparing", "Preparing patch engine…",
                    1, false, 0, 0, 0L, 0L, false));
            currentPatchJobId = null;
            // The split APKs are resolved here, where the failure is visible,
            // instead of leaving it to the silent lookup inside the engine.
            PatchingService.start(this, apk, packageName, label, resolveSplits(targetPackage));
        } catch (Throwable failure) {
            if (patchProgress != null) {
                patchProgress.dismiss();
                patchProgress = null;
            }
            YinetsuDialogs.result(this, "PATCH COULD NOT START",
                    failure.getMessage() == null ? "Android could not start the patch service." : failure.getMessage(),
                    false, "CLOSE", null);
        }
    }

    /** The split APKs of an installed package, empty when it has none. */
    private java.util.List<File> resolveSplits(String packageName) {
        java.util.List<File> splits = new java.util.ArrayList<>();
        if (packageName == null || packageName.length() == 0) return splits;
        try {
            android.content.pm.ApplicationInfo info = getPackageManager()
                    .getApplicationInfo(packageName, 0);
            if (info == null || info.splitSourceDirs == null) return splits;
            for (String path : info.splitSourceDirs) {
                if (path == null || path.length() == 0) continue;
                File split = new File(path);
                if (split.isFile()) splits.add(split);
            }
        } catch (Throwable ignored) {
        }
        return splits;
    }

    private void afterPatch(PatchEngine.PatchResult result) {
        if (result == null || result.output == null || !result.output.isFile()) return;
        pendingInstall = result.output;
        pendingPackage = result.packageName;
        // The container written next to the APK must be reachable from here,
        // otherwise nobody ever learns it exists.
        pendingContainer = result.containerOutput != null && result.containerOutput.isFile()
                ? result.containerOutput : null;
        // What the patch did is shown with the install dialog: the ad removal
        // and the Play Store wall are the two facts the user wants to know.
        StringBuilder note = new StringBuilder();
        if (result.adsRemoved > 0) {
            note.append("ADS REMOVED: ").append(result.adsRemoved)
                    .append(" ad entry point(s) were taken out of the app"
                    + (result.adsNote != null && result.adsNote.length() > 0
                    ? " (" + result.adsNote + ")" : ""))
                    .append(".\n");
        }
        if (result.playWallGuards > 0) {
            note.append("PLAY WALL REMOVED: ").append(result.playWallGuards)
                    .append(" guard(s) were taken out.\n");
        }
        pendingPatchNote = note.toString();
        boolean hasOrigin = result.playStoreBuild
                || (result.originalSigner != null && result.originalSigner.length() > 0)
                || result.splitApkCount > 0;
        if (hasOrigin) {
            showOriginNotice(result);
            return;
        }
        continueAfterPatch(result);
    }

    /** The install flow that follows the notice. */
    private void continueAfterPatch(PatchEngine.PatchResult result) {
        boolean installed = isInstalled(result.packageName);
        boolean signerMatches = !installed || PatchEngine.sameSigner(this, result.packageName);
        // A split install can never be updated by a monolithic package: the
        // package manager answers with INSTALL_FAILED_MISSING_SPLIT. The old
        // build has to go first.
        boolean splitInstall = installed && PatchEngine.installedHasSplits(this, result.packageName);
        if (installed && (!signerMatches || splitInstall)) {
            showPackageConflictConfirmation(result.output, result.packageName);
        } else {
            showInstallConfirmation(result.output, result.packageName);
        }
    }

    /**
     * Explains what the patch did about the identity of the app.
     *
     * A Play Store build is signed by the Play App Signing key and the
     * rebuilt package carries the Yinetsu key. The own-identity checks of the
     * app are covered by the spoof, but the checks that Google runs on their
     * side are not, and the user deserves to know that before the install.
     */
    private void showOriginNotice(final PatchEngine.PatchResult result) {
        StringBuilder body = new StringBuilder();
        if (result.playStoreBuild) {
            body.append("This app came from the Play Store, so it is signed by the Play App "
                    + "Signing key. Yinetsu rebuilt it and signed it with its own key.\n\n");
        } else {
            body.append("This app was signed with its own key. Yinetsu rebuilt it and signed it "
                    + "with the Yinetsu key.\n\n");
        }
        body.append("COVERED: the app's own identity checks. ");
        if (!result.identityArmed) {
            body.append("NOT ARMED: the original certificate could not be carried into the "
                    + "package, so the app still sees the Yinetsu key and may refuse to start.");
        } else if (result.spoofedLookups > 0) {
            body.append(result.spoofedLookups).append(" signature lookup(s) now answer with the "
                    + "certificate the app really had.");
        } else {
            body.append("The original certificate travels inside the patched package.");
        }
        if (result.playWallGuards > 0) {
            body.append("\nThe Play Store licensing wall was removed (")
                    .append(result.playWallGuards)
                    .append(" guard(s) taken out: the \"Get this game from Play\" screen and the "
                            + "shutdown that follows it do not come up.");
        }
        if (result.adsRemoved > 0) {
            body.append("\nADS REMOVED: ").append(result.adsRemoved)
                    .append(" ad entry point(s) were taken out of the app"
                    + (result.adsNote != null && result.adsNote.length() > 0
                    ? " (" + result.adsNote + ")" : ""))
                    .append(".");
        }
        if (result.originalSigner != null && result.originalSigner.length() > 0) {
            body.append("\nOriginal signer SHA-256: ").append(result.originalSigner);
        }
        body.append("\n\nNOT FIXABLE FROM A PATCH:\n");
        body.append("• Play Integrity / SafetyNet attestation (Google checks the real signature)\n");
        body.append("• Google Sign-In and Play Billing (the Play Store refuses the Yinetsu key)\n");
        body.append("• the Play source stamp and any native signature check\n");
        if (result.splitCount > 0) {
            body.append("\nThe install is made of ").append(result.splitCount)
                    .append(" split APKs. The patch rebuilds the base APK.\n");
        }
        if (result.splitApkCount > 0) {
            body.append("\nSPLIT PACKAGE: ").append(result.splitApkCount)
                    .append(" split APK(s) around this app.\n");
            // The patched build always stands on its own: the requirement of
            // the manifest is taken out and the libraries of the splits are
            // merged in, whatever the ANTI SPLIT switch says.
            body.append(result.mergedLibraries > 0
                    ? result.mergedLibraries + " native libraries were merged into the patched "
                    + "base, so the result is ONE apk that installs on its own."
                    : "The result is ONE apk that installs on its own.");
            if (result.manifestPatched) {
                body.append("\nThe split requirement of the manifest was removed (")
                        .append(result.manifestNote)
                        .append("), so the package manager no longer asks for the missing split.");
            }
            if (!result.antiSplit) {
                body.append("\nThe container keeps the splits and they are signed with the same key, "
                        + "so a split installer can take the whole set.");
            }
        }
        body.append("\nThe Play build is replaced by this one (its local data resets) and the "
                + "Play Store overwrites the patch on the next update of the app.");
        pendingProvenanceNote = result.playStoreBuild
                ? "This app came from the Play Store: the patched build replaces the Play build, "
                + "the local data of the app resets and the next Play update overwrites the patch."
                : "The patched build replaces this one and the local data of the app resets.";
        YinetsuDialogs.result(this, result.playStoreBuild ? "PLAY STORE BUILD PATCHED" : "APP PATCHED",
                body.toString(), true, "CONTINUE", () -> continueAfterPatch(result));
    }

    /**
     * A different signing certificate means Android cannot update in place.
     * The existing app is never removed until the user confirms this dialog.
     */
    private void showPackageConflictConfirmation(final File apk, final String packageName) {
        final boolean useShizuku = com.yinetsu.studio.install.ApkInstaller.mode(this)
                == com.yinetsu.studio.install.ApkInstaller.MODE_SHIZUKU
                && com.yinetsu.studio.install.ApkInstaller.shizukuReady();
        String body = "An app with this package is already installed, but its signing key does not "
                + "match the patched build. Android cannot replace it as an update.\n\n"
                + "Removing the existing app may erase its local data. Nothing will be removed "
                + "unless you confirm. After removal, Yinetsu will ask again before installing "
                + "the patched APK.\n\n"
                + (pendingProvenanceNote != null && pendingProvenanceNote.length() > 0
                ? pendingProvenanceNote + "\n\n" : "")
                + (useShizuku ? "Removal method: authorized Shizuku session."
                : "Removal method: Android's own uninstall confirmation.");
        YinetsuDialogs.result(this, "PACKAGE SIGNATURE CONFLICT", body, false,
                useShizuku ? "CONFIRM UNINSTALL" : "OPEN UNINSTALLER", () -> {
                    if (useShizuku) uninstallWithShizuku(packageName, apk);
                    else {
                        waitingForUninstall = true;
                        try {
                            startActivity(new Intent(Intent.ACTION_DELETE,
                                    Uri.parse("package:" + packageName)));
                        } catch (Throwable failure) {
                            waitingForUninstall = false;
                            YinetsuDialogs.result(this, "UNINSTALLER UNAVAILABLE",
                                    "Android could not open the uninstall screen. No package was removed.",
                                    false, "CLOSE", null);
                        }
                    }
                });
    }

    /** Explicit Shizuku uninstall, followed by a second explicit install choice. */
    private void uninstallWithShizuku(final String packageName, final File apk) {
        showInstallProgress("WAITING FOR SHIZUKU PACKAGE REMOVAL…");
        com.yinetsu.studio.install.ApkInstaller.uninstallShizuku(this, packageName,
                new com.yinetsu.studio.install.ApkInstaller.Callback() {
            @Override public void onStage(String stage) { showInstallProgress(stage); }
            @Override public void onResult(boolean success, String message, boolean usedShizuku) {
                hideInstallProgress();
                if (success) {
                    pendingInstall = apk;
                    pendingPackage = packageName;
                    YinetsuDialogs.result(PatchActivity.this, "PACKAGE REMOVED",
                            "The existing package was removed after your confirmation. The patched APK "
                                    + "has not been installed yet.", true, "CONTINUE TO INSTALL",
                            () -> showInstallConfirmation(apk, packageName));
                } else {
                    YinetsuDialogs.result(PatchActivity.this, "UNINSTALL FAILED",
                            message == null ? "Shizuku could not remove the existing package." : message,
                            false, "CLOSE", null);
                }
            }
        });
    }

    /** Shows a final install choice; Shizuku never installs automatically. */
    private void showInstallConfirmation(final File apk, final String packageName) {
        if (apk == null || !apk.isFile()) {
            YinetsuDialogs.result(this, "APK NOT FOUND", "The patched APK is no longer available.",
                    false, "CLOSE", null);
            return;
        }
        pendingInstall = apk;
        pendingPackage = packageName;
        if (packageName != null && isInstalled(packageName)
                && (!PatchEngine.sameSigner(this, packageName)
                || PatchEngine.installedHasSplits(this, packageName))) {
            showPackageConflictConfirmation(apk, packageName);
            return;
        }
        boolean shizukuSelected = com.yinetsu.studio.install.ApkInstaller.mode(this)
                == com.yinetsu.studio.install.ApkInstaller.MODE_SHIZUKU;
        boolean shizukuReady = com.yinetsu.studio.install.ApkInstaller.shizukuReady();
        boolean useShizuku = shizukuSelected && shizukuReady;
        String method = useShizuku
                ? "The authorized Shizuku session will ask Android Package Manager to install it."
                : "Android's package installer will open and show its own final confirmation.";
        if (shizukuSelected && !shizukuReady) {
            method = "Shizuku is unavailable right now. This will open Android's package installer instead.";
        }
        String body = "PATCHED APK READY\n\n"
                + "Package: " + (packageName == null ? apk.getName() : packageName) + "\n"
                + "File: " + apk.getName() + "\n\n"
                + method + "\n\n"
                + (pendingPatchNote == null || pendingPatchNote.length() == 0
                ? "" : pendingPatchNote + "\n")
                + "No installation starts until you press the button below.";
        if (pendingContainer != null && pendingContainer.isFile()) {
            body = "PATCHED APK READY\n\n"
                    + "Package: " + (packageName == null ? apk.getName() : packageName) + "\n"
                    + "File: " + apk.getName() + "\n"
                    + "Split container: " + pendingContainer.getName() + "\n\n"
                    + method + "\n\n"
                    + "A split container was written next to the APK. The button below installs the "
                    + "standalone APK; the container is offered in the workspace if a split "
                    + "installer is needed.\n\n"
                    + "No installation starts until you press the button below.";
        }
        YinetsuDialogs.result(this, useShizuku ? "CONFIRM SHIZUKU INSTALL" : "CONFIRM INSTALL",
                body, true, useShizuku ? "INSTALL WITH SHIZUKU" : "OPEN ANDROID INSTALLER",
                () -> launchInstaller(apk));
    }

    /**
     * Starts the installer only after showInstallConfirmation() has received
     * the user's tap. Any incompatible old package must already be removed.
     */
    private void launchInstaller(final File apk) {
        if (apk == null || !apk.isFile()) return;
        final String packageName = pendingPackage;
        final boolean silent = com.yinetsu.studio.install.ApkInstaller.silentAvailable(this);
        if (silent) showInstallProgress("STAGING APK…");
        try {
            com.yinetsu.studio.install.ApkInstaller.install(this, apk, packageName, false,
                    new com.yinetsu.studio.install.ApkInstaller.Callback() {
                @Override public void onStage(String stage) {
                    if (silent) showInstallProgress(stage);
                }
                @Override public void onResult(boolean success, String message, boolean usedShizuku) {
                    if (success) {
                        pendingInstall = null;
                        if (usedShizuku) showInstallResult(true, message);
                        else hideInstallProgress();
                        return;
                    }
                    hideInstallProgress();
                    if (!com.yinetsu.studio.install.ApkInstaller.unknownSourcesGranted(PatchActivity.this)
                            && !usedShizuku) {
                        waitingForInstallPermission = true;
                        YinetsuDialogs.result(PatchActivity.this, "INSTALL PERMISSION",
                                "Enable Install unknown apps for Yinetsu Guardian, then return. "
                                        + "You will be asked to confirm the install again.",
                                true, "OPEN SETTINGS", () ->
                                        com.yinetsu.studio.install.ApkInstaller
                                                .openUnknownSourcesSettings(PatchActivity.this));
                        return;
                    }
                    final boolean canSilent = !usedShizuku
                            && com.yinetsu.studio.install.ApkInstaller.shizukuReady();
                    String body = message == null ? "The installer refused the APK." : message;
                    if (canSilent) body += "\n\nShizuku is ready. You can review and explicitly confirm a retry.";
                    YinetsuDialogs.result(PatchActivity.this, "INSTALL FAILED", body,
                            false, canSilent ? "REVIEW SHIZUKU INSTALL" : "CLOSE",
                            canSilent ? () -> retrySilently(apk, packageName) : null);
                }
            });
        } catch (Throwable failure) {
            hideInstallProgress();
            toast("Installer refused the APK: " + failure.getMessage());
        }
    }

    /** A retry also returns through the same explicit confirmation dialog. */
    private void retrySilently(final File apk, final String packageName) {
        if (!com.yinetsu.studio.install.ApkInstaller.shizukuReady()) {
            YinetsuDialogs.result(this, "SHIZUKU UNAVAILABLE",
                    "Start Shizuku and grant Yinetsu Guardian permission before retrying.",
                    false, "CLOSE", null);
            return;
        }
        com.yinetsu.studio.install.ApkInstaller.setMode(this,
                com.yinetsu.studio.install.ApkInstaller.MODE_SHIZUKU);
        updateInstallUi();
        showInstallConfirmation(apk, packageName);
    }

    /** True when the package is installed on the device right now. */
    private boolean isInstalled(String packageName) {
        if (packageName == null || packageName.length() == 0) return false;
        try {
            getPackageManager().getApplicationInfo(packageName, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Serializes the read-modify-write of the patched list. Two patches that
     * finish close together used to drop one entry: both read the same list
     * and the second write replaced the first one. */
    private static final Object PATCHED_LIST_LOCK = new Object();

    private void rememberPatched(String packageName, String label) {
        if (packageName == null || packageName.length() == 0) return;
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        synchronized (PATCHED_LIST_LOCK) {
            String raw = prefs.getString("packages", "");
            StringBuilder builder = new StringBuilder();
            if (raw != null && raw.length() > 0) {
                /* Element-wise, not substring: a contains() on the whole list
                 * treats "com.foo.bar" as already present when "com.foo" is. */
                boolean seen = false;
                for (String part : raw.split(";")) {
                    String value = part.trim();
                    if (value.length() == 0) continue;
                    if (value.equals(packageName)) seen = true;
                    builder.append(value).append(';');
                }
                if (!seen) builder.append(packageName).append(';');
            } else {
                builder.append(packageName).append(';');
            }
            prefs.edit().putString("packages", builder.toString()).apply();
        }
    }

    /* ------------------------------------------------------------ permissions */

    private void ensureStorageAccess() {
        if (Workspace.hasStoragePermission(this)) {
            Workspace.ensureReady();
            return;
        }
        requestStorage();
    }

    private void requestStorage() {
        YinetsuDialogs.result(this, "STORAGE ACCESS",
                "Yinetsu stores every patched APK in the YINETSU WORKSPACE folder on the main "
                        + "storage. Android needs your permission to write there.",
                true, "ALLOW STORAGE", () -> {
                    try {
                        requestPermissions(new String[]{
                                Manifest.permission.READ_EXTERNAL_STORAGE,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE}, PERMISSION_REQUEST);
                    } catch (Throwable ignored) {
                    }
                });
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                                   int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        // The Shizuku permission comes back through the same callback: refresh the
        // mode pill and the status line so the switch shows the real state.
        if (requestCode == com.yinetsu.studio.install.ApkInstaller.SHIZUKU_REQUEST_CODE) {
            updateInstallUi();
            final boolean ready=com.yinetsu.studio.install.ApkInstaller.shizukuReady();
            // No toast: the state of the installer is shown on the live strip.
            showInstallResult(ready, ready ? "SHIZUKU PERMISSION GRANTED"
                    : "SHIZUKU PERMISSION DENIED",
                    "SHIZUKU  •  " + (ready ? "PERMISSION GRANTED" : "PERMISSION DENIED"));
            return;
        }
        if (requestCode != PERMISSION_REQUEST) return;
        if (Workspace.hasStoragePermission(this)) {
            Workspace.ensureReady();
            toast("YINETSU WORKSPACE ready");
            if (selectedTab == 3) showTab(3);
        } else {
            YinetsuDialogs.result(this, "STORAGE DENIED",
                    "Without storage access the patched APK cannot be saved in the workspace.",
                    false, "CLOSE", null);
        }
    }

    /* -------------------------------------------------------------- helpers */

    private boolean isBankingProtectionError(String message, String detail) {
        String combined = ((message == null ? "" : message) + " "
                + (detail == null ? "" : detail)).toLowerCase(Locale.US);
        return combined.contains("patch blocked")
                || combined.contains("does not allow patching banking")
                || combined.contains("protected financial target");
    }

    /**
     * Rotates the banking-protection copy on every blocked attempt. The index is
     * persisted so repeated attempts, including after restarting the app, keep
     * receiving a different message instead of resetting to the first one.
     */
    private String nextBankingProtectionMessage() {
        final String[] messages = {
            "NICE TRY, MOTHERFUCKER! BANKING APPS, DIGITAL WALLETS, AND FINANCIAL APPS ARE OFF-LIMITS. WE DO NOT ALLOW THAT SHIT HERE.",
            "MAN?! ARE YOU DEAF? WE DO NOT ALLOW BANKING APPS TO BE PATCHED. PICK A DIFFERENT APP.",
            "NOPE. NOT HAPPENING. YOUR BANKING APP IS PROTECTED. STOP TRYING TO PATCH FINANCIAL APPS.",
            "STILL TRYING? THAT IS A BANKING APP. IT IS BLOCKED ON PURPOSE. LEAVE IT THE FUCK ALONE.",
            "READ THE WARNING. BANKS AND DIGITAL WALLETS ARE STRICTLY OFF-LIMITS. THIS PATCHER IS NOT FOR THAT SHIT.",
            "SERIOUSLY? YOU CANNOT PATCH BANKING OR PAYMENT APPS. FIND SOMETHING ELSE TO DO.",
            "ACCESS DENIED, SMARTASS. FINANCIAL APPS STAY UNTOUCHED. TRY PATCHING AN ALLOWED TARGET.",
            "HOW MANY TIMES DO WE HAVE TO SAY IT? NO BANKING APPS. NO WALLETS. NO FINANCIAL APPS. PERIOD.",
            "THAT IS YOUR BANKING APP, NOT A PATCHING TARGET. BACK OFF AND CHOOSE A NON-FINANCIAL APP.",
            "NICE ATTEMPT. THIS PROTECTION IS HERE FOR A REASON. BANKING AND PAYMENT APPS ARE NOT PATCHABLE HERE.",
            "YOU KEEP CLICKING, BUT THE ANSWER IS STILL NO. BANKING APPS ARE BLOCKED. MOVE ON.",
            "GO TOUCH SOME GRASS. BANKING APPS, WALLETS, AND FINANCIAL SERVICES ARE NOT ALLOWED HERE."
        };
        android.content.SharedPreferences rotation = getSharedPreferences(
                "yinetsu_guardian_block_message_rotation", MODE_PRIVATE);
        int index = rotation.getInt("next_index", 0);
        int safeIndex = index % messages.length;
        if (safeIndex < 0) safeIndex += messages.length;
        String selected = messages[safeIndex];
        rotation.edit().putInt("next_index", index + 1).apply();
        return selected;
    }

    private TextView text(String value, float size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        return view;
    }

    private GradientDrawable pill(int color, int radius, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private RippleDrawable ripple(android.graphics.drawable.Drawable content, int rippleColor) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, null);
    }

    private RippleDrawable ripple(int color, int stroke) {
        return ripple(pill(color, 13, stroke), UiTheme.rippleSoft());
    }

    private void toast(String message) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show();
    }

    private static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024f);
        return String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f));
    }

    private static String stamp(long millis) {
        return new SimpleDateFormat("MMM d, HH:mm", Locale.US).format(new Date(millis));
    }

    private static final class AppEntry {
        String packageName;
        String label;
        String path;
        android.graphics.drawable.Drawable icon;
        boolean system;
    }

    private static final class ActiveEntry {
        String packageName;
        String label;
        android.graphics.drawable.Drawable icon;
    }
}
