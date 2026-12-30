package com.yinetsu.studio.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.media.AudioManager;
import android.media.SoundPool;
import android.os.SystemClock;
import android.animation.ValueAnimator;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import zenx.yinetsu.guardian.R;
import com.yinetsu.studio.UiTheme;
import com.yinetsu.studio.agent.AgentBridge;

import java.io.File;
import java.util.Locale;

/**
 * TOOLS tab body for Yinetsu Guardian 5.0: speedhack, time clock, memory tools,
 * and agent diagnostics.
 *
 * Custom-drawn only: GradientDrawable cards, neon accent strokes, press scale
 * feedback. No stock dialogs, no toasts. All AgentBridge calls run off the UI
 * thread; results post back through main.
 *
 * <p>Note: written against the v5 AgentBridge API documented in
 * docs/GG5_PROTOCOL.md section 4 (setSpeed / jumpTime / freezeClock /
 * dumpMemory / fillMemory / copyMemory / ping / unfreezeAll / isConnected).
 */
public final class GgToolsPanel {
    private GgToolsPanel() {
    }

    public static View build(final Context context, final AgentBridge bridge,
                             final String targetPackage, final Runnable onStatus) {
        final float density = context.getResources().getDisplayMetrics().density;
        final Handler main = new Handler(Looper.getMainLooper());
        // Re-created on demand: a terminated pool throws on the UI thread
        // and kills the app (see WorkerPool).
        final WorkerPool bg = new WorkerPool();

        final Ui ui = new Ui(context, density, onStatus);
        final SpeedRail[] seekRef = new SpeedRail[1];

        final FrameLayout root = new FrameLayout(context);
        root.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        /*
         * Use the same four SoundPool samples and the same "ui_sounds" preference
         * as the SETTINGS tab. This makes controls in extracted tabs audible too.
         */
        final ToolsSounds sounds = new ToolsSounds(context);
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) {
            }

