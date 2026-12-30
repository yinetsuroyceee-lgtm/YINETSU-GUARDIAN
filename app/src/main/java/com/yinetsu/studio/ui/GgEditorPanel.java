package com.yinetsu.studio.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.inputmethod.InputMethodManager;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.yinetsu.studio.UiTheme;
import com.yinetsu.studio.agent.AgentBridge;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * MEMORY EDITOR tab body for Yinetsu Guardian 5.0.
 *
 * Custom-drawn only: GradientDrawable cards, neon accent strokes, monospace
 * numeric rows, press scale feedback. No stock dialogs, no toasts.
 * All AgentBridge calls run off the UI thread; results post back through main.
 *
 * <p>Note: this panel is written against the v5 AgentBridge API documented in
 * docs/GG5_PROTOCOL.md section 4 (memoryMaps / readBlock / writeBlock). If the
 * shipped AgentBridge has not been rewritten yet, those symbols do not exist
 * and the file will not compile against it.
 */
public final class GgEditorPanel {
    private GgEditorPanel() {
    }

    private static final int ROW_BYTES = 16;
    private static final int DUMP_LEN = 256;

    public static View build(final Context context, final AgentBridge bridge,
                             final String targetPackage, final Runnable onStatus) {
        final float density = context.getResources().getDisplayMetrics().density;
        final Handler main = new Handler(Looper.getMainLooper());
        // The pool is re-created when the panel comes back, so leaving the
        // tab and returning never throws (see WorkerPool).
        final WorkerPool pool = new WorkerPool();
        final long[] cur = {-1L};

        final Ui ui = new Ui(context, density, onStatus);
        // Java forbids forward references to locals, so the cross referenced
        // actions live in holders that are filled in below.
        final Runnable[] loadRegionsRef = new Runnable[1];
        final Runnable[] renderRegionsRef = new Runnable[1];
        final Runnable[] dumpAtRef = new Runnable[1];
        final Runnable[] hideEditorRef = new Runnable[1];

        final FrameLayout root = new FrameLayout(context);
        root.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        // The worker thread must not outlive the panel. The pool is re-created
        // on the next use, so leaving the tab and coming back never throws.
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) {
            }

