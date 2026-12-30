package com.yinetsu.studio;

import zenx.yinetsu.guardian.R;

import android.app.Activity;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.graphics.Canvas;
import android.graphics.Movie;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.widget.*;
import android.view.Window;
import android.view.WindowManager;

/**
 * Yinetsu Guardian launcher screen.
 *
 * Appearance rules: the Tactical HUD boots in DARK mode on its first launch.
 * LIGHT mode remains available from the top-right switch; the selected mode is
 * persisted and shared with the floating interface.
 */
public class MainActivity extends Activity {
    private int dp(float v){return (int)(v*getResources().getDisplayMetrics().density+.5f);}
    private TextView permissionStatus;
    private int renderedAccent = 0;
    private boolean showingPermissionGate = false;
    private boolean renderedOverlayActive = false;
    private final UpdateManager updateManager = new UpdateManager();
    private boolean updateCheckInProgress = false;
    private boolean waitingForUpdateInstallPermission = false;
    private java.io.File verifiedUpdateApk;
    private Dialog updateProgressDialog;
    private ProgressBar updateProgressBar;
    private TextView updateProgressText;

    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        UiTheme.load(this);
        // The Tactical HUD is designed around the dark command palette. Apply it
        // once on upgrade/new install, then always respect the user's switch.
        android.content.SharedPreferences hudPrefs=getSharedPreferences(UiTheme.PREFS,MODE_PRIVATE);
        if(!hudPrefs.getBoolean("tactical_hud_defaulted",false)){
            UiTheme.setMode(this,UiTheme.MODE_DARK);
            hudPrefs.edit().putBoolean("tactical_hud_defaulted",true).apply();
            UiTheme.load(this);
        }
        // Require explicit acceptance of the current Terms before exposing the app.
        if (!TermsActivity.hasAcceptedCurrentTerms(this)) {
            startActivity(new Intent(this, TermsActivity.class));
            finish();
            return;
        }
        if (!hasRequiredPermissions()) {
            buildPermissionGate();
            return;
        }
        // The bridge has to be alive before any patched target dials in.
        com.yinetsu.studio.agent.AgentBridge.get(this).start();
        buildScreen();
        applySystemBars();
        maybeCheckForUpdates();
    }

    @Override protected void onResume(){
        super.onResume();
        if (!hasRequiredPermissions()) {
            buildPermissionGate();
            return;
        }
        if (showingPermissionGate) {
            showingPermissionGate = false;
            com.yinetsu.studio.agent.AgentBridge.get(this).start();
            buildScreen(); applySystemBars();
            maybeCheckForUpdates();
            return;
        }
        // The overlay can flip the theme while this screen is in the background.
        android.content.SharedPreferences prefs=getSharedPreferences(UiTheme.PREFS,MODE_PRIVATE);
        int stored=prefs.getInt(UiTheme.KEY_MODE,UiTheme.MODE_LIGHT);
        int storedAccent=prefs.getInt("accent",UiTheme.DEFAULT_ACCENT);
        UiTheme.selectedAccent(this);
        boolean modeChanged=stored!=UiTheme.mode();
        boolean accentChanged=storedAccent!=renderedAccent;
        if(modeChanged)UiTheme.setMode(this,stored);
        if(modeChanged||accentChanged){buildScreen();applySystemBars();}
        updatePermissionStatus();
        if(renderedOverlayActive!=isOverlayActive()) buildScreen();
        if (waitingForUpdateInstallPermission && canInstallUnknownApps()) {
            waitingForUpdateInstallPermission = false;
            if (verifiedUpdateApk != null && verifiedUpdateApk.isFile()) showVerifiedUpdateInstall(verifiedUpdateApk);
        }
    }

    private void applySystemBars(){
        getWindow().setStatusBarColor(UiTheme.statusBar());
        getWindow().setNavigationBarColor(UiTheme.navBar());
        int flags=View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
        if(!UiTheme.isDark()){
            flags|=View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if(Build.VERSION.SDK_INT>=26)flags|=View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    private boolean hasRequiredPermissions(){
        boolean overlay=Build.VERSION.SDK_INT<23||Settings.canDrawOverlays(this);
        return overlay && com.yinetsu.studio.workspace.Workspace.hasStoragePermission(this);
    }

    /** Blocking first-run gate: the floating interface cannot operate without overlay access. */
    private void buildPermissionGate(){
        showingPermissionGate=true;
        LinearLayout page=new LinearLayout(this); page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER); page.setPadding(dp(26),dp(28),dp(26),dp(28));
        page.setBackgroundColor(UiTheme.pageMid());
        TextView brand=label("YINETSU GUARDIAN",13,UiTheme.accentInk(UiTheme.selectedAccent(this)),true);
        brand.setGravity(Gravity.CENTER); page.addView(brand,new LinearLayout.LayoutParams(-1,dp(36)));
        TextView title=label("PERMISSION SETUP",23,UiTheme.textPrimary(),true);
        title.setGravity(Gravity.CENTER); LinearLayout.LayoutParams tp=new LinearLayout.LayoutParams(-1,-2);tp.topMargin=dp(14);page.addView(title,tp);
        TextView detail=label("Allow display over other apps to enable the floating Guardian interface. This permission is required before the main interface can open.",13,UiTheme.textSecondary(),false);
        detail.setGravity(Gravity.CENTER); LinearLayout.LayoutParams dp1=new LinearLayout.LayoutParams(-1,-2);dp1.topMargin=dp(14);page.addView(detail,dp1);
        TextView status=label("●  OVERLAY ACCESS  •  REQUIRED",11,UiTheme.warning(),true);status.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams sp=new LinearLayout.LayoutParams(-1,dp(48));sp.topMargin=dp(22);page.addView(status,sp);
        Button allow=button("ALLOW OVERLAY ACCESS",UiTheme.accentFill(UiTheme.selectedAccent(this)),UiTheme.onAccent());
        LinearLayout.LayoutParams ap=new LinearLayout.LayoutParams(-1,dp(54));ap.topMargin=dp(10);page.addView(allow,ap);
        allow.setOnClickListener(v->{try{Intent i=new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:"+getPackageName()));startActivity(i);}catch(Throwable ignored){}});
        boolean storageReady=com.yinetsu.studio.workspace.Workspace.hasStoragePermission(this);
        TextView storageStatus=label(storageReady?"●  STORAGE ACCESS  •  GRANTED":"●  STORAGE ACCESS  •  REQUIRED",11,storageReady?UiTheme.positive():UiTheme.warning(),true);
        storageStatus.setGravity(Gravity.CENTER);LinearLayout.LayoutParams stp=new LinearLayout.LayoutParams(-1,dp(42));stp.topMargin=dp(8);page.addView(storageStatus,stp);
        Button storage=button(storageReady?"STORAGE ACCESS READY":"ALLOW STORAGE ACCESS",0x00000000,UiTheme.textPrimary());
        LinearLayout.LayoutParams stbp=new LinearLayout.LayoutParams(-1,dp(50));page.addView(storage,stbp);
        storage.setOnClickListener(v->{if(Build.VERSION.SDK_INT>=23){requestPermissions(new String[]{android.Manifest.permission.READ_EXTERNAL_STORAGE,android.Manifest.permission.WRITE_EXTERNAL_STORAGE},4712);}});
        TextView optional=label("SHIZUKU IS OPTIONAL  •  NORMAL INSTALLATION REMAINS AVAILABLE",9,UiTheme.textMuted(),true);
        optional.setGravity(Gravity.CENTER);LinearLayout.LayoutParams op=new LinearLayout.LayoutParams(-1,-2);op.topMargin=dp(20);page.addView(optional,op);
        setContentView(page); applySystemBars();
    }

    private static final int HUD_CYAN = 0xFF37C8F4;
    private static final int HUD_CYAN_SOFT = 0xFF1A7399;
    private static final int HUD_GOLD = 0xFFFFD447;
    private static final int HUD_BG = 0xFF06111F;
    private static final int HUD_PANEL = 0xFF0B1B2D;
    private static final int HUD_TEXT = 0xFFF1F7FC;
    private static final int HUD_MUTED = 0xFF91AABD;

    private void buildScreen(){
        final boolean overlayActive=isOverlayActive();
        renderedOverlayActive=overlayActive;
        renderedAccent=UiTheme.selectedAccent(this);
        final boolean overlayReady=Build.VERSION.SDK_INT<23||Settings.canDrawOverlays(this);
        final boolean storageReady=com.yinetsu.studio.workspace.Workspace.hasStoragePermission(this);
        final int pageColor=UiTheme.isDark()?HUD_BG:0xFFE9F2F9;
        final int primary=UiTheme.isDark()?HUD_TEXT:0xFF14283A;
        final int muted=UiTheme.isDark()?HUD_MUTED:0xFF526A7D;

        LinearLayout root=new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(pageColor);

        ScrollView scroll=new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        LinearLayout page=new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(17),dp(13),dp(17),dp(16));
        page.setBackgroundColor(pageColor);

        // Tactical HUD header.
        LinearLayout header=new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView wordmark=hudLabel("YINETSU  //  GUARDIAN",10,primary,true);
        wordmark.setLetterSpacing(.17f);
        header.addView(wordmark,new LinearLayout.LayoutParams(0,dp(40),1));
        TextView themeSwitch=hudLabel(UiTheme.isDark()?"◐  DARK MODE":"◑  LIGHT MODE",8.5f,
                UiTheme.isDark()?HUD_CYAN:0xFF286D93,true);
        themeSwitch.setGravity(Gravity.CENTER);
        themeSwitch.setPadding(dp(13),0,dp(13),0);
        themeSwitch.setBackground(hudOutlineBackground(UiTheme.isDark()?0xFF0D2033:0xFFF8FCFF,HUD_CYAN_SOFT,dp(18)));
        themeSwitch.setOnClickListener(v->toggleTheme());
        header.addView(themeSwitch,new LinearLayout.LayoutParams(-2,dp(36)));
        page.addView(header,new LinearLayout.LayoutParams(-1,dp(40)));

        // Tactical hero: orbital YG core on the left, system identity on the right.
        FrameLayout hero=new FrameLayout(this);
        hero.setBackground(hudPanelBackground(HUD_PANEL,HUD_CYAN_SOFT,dp(20)));
        hero.setClipToPadding(true);
        hero.setClipChildren(true);
        hero.setClipToOutline(true);
        HudGridView heroGrid=new HudGridView(this);
        hero.addView(heroGrid,new FrameLayout.LayoutParams(-1,-1));
        LinearLayout heroContent=new LinearLayout(this);
        heroContent.setGravity(Gravity.CENTER_VERTICAL);
        heroContent.setPadding(dp(13),dp(14),dp(13),dp(14));
        heroContent.setOrientation(LinearLayout.HORIZONTAL);
        AnimatedEmblemFrame emblem=new AnimatedEmblemFrame(this,UiTheme.logoDrawable(this));
        heroContent.addView(emblem,new LinearLayout.LayoutParams(dp(126),dp(126)));
        LinearLayout heroCopy=new LinearLayout(this);
        heroCopy.setGravity(Gravity.CENTER_VERTICAL);
        heroCopy.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams heroCopyP=new LinearLayout.LayoutParams(0,-2,1);
        heroCopyP.leftMargin=dp(10);
        heroContent.addView(heroCopy,heroCopyP);
        TextView eyebrow=hudLabel("ZEN-X  /  PROJECT",8,HUD_GOLD,true);
        eyebrow.setLetterSpacing(.12f);
        heroCopy.addView(eyebrow);
        TextView systemTitle=hudLabel("SYSTEM CHECK",12,HUD_TEXT,true);
        LinearLayout.LayoutParams systemTitleP=new LinearLayout.LayoutParams(-1,-2);
        systemTitleP.topMargin=dp(7);
        heroCopy.addView(systemTitle,systemTitleP);
        heroCopy.addView(hudIndicatorRow("OVERLAY ACCESS",overlayReady));
        LinearLayout.LayoutParams storageRowP=new LinearLayout.LayoutParams(-1,-2);
        storageRowP.topMargin=dp(6);
        heroCopy.addView(hudIndicatorRow("STORAGE ACCESS",storageReady),storageRowP);
        boolean setupReady=overlayReady&&storageReady;
        TextView ready=hudLabel(setupReady?"READY  /  ALL CHECKS PASSED":"ACTION REQUIRED",7,
                setupReady?0xFF61DFA2:0xFFFFC65A,true);
        LinearLayout.LayoutParams readyP=new LinearLayout.LayoutParams(-1,-2);
        readyP.topMargin=dp(8);
        heroCopy.addView(ready,readyP);
        hero.addView(heroContent,new FrameLayout.LayoutParams(-1,-1));
        LinearLayout.LayoutParams heroP=new LinearLayout.LayoutParams(-1,dp(166));
        heroP.topMargin=dp(12);
        page.addView(hero,heroP);

        // Sliding control. The handle travels right to start and left to stop.
        LinearLayout control=new LinearLayout(this);
        control.setOrientation(LinearLayout.VERTICAL);
        control.setPadding(dp(14),dp(13),dp(14),dp(14));
        control.setBackground(hudPanelBackground(HUD_PANEL,HUD_CYAN_SOFT,dp(18)));
        LinearLayout controlHeader=new LinearLayout(this);
        controlHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView controlTitle=hudLabel("GUARDIAN CONTROL",10,HUD_TEXT,true);
        controlTitle.setLetterSpacing(.08f);
        controlHeader.addView(controlTitle,new LinearLayout.LayoutParams(0,dp(24),1));
        TextView controlState=hudLabel(overlayActive?"● ACTIVE":"● STANDBY",8,
                overlayActive?0xFF62E2A4:HUD_MUTED,true);
        controlHeader.addView(controlState);
        control.addView(controlHeader);
        TextView controlSub=hudLabel("STRONGER  •  FASTER  •  SAFER",7.5f,HUD_MUTED,true);
        controlSub.setLetterSpacing(.12f);
        LinearLayout.LayoutParams controlSubP=new LinearLayout.LayoutParams(-1,-2);
        controlSubP.topMargin=dp(2);
        control.addView(controlSub,controlSubP);
        GuardianSlideControl slide=new GuardianSlideControl(this);
        slide.setActive(overlayActive,false);
        slide.setOnSlideListener(start->{
            if(start){
                if(Build.VERSION.SDK_INT>=23&&!Settings.canDrawOverlays(this)){
                    Intent permission=new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:"+getPackageName()));
                    startActivity(permission);
                    Toast.makeText(this,"Allow overlay access, then slide to start",Toast.LENGTH_SHORT).show();
                    return false;
                }
                startOverlay();
            }else{
                stopService(new Intent(this,FloatingMenuService.class));
                getSharedPreferences("yinetsu_runtime",MODE_PRIVATE).edit().putBoolean("overlay_active",false).apply();
                Toast.makeText(this,"Yinetsu Guardian stopped",Toast.LENGTH_SHORT).show();
            }
            controlState.setText(start?"● ACTIVE":"● STANDBY");
            controlState.setTextColor(start?0xFF62E2A4:HUD_MUTED);
            controlSub.setText(start?"FLOATING GUARDIAN IS RUNNING":"STRONGER  •  FASTER  •  SAFER");
            renderedOverlayActive=start;
            return true;
        });
        LinearLayout.LayoutParams slideP=new LinearLayout.LayoutParams(-1,dp(64));
        slideP.topMargin=dp(12);
        control.addView(slide,slideP);
        LinearLayout.LayoutParams controlP=new LinearLayout.LayoutParams(-1,-2);
        controlP.topMargin=dp(12);
        page.addView(control,controlP);

        // Main operation shortcut.
        LinearLayout operationsHeader=new LinearLayout(this);
        operationsHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView opTitle=hudLabel("OPERATIONS",9,muted,true);
        opTitle.setLetterSpacing(.13f);
        operationsHeader.addView(opTitle,new LinearLayout.LayoutParams(0,dp(29),1));
        operationsHeader.addView(hudLabel("01  /  APK PATCHING",7.5f,muted,true));
        LinearLayout.LayoutParams opsHeaderP=new LinearLayout.LayoutParams(-1,-2);
        opsHeaderP.topMargin=dp(13);
        page.addView(operationsHeader,opsHeaderP);

        LinearLayout patcher=new LinearLayout(this);
        patcher.setGravity(Gravity.CENTER_VERTICAL);
        patcher.setPadding(dp(13),dp(11),dp(13),dp(11));
        patcher.setBackground(new RippleDrawable(ColorStateList.valueOf(0x4437C8F4),
                hudPanelBackground(0xFF0D263C,HUD_CYAN,dp(15)),null));
        TextView patchIcon=hudLabel("01",11,HUD_CYAN,true);
        patchIcon.setGravity(Gravity.CENTER);
        patchIcon.setBackground(hudOutlineBackground(0xFF102A40,HUD_CYAN_SOFT,dp(11)));
        patcher.addView(patchIcon,new LinearLayout.LayoutParams(dp(42),dp(42)));
        LinearLayout patchCopy=new LinearLayout(this);
        patchCopy.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams patchCopyP=new LinearLayout.LayoutParams(0,-2,1);
        patchCopyP.leftMargin=dp(12);
        patcher.addView(patchCopy,patchCopyP);
        patchCopy.addView(hudLabel("OPEN PATCHER",12,HUD_TEXT,true));
        TextView patchSub=hudLabel("Select an APK and manage your patching workflow",7.6f,HUD_MUTED,false);
        LinearLayout.LayoutParams patchSubP=new LinearLayout.LayoutParams(-1,-2);
        patchSubP.topMargin=dp(4);
        patchCopy.addView(patchSub,patchSubP);
        patcher.addView(hudLabel("›",27,HUD_CYAN,true));
        patcher.setOnClickListener(v->startActivity(new Intent(this,PatchActivity.class)));
        LinearLayout.LayoutParams patchP=new LinearLayout.LayoutParams(-1,dp(70));
        page.addView(patcher,patchP);

        // Workspace quick access.
        LinearLayout workspace=new LinearLayout(this);
        workspace.setGravity(Gravity.CENTER_VERTICAL);
        workspace.setPadding(dp(13),dp(10),dp(13),dp(10));
        workspace.setBackground(hudPanelBackground(UiTheme.isDark()?0xFF0A1928:0xFFF7FBFF,HUD_CYAN_SOFT,dp(14)));
        TextView wsIcon=hudLabel("WS",8.5f,HUD_GOLD,true);
        wsIcon.setGravity(Gravity.CENTER);
        wsIcon.setBackground(hudOutlineBackground(0xFF17283A,0xFF6E6840,dp(9)));
        workspace.addView(wsIcon,new LinearLayout.LayoutParams(dp(38),dp(38)));
        LinearLayout wsCopy=new LinearLayout(this);
        wsCopy.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams wsCopyP=new LinearLayout.LayoutParams(0,-2,1);
        wsCopyP.leftMargin=dp(11);
        workspace.addView(wsCopy,wsCopyP);
        wsCopy.addView(hudLabel("YINETSU WORKSPACE",9,primary,true));
        TextView wsPath=hudLabel(com.yinetsu.studio.workspace.Workspace.root().getAbsolutePath(),7.4f,muted,false);
        wsPath.setSingleLine(true);
        wsPath.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams wsPathP=new LinearLayout.LayoutParams(-1,-2);
        wsPathP.topMargin=dp(3);
        wsCopy.addView(wsPath,wsPathP);
        TextView local=hudLabel("LOCAL",7,HUD_CYAN,true);
        local.setLetterSpacing(.1f);
        workspace.addView(local);
        LinearLayout.LayoutParams wsP=new LinearLayout.LayoutParams(-1,dp(61));
        wsP.topMargin=dp(8);
        page.addView(workspace,wsP);
        workspace.setOnClickListener(v->{
            Intent files=new Intent(this,PatchActivity.class).putExtra("initial_tab",3);
            startActivity(files);
        });

        // ABOUT is a real profile card, not a lonely footer label.
        LinearLayout aboutCard=new LinearLayout(this);
        aboutCard.setGravity(Gravity.CENTER_VERTICAL);
        aboutCard.setPadding(dp(13),dp(11),dp(13),dp(11));
        aboutCard.setBackground(hudPanelBackground(UiTheme.isDark()?0xFF0A1928:0xFFF8FBFF,HUD_CYAN_SOFT,dp(15)));
        AnimatedEmblemFrame aboutMark=new AnimatedEmblemFrame(this,UiTheme.logoDrawable(this));
        aboutCard.addView(aboutMark,new LinearLayout.LayoutParams(dp(52),dp(52)));
        LinearLayout aboutCopy=new LinearLayout(this);
        aboutCopy.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams aboutCopyP=new LinearLayout.LayoutParams(0,-2,1);
        aboutCopyP.leftMargin=dp(12);
        aboutCard.addView(aboutCopy,aboutCopyP);
        aboutCopy.addView(hudLabel("ABOUT YINETSU",10,primary,true));
        TextView aboutSub=hudLabel("CREATOR PROFILE  /  ZEN-X PROJECT",7.4f,muted,true);
        LinearLayout.LayoutParams aboutSubP=new LinearLayout.LayoutParams(-1,-2);
        aboutSubP.topMargin=dp(4);
        aboutCopy.addView(aboutSub,aboutSubP);
        aboutCard.addView(hudLabel("›",25,HUD_CYAN,true));
        aboutCard.setOnClickListener(v->showAbout());
        LinearLayout.LayoutParams aboutP=new LinearLayout.LayoutParams(-1,dp(76));
        aboutP.topMargin=dp(9);
        page.addView(aboutCard,aboutP);

        LinearLayout updateCard=new LinearLayout(this);
        updateCard.setGravity(Gravity.CENTER_VERTICAL);
        updateCard.setPadding(dp(13),dp(10),dp(13),dp(10));
        updateCard.setBackground(hudPanelBackground(UiTheme.isDark()?0xFF0A1928:0xFFF8FBFF,HUD_CYAN_SOFT,dp(15)));
        TextView updateMark=hudLabel("UP",9,HUD_CYAN,true);
        updateMark.setGravity(Gravity.CENTER);
        updateMark.setBackground(hudOutlineBackground(0xFF102A40,HUD_CYAN_SOFT,dp(10)));
        updateCard.addView(updateMark,new LinearLayout.LayoutParams(dp(42),dp(42)));
        LinearLayout updateCopy=new LinearLayout(this);
        updateCopy.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams updateCopyP=new LinearLayout.LayoutParams(0,-2,1);
        updateCopyP.leftMargin=dp(11);
        updateCard.addView(updateCopy,updateCopyP);
        updateCopy.addView(hudLabel("CHECK UPDATE",9,primary,true));
        TextView updateSub=hudLabel("CHECK THE OFFICIAL GITHUB RELEASE CHANNEL",7.2f,muted,true);
        LinearLayout.LayoutParams updateSubP=new LinearLayout.LayoutParams(-1,-2);
        updateSubP.topMargin=dp(4);
        updateCopy.addView(updateSub,updateSubP);
        updateCard.addView(hudLabel("↻",21,HUD_CYAN,true));
        updateCard.setOnClickListener(v->checkForUpdates(true));
        LinearLayout.LayoutParams updateP=new LinearLayout.LayoutParams(-1,dp(66));
        updateP.topMargin=dp(9);
        page.addView(updateCard,updateP);

        TextView footer=hudLabel("ZEN-X  /  GUARDIAN  "+com.yinetsu.studio.install.ApkInstaller.buildStamp(this),7,muted,true);
        footer.setGravity(Gravity.CENTER);
        footer.setLetterSpacing(.14f);
        LinearLayout.LayoutParams footerP=new LinearLayout.LayoutParams(-1,dp(26));
        footerP.topMargin=dp(5);
        page.addView(footer,footerP);

        scroll.addView(page,new ScrollView.LayoutParams(-1,-2));
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        root.addView(buildHudNavigation(scroll),new LinearLayout.LayoutParams(-1,dp(62)));
        setContentView(root);
    }

    private TextView hudLabel(String value,float size,int color,boolean bold){
        TextView t=new TextView(this);
        t.setText(value);t.setTextSize(size);t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif-condensed",bold?Typeface.BOLD:Typeface.NORMAL));
        return t;
    }

    private GradientDrawable hudPanelBackground(int fill,int stroke,int radius){
        GradientDrawable bg=new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{fill,UiTheme.isDark()?0xFF091522:0xFFF5F9FD});
        bg.setCornerRadius(radius);bg.setStroke(dp(1),stroke);return bg;
    }

    private GradientDrawable hudOutlineBackground(int fill,int stroke,int radius){
        GradientDrawable bg=new GradientDrawable();bg.setColor(fill);bg.setCornerRadius(radius);
        bg.setStroke(dp(1),stroke);return bg;
    }

    private View hudStatusCell(String title,String state,boolean ready){
        LinearLayout cell=new LinearLayout(this);cell.setGravity(Gravity.CENTER_VERTICAL);
        cell.setOrientation(LinearLayout.VERTICAL);cell.setPadding(dp(11),dp(8),dp(10),dp(8));
        cell.setBackground(hudPanelBackground(0xFF0B1A2A,0xFF1C4965,dp(12)));
        TextView h=hudLabel(title,7,HUD_MUTED,true);h.setLetterSpacing(.08f);cell.addView(h);
        LinearLayout line=new LinearLayout(this);line.setGravity(Gravity.CENTER_VERTICAL);
        View led=new View(this);GradientDrawable ledBg=new GradientDrawable();ledBg.setShape(GradientDrawable.OVAL);
        ledBg.setColor(ready?0xFF59E3A1:0xFFFFC65A);led.setBackground(ledBg);
        line.addView(led,new LinearLayout.LayoutParams(dp(6),dp(6)));
        TextView v=hudLabel(state,10,ready?0xFF65E6AB:0xFFFFC65A,true);
        LinearLayout.LayoutParams vp=new LinearLayout.LayoutParams(-2,-2);vp.leftMargin=dp(6);line.addView(v,vp);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=dp(4);cell.addView(line,lp);
        return cell;
    }

    /** Single-item home dock. Other destinations stay out of the main navigation. */
    private View buildHudNavigation(ScrollView scroll){
        FrameLayout dock=new FrameLayout(this);
        GradientDrawable bg=new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF071827,0xFF040C16});
        bg.setStroke(dp(1),0xFF174B68);
        dock.setBackground(bg);
        LinearLayout home=new LinearLayout(this);
        home.setGravity(Gravity.CENTER);
        home.setOrientation(LinearLayout.HORIZONTAL);
        home.setPadding(dp(26),0,dp(26),0);
        GradientDrawable active=new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xFF10334D,0xFF0A2033});
        active.setCornerRadius(dp(17));
        active.setStroke(dp(1),0xFF2586B2);
        home.setBackground(new RippleDrawable(ColorStateList.valueOf(0x5537C8F4),active,null));
        TextView icon=hudLabel("⌂",20,HUD_CYAN,true);
        icon.setGravity(Gravity.CENTER);
        home.addView(icon,new LinearLayout.LayoutParams(dp(28),dp(34)));
        TextView name=hudLabel("HOME",9,HUD_TEXT,true);
        name.setLetterSpacing(.16f);
        LinearLayout.LayoutParams nameP=new LinearLayout.LayoutParams(-2,-2);
        nameP.leftMargin=dp(9);
        home.addView(name,nameP);
        FrameLayout.LayoutParams hp=new FrameLayout.LayoutParams(-2,dp(48),Gravity.CENTER);
        hp.leftMargin=dp(8);hp.rightMargin=dp(8);
        dock.addView(home,hp);
        home.setOnClickListener(v->{v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);scroll.smoothScrollTo(0,0);});
        return dock;
    }

    private void openOverlaySection(int tab){
        Intent service=new Intent(this,FloatingMenuService.class).putExtra("yinetsu_open_tab",tab);
        try{if(Build.VERSION.SDK_INT>=26)startForegroundService(service);else startService(service);}
        catch(Throwable e){Toast.makeText(this,"Unable to open Guardian tools",Toast.LENGTH_SHORT).show();}
    }

    private static final class HudGridView extends View{
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final ValueAnimator scan;
        private float scanY=.2f;
        HudGridView(Activity c){super(c);setWillNotDraw(false);paint.setStrokeWidth(1f);
            scan=ValueAnimator.ofFloat(0f,1f);scan.setDuration(5200);scan.setRepeatCount(ValueAnimator.INFINITE);
            scan.addUpdateListener(a->{scanY=(float)a.getAnimatedValue();invalidate();});}
        @Override protected void onAttachedToWindow(){super.onAttachedToWindow();if(!scan.isStarted())scan.start();}
        @Override protected void onDetachedFromWindow(){scan.cancel();super.onDetachedFromWindow();}
        @Override protected void onDraw(Canvas c){super.onDraw(c);float d=getResources().getDisplayMetrics().density;
            paint.setColor(0x142CC7F4);paint.setStrokeWidth(d);
            for(float x=dpF(18);x<getWidth();x+=dpF(22))c.drawLine(x,0,x,getHeight(),paint);
            for(float y=dpF(18);y<getHeight();y+=dpF(22))c.drawLine(0,y,getWidth(),y,paint);
            paint.setColor(0x302CC7F4);paint.setStrokeWidth(dpF(1.2f));
            float y=scanY*getHeight();c.drawLine(0,y,getWidth(),y,paint);
            paint.setColor(0x3037C8F4);c.drawLine(0,getHeight()-dpF(15),getWidth()*.26f,getHeight()-dpF(15),paint);
        }
        private float dpF(float v){return v*getResources().getDisplayMetrics().density;}
    }

    private final class AnimatedEmblemFrame extends FrameLayout{
        private final ImageView logo;
        private final View orbit;
        private AnimatorSet animator;
        AnimatedEmblemFrame(Activity c,int drawable){super(c);setClipChildren(false);setClipToPadding(false);
            orbit=new HudOrbitView(c);addView(orbit,new FrameLayout.LayoutParams(-1,-1));
            logo=new ImageView(c);logo.setImageResource(drawable);logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER);
            lp.setMargins(dp(11),dp(11),dp(11),dp(11));addView(logo,lp);}
        @Override protected void onAttachedToWindow(){super.onAttachedToWindow();
            animator=new AnimatorSet();
            ObjectAnimator sx=ObjectAnimator.ofFloat(logo,"scaleX",.94f,1.045f);sx.setDuration(1800);sx.setRepeatCount(ValueAnimator.INFINITE);sx.setRepeatMode(ValueAnimator.REVERSE);
            ObjectAnimator sy=ObjectAnimator.ofFloat(logo,"scaleY",.94f,1.045f);sy.setDuration(1800);sy.setRepeatCount(ValueAnimator.INFINITE);sy.setRepeatMode(ValueAnimator.REVERSE);
            ObjectAnimator rot=ObjectAnimator.ofFloat(orbit,"rotation",0f,360f);rot.setDuration(18000);rot.setRepeatCount(ValueAnimator.INFINITE);
            animator.playTogether(sx,sy,rot);animator.start();}
        @Override protected void onDetachedFromWindow(){if(animator!=null){animator.cancel();animator=null;}super.onDetachedFromWindow();}
    }

    private final class HudOrbitView extends View{
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        HudOrbitView(Activity c){super(c);}
        @Override protected void onDraw(Canvas canvas){super.onDraw(canvas);float cx=getWidth()/2f,cy=getHeight()/2f;
            float r=Math.min(getWidth(),getHeight())*.46f;p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(dp(1));
            p.setColor(0x6637C8F4);canvas.drawCircle(cx,cy,r,p);p.setColor(0x3337C8F4);canvas.drawCircle(cx,cy,r*.78f,p);
            p.setColor(0xAA37C8F4);p.setStrokeWidth(dp(1.4f));RectF arc=new RectF(cx-r,cy-r,cx+r,cy+r);
            canvas.drawArc(arc,-40,75,false,p);canvas.drawArc(arc,155,48,false,p);
            p.setStyle(Paint.Style.FILL);p.setColor(HUD_CYAN);canvas.drawCircle(cx+r*.94f,cy-r*.22f,dp(2.4f),p);
        }
    }

    private interface OnGuardianSlideListener{boolean onSlide(boolean start);}


    /**
     * Animated Zenitsu character showcase. The GIF is decoded with android.graphics.Movie
     * so it works on the project's minSdk 23 without adding a third-party image library.
     */
    private final class CharacterShowcaseView extends View{
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
        private Movie movie;
        private long animationStartedAt;
        private boolean attached;
        CharacterShowcaseView(Activity c){
            super(c);
            setLayerType(View.LAYER_TYPE_SOFTWARE,null);
            try{movie=Movie.decodeStream(getAssets().open("zenitsu_about.gif"));}
            catch(Exception ignored){movie=null;}
            setContentDescription("Animated Zenitsu character artwork");
        }
        @Override protected void onAttachedToWindow(){
            super.onAttachedToWindow();
            attached=true;
            animationStartedAt=SystemClock.uptimeMillis();
            postInvalidateOnAnimation();
        }
        @Override protected void onDetachedFromWindow(){
            attached=false;
            super.onDetachedFromWindow();
        }
        @Override protected void onDraw(Canvas canvas){
            super.onDraw(canvas);
            float w=getWidth(),h=getHeight();
            if(w<=0||h<=0)return;
            RectF bounds=new RectF(0,0,w,h);
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new android.graphics.LinearGradient(0,0,w,h,
                    0xFF050B13,0xFF101B2A,Shader.TileMode.CLAMP));
            canvas.drawRoundRect(bounds,dp(13),dp(13),paint);
            paint.setShader(null);
            int save=canvas.save();
            android.graphics.Path clip=new android.graphics.Path();
            clip.addRoundRect(bounds,dp(13),dp(13),android.graphics.Path.Direction.CW);
            canvas.clipPath(clip);
            if(movie!=null){
                int duration=movie.duration();
                if(duration<=0)duration=1000;
                int frame=(int)((SystemClock.uptimeMillis()-animationStartedAt)%duration);
                movie.setTime(frame);
                float mw=Math.max(1,movie.width()),mh=Math.max(1,movie.height());
                float scale=Math.max(w/mw,h/mh);
                float drawW=mw*scale,drawH=mh*scale;
                canvas.translate((w-drawW)*.5f,(h-drawH)*.5f);
                canvas.scale(scale,scale);
                movie.draw(canvas,0,0,paint);
            }else{
                // Graceful fallback if the bundled animation cannot be decoded.
                paint.setColor(0xFFFFC83D);
                paint.setTextSize(dp(18));
                paint.setTypeface(Typeface.create("sans-serif",Typeface.BOLD));
                canvas.drawText("ZENITSU",dp(16),h*.55f,paint);
            }
            canvas.restoreToCount(save);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(0xAAE7B83E);
            canvas.drawRoundRect(new RectF(dp(.5f),dp(.5f),w-dp(.5f),h-dp(.5f)),dp(13),dp(13),paint);
            paint.setStyle(Paint.Style.FILL);
            if(attached)postInvalidateDelayed(33);
        }
    }

    /** Drag the core to the right to start; drag it back left to stop. */
    private final class GuardianSlideControl extends View{
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        private float progress=0f,downX=0f,downProgress=0f;
        private boolean active=false,dragging=false;
        private OnGuardianSlideListener listener;
        private ValueAnimator settle;
        GuardianSlideControl(Activity c){super(c);setLayerType(View.LAYER_TYPE_SOFTWARE,null);setFocusable(true);}
        void setOnSlideListener(OnGuardianSlideListener l){listener=l;}
        void setActive(boolean value,boolean animate){active=value;animateTo(value?1f:0f,animate);}
        @Override protected void onDraw(Canvas canvas){super.onDraw(canvas);float w=getWidth(),h=getHeight();
            float radius=h*.48f,edge=dp(5),knobR=h*.39f,left=edge+knobR,right=w-edge-knobR;
            RectF track=new RectF(edge,edge,w-edge,h-edge);
            p.setStyle(Paint.Style.FILL);p.setShader(new android.graphics.LinearGradient(0,0,w,h,0xFF102C43,0xFF081726,Shader.TileMode.CLAMP));
            canvas.drawRoundRect(track,radius,radius,p);p.setShader(null);
            p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(dp(1));p.setColor(0xFF267A9D);canvas.drawRoundRect(track,radius,radius,p);
            float cx=left+(right-left)*progress,cy=h/2f;
            p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(dp(1));p.setColor(0x3337C8F4);
            for(int i=1;i<=7;i++){float x=edge+dp(16)+i*dp(16);canvas.drawLine(x,edge+dp(7),x,h-edge-dp(7),p);}
            p.setStyle(Paint.Style.FILL);p.setColor(0xFF1C5678);
            if(active)canvas.drawRoundRect(new RectF(left,edge+dp(2),cx+knobR*.55f,h-edge-dp(2)),radius,radius,p);
            else canvas.drawRoundRect(new RectF(cx-knobR*.55f,edge+dp(2),right,h-edge-dp(2)),radius,radius,p);
            p.setColor(0xFF071421);p.setShadowLayer(dp(10),0,0,0x8837C8F4);canvas.drawCircle(cx,cy,knobR,p);p.clearShadowLayer();
            p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(dp(2));p.setColor(HUD_CYAN);canvas.drawCircle(cx,cy,knobR-dp(2),p);
            p.setStyle(Paint.Style.FILL);p.setColor(HUD_CYAN);p.setTextAlign(Paint.Align.CENTER);p.setTypeface(Typeface.create(Typeface.DEFAULT,Typeface.BOLD));p.setTextSize(dp(16));
            String chevrons=active?"‹‹":"››";canvas.drawText(chevrons,cx,cy+dp(6),p);
            p.setTextAlign(Paint.Align.CENTER);p.setTextSize(dp(9));p.setColor(0xFFE8F5FC);
            String instruction=active?"SLIDE LEFT TO STOP":"SLIDE RIGHT TO START";
            canvas.drawText(instruction,w/2f,cy+dp(3),p);
            p.setTextSize(dp(6.5f));p.setColor(0xFF82AFC4);canvas.drawText(active?"GUARDIAN ACTIVE":"DRAG THE CORE",w/2f,h-dp(10),p);
        }
        @Override public boolean onTouchEvent(MotionEvent event){float w=getWidth(),h=getHeight();float left=h*.39f+dp(5),right=w-h*.39f-dp(5);
            switch(event.getActionMasked()){
                case MotionEvent.ACTION_DOWN:{
                    float handleX=left+(right-left)*progress;
                    if(Math.abs(event.getX()-handleX)>h*.68f)return false;
                    if(settle!=null)settle.cancel();downX=event.getX();downProgress=progress;dragging=true;return true;
                }
                case MotionEvent.ACTION_MOVE:{
                    if(!dragging)return false;
                    float fraction=Math.max(0f,Math.min(1f,downProgress+(event.getX()-downX)/(right-left)));
                    progress=fraction;invalidate();return true;
                }
                case MotionEvent.ACTION_CANCEL:{
                    if(!dragging)return false;dragging=false;animateTo(active?1f:0f,true);return true;
                }
                case MotionEvent.ACTION_UP:{
                    if(!dragging)return false;dragging=false;
                    boolean start=!active&&progress>=.72f;
                    boolean stop=active&&progress<=.28f;
                    if(start||stop){
                        boolean accepted=listener!=null&&listener.onSlide(start);
                        if(accepted){performHapticFeedback(HapticFeedbackConstants.CONFIRM);active=start;animateTo(active?1f:0f,true);}
                        else animateTo(active?1f:0f,true);
                    }else animateTo(active?1f:0f,true);
                    performClick();return true;
                }
            }
            return true;
        }
        @Override protected void onDetachedFromWindow(){if(settle!=null){settle.cancel();settle=null;}super.onDetachedFromWindow();}
        private void animateTo(float value,boolean animate){
            if(settle!=null)settle.cancel();
            if(!animate){progress=value;invalidate();return;}
            settle=ValueAnimator.ofFloat(progress,value);settle.setDuration(260);
            settle.addUpdateListener(a->{progress=(float)a.getAnimatedValue();invalidate();});settle.start();
        }
        @Override public boolean performClick(){super.performClick();return true;}
    }

    private View hudIndicatorRow(String title,boolean ready){
        LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);
        View led=new View(this);GradientDrawable dot=new GradientDrawable();dot.setShape(GradientDrawable.OVAL);
        dot.setColor(ready?0xFF5DE3A3:0xFFFFC65A);led.setBackground(dot);
        row.addView(led,new LinearLayout.LayoutParams(dp(6),dp(6)));
        TextView name=hudLabel(title,7,HUD_MUTED,true);
        LinearLayout.LayoutParams nameP=new LinearLayout.LayoutParams(0,-2,1);nameP.leftMargin=dp(6);
        row.addView(name,nameP);
        TextView value=hudLabel(ready?"READY":"REQUIRED",7.2f,ready?0xFF65E6AB:0xFFFFC65A,true);
        row.addView(value);return row;
    }

    private View statusTile(String heading,String value,String note,boolean ready){
        LinearLayout tile=new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setPadding(dp(12),dp(11),dp(12),dp(10));
        tile.setBackground(surfaceBackground(dp(15)));
        TextView title=label(heading,7.5f,UiTheme.textMuted(),true);
        title.setLetterSpacing(.09f);
        tile.addView(title);
        TextView state=label(value,11,ready?UiTheme.positive():UiTheme.warning(),true);
        LinearLayout.LayoutParams stateP=new LinearLayout.LayoutParams(-1,-2);
        stateP.topMargin=dp(5);
        tile.addView(state,stateP);
        TextView detail=label(note,7.5f,UiTheme.textFaint(),false);
        detail.setSingleLine(true);
        detail.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams detailP=new LinearLayout.LayoutParams(-1,-2);
        detailP.topMargin=dp(3);
        tile.addView(detail,detailP);
        if("OVERLAY ACCESS".equals(heading)) permissionStatus=state;
        return tile;
    }

    private GradientDrawable surfaceBackground(int radiusDp){
        GradientDrawable bg=new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{UiTheme.pageCardTop(),UiTheme.pageCardBottom()});
        bg.setCornerRadius(dp(radiusDp));
        bg.setStroke(dp(1),UiTheme.pageStroke());
        return bg;
    }

    private void maybeCheckForUpdates(){
        // Instant check: every launch hits the release channel immediately.
        checkForUpdates(false);
    }

    private void checkForUpdates(final boolean manual){
        if(updateCheckInProgress) return;
        updateCheckInProgress=true;
        if(manual) Toast.makeText(this,"Checking GitHub Releases…",Toast.LENGTH_SHORT).show();
        updateManager.check(this,new UpdateManager.CheckCallback(){
            @Override public void onUpdate(UpdateManager.UpdateInfo info){
                updateCheckInProgress=false;
                getSharedPreferences("yinetsu_updates",MODE_PRIVATE).edit().putLong("last_auto_check",System.currentTimeMillis()).apply();
                showUpdateAvailable(info);
            }
            @Override public void onCurrent(String message){
                updateCheckInProgress=false;
                getSharedPreferences("yinetsu_updates",MODE_PRIVATE).edit().putLong("last_auto_check",System.currentTimeMillis()).apply();
                if(manual) Toast.makeText(MainActivity.this,message,Toast.LENGTH_LONG).show();
            }
            @Override public void onError(String message){
                updateCheckInProgress=false;
                if(manual) showUpdateMessage("UPDATE CHECK FAILED",message);
            }
        });
    }

    private void showUpdateAvailable(final UpdateManager.UpdateInfo info){
        final Dialog dialog=new Dialog(this);
        LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(19),dp(19),dp(19),dp(16));
        panel.setBackground(hudPanelBackground(UiTheme.isDark()?0xFF0B1B2D:0xFFF7FBFF,HUD_CYAN_SOFT,dp(20)));
        TextView eyebrow=hudLabel("YINETSU  /  UPDATE AVAILABLE",8,HUD_CYAN,true);eyebrow.setLetterSpacing(.13f);panel.addView(eyebrow);
        TextView title=hudLabel(info.versionName.length()==0?"NEW RELEASE":info.versionName,22,UiTheme.textPrimary(),true);
        LinearLayout.LayoutParams titleP=new LinearLayout.LayoutParams(-1,-2);titleP.topMargin=dp(8);panel.addView(title,titleP);
        String size=info.apkSize>0?String.format(java.util.Locale.US,"%.2f MB",info.apkSize/1048576.0):"Size available during download";
        TextView details=hudLabel("VERSION CODE  "+(info.versionCode>0?info.versionCode:"SEE APK")+"   •   "+size,8,UiTheme.textMuted(),true);
        LinearLayout.LayoutParams detailsP=new LinearLayout.LayoutParams(-1,-2);detailsP.topMargin=dp(7);panel.addView(details,detailsP);
        if(info.rebuild){
            TextView rebuild=hudLabel("SAME VERSION • CHANGED BUILD — SHA-256 differs from your installed copy",8,HUD_CYAN,true);
            LinearLayout.LayoutParams rebuildP=new LinearLayout.LayoutParams(-1,-2);rebuildP.topMargin=dp(4);panel.addView(rebuild,rebuildP);
        }
        TextView date=hudLabel(info.releaseDate.length()>0?"PUBLISHED  "+info.releaseDate:"OFFICIAL GITHUB RELEASE",7.5f,UiTheme.textMuted(),false);
        LinearLayout.LayoutParams dateP=new LinearLayout.LayoutParams(-1,-2);dateP.topMargin=dp(4);panel.addView(date,dateP);
        TextView changeTitle=hudLabel("RELEASE NOTES",8,HUD_CYAN,true);LinearLayout.LayoutParams ctP=new LinearLayout.LayoutParams(-1,-2);ctP.topMargin=dp(16);panel.addView(changeTitle,ctP);
        TextView changes=hudLabel(info.changelog.length()==0?"No changelog was provided for this release.":info.changelog,10,UiTheme.textSecondary(),false);
        changes.setMaxHeight(dp(150));changes.setTextIsSelectable(true);
        ScrollView notes=new ScrollView(this);notes.setFillViewport(false);notes.setVerticalScrollBarEnabled(false);notes.addView(changes);
        LinearLayout.LayoutParams notesP=new LinearLayout.LayoutParams(-1,-2);notesP.topMargin=dp(7);panel.addView(notes,notesP);
        LinearLayout actions=new LinearLayout(this);actions.setGravity(Gravity.CENTER_VERTICAL);
        TextView later=hudLabel("LATER",9,UiTheme.textMuted(),true);later.setGravity(Gravity.CENTER);later.setPadding(dp(13),0,dp(13),0);
        actions.addView(later,new LinearLayout.LayoutParams(0,dp(46),1));
        Button download=button("DOWNLOAD UPDATE",UiTheme.accentFill(UiTheme.selectedAccent(this)),UiTheme.onAccent());
        actions.addView(download,new LinearLayout.LayoutParams(0,dp(46),1.5f));
        LinearLayout.LayoutParams actionsP=new LinearLayout.LayoutParams(-1,-2);actionsP.topMargin=dp(17);panel.addView(actions,actionsP);
        later.setOnClickListener(v->dialog.dismiss());
        download.setOnClickListener(v->{dialog.dismiss();startUpdateDownload(info);});
        dialog.setContentView(panel);showHudDialog(dialog,.91f);
    }

    private void startUpdateDownload(UpdateManager.UpdateInfo info){
        final Dialog progress=new Dialog(this);updateProgressDialog=progress;
        LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);panel.setPadding(dp(19),dp(19),dp(19),dp(17));
        panel.setBackground(hudPanelBackground(UiTheme.isDark()?0xFF0B1B2D:0xFFF7FBFF,HUD_CYAN_SOFT,dp(19)));
        panel.addView(hudLabel("DOWNLOADING UPDATE",10,HUD_CYAN,true));
        updateProgressText=hudLabel("Preparing secure download…",9,UiTheme.textSecondary(),false);
        LinearLayout.LayoutParams textP=new LinearLayout.LayoutParams(-1,-2);textP.topMargin=dp(13);panel.addView(updateProgressText,textP);
        updateProgressBar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        updateProgressBar.setMax(1000);updateProgressBar.setIndeterminate(true);
        LinearLayout.LayoutParams barP=new LinearLayout.LayoutParams(-1,dp(7));barP.topMargin=dp(12);panel.addView(updateProgressBar,barP);
        TextView cancel=hudLabel("CANCEL DOWNLOAD",8,UiTheme.textMuted(),true);cancel.setGravity(Gravity.CENTER);cancel.setPadding(0,dp(15),0,0);panel.addView(cancel,new LinearLayout.LayoutParams(-1,-2));
        cancel.setOnClickListener(v->{updateManager.cancel();progress.dismiss();});
        progress.setContentView(panel);progress.setCancelable(false);showHudDialog(progress,.88f);
        updateManager.downloadAndVerify(this,info,new UpdateManager.DownloadCallback(){
            @Override public void onProgress(long done,long total){
                if(updateProgressDialog!=progress||!progress.isShowing())return;
                if(total>0){updateProgressBar.setIndeterminate(false);updateProgressBar.setProgress((int)Math.min(1000,(done*1000L)/total));updateProgressText.setText(String.format(java.util.Locale.US,"%.2f / %.2f MB  •  %d%%",done/1048576.0,total/1048576.0,(done*100L)/total));}
                else{updateProgressBar.setIndeterminate(true);updateProgressText.setText(String.format(java.util.Locale.US,"%.2f MB downloaded",done/1048576.0));}
            }
            @Override public void onComplete(java.io.File apk){
                if(progress.isShowing())progress.dismiss();updateProgressDialog=null;verifiedUpdateApk=apk;showVerifiedUpdateInstall(apk);
            }
            @Override public void onError(String message){
                if(progress.isShowing())progress.dismiss();updateProgressDialog=null;
                if(message==null||!message.toLowerCase(java.util.Locale.US).contains("cancel"))showUpdateMessage("UPDATE DOWNLOAD FAILED",message);
            }
        });
    }

    private void showVerifiedUpdateInstall(final java.io.File apk){
        if(apk==null||!apk.isFile()){showUpdateMessage("UPDATE FILE MISSING","Download the update again.");return;}
        final Dialog dialog=new Dialog(this);
        LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);panel.setPadding(dp(19),dp(19),dp(19),dp(17));
        panel.setBackground(hudPanelBackground(UiTheme.isDark()?0xFF0B1B2D:0xFFF7FBFF,HUD_CYAN_SOFT,dp(19)));
        panel.addView(hudLabel("VERIFICATION COMPLETE",9,0xFF62DFA4,true));
        TextView title=hudLabel("READY TO INSTALL",19,UiTheme.textPrimary(),true);LinearLayout.LayoutParams tp=new LinearLayout.LayoutParams(-1,-2);tp.topMargin=dp(8);panel.addView(title,tp);
        TextView note=hudLabel("SHA-256, package identity, version code and signing certificate have been verified. Android will ask you to confirm the installation.",9,UiTheme.textSecondary(),false);
        LinearLayout.LayoutParams np=new LinearLayout.LayoutParams(-1,-2);np.topMargin=dp(8);panel.addView(note,np);
        LinearLayout actions=new LinearLayout(this);actions.setGravity(Gravity.CENTER_VERTICAL);
        TextView later=hudLabel("NOT NOW",8.5f,UiTheme.textMuted(),true);later.setGravity(Gravity.CENTER);actions.addView(later,new LinearLayout.LayoutParams(0,dp(46),1));
        Button install=button("CONTINUE TO INSTALLER",UiTheme.accentFill(UiTheme.selectedAccent(this)),UiTheme.onAccent());actions.addView(install,new LinearLayout.LayoutParams(0,dp(46),1.7f));
        LinearLayout.LayoutParams ap=new LinearLayout.LayoutParams(-1,-2);ap.topMargin=dp(16);panel.addView(actions,ap);
        later.setOnClickListener(v->dialog.dismiss());
        install.setOnClickListener(v->{dialog.dismiss();launchVerifiedUpdate(apk);});
        dialog.setContentView(panel);showHudDialog(dialog,.91f);
    }

    private boolean canInstallUnknownApps(){
        return Build.VERSION.SDK_INT<26 || getPackageManager().canRequestPackageInstalls();
    }

    private void launchVerifiedUpdate(java.io.File apk){
        if(Build.VERSION.SDK_INT>=26&&!canInstallUnknownApps()){
            waitingForUpdateInstallPermission=true;
            try{startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+getPackageName())));}
            catch(Throwable e){showUpdateMessage("PERMISSION REQUIRED","Allow Yinetsu Guardian to install updates from this source, then return to the app.");}
            return;
        }
        try{
            com.yinetsu.studio.install.ApkInstaller.launchSystemInstaller(this,apk);
        }catch(Throwable e){showUpdateMessage("INSTALLER COULD NOT OPEN",e.getMessage()==null?"Android could not open the package installer.":e.getMessage());}
    }

    private void showUpdateMessage(String title,String message){
        final Dialog dialog=new Dialog(this);
        LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);panel.setPadding(dp(19),dp(19),dp(19),dp(15));
        panel.setBackground(hudPanelBackground(UiTheme.isDark()?0xFF0B1B2D:0xFFF7FBFF,HUD_CYAN_SOFT,dp(19)));
        panel.addView(hudLabel(title,10,HUD_CYAN,true));
        TextView detail=hudLabel(message==null?"An unexpected error occurred.":message,10,UiTheme.textSecondary(),false);
        LinearLayout.LayoutParams dp1=new LinearLayout.LayoutParams(-1,-2);dp1.topMargin=dp(10);panel.addView(detail,dp1);
        TextView close=hudLabel("CLOSE",9,UiTheme.textMuted(),true);close.setGravity(Gravity.CENTER);close.setPadding(0,dp(16),0,0);panel.addView(close,new LinearLayout.LayoutParams(-1,-2));
        close.setOnClickListener(v->dialog.dismiss());dialog.setContentView(panel);showHudDialog(dialog,.90f);
    }

    private void showHudDialog(Dialog dialog,float widthFraction){
        Window w=dialog.getWindow();
        if(w!=null){w.setBackgroundDrawableResource(android.R.color.transparent);w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);WindowManager.LayoutParams a=w.getAttributes();a.width=(int)(getResources().getDisplayMetrics().widthPixels*widthFraction);a.height=WindowManager.LayoutParams.WRAP_CONTENT;a.dimAmount=.66f;w.setAttributes(a);}
        dialog.show();
        if(dialog.getWindow()!=null){dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);dialog.getWindow().setLayout((int)(getResources().getDisplayMetrics().widthPixels*widthFraction),WindowManager.LayoutParams.WRAP_CONTENT);}
    }

    private void showAbout(){
        final Dialog dialog=new Dialog(this);
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18),dp(18),dp(18),dp(16));
        LinearLayout showcase=new LinearLayout(this);showcase.setOrientation(LinearLayout.VERTICAL);
        showcase.setGravity(Gravity.CENTER);showcase.setPadding(dp(7),dp(7),dp(7),dp(7));
        showcase.setBackground(hudPanelBackground(0xFF081827,HUD_CYAN_SOFT,dp(17)));
        showcase.addView(new CharacterShowcaseView(this),new LinearLayout.LayoutParams(-1,dp(176)));
        LinearLayout.LayoutParams showcaseP=new LinearLayout.LayoutParams(-1,-2);showcaseP.bottomMargin=dp(16);
        root.addView(showcase,showcaseP);
        GradientDrawable bg=new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{UiTheme.pageCardTop(),UiTheme.pageCardBottom()});
        bg.setCornerRadius(dp(22));bg.setStroke(dp(1),UiTheme.pageStroke());root.setBackground(bg);

        TextView eyebrow=label("CREATOR PROFILE",9,UiTheme.accentInk(UiTheme.selectedAccent(this)),true);
        eyebrow.setLetterSpacing(.18f);eyebrow.setGravity(Gravity.CENTER);root.addView(eyebrow);
        TextView creator=label("YINETSU",25,UiTheme.textPrimary(),true);creator.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,-2);cp.topMargin=dp(7);root.addView(creator,cp);
        TextView role=label("Creator & Developer of Yinetsu Guardian",11,UiTheme.textSecondary(),false);role.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rp=new LinearLayout.LayoutParams(-1,-2);rp.topMargin=dp(3);root.addView(role,rp);

        View divider=new View(this);divider.setBackgroundColor(UiTheme.pageStroke());
        LinearLayout.LayoutParams divp=new LinearLayout.LayoutParams(-1,dp(1));divp.topMargin=dp(17);divp.bottomMargin=dp(15);root.addView(divider,divp);
        addAboutLine(root,"REAL NAME","Royce Pascua Nepomuceno");
        addAboutLine(root,"DEVELOPER","Independent Filipino Developer");
        addAboutLine(root,"PROJECT","Zen-X");

        TextView connect=label("CONNECT WITH YINETSU",9,UiTheme.textMuted(),true);connect.setLetterSpacing(.13f);
        LinearLayout.LayoutParams conp=new LinearLayout.LayoutParams(-1,-2);conp.topMargin=dp(20);conp.bottomMargin=dp(9);root.addView(connect,conp);
        root.addView(socialButton(R.drawable.ic_youtube_brand,"YouTube","@yinetsu",()->openSocial("https://youtube.com/@yinetsu?si=RoBLGa3BOtKdhCq9")),new LinearLayout.LayoutParams(-1,dp(54)));
        LinearLayout.LayoutParams discp=new LinearLayout.LayoutParams(-1,dp(54));discp.topMargin=dp(9);
        root.addView(socialButton(R.drawable.ic_discord_brand,"Discord","Join the Zen-X community",()->openSocial("https://discord.gg/2Tza4zqMfG")),discp);

        TextView close=label("CLOSE",10,UiTheme.accentInk(UiTheme.selectedAccent(this)),true);close.setGravity(Gravity.CENTER);
        close.setPadding(0,dp(15),0,dp(2));close.setOnClickListener(v->dialog.dismiss());root.addView(close,new LinearLayout.LayoutParams(-1,-2));
        dialog.setContentView(root);Window w=dialog.getWindow();if(w!=null){w.setBackgroundDrawableResource(android.R.color.transparent);w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);WindowManager.LayoutParams a=w.getAttributes();a.width=(int)(getResources().getDisplayMetrics().widthPixels*.90f);a.height=WindowManager.LayoutParams.WRAP_CONTENT;a.dimAmount=.62f;w.setAttributes(a);}
        dialog.show();if(dialog.getWindow()!=null){dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);dialog.getWindow().setLayout((int)(getResources().getDisplayMetrics().widthPixels*.90f),WindowManager.LayoutParams.WRAP_CONTENT);}
    }

    private void addAboutLine(LinearLayout parent,String heading,String value){
        LinearLayout row=new LinearLayout(this);row.setOrientation(LinearLayout.VERTICAL);
        TextView h=label(heading,8.5f,UiTheme.textMuted(),true);h.setLetterSpacing(.12f);row.addView(h);
        TextView v=label(value,12,UiTheme.textPrimary(),false);LinearLayout.LayoutParams vp=new LinearLayout.LayoutParams(-1,-2);vp.topMargin=dp(3);row.addView(v,vp);
        LinearLayout.LayoutParams rp=new LinearLayout.LayoutParams(-1,-2);rp.bottomMargin=dp(11);parent.addView(row,rp);
    }

    private View socialButton(int iconRes,String title,String subtitle,Runnable action){
        LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);row.setPadding(dp(13),0,dp(13),0);
        GradientDrawable shape=new GradientDrawable();shape.setColor(UiTheme.chipBg());shape.setCornerRadius(dp(13));shape.setStroke(dp(1),UiTheme.chipStroke());
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(UiTheme.rippleSoft()),shape,null));
        ImageView icon=new ImageView(this);icon.setImageResource(iconRes);icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        row.addView(icon,new LinearLayout.LayoutParams(dp(27),dp(27)));
        LinearLayout texts=new LinearLayout(this);texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tp=new LinearLayout.LayoutParams(0,-2,1);tp.leftMargin=dp(12);row.addView(texts,tp);
        texts.addView(label(title,12,UiTheme.textPrimary(),true));
        TextView sub=label(subtitle,9,UiTheme.textMuted(),false);LinearLayout.LayoutParams sp=new LinearLayout.LayoutParams(-1,-2);sp.topMargin=dp(2);texts.addView(sub,sp);
        TextView arrow=label("↗",18,UiTheme.textSecondary(),true);row.addView(arrow);
        row.setOnClickListener(v->action.run());return row;
    }

    private void openSocial(String url){
        try{Intent i=new Intent(Intent.ACTION_VIEW,Uri.parse(url));startActivity(i);}
        catch(Exception e){Toast.makeText(this,"Unable to open link",Toast.LENGTH_SHORT).show();}
    }

    private void toggleTheme(){
        UiTheme.toggle(this);
        // Tell the running overlay to repaint with the same palette.
        sendBroadcast(new Intent(UiTheme.ACTION_THEME_CHANGED).setPackage(getPackageName())
                .putExtra("theme_mode",UiTheme.mode()));
        buildScreen();
        applySystemBars();
    }

    private boolean isOverlayActive(){return getSharedPreferences("yinetsu_runtime",MODE_PRIVATE).getBoolean("overlay_active",false);}
    private void startOverlay(){Intent service=new Intent(this,FloatingMenuService.class);if(Build.VERSION.SDK_INT>=26)startForegroundService(service);else startService(service);getSharedPreferences("yinetsu_runtime",MODE_PRIVATE).edit().putBoolean("overlay_active",true).apply();Toast.makeText(this,"Yinetsu Guardian is active",Toast.LENGTH_SHORT).show();}
    private void updatePermissionStatus(){
        if(permissionStatus==null)return;
        boolean allowed=Build.VERSION.SDK_INT<23||Settings.canDrawOverlays(this);
        permissionStatus.setText(allowed?"READY":"REQUIRED");
        permissionStatus.setTextColor(allowed?UiTheme.positive():UiTheme.warning());
    }
    private TextView label(String s,float size,int color,boolean bold){TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(color);if(bold)t.setTypeface(Typeface.create("sans-serif",Typeface.BOLD));return t;}
    private Button button(String value,int fill,int textColor){
        Button b=new Button(this);b.setText(value);b.setAllCaps(false);b.setTextSize(12);b.setLetterSpacing(.06f);
        b.setTypeface(Typeface.DEFAULT,Typeface.BOLD);b.setTextColor(textColor);
        GradientDrawable shape=new GradientDrawable();
        if(fill!=0){
            shape.setOrientation(GradientDrawable.Orientation.TL_BR);
            int selectedAccent=UiTheme.selectedAccent(this);
            int base=UiTheme.accentFill(selectedAccent);
            int edge=UiTheme.accentInk(selectedAccent);
            shape.setColors(new int[]{base,base,edge});
        }else shape.setColor(fill);
        shape.setCornerRadius(dp(14));shape.setStroke(dp(1),0x66FFE28A);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),shape,null));b.setElevation(dp(4));return b;
    }
}