            public void onViewDetachedFromWindow(View v) {
                sounds.release();
                // The worker thread must not outlive the panel.
                bg.shutdown();
            }
        });

        final LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));

        final TextView status = ui.text("READY", 8.5f, UiTheme.textMuted(), true);
        status.setGravity(Gravity.CENTER);
        body.addView(status, ui.lp(-1, -2, 0, 4, 0, 0));

        /* ================= SPEEDHACK card ================= */
        final LinearLayout speedCard = ui.cardBox();
        speedCard.addView(ui.cardHead("SPEEDHACK",
                "bridge.setSpeed(x)  •  bridge.jumpTime(s)  •  bridge.freezeClock(b)"
                        + "  •  bridge.audioSync(b)", null));
        body.addView(speedCard, ui.lp(-1, -2, 0, 10, 0, 0));

        final double[] presets = {0.1, 0.25, 0.5, 1.0, 2.0, 4.0, 8.0};
        final String[] presetLabels = {"0.1x", "0.25x", "0.5x", "1x", "2x", "4x", "8x"};
        final int[] active = {3};
        final double[] speedMult = {1.0};
        /** The last speed the target confirmed; a failed request rolls back to it. */
        final double[] lastAppliedSpeed = {1.0};

        final TextView speedLabel = ui.text("SPEED: 1.00x", 11, UiTheme.textPrimary(), true);
        speedCard.addView(speedLabel, ui.lp(-2, -2, 0, 8, 0, 2));

        final TextView[] presetChips = new TextView[presets.length];
        LinearLayout presetRow = new LinearLayout(context);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < presets.length; i++) {
            final int index = i;
            final double value = presets[i];
            TextView b = ui.chip(presetLabels[i], index == active[0]);
            b.setTextSize(8.5f);
            presetChips[index] = b;
            presetRow.addView(b, ui.lp(0, ui.dp(32), 1, 0, ui.dp(4), 0));
        }
        speedCard.addView(presetRow, ui.lp(-1, -2, 0, 6, 0, 0));

        final Runnable applySpeed = new Runnable() {
            public void run() {
                if (bridge == null) {
                    ui.setStatus(status, "BRIDGE OFFLINE", UiTheme.warning());
                    return;
                }
                final String pkg = activePackage(bridge, targetPackage);
                if (pkg == null || pkg.length() == 0) {
                    ui.setStatus(status, "NO TARGET", UiTheme.warning());
                    return;
                }
                if (!bridge.isConnected(pkg)) {
                    ui.setStatus(status, "TARGET NOT CONNECTED", UiTheme.warning());
                    return;
                }
                final double mult = GgToolsPolicy.roundSpeed(speedMult[0]);
                ui.setStatus(status, "SETTING SPEED…", UiTheme.accentInk(UiTheme.selectedAccent(context)));
                bg.run(new Runnable() {
                    public void run() {
                        String failure = "";
                        try {
                            failure = bridge.speedError(pkg, mult);
                        } catch (Throwable t) {
                            failure = "native failure";
                        }
                        final String reason = failure;
                        main.post(new Runnable() {
                            public void run() {
                                if (reason.length() == 0) {
                                    lastAppliedSpeed[0] = mult;
                                    speedLabel.setText(String.format(Locale.US, "SPEED: %.2fx", mult));
                                    ui.setStatus(status,
                                            "SPEED SET " + String.format(Locale.US, "%.2fx", mult),
                                            UiTheme.positive());
                                } else {
                                    final double restored = lastAppliedSpeed[0];
                                    speedMult[0] = restored;
                                    speedLabel.setText(String.format(Locale.US, "SPEED: %.2fx", restored));
                                    final int nearest = GgToolsPolicy.nearestPreset(restored, presets);
                                    active[0] = nearest;
                                    paintPreset(ui, presetChips, nearest);
                                    if (seekRef[0] != null) seekRef[0].setProgress(
                                            GgToolsPolicy.progressFor(restored));
                                    ui.setStatus(status, "SET SPEED FAILED: " + shortReason(reason),
                                            UiTheme.warning());
                                }
                            }
                        });
                    }
                });
            }
        };

        for (int i = 0; i < presets.length; i++) {
            final int index = i;
            final double value = presets[i];
            presetChips[index].setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    sounds.play(0);
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    active[0] = index;
                    speedMult[0] = value;
                    paintPreset(ui, presetChips, active[0]);
                    if (seekRef[0] != null) {
                        seekRef[0].setProgress(GgToolsPolicy.progressFor(value));
                    }
                    applySpeed.run();
                }
            });
        }

        final SpeedRail speedRail = new SpeedRail(context, density,
                GgToolsPolicy.progressFor(1.0),
                speedLabel, sounds, new SpeedRail.CommitListener() {
                    public void onCommit(double value) {
                        final double rounded = GgToolsPolicy.roundSpeed(value);
                        speedMult[0] = rounded;
                        final int nearest = GgToolsPolicy.nearestPreset(rounded, presets);
                        if (nearest >= 0 && Math.abs(presets[nearest] - rounded) < 0.001d) {
                            active[0] = nearest;
                            paintPreset(ui, presetChips, active[0]);
                        }
                        applySpeed.run();
                    }
                });
        seekRef[0] = speedRail;
        speedCard.addView(speedRail, ui.lp(-1, ui.dp(34), 0, 10, 0, 0));

        /* ---------- TIME JUMP ---------- */
        LinearLayout jumpRow = new LinearLayout(context);
        jumpRow.setOrientation(LinearLayout.HORIZONTAL);
        jumpRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView jumpLbl = ui.text("SECONDS", 8, UiTheme.textMuted(), true);
        final EditText jumpSeconds = ui.edit("30", 12f);
        jumpSeconds.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        jumpSeconds.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN);
        final TextView jumpBtn = ui.chip("JUMP", true);
        jumpRow.addView(jumpLbl, ui.lp(-2, -2));
        jumpRow.addView(jumpSeconds, ui.lp(ui.dp(80), ui.dp(36), ui.dp(8), 0, ui.dp(6), 0));
        jumpRow.addView(jumpBtn, ui.lp(-2, ui.dp(36), 0, 0, 0, 0));
        speedCard.addView(jumpRow, ui.lp(-1, -2, 0, 10, 0, 0));

        jumpBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sounds.play(0);
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                final double seconds;
                try {
                    seconds = GgToolsPolicy.parsePositiveSeconds(
                            jumpSeconds.getText().toString());
                } catch (NumberFormatException nfe) {
                    ui.setStatus(status, "BAD SECONDS", UiTheme.warning());
                    return;
                }
                if (bridge == null) {
                    ui.setStatus(status, "BRIDGE OFFLINE", UiTheme.warning());
                    return;
                }
                final String pkg = activePackage(bridge, targetPackage);
                if (pkg == null || pkg.length() == 0) {
                    ui.setStatus(status, "NO TARGET", UiTheme.warning());
                    return;
                }
                if (!bridge.isConnected(pkg)) {
                    ui.setStatus(status, "TARGET NOT CONNECTED", UiTheme.warning());
                    return;
                }
                ui.setStatus(status, "JUMPING TIME…", UiTheme.accentInk(UiTheme.selectedAccent(context)));
                bg.run(new Runnable() {
                    public void run() {
                        String failure = "";
                        try {
                            failure = bridge.jumpError(pkg, seconds);
                        } catch (Throwable t) {
                            failure = "native failure";
                        }
                        final String reason = failure;
                        main.post(new Runnable() {
                            public void run() {
                                if (reason.length() == 0) {
                                    ui.setStatus(status, "TIME JUMPED "
                                            + String.format(Locale.US, "%.2fs", seconds),
                                            UiTheme.positive());
                                } else {
                                    ui.setStatus(status, "JUMP TIME FAILED: " + shortReason(reason),
                                            UiTheme.warning());
                                }
                            }
                        });
                    }
                });
            }
        });

        /* ---------- FREEZE CLOCK toggle: same custom ToggleView as SETTINGS ---------- */
        final boolean[] clockFrozen = {false};
        LinearLayout clockRow = new LinearLayout(context);
        clockRow.setOrientation(LinearLayout.HORIZONTAL);
        clockRow.setGravity(Gravity.CENTER_VERTICAL);

        final SettingsToggle toggle = new SettingsToggle(context, density, false);
        final TextView clockLbl = ui.text("FREEZE CLOCK", 10, UiTheme.textPrimary(), true);
        final TextView clockState = ui.text("OFF", 8.5f, UiTheme.textMuted(), true);
        clockRow.addView(toggle, ui.lp(ui.dp(54), ui.dp(32), 0, 0, ui.dp(8), 0));
        clockRow.addView(clockLbl, ui.lp(-2, -2));
        clockRow.addView(clockState, ui.lp(-2, -2, ui.dp(6), 0, 0, 0));
        speedCard.addView(clockRow, ui.lp(-1, -2, 0, 0, 0, 0));

        final Runnable toggleClock = new Runnable() {
            public void run() {
                if (bridge == null) {
                    ui.setStatus(status, "BRIDGE OFFLINE", UiTheme.warning());
                    return;
                }
                final String pkg = activePackage(bridge, targetPackage);
                if (pkg == null || pkg.length() == 0) {
                    ui.setStatus(status, "NO TARGET", UiTheme.warning());
                    return;
                }
                if (!bridge.isConnected(pkg)) {
                    ui.setStatus(status, "TARGET NOT CONNECTED", UiTheme.warning());
                    return;
                }
                final boolean before = clockFrozen[0];
                final boolean on = !before;
                ui.setStatus(status, on ? "FREEZING CLOCK…" : "RELEASING CLOCK…",
                        UiTheme.accentInk(UiTheme.selectedAccent(context)));
                bg.run(new Runnable() {
                    public void run() {
                        String failure = "";
                        try {
                            failure = bridge.freezeError(pkg, on);
                        } catch (Throwable t) {
                            failure = "native failure";
                        }
                        final String reason = failure;
                        main.post(new Runnable() {
                            public void run() {
                                if (reason.length() == 0) {
                                    clockFrozen[0] = on;
                                    toggle.setChecked(on, true);
                                    sounds.play(on ? 2 : 3);
                                    toggle.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                                    clockState.setText(on ? "ON" : "OFF");
                                    clockState.setTextColor(on
                                            ? UiTheme.positive() : UiTheme.textMuted());
                                    ui.setStatus(status,
                                            on ? "CLOCK FROZEN" : "CLOCK UNFROZEN",
                                            UiTheme.positive());
                                } else {
                                    clockFrozen[0] = before;
                                    toggle.setChecked(before, false);
                                    clockState.setText(before ? "ON" : "OFF");
                                    clockState.setTextColor(before
                                            ? UiTheme.positive() : UiTheme.textMuted());
                                    ui.setStatus(status, "CLOCK FAILED: " + shortReason(reason),
                                            UiTheme.warning());
                                }
                            }
                        });
                    }
                });
            }
        };
        toggle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                toggleClock.run();
            }
        });

        /* ---------- SOUND SPEED: the sound follows the speed hack ----------
         *
         * The mixer reads the same libc clocks as the game logic, so a scaled
         * clock also speeds the sound up. NORMAL puts a dedicated audio
         * library back on the real clock while the game logic keeps running
         * fast.
         */
        final boolean[] soundSync = {true};
        final int[] soundModules = {0};
        LinearLayout soundRow = new LinearLayout(context);
        soundRow.setOrientation(LinearLayout.HORIZONTAL);
        soundRow.setGravity(Gravity.CENTER_VERTICAL);
        final TextView soundLbl = ui.text("SOUND SPEED", 10, UiTheme.textPrimary(), true);
        final TextView soundHint = ui.text("FOLLOWING SPEED HACK", 8, UiTheme.textMuted(), true);
        final TextView soundBtn = ui.chip("SYNC", true);
        soundBtn.setTextSize(9.5f);
        soundRow.addView(soundLbl, ui.lp(-2, -2, 0, 0, ui.dp(6), 0));
        soundRow.addView(soundHint, ui.lp(0, -2, 1, 0, 0, 0));
        soundRow.addView(soundBtn, ui.lp(-2, ui.dp(32), 0, 0, 0, 0));
        speedCard.addView(soundRow, ui.lp(-1, -2, 0, 0, 0, 0));

        soundBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sounds.play(0);
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                if (bridge == null) {
                    ui.setStatus(status, "BRIDGE OFFLINE", UiTheme.warning());
                    return;
                }
                final String pkg = activePackage(bridge, targetPackage);
                if (pkg == null || pkg.length() == 0) {
                    ui.setStatus(status, "NO TARGET", UiTheme.warning());
                    return;
                }
                if (!bridge.isConnected(pkg)) {
                    ui.setStatus(status, "TARGET NOT CONNECTED", UiTheme.warning());
                    return;
                }
                final boolean wanted = !soundSync[0];
                ui.setStatus(status, wanted ? "SYNCING SOUND…" : "NORMALIZING SOUND…",
                        UiTheme.accentInk(UiTheme.selectedAccent(context)));
                bg.run(new Runnable() {
                    public void run() {
                        String answer = null;
                        String failure = "";
                        try {
                            answer = bridge.audioSync(pkg, Boolean.valueOf(wanted));
                            if (answer == null) {
                                failure = bridge.audioSyncError(pkg, Boolean.valueOf(wanted));
                            }
                        } catch (Throwable ignored) {
                            answer = null;
                            failure = "native failure";
                        }
                        final String reply = answer;
                        final String reason = failure;
                        main.post(new Runnable() {
                            public void run() {
                                if (reply == null) {
                                    ui.setStatus(status, "SOUND SYNC FAILED: "
                                            + shortReason(reason.length() > 0
                                            ? reason : "no answer from target"),
                                            UiTheme.warning());
                                    return;
                                }
                                final String[] parts = reply.split("\\|");
                                final boolean now = parts.length > 0 && "1".equals(parts[0].trim());
                                int modules = 0;
                                if (parts.length > 1) {
                                    try {
                                        modules = Integer.parseInt(parts[1].trim());
                                    } catch (Throwable ignored) {
                                        modules = 0;
                                    }
                                }
                                final boolean art = parts.length > 2 && "1".equals(parts[2].trim());
                                soundSync[0] = now;
                                soundModules[0] = modules;
                                paintSound(ui, soundBtn, soundHint, now, modules, art);
                                ui.setStatus(status, now ? "SOUND FOLLOWS SPEED" : "SOUND NORMAL",
                                        UiTheme.positive());
                            }
                        });
                    }
                });
            }
        });

        /* ================= MEMORY TOOLS card ================= */
        final LinearLayout toolsCard = ui.cardBox();
        toolsCard.addView(ui.cardHead("MEMORY TOOLS",
                "bridge.dumpMemory  •  bridge.fillMemory  •  bridge.copyMemory", null));
        body.addView(toolsCard, ui.lp(-1, -2, 0, 10, 0, 0));

        final EditText dumpFrom = ui.edit("0x7F1000", 10f);
        final EditText dumpTo = ui.edit("0x7F2000", 10f);
        final EditText dumpPath = ui.edit("/sdcard/YINETSU GUARDIAN/dump.bin", 10f);
        final TextView dumpBtn = ui.chip("DUMP MEMORY", true);
        dumpBtn.setTextSize(10.5f);
        toolsCard.addView(ui.fieldLabel("DUMP MEMORY"), ui.lp(-1, ui.dp(16), 0, ui.dp(5), 0, 0));
        toolsCard.addView(addressRangeRow(ui, dumpFrom, dumpTo,
                "FROM ADDRESS", "TO ADDRESS"), ui.lp(-1, -2, 0, ui.dp(2), 0, 0));
        toolsCard.addView(ui.fieldLabel("OUTPUT FILE"), ui.lp(-1, ui.dp(16), 0, ui.dp(7), 0, 0));
        toolsCard.addView(dumpPath, ui.lp(-1, ui.dp(44), 0, ui.dp(2), 0, 0));
        toolsCard.addView(dumpBtn, ui.lp(-1, ui.dp(46), 0, ui.dp(7), 0, 0));

        addMemoryDivider(toolsCard, ui);

        final EditText fillFrom = ui.edit("0x7F1000", 10f);
        final EditText fillTo = ui.edit("0x7F2000", 10f);
        final EditText fillByte = ui.edit("00", 10f);
        fillByte.setFilters(new InputFilter[]{new InputFilter.LengthFilter(2),
                new InputFilter.AllCaps()});
        fillByte.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        fillByte.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN);
        final TextView fillBtn = ui.chip("FILL MEMORY", true);
        fillBtn.setTextSize(10.5f);
        toolsCard.addView(ui.fieldLabel("FILL MEMORY"), ui.lp(-1, ui.dp(16), 0, 0, 0, 0));
        toolsCard.addView(addressRangeRow(ui, fillFrom, fillTo,
                "FROM ADDRESS", "TO ADDRESS"), ui.lp(-1, -2, 0, ui.dp(2), 0, 0));
        toolsCard.addView(ui.fieldLabel("BYTE VALUE  •  HEX (00–FF)"),
                ui.lp(-1, ui.dp(16), 0, ui.dp(7), 0, 0));
        toolsCard.addView(fillByte, ui.lp(-1, ui.dp(44), 0, ui.dp(2), 0, 0));
        toolsCard.addView(fillBtn, ui.lp(-1, ui.dp(46), 0, ui.dp(7), 0, 0));

        addMemoryDivider(toolsCard, ui);

        final EditText copyFrom = ui.edit("0x7F1000", 10f);
        final EditText copyTo = ui.edit("0x7F2000", 10f);
        final EditText copySize = ui.edit("4096", 10f);
        copySize.setInputType(InputType.TYPE_CLASS_NUMBER);
        final TextView copyBtn = ui.chip("COPY MEMORY", true);
        copyBtn.setTextSize(10.5f);
        toolsCard.addView(ui.fieldLabel("COPY MEMORY"), ui.lp(-1, ui.dp(16), 0, 0, 0, 0));
        toolsCard.addView(addressRangeRow(ui, copyFrom, copyTo,
                "SOURCE ADDRESS", "DESTINATION ADDRESS"),
                ui.lp(-1, -2, 0, ui.dp(2), 0, 0));
        toolsCard.addView(ui.fieldLabel("COPY SIZE  •  BYTES"),
                ui.lp(-1, ui.dp(16), 0, ui.dp(7), 0, 0));
        toolsCard.addView(copySize, ui.lp(-1, ui.dp(44), 0, ui.dp(2), 0, 0));
        toolsCard.addView(copyBtn, ui.lp(-1, ui.dp(46), 0, ui.dp(7), 0, 0));

        dumpBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sounds.play(0);
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                final long from;
                final long to;
                try {
                    from = GgToolsPolicy.parseAddress(dumpFrom.getText().toString());
                    to = GgToolsPolicy.parseAddress(dumpTo.getText().toString());
                    GgToolsPolicy.requireRange(from, to);
                } catch (Throwable t) {
                    ui.setStatus(status, "BAD RANGE", UiTheme.warning());
                    return;
                }
                final String path = dumpPath.getText().toString().trim();
                if (path.length() == 0 || !path.startsWith("/")) {
                    ui.setStatus(status, "ABSOLUTE PATH REQUIRED", UiTheme.warning());
                    return;
                }
                if (bridge == null) {
                    ui.setStatus(status, "BRIDGE OFFLINE", UiTheme.warning());
                    return;
                }
                final String pkg = activePackage(bridge, targetPackage);
                if (pkg == null || pkg.length() == 0) {
                    ui.setStatus(status, "NO TARGET", UiTheme.warning());
                    return;
                }
                if (!bridge.isConnected(pkg)) {
                    ui.setStatus(status, "TARGET NOT CONNECTED", UiTheme.warning());
                    return;
                }
                ui.setStatus(status, "DUMPING MEMORY…",
                        UiTheme.accentInk(UiTheme.selectedAccent(context)));
                bg.run(new Runnable() {
                    public void run() {
                        AgentBridge.DumpResult result;
                        try {
                            result = bridge.dumpMemoryToFile(pkg, from, to, new File(path));
                        } catch (Throwable x) {
                            result = AgentBridge.DumpResult.failure(path, "dump failed");
                        }
                        final AgentBridge.DumpResult output = result;
                        main.post(new Runnable() {
                            public void run() {
                                if (output != null && output.ok) {
                                    ui.setStatus(status, "DUMPED " + formatBytes(output.bytes)
                                            + " → " + output.path, UiTheme.positive());
                                } else {
                                    final String error = output == null ? "dump failed" : output.error;
                                    ui.setStatus(status, error.length() == 0
                                            ? "DUMP FAILED" : error.toUpperCase(Locale.US),
                                            UiTheme.warning());
                                }
                            }
                        });
                    }
                });
            }
        });

        fillBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sounds.play(0);
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                final long from;
                final long to;
                final int byteValue;
                try {
                    from = GgToolsPolicy.parseAddress(fillFrom.getText().toString());
                    to = GgToolsPolicy.parseAddress(fillTo.getText().toString());
                    GgToolsPolicy.requireTransferRange(from, to);
                    byteValue = GgToolsPolicy.parseByte(fillByte.getText().toString());
                } catch (Throwable t) {
                    ui.setStatus(status, "BAD INPUT", UiTheme.warning());
                    return;
                }
                if (bridge == null) {
                    ui.setStatus(status, "BRIDGE OFFLINE", UiTheme.warning());
                    return;
                }
                final String pkg = activePackage(bridge, targetPackage);
                if (pkg == null || pkg.length() == 0) {
                    ui.setStatus(status, "NO TARGET", UiTheme.warning());
                    return;
                }
                if (!bridge.isConnected(pkg)) {
                    ui.setStatus(status, "TARGET NOT CONNECTED", UiTheme.warning());
                    return;
                }
                ui.setStatus(status, "FILLING MEMORY…",
                        UiTheme.accentInk(UiTheme.selectedAccent(context)));
                bg.run(new Runnable() {
                    public void run() {
                        boolean result = false;
                        try {
                            result = bridge.fillMemory(pkg, from, to, byteValue);
                        } catch (Throwable x) {
                            result = false;
                        }
                        final boolean ok = result;
                        main.post(new Runnable() {
                            public void run() {
                                ui.setStatus(status,
                                        ok ? "FILLED " + formatBytes(to - from)
                                                : "FILL MEMORY FAILED",
                                        ok ? UiTheme.positive() : UiTheme.warning());
                            }
                        });
                    }
                });
            }
        });

        copyBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sounds.play(0);
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                final long from;
                final long to;
                final int length;
                try {
                    from = GgToolsPolicy.parseAddress(copyFrom.getText().toString());
                    to = GgToolsPolicy.parseAddress(copyTo.getText().toString());
                    length = GgToolsPolicy.parseCopyLength(copySize.getText().toString());
                } catch (Throwable t) {
                    ui.setStatus(status, "BAD COPY INPUT", UiTheme.warning());
                    return;
                }
                if (bridge == null) {
                    ui.setStatus(status, "BRIDGE OFFLINE", UiTheme.warning());
                    return;
                }
                final String pkg = activePackage(bridge, targetPackage);
                if (pkg == null || pkg.length() == 0) {
                    ui.setStatus(status, "NO TARGET", UiTheme.warning());
                    return;
                }
                if (!bridge.isConnected(pkg)) {
                    ui.setStatus(status, "TARGET NOT CONNECTED", UiTheme.warning());
                    return;
                }
                ui.setStatus(status, "COPYING MEMORY…",
                        UiTheme.accentInk(UiTheme.selectedAccent(context)));
                bg.run(new Runnable() {
                    public void run() {
                        boolean result = false;
                        try {
                            result = bridge.copyMemory(pkg, from, to, length);
                        } catch (Throwable x) {
                            result = false;
                        }
                        final boolean ok = result;
                        main.post(new Runnable() {
                            public void run() {
                                ui.setStatus(status,
                                        ok ? "COPIED " + formatBytes(length)
                                                : "COPY MEMORY FAILED",
                                        ok ? UiTheme.positive() : UiTheme.warning());
                            }
                        });
                    }
                });
            }
        });

        /* ================= AGENT card ================= */
        final LinearLayout agentCard = ui.cardBox();
        agentCard.addView(ui.cardHead("AGENT",
                "Target heartbeat  •  release frozen values  •  status", null));
        body.addView(agentCard, ui.lp(-1, -2, 0, 10, 0, 0));

        final TextView pingBtn = ui.chip("PING AGENT", true);
        final TextView freezeAllBtn = ui.chip("UNFREEZE ALL", false);
        final TextView clearBtn = ui.chip("CLEAR STATUS", false);
        LinearLayout agentRow = new LinearLayout(context);
        agentRow.setOrientation(LinearLayout.HORIZONTAL);
        agentRow.setGravity(Gravity.CENTER_VERTICAL);
        agentRow.addView(pingBtn, ui.lp(0, ui.dp(34), 1, 0, ui.dp(4), 0));
        agentRow.addView(freezeAllBtn, ui.lp(0, ui.dp(34), 1, 0, ui.dp(4), 0));
        agentRow.addView(clearBtn, ui.lp(0, ui.dp(34), 1, 0, 0, 0));
        agentCard.addView(agentRow, ui.lp(-1, -2, 0, 0, 0, 0));

        pingBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sounds.play(0);
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                if (bridge == null) {
                    ui.setStatus(status, "BRIDGE OFFLINE", UiTheme.warning());
                    return;
                }
                final String pkg = activePackage(bridge, targetPackage);
                if (pkg == null || pkg.length() == 0) {
                    ui.setStatus(status, "NO TARGET", UiTheme.warning());
                    return;
                }
                ui.setStatus(status, "PINGING…", UiTheme.accentInk(UiTheme.selectedAccent(context)));
                bg.run(new Runnable() {
                    public void run() {
                        boolean result = false;
                        try {
                            result = bridge.ping(pkg, 3000L);
                        } catch (Throwable t) {
                            result = false;
                        }
                        final boolean ok = result;
                        main.post(new Runnable() {
                            public void run() {
                                ui.setStatus(status,
                                        ok ? "PONG • AGENT ALIVE" : "NO REPLY • TARGET DEAD",
                                        ok ? UiTheme.positive() : UiTheme.warning());
                            }
                        });
                    }
                });
            }
        });

        freezeAllBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sounds.play(0);
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                if (bridge == null) {
                    ui.setStatus(status, "BRIDGE OFFLINE", UiTheme.warning());
                    return;
                }
                final String pkg = activePackage(bridge, targetPackage);
                if (pkg == null || pkg.length() == 0) {
                    ui.setStatus(status, "NO TARGET", UiTheme.warning());
                    return;
                }
                if (!bridge.isConnected(pkg)) {
                    ui.setStatus(status, "TARGET NOT CONNECTED", UiTheme.warning());
                    return;
                }
                ui.setStatus(status, "RELEASING FROZEN VALUES…",
                        UiTheme.accentInk(UiTheme.selectedAccent(context)));
                bg.run(new Runnable() {
                    public void run() {
                        boolean result = false;
                        try {
                            result = bridge.unfreezeAll(pkg);
                        } catch (Throwable t) {
                            result = false;
                        }
                        final boolean ok = result;
                        main.post(new Runnable() {
                            public void run() {
                                ui.setStatus(status,
                                        ok ? "FREEZE LIST CLEARED" : "UNFREEZE ALL FAILED",
                                        ok ? UiTheme.positive() : UiTheme.warning());
                            }
                        });
                    }
                });
            }
        });

        clearBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sounds.play(0);
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                ui.setStatus(status, "READY", UiTheme.textMuted());
            }
        });

        /* Read the live target state once. The old panel always claimed 1x and
         * OFF, even when the target was already at another speed or frozen. */
        final String initialPackage = activePackage(bridge, targetPackage);
        if (bridge == null) {
            ui.setStatus(status, "BRIDGE OFFLINE", UiTheme.warning());
        } else if (initialPackage == null || initialPackage.length() == 0) {
            ui.setStatus(status, "NO TARGET", UiTheme.warning());
        } else if (!bridge.isConnected(initialPackage)) {
            ui.setStatus(status, "TARGET NOT CONNECTED", UiTheme.warning());
        }
        if (bridge != null && initialPackage != null && initialPackage.length() > 0
                && bridge.isConnected(initialPackage)) {
            bg.run(new Runnable() {
                public void run() {
                    final double liveSpeed;
                    final int liveClock;
                    final String liveSound;
                    try {
                        liveSpeed = GgToolsPolicy.roundSpeed(bridge.getSpeed(initialPackage));
                        liveClock = bridge.clockState(initialPackage);
                    } catch (Throwable ignored) {
                        main.post(new Runnable() {
                            public void run() {
                                ui.setStatus(status, "TARGET STATE UNKNOWN", UiTheme.warning());
                            }
                        });
                        return;
                    }
                    String soundReply = null;
                    try {
                        soundReply = bridge.audioSync(initialPackage, null);
                    } catch (Throwable ignored) {
                        soundReply = null;
                    }
                    liveSound = soundReply;
                    main.post(new Runnable() {
                        public void run() {
                            final String current = activePackage(bridge, targetPackage);
                            if (!initialPackage.equals(current)) return;
                            speedMult[0] = liveSpeed;
                            lastAppliedSpeed[0] = liveSpeed;
                            speedLabel.setText(String.format(Locale.US, "SPEED: %.2fx", liveSpeed));
                            if (seekRef[0] != null) {
                                seekRef[0].setProgress(GgToolsPolicy.progressFor(liveSpeed));
                            }
                            final int nearest = GgToolsPolicy.nearestPreset(liveSpeed, presets);
                            active[0] = nearest >= 0
                                    && Math.abs(presets[nearest] - liveSpeed) < 0.001d ? nearest : -1;
                            paintPreset(ui, presetChips, active[0]);
                            if (liveClock >= 0) {
                                clockFrozen[0] = liveClock == 1;
                                toggle.setChecked(clockFrozen[0], false);
                                clockState.setText(clockFrozen[0] ? "ON" : "OFF");
                                clockState.setTextColor(clockFrozen[0]
                                        ? UiTheme.positive() : UiTheme.textMuted());
                            }
                            if (liveSound != null) {
                                final String[] parts = liveSound.split("\\|");
                                final boolean now = parts.length > 0 && "1".equals(parts[0].trim());
                                int modules = 0;
                                if (parts.length > 1) {
                                    try {
                                        modules = Integer.parseInt(parts[1].trim());
                                    } catch (Throwable ignored) {
                                        modules = 0;
                                    }
                                }
                                final boolean art = parts.length > 2 && "1".equals(parts[2].trim());
                                soundSync[0] = now;
                                soundModules[0] = modules;
                                paintSound(ui, soundBtn, soundHint, now, modules, art);
                            }
                            ui.setStatus(status, "TARGET STATE SYNCED", UiTheme.positive());
                        }
                    });
                }
            });
        }

        root.addView(body);
        return root;
    }


    /**
     * Four-sample UI sound player shared with the SETTINGS tab.
     * Sample order matches FloatingMenuService: click, slider, toggle-on, toggle-off.
     */
    private static final class ToolsSounds {
        private final Context app;
        private final SoundPool pool;
        private final int[] ids = new int[4];
        private volatile boolean ready;
        private volatile boolean released;
        private int loaded;
        private long lastSoundAt;

        ToolsSounds(Context context) {
            Context application = context.getApplicationContext();
            app = application == null ? context : application;
            SoundPool candidate = null;
            try {
                candidate = new SoundPool(4, AudioManager.STREAM_SYSTEM, 0);
                candidate.setOnLoadCompleteListener(new SoundPool.OnLoadCompleteListener() {
                    public void onLoadComplete(SoundPool soundPool, int sampleId, int status) {
                        if (status == 0) {
                            synchronized (ToolsSounds.this) {
                                loaded++;
                                if (loaded >= 4) ready = true;
                            }
                        }
                    }
                });
                ids[0] = candidate.load(app, R.raw.ui_click, 1);
                ids[1] = candidate.load(app, R.raw.ui_slider, 1);
                ids[2] = candidate.load(app, R.raw.ui_toggle_on, 1);
                ids[3] = candidate.load(app, R.raw.ui_toggle_off, 1);
            } catch (Throwable ignored) {
                try {
                    if (candidate != null) candidate.release();
                } catch (Throwable ignoredAgain) {
                }
                candidate = null;
            }
            pool = candidate;
        }

        void play(int kind) {
            if (released || pool == null || !ready) return;
            try {
                if (!app.getSharedPreferences(UiTheme.PREFS, Context.MODE_PRIVATE)
                        .getBoolean("ui_sounds", true)) return;
                long now = SystemClock.uptimeMillis();
                synchronized (this) {
                    if (now - lastSoundAt < 55L) return;
                    lastSoundAt = now;
                }
                int index = Math.max(0, Math.min(3, kind));
                pool.play(ids[index], .52f, .52f, 1, 0, 1f);
            } catch (Throwable ignored) {
            }
        }

        void release() {
            if (released) return;
            released = true;
            try {
                if (pool != null) pool.release();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Direct port of SETTINGS.ToggleView; same 54x32 capsule and animated rectangular thumb. */
    private static final class SettingsToggle extends View {
        private final float density;
        private boolean checked;
        private float position;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private ValueAnimator animator;

        SettingsToggle(Context context, float density, boolean initial) {
            super(context);
            this.density = density;
            checked = initial;
            position = initial ? 1f : 0f;
            setClickable(true);
            setFocusable(true);
            setContentDescription(initial ? "Enabled" : "Disabled");
        }

        private int dp(float value) {
            return (int) (value * density + 0.5f);
        }

        private int accent() {
            return UiTheme.accentFill(UiTheme.selectedAccent(getContext()));
        }

        boolean isChecked() {
            return checked;
        }

        void setChecked(boolean value, boolean animate) {
            checked = value;
            if (animator != null) animator.cancel();
            float target = value ? 1f : 0f;
            if (animate) {
                animator = ValueAnimator.ofFloat(position, target);
                animator.setDuration(190L);
                animator.setInterpolator(new DecelerateInterpolator());
                animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                    public void onAnimationUpdate(ValueAnimator animation) {
                        position = (Float) animation.getAnimatedValue();
                        invalidate();
                    }
                });
                animator.start();
            } else {
                position = target;
                invalidate();
            }
            setContentDescription(value ? "Enabled" : "Disabled");
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float width = getWidth();
            float height = getHeight();
            float trackHeight = dp(23);
            float left = dp(2);
            float right = width - dp(2);
            float top = (height - trackHeight) / 2f;
            int selected = accent();

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(checked ? UiTheme.tint(selected, 58) : UiTheme.trackOff());
            canvas.drawRoundRect(left, top, right, top + trackHeight,
                    trackHeight / 2f, trackHeight / 2f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(checked ? UiTheme.tint(selected, 210) : UiTheme.trackOffStroke());
            canvas.drawRoundRect(left, top, right, top + trackHeight,
                    trackHeight / 2f, trackHeight / 2f, paint);
            paint.setStyle(Paint.Style.FILL);

            float segmentWidth = dp(21);
            float cx = left + dp(3) + position * (right - left - segmentWidth - dp(6));
            paint.setColor(checked ? selected : UiTheme.knobOff());
            canvas.drawRoundRect(cx, top + dp(3), cx + segmentWidth,
                    top + trackHeight - dp(3), dp(8), dp(8), paint);

            if (checked) {
                paint.setColor(Color.WHITE);
                paint.setAlpha(210);
                canvas.drawCircle(cx + segmentWidth / 2f, top + trackHeight / 2f,
                        dp(2), paint);
            }
        }
    }

    /** Direct port of SETTINGS.MotionSpeedRail; speed range is mapped to the existing bridge API. */
    private static final class SpeedRail extends View {
        interface CommitListener {
            void onCommit(double value);
        }

        private final float density;
        private final TextView label;
        private final ToolsSounds sounds;
        private final CommitListener listener;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float progress;
        private int lastBucket = -1;

        SpeedRail(Context context, float density, int initialProgress, TextView label,
                  ToolsSounds sounds, CommitListener listener) {
            super(context);
            this.density = density;
            this.label = label;
            this.sounds = sounds;
            this.listener = listener;
            this.progress = Math.max(0f, Math.min(1f, initialProgress / 1000f));
            setContentDescription("Speed multiplier");
            setClickable(true);
        }

        private int dp(float value) {
            return (int) (value * density + 0.5f);
        }

        void setProgress(int value) {
            progress = Math.max(0f, Math.min(1f, value / 1000f));
            if (label != null) {
                label.setText(String.format(Locale.US, "SPEED: %.2fx",
                        GgToolsPolicy.multFor(Math.round(progress * 1000f))));
            }
            invalidate();
        }

        private void update(float x, boolean commit) {
            float pad = dp(4);
            float usable = Math.max(1f, getWidth() - pad * 2f);
            progress = Math.max(0f, Math.min(1f, (x - pad) / usable));
            final double value = GgToolsPolicy.multFor(Math.round(progress * 1000f));

            if (label != null) {
                label.setText(String.format(Locale.US, "SPEED: %.2fx", value));
            }
            invalidate();

            int bucket = Math.round(progress * 24f);
            if (bucket != lastBucket) {
                lastBucket = bucket;
                sounds.play(1);
            }
            if (commit) {
                sounds.play(2);
                if (listener != null) listener.onCommit(value);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float pad = dp(4);
            float centerY = getHeight() / 2f;
            float thickness = dp(4);
            float left = pad + dp(1);
            float right = getWidth() - pad - dp(1);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(UiTheme.railTrack());
            canvas.drawRoundRect(left, centerY - thickness / 2f,
                    right, centerY + thickness / 2f,
                    thickness / 2f, thickness / 2f, paint);

            float x = left + (right - left) * progress;
            int selected = UiTheme.selectedAccent(getContext());
            paint.setColor(UiTheme.tint(selected, 105));
            canvas.drawRoundRect(left, centerY - thickness / 2f,
                    x, centerY + thickness / 2f,
                    thickness / 2f, thickness / 2f, paint);

            paint.setColor(selected);
            canvas.drawRoundRect(x - dp(1), centerY - dp(9),
                    x + dp(1), centerY + dp(9), dp(1), dp(1), paint);

            paint.setColor(UiTheme.railMarker());
            paint.setAlpha(220);
            canvas.drawRect(x - dp(1), centerY - dp(3),
                    x + dp(1), centerY + dp(3), paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                update(event.getX(), false);
                return true;
            }
            if (action == MotionEvent.ACTION_UP) {
                update(event.getX(), true);
                performClick();
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                update(event.getX(), true);
                return true;
            }
            return true;
        }

        @Override
        public boolean performClick() {
            super.performClick();
            return true;
        }
    }

    /* --------------------------------------------------------------- ui kit */

    private static final class Ui {
        private final Context c;
        private final float d;
        private final Runnable onStatus;

        Ui(Context context, float density, Runnable onStatus) {
            this.c = context;
            this.d = density;
            this.onStatus = onStatus;
        }

        int dp(float v) {
            return (int) (v * d + 0.5f);
        }

        TextView text(String value, float size, int color, boolean bold) {
            TextView t = new TextView(c);
            t.setText(value);
            t.setTextSize(size);
            t.setTextColor(color);
            t.setGravity(Gravity.CENTER_VERTICAL);
            if (bold) {
                t.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            }
            return t;
        }

        EditText edit(String hint, float size) {
            EditText e = new EditText(c);
            e.setHint(hint);
            e.setHintTextColor(UiTheme.textMuted());
            e.setTextColor(UiTheme.textPrimary());
            e.setTextSize(size);
            e.setSingleLine(true);
            e.setFocusable(true);
            e.setFocusableInTouchMode(true);
            e.setClickable(true);
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            e.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                    | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN);
            UiTheme.applyEditTextAccent(e, c);
            e.setTypeface(Typeface.MONOSPACE);
            e.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    final EditText field = (EditText) v;
                    field.requestFocus();
                    field.postDelayed(new Runnable() {
                        public void run() {
                            android.view.inputmethod.InputMethodManager imm =
                                    (android.view.inputmethod.InputMethodManager) c.getSystemService(
                                            Context.INPUT_METHOD_SERVICE);
                            if (imm != null) imm.showSoftInput(field,
                                    android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                        }
                    }, 120);
                }
            });
            GradientDrawable eb = new GradientDrawable();
            eb.setColor(UiTheme.chipBg());
            eb.setCornerRadius(dp(12));
            eb.setStroke(dp(1), UiTheme.chipStroke());
            e.setBackground(eb);
            e.setPadding(dp(12), dp(8), dp(12), dp(8));
            return e;
        }

        TextView fieldLabel(String label) {
            TextView t = text(label, 8f, UiTheme.textMuted(), true);
            t.setLetterSpacing(.05f);
            return t;
        }

        TextView chip(String label, boolean primary) {
            TextView t = text(label, 9.5f, primary ? UiTheme.onAccent() : UiTheme.textSecondary(),
                    true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(10), dp(8), dp(10), dp(8));
            GradientDrawable s = new GradientDrawable();
            s.setCornerRadius(dp(12));
            if (primary) {
                s.setColor(accentFill());
                s.setStroke(dp(1), tint(accentFill(), 140));
            } else {
                s.setColor(UiTheme.chipBg());
                s.setStroke(dp(1), UiTheme.chipStroke());
            }
            t.setBackground(new RippleDrawable(ColorStateList.valueOf(UiTheme.rippleSoft()), s,
                    null));
            t.setClickable(true);
            t.setFocusable(false);
            pressable(t);
            return t;
        }

        int accentFill() {
            return UiTheme.accentFill(UiTheme.selectedAccent(c));
        }

        int tint(int color, int alpha) {
            return (color & 0x00ffffff) | (alpha << 24);
        }

        LinearLayout cardBox() {
            LinearLayout c = new LinearLayout(this.c);
            c.setOrientation(LinearLayout.VERTICAL);
            c.setPadding(dp(14), dp(13), dp(14), dp(13));
            GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
            bg.setCornerRadius(dp(18));
            bg.setStroke(dp(1), UiTheme.hairline());
            c.setBackground(bg);
            c.setClipChildren(false);
            c.setClipToPadding(false);
            c.setElevation(dp(2));
            return c;
        }

        LinearLayout cardHead(String title, String subtitle, String actionLabel) {
            LinearLayout head = new LinearLayout(c);
            head.setOrientation(LinearLayout.VERTICAL);
            LinearLayout top = new LinearLayout(c);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            View rail = new View(c);
            GradientDrawable rd = new GradientDrawable();
            rd.setCornerRadius(dp(2));
            rd.setColor(UiTheme.selectedAccent(c));
            rail.setBackground(rd);
            top.addView(rail, lp(dp(3), dp(16)));
            TextView t = text(title, 15, UiTheme.textPrimary(), true);
            t.setLetterSpacing(.03f);
            top.addView(t, lp(-2, -2, dp(8), 0, 0, 0));
            head.addView(top, lp(-1, -2));
            TextView s = text(subtitle, 8.5f, UiTheme.textMuted(), true);
            s.setLetterSpacing(.12f);
            head.addView(s, lp(-1, -2, 0, dp(3), 0, dp(10)));
            return head;
        }

        void setStatus(TextView s, String msg, int color) {
            s.setText(msg);
            s.setTextColor(color);
            if (onStatus != null) {
                onStatus.run();
            }
        }

        void pressable(final View v) {
            v.setOnTouchListener(new View.OnTouchListener() {
                public boolean onTouch(View view, MotionEvent event) {
                    int action = event.getActionMasked();
                    if (action == MotionEvent.ACTION_DOWN) {
                        view.animate().scaleX(.96f).scaleY(.96f).setDuration(90).start();
                    } else if (action == MotionEvent.ACTION_UP
                            || action == MotionEvent.ACTION_CANCEL) {
                        view.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
                    }
                    return false;
                }
            });
        }

        LinearLayout.LayoutParams lp(int w, int h) {
            return new LinearLayout.LayoutParams(w, h);
        }

        LinearLayout.LayoutParams lp(int w, int h, float weight) {
            return new LinearLayout.LayoutParams(w, h, weight);
        }

        LinearLayout.LayoutParams lp(int w, int h, int lm, int tm, int rm, int bm) {
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
            p.setMargins(lm, tm, rm, bm);
            return p;
        }

        LinearLayout.LayoutParams lp(int w, int h, int lm, int tm, int rm, int bm, float weight) {
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h, weight);
            p.setMargins(lm, tm, rm, bm);
            return p;
        }
    }

    /* --------------------------------------------------------------- layout bits */

    private static LinearLayout addressRangeRow(Ui ui, EditText from, EditText to,
                                                String fromLabel, String toLabel) {
        LinearLayout row = new LinearLayout(ui.c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);

        LinearLayout fromColumn = new LinearLayout(ui.c);
        fromColumn.setOrientation(LinearLayout.VERTICAL);
        fromColumn.addView(ui.text(fromLabel, 7.5f, UiTheme.textMuted(), true),
                ui.lp(-1, ui.dp(15)));
        fromColumn.addView(from, ui.lp(-1, ui.dp(44), 0, ui.dp(2), 0, 0));

        LinearLayout toColumn = new LinearLayout(ui.c);
        toColumn.setOrientation(LinearLayout.VERTICAL);
        toColumn.addView(ui.text(toLabel, 7.5f, UiTheme.textMuted(), true),
                ui.lp(-1, ui.dp(15)));
        toColumn.addView(to, ui.lp(-1, ui.dp(44), 0, ui.dp(2), 0, 0));

        row.addView(fromColumn, ui.lp(0, -2, 0, 0, ui.dp(7), 0, 1f));
        row.addView(toColumn, ui.lp(0, -2, ui.dp(7), 0, 0, 0, 1f));
        return row;
    }

    private static void addMemoryDivider(LinearLayout card, Ui ui) {
        View divider = new View(ui.c);
        divider.setBackgroundColor(UiTheme.hairline());
        card.addView(divider, ui.lp(-1, ui.dp(1), 0, ui.dp(11), 0, ui.dp(9)));
    }

    /* --------------------------------------------------------------- helpers */

    /** Resolves the package that is active at the moment of the tap. */
    private static String activePackage(AgentBridge bridge, String fallback) {
        if (bridge != null) {
            // An empty active package means "no target selected". Falling back
            // to the package captured when the panel was built would send the
            // next command back to the old target.
            final String current = bridge.activePackage();
            return current == null ? "" : current;
        }
        return fallback == null ? "" : fallback;
    }

    /** Repaints every speed preset with one consistent selected state. */
    private static void paintPreset(Ui ui, TextView[] chips, int activeIndex) {
        if (chips == null) return;
        for (int index = 0; index < chips.length; index++) {
            final boolean selected = index == activeIndex;
            chips[index].setTextColor(selected
                    ? UiTheme.onAccent() : UiTheme.textSecondary());
            GradientDrawable shape = new GradientDrawable();
            shape.setCornerRadius(ui.dp(12));
            if (selected) {
                shape.setColor(ui.accentFill());
                shape.setStroke(ui.dp(1), ui.tint(ui.accentFill(), 140));
            } else {
                shape.setColor(UiTheme.chipBg());
                shape.setStroke(ui.dp(1), UiTheme.chipStroke());
            }
            chips[index].setBackground(new RippleDrawable(
                    ColorStateList.valueOf(UiTheme.rippleSoft()), shape, null));
        }
    }

    /**
     * Paints the SOUND SPEED control.
     *
     * SYNC is the wanted state: the sound follows the speed hack, so the mixer
     * runs on the scaled clock and the clip speeds up with the game. NORMAL
     * keeps a dedicated audio library on the real clock.
     */
    private static void paintSound(Ui ui, TextView button, TextView hint, boolean sync,
                                   int modules, boolean art) {
        if (button != null) {
            button.setText(sync ? "SYNC" : "NORMAL");
            button.setTextColor(sync ? UiTheme.onAccent() : UiTheme.textSecondary());
            GradientDrawable shape = new GradientDrawable();
            shape.setCornerRadius(ui.dp(12));
            if (sync) {
                shape.setColor(ui.accentFill());
                shape.setStroke(ui.dp(1), ui.tint(ui.accentFill(), 140));
            } else {
                shape.setColor(UiTheme.chipBg());
                shape.setStroke(ui.dp(1), UiTheme.chipStroke());
            }
            button.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(UiTheme.rippleSoft()), shape, null));
        }
        if (hint != null) {
            if (sync) {
                // The mixer reads the same clock as the game logic, so the
                // sound follows the speed hack.
                hint.setText(art ? "JAVA TIMING SYNCED" : "FOLLOWING SPEED HACK");
                hint.setTextColor(UiTheme.textMuted());
            } else if (modules > 0) {
                hint.setText("AUDIO OFF · " + modules + " LIB");
                hint.setTextColor(UiTheme.warning());
            } else {
                // No dedicated audio library: the mixer lives inside the game
                // library (or inside the Java runtime), so it cannot be
                // unscaled without stopping the game.
                hint.setText(art ? "AUDIO SHARES JAVA CLOCK" : "MIXER INSIDE GAME LIB");
                hint.setTextColor(UiTheme.warning());
            }
        }
    }

    /**
     * Shortens an error text for the one line status.
     *
     * The target sends the real reason ("ERR|time hooks unavailable"), and a
     * long text must not push the status out of the panel.
     */
    private static String shortReason(String reason) {
        if (reason == null) return "";
        String text = reason.trim();
        if (text.startsWith("ERR|")) text = text.substring(4);
        if (text.length() > 34) text = text.substring(0, 33) + "…";
        return text.length() > 0 ? text : "unknown error";
    }

    /** Compact byte count for the status line. */
    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.US, "%.1f KiB", bytes / 1024.0d);
        }
        return String.format(Locale.US, "%.1f MiB", bytes / (1024.0d * 1024.0d));
    }

    /** Placeholder holder type removed at compile time; kept for flow simplicity. */
    private static final class BooleanHolder {
        boolean value;
    }
}