            public void onViewDetachedFromWindow(View v) {
                pool.shutdown();
            }
        });

        final LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));

        final TextView status = ui.text("READY  •  PICK A REGION OR JUMP TO 0xADDR", 8.5f,
                UiTheme.textMuted(), true);
        status.setGravity(Gravity.CENTER);
        body.addView(status, ui.lp(-1, -2, 0, 4, 0, 0));

        // ---------------- MEMORY REGIONS card ----------------
        // The region list is paged: a game can have thousands of mappings and
        // building a row for every one of them froze the panel.
        final int[] pageOffset = {0};
        final int[] pageSize = {120};
        final LinearLayout regionsCard = ui.cardBox();
        regionsCard.addView(ui.cardHead("MEMORY REGIONS",
                "bridge.memoryMaps(\"\")  •  tap a region to dump its first 256 bytes",
                "REFRESH REGIONS", new Runnable() {
                    public void run() {
                        // The bridge call is blocking: it never runs on the UI
                        // thread, that was the "the editor freezes" part.
                        pageOffset[0] = 0;
                        pool.run(loadRegionsRef[0]);
                    }
                }));
        final LinearLayout regionList = new LinearLayout(context);
        regionList.setOrientation(LinearLayout.VERTICAL);
        regionsCard.addView(regionList);
        body.addView(regionsCard, ui.lp(-1, -2, 0, 10, 0, 0));

        final String[][] mapsHolder = {null};
        final LinearLayout[] selRegion = {null};

        loadRegionsRef[0] = new Runnable() {
            public void run() {
                ui.setStatus(status, "LOADING REGIONS…", UiTheme.accentInk(UiTheme.selectedAccent(context)));
                if (bridge == null) {
                    main.post(new Runnable() {
                        public void run() {
                            ui.setStatus(status, "BRIDGE OFFLINE", UiTheme.warning());
                        }
                    });
                    return;
                }
                String[] maps = null;
                try {
                    maps = bridge.memoryMaps("", pageOffset[0], pageSize[0]);
                } catch (Throwable t) {
                    maps = null;
                }
                mapsHolder[0] = maps;
                main.post(new Runnable() {
                    public void run() {
                        renderRegionsRef[0].run();
                    }
                });
            }
        };

        renderRegionsRef[0] = new Runnable() {
            public void run() {
                regionList.removeAllViews();
                selRegion[0] = null;
                String[] maps = mapsHolder[0];
                if (maps == null || maps.length == 0) {
                    regionList.addView(ui.text("NO REGIONS  •  TARGET NOT CONNECTED", 8.5f,
                            UiTheme.textMuted(), false));
                    return;
                }
                List<String[]> rows = parseMaps(maps);
                final int maxRows = pageSize[0];
                int shownRows = 0;
                for (final String[] r : rows) {
                    if (shownRows++ >= maxRows) break;
                    final long start = parseStart(r[0]);
                    LinearLayout row = new LinearLayout(context);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6));
                    LinearLayout.LayoutParams rp = ui.lp(-1, -2);
                    rp.bottomMargin = ui.dp(5);
                    GradientDrawable rowBg = new GradientDrawable();
                    rowBg.setColor(UiTheme.cardTop());
                    rowBg.setCornerRadius(ui.dp(10));
                    rowBg.setStroke(ui.dp(1), UiTheme.hairline());
                    row.setBackground(rowBg);
                    ui.pressable(row);
                    TextView range = ui.text(r[0], 8f, UiTheme.textPrimary(), true);
                    range.setTypeface(Typeface.MONOSPACE);
                    range.setSingleLine(true);
                    range.setEllipsize(TextUtils.TruncateAt.END);
                    row.addView(range, ui.lp(ui.dp(112), -2));
                    TextView perms = ui.text(r[1], 7.5f, UiTheme.textSecondary(), false);
                    perms.setTypeface(Typeface.MONOSPACE);
                    perms.setSingleLine(true);
                    row.addView(perms, ui.lp(ui.dp(36), -2));
                    TextView path = ui.text(r[2], 8f, UiTheme.textMuted(), false);
                    path.setSingleLine(true);
                    path.setEllipsize(TextUtils.TruncateAt.END);
                    row.addView(path, ui.lp(0, -2, 1));
                    row.setOnClickListener(new View.OnClickListener() {
                        public void onClick(View v) {
                            if (selRegion[0] != null) {
                                GradientDrawable d = (GradientDrawable) selRegion[0].getBackground();
                                if (d != null) {
                                    d.setStroke(ui.dp(1), UiTheme.hairline());
                                }
                            }
                            GradientDrawable d = (GradientDrawable) row.getBackground();
                            if (d != null) {
                                d.setStroke(ui.dp(2), UiTheme.selectedAccent(context));
                            }
                            selRegion[0] = row;
                            cur[0] = start;
                            dumpAtRef[0].run();
                        }
                    });
                    regionList.addView(row, rp);
                }
                if (rows.size() >= maxRows) {
                    // A full page means there are more mappings: the next one
                    // is fetched only when the user asks for it.
                    final TextView more = ui.chip("LOAD MORE REGIONS", false);
                    more.setOnClickListener(new View.OnClickListener() {
                        public void onClick(View v) {
                            pageOffset[0] += pageSize[0];
                            pool.run(loadRegionsRef[0]);
                        }
                    });
                    regionList.addView(more, ui.lp(-1, ui.dp(34), 0, ui.dp(4), 0, 0));
                } else {
                    regionList.addView(ui.text(rows.size() + " REGIONS  •  USE THE JUMP BOX "
                            + "FOR A DIRECT ADDRESS", 8f, UiTheme.textFaint(), true));
                }
            }
        };

        // ---------------- HEX DUMP card ----------------
        final LinearLayout hexCard = ui.cardBox();
        hexCard.addView(ui.cardHead("HEX DUMP",
                "bridge.readBlock  •  16 bytes per row  •  tap a row to edit a byte", null, null));
        final LinearLayout controls = new LinearLayout(context);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        final TextView refresh = ui.chip("REFRESH", true);
        final EditText jumpInput = ui.edit("7f1234", 9f);
        jumpInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(12),
                new InputFilter.AllCaps()});
        final TextView jump = ui.chip("JUMP", false);
        controls.addView(refresh, ui.lp(-2, ui.dp(36), 0, 0, ui.dp(6), 0));
        controls.addView(jumpInput, ui.lp(ui.dp(104), ui.dp(36), 0, 0, ui.dp(6), 0));
        controls.addView(jump, ui.lp(-2, ui.dp(36), 0, 0, 0, 0));
        hexCard.addView(controls, ui.lp(-1, -2, 0, 8, 0, 0));
        final ScrollView hexScroll = new ScrollView(context);
        hexScroll.setLayoutParams(new LinearLayout.LayoutParams(-1, ui.dp(280)));
        final LinearLayout hexRows = new LinearLayout(context);
        hexRows.setOrientation(LinearLayout.VERTICAL);
        hexScroll.addView(hexRows, new FrameLayout.LayoutParams(-1, -2));
        hexScroll.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, MotionEvent e) {
                if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                return false;
            }
        });
        hexCard.addView(hexScroll);
        body.addView(hexCard, ui.lp(-1, -2, 0, 10, 0, 0));

        // ---------------- inline byte editor overlay ----------------
        final FrameLayout editorOverlay = new FrameLayout(context);
        editorOverlay.setLayoutParams(new FrameLayout.LayoutParams(-1, -1));
        editorOverlay.setVisibility(View.GONE);
        final View dim = new View(context);
        dim.setBackgroundColor(Color.argb(150, 0, 0, 0));
        dim.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                hideEditorRef[0].run();
            }
        });
        editorOverlay.addView(dim, new FrameLayout.LayoutParams(-1, -1));
        final LinearLayout editorCard = new LinearLayout(context);
        editorCard.setOrientation(LinearLayout.VERTICAL);
        editorCard.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(14));
        GradientDrawable ebg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
        ebg.setCornerRadius(ui.dp(20));
        ebg.setStroke(ui.dp(1), UiTheme.hairline());
        editorCard.setBackground(ebg);
        editorCard.setElevation(ui.dp(8));
        final TextView editorTitle = ui.text("EDIT BYTE", 13, UiTheme.textPrimary(), true);
        editorCard.addView(editorTitle, ui.lp(-2, -2, 0, 0, 0, 2));
        final TextView editorAddr = ui.text("0x000000", 8.5f, UiTheme.textMuted(), false);
        editorAddr.setTypeface(Typeface.MONOSPACE);
        editorCard.addView(editorAddr, ui.lp(-2, -2, 0, 0, 0, 10));
        final EditText editorInput = ui.edit("00", 17f);
        editorInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(2),
                new InputFilter.AllCaps()});
        editorCard.addView(editorInput, ui.lp(-1, ui.dp(44), 0, 0, 0, 10));
        final LinearLayout editorActions = new LinearLayout(context);
        editorActions.setOrientation(LinearLayout.HORIZONTAL);
        editorActions.setGravity(Gravity.CENTER);
        final TextView editorCancel = ui.chip("CANCEL", false);
        final TextView editorSave = ui.chip("SAVE", true);
        editorActions.addView(editorCancel, ui.lp(-2, ui.dp(34), 0, ui.dp(6), 0, 0));
        editorActions.addView(editorSave, ui.lp(-2, ui.dp(34), 0, 0, 0, 0));
        editorCard.addView(editorActions, ui.lp(-1, -2, 0, 0, 0, 0));
        editorOverlay.addView(editorCard, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        hideEditorRef[0] = new Runnable() {
            public void run() {
                editorOverlay.setVisibility(View.GONE);
            }
        };

        final Runnable showEditor = new Runnable() {
            public void run() {
                editorAddr.setText(addrHex(cur[0]));
                editorInput.setText("");
                editorOverlay.setVisibility(View.VISIBLE);
                editorCard.setAlpha(0f);
                editorCard.setScaleX(0.9f);
                editorCard.setScaleY(0.9f);
                editorCard.animate().alpha(1f).scaleX(1f).scaleY(1f)
                        .setDuration(220).setInterpolator(new DecelerateInterpolator(1.6f)).start();
            }
        };

        final Runnable saveEditor = new Runnable() {
            public void run() {
                String hex = editorInput.getText().toString().trim();
                if (hex.length() == 0) {
                    hideEditorRef[0].run();
                    return;
                }
                if (hex.length() != 2) {
                    editorInput.setText("");
                    return;
                }
                int b;
                try {
                    b = Integer.parseInt(hex, 16);
                    if (b < 0 || b > 255) {
                        throw new NumberFormatException();
                    }
                } catch (NumberFormatException nfe) {
                    editorInput.setText("");
                    return;
                }
                long a;
                try {
                    a = parseHex(editorAddr.getText().toString().trim());
                } catch (Throwable t) {
                    hideEditorRef[0].run();
                    return;
                }
                final long addr = a;
                final byte[] data = new byte[]{(byte) b};
                pool.run(new Runnable() {
                    public void run() {
                        boolean written = false;
                        if (bridge != null) {
                            try {
                                written = bridge.writeBlock(addr, data);
                            } catch (Throwable t) {
                                written = false;
                            }
                        }
                        final boolean ok = written;
                        main.post(new Runnable() {
                            public void run() {
                                ui.setStatus(status,
                                        ok ? "BYTE WRITTEN  @  " + addrHex(addr) : "WRITE FAILED",
                                        ok ? UiTheme.positive() : UiTheme.warning());
                                hideEditorRef[0].run();
                                if (ok && cur[0] >= 0) {
                                    dumpAtRef[0].run();
                                }
                            }
                        });
                    }
                });
            }
        };

        editorSave.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                saveEditor.run();
            }
        });
        editorCancel.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                hideEditorRef[0].run();
            }
        });

        // ---------------- dump + navigation wiring ----------------
        dumpAtRef[0] = new Runnable() {
            public void run() {
                if (cur[0] < 0) {
                    ui.setStatus(status, "READY  •  PICK A REGION OR JUMP TO 0xADDR",
                            UiTheme.textMuted());
                    return;
                }
                final long addr = cur[0];
                ui.setStatus(status, "DUMPING " + addrHex(addr) + "…", UiTheme.accentInk(UiTheme.selectedAccent(context)));
                if (bridge == null) {
                    ui.setStatus(status, "BRIDGE OFFLINE", UiTheme.warning());
                    return;
                }
                pool.run(new Runnable() {
                    public void run() {
                        byte[] fetched = null;
                        try {
                            fetched = bridge.readBlock(addr, DUMP_LEN);
                        } catch (Throwable t) {
                            fetched = null;
                        }
                        final byte[] data = fetched;
                        main.post(new Runnable() {
                            public void run() {
                                hexRows.removeAllViews();
                                if (data == null) {
                                    ui.setStatus(status, "READ FAILED  •  TARGET NOT CONNECTED",
                                            UiTheme.warning());
                                    return;
                                }
                                int len = data.length;
                                for (int off = 0; off < len; off += ROW_BYTES) {
                                    final long rowAddr = addr + off;
                                    final int end = Math.min(off + ROW_BYTES, len);
                                    LinearLayout row = new LinearLayout(context);
                                    row.setOrientation(LinearLayout.HORIZONTAL);
                                    row.setGravity(Gravity.CENTER_VERTICAL);
                                    row.setPadding(ui.dp(7), ui.dp(4), ui.dp(7), ui.dp(4));
                                    LinearLayout.LayoutParams rp = ui.lp(-1, -2);
                                    rp.bottomMargin = ui.dp(3);
                                    GradientDrawable rowBg = new GradientDrawable();
                                    rowBg.setColor(UiTheme.cardTop());
                                    rowBg.setCornerRadius(ui.dp(8));
                                    rowBg.setStroke(ui.dp(1), UiTheme.hairline());
                                    row.setBackground(rowBg);
                                    ui.pressable(row);
                                    TextView a = ui.text("0x"
                                            + Long.toHexString(rowAddr).toUpperCase(Locale.US), 7f,
                                            UiTheme.textMuted(), true);
                                    a.setTypeface(Typeface.MONOSPACE);
                                    a.setSingleLine(true);
                                    row.addView(a, ui.lp(ui.dp(56), -2));
                                    StringBuilder hb = new StringBuilder();
                                    for (int i = off; i < end; i++) {
                                        if (i > off) {
                                            hb.append(' ');
                                        }
                                        hb.append(Character.forDigit((data[i] >> 4) & 0xF, 16));
                                        hb.append(Character.forDigit(data[i] & 0xF, 16));
                                    }
                                    while (hb.length() < ROW_BYTES * 3 - 1) {
                                        hb.append(' ');
                                    }
                                    TextView hv = ui.text(hb.toString(), 7f, UiTheme.textPrimary(),
                                            true);
                                    hv.setTypeface(Typeface.MONOSPACE);
                                    hv.setSingleLine(true);
                                    row.addView(hv, ui.lp(ui.dp(200), -2));
                                    StringBuilder ab = new StringBuilder("|");
                                    for (int i = off; i < end; i++) {
                                        int cc = data[i] & 0xFF;
                                        ab.append(cc >= 32 && cc < 127 ? (char) cc : '.');
                                    }
                                    ab.append('|');
                                    TextView av = ui.text(ab.toString(), 7f,
                                            UiTheme.textSecondary(), false);
                                    av.setTypeface(Typeface.MONOSPACE);
                                    av.setSingleLine(true);
                                    row.addView(av, ui.lp(ui.dp(44), -2));
                                    row.setOnClickListener(new View.OnClickListener() {
                                        public void onClick(View v) {
                                            cur[0] = rowAddr;
                                            showEditor.run();
                                        }
                                    });
                                    hexRows.addView(row, rp);
                                }
                                ui.setStatus(status, "DUMPED " + data.length + " BYTES  @  "
                                        + addrHex(addr), UiTheme.positive());
                            }
                        });
                    }
                });
            }
        };

        refresh.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                dumpAtRef[0].run();
            }
        });
        jump.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String s = jumpInput.getText().toString().trim();
                long a;
                try {
                    a = parseHex(s);
                } catch (Throwable t) {
                    ui.setStatus(status, "BAD ADDRESS", UiTheme.warning());
                    return;
                }
                cur[0] = a;
                dumpAtRef[0].run();
            }
        });

        root.addView(body);
        root.addView(editorOverlay);
        pool.run(loadRegionsRef[0]);
        return root;
    }

    /* --------------------------------------------------------------- ui kit */

    /**
     * Small private helpers mirroring the service's visual language (dp, text,
     * chip, card, pressable). Kept private to this panel; nothing is copied from
     * FloatingMenuService except the style.
     */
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
            e.setHintTextColor(UiTheme.textFaint());
            e.setTextColor(UiTheme.textPrimary());
            e.setTextSize(size);
            e.setSingleLine(true);
            e.setFocusable(true);
            e.setFocusableInTouchMode(true);
            e.setClickable(true);
            e.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                    | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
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
                            InputMethodManager imm = (InputMethodManager)
                                    c.getSystemService(Context.INPUT_METHOD_SERVICE);
                            if (imm != null) imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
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
            t.setBackground(new RippleDrawable(ColorStateList.valueOf(UiTheme.rippleSoft()), s, null));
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

        LinearLayout cardHead(String title, String subtitle, String actionLabel,
                              final Runnable onAction) {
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
            if (actionLabel != null) {
                TextView chip = chip(actionLabel, true);
                chip.setTextSize(8.5f);
                if (onAction != null) {
                    chip.setOnClickListener(new View.OnClickListener() {
                        public void onClick(View v) {
                            onAction.run();
                        }
                    });
                }
                top.addView(chip, lp(-2, dp(30), dp(6), 0, 0, 0));
            }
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
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h, weight);
            return p;
        }

        LinearLayout.LayoutParams lp(int w, int h, int lm, int tm, int rm, int bm) {
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
            p.setMargins(lm, tm, rm, bm);
            return p;
        }
    }

    /* --------------------------------------------------------------- helpers */

    private static String addrHex(long a) {
        return "0x" + Long.toHexString(a).toUpperCase(Locale.US);
    }

    private static long parseHex(String s) {
        String t = s.trim();
        if (t.startsWith("0x") || t.startsWith("0X")) {
            t = t.substring(2);
        }
        return Long.parseLong(t, 16);
    }

    private static long parseStart(String range) {
        int dash = range.indexOf('-');
        String part = dash < 0 ? range : range.substring(0, dash);
        return parseHex(part);
    }

    /**
     * Splits the bridge's maps output into [range, perms, path, flags] records.
     * Tolerates either pre-formatted lines or flattened fields.
     */
    private static List<String[]> parseMaps(String[] maps) {
        List<String[]> out = new ArrayList<String[]>();
        String[] cur = null;
        for (int i = 0; i < maps.length; i++) {
            String raw = maps[i];
            if (raw == null) {
                continue;
            }
            String f = raw.trim();
            if (f.isEmpty()) {
                continue;
            }
            // Packed row: "range\tperms\tpath\tclass".
            if (f.indexOf('\t') >= 0) {
                String[] parts = f.split("\t", 4);
                out.add(new String[]{parts[0],
                        parts.length > 1 ? parts[1] : "",
                        parts.length > 2 ? parts[2] : "",
                        parts.length > 3 ? parts[3] : ""});
                continue;
            }
            boolean range = f.contains("0x") && f.contains("-");
            if (range) {
                if (cur != null) {
                    out.add(cur);
                }
                cur = new String[]{f, "", "", ""};
            } else if (cur != null) {
                if (cur[1].isEmpty()) {
                    cur[1] = f;
                } else if (cur[2].isEmpty()) {
                    cur[2] = f;
                } else if (cur[3].isEmpty()) {
                    cur[3] = f;
                }
            }
        }
        if (cur != null) {
            out.add(cur);
        }
        return out;
    }
}
