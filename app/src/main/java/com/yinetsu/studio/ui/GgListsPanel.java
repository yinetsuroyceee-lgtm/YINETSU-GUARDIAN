package com.yinetsu.studio.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.yinetsu.studio.UiTheme;
import com.yinetsu.studio.agent.AgentBridge;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * SAVED LISTS tab body for Yinetsu Guardian.
 *
 * The user pins interesting addresses here, edits them later, freezes them or
 * jumps to them in the memory editor. The list is stored on disk as JSON, so
 * it survives the overlay being closed.
 *
 * A captured struct is a group: the base address and the members around it.
 * Every member carries a check box, its value is read live from the target
 * and the whole group can be selected, edited or frozen with one tap.
 *
 * 5.7.0 turns the tab into the full GameGuardian list:
 *
 * <ul>
 *   <li>named lists (tabs) with their own entries;</li>
 *   <li>search, sort and filter over the entries;</li>
 *   <li>a confirmation and an undo for every delete;</li>
 *   <li>rename, retype, move and hex view per entry;</li>
 *   <li>export and import of the list;</li>
 *   <li>watch (a changed value is highlighted) and a freeze interval;</li>
 *   <li>a pointer scan and a struct template per group;</li>
 *   <li>manual grouping and a bulk edit with one value per member.</li>
 * </ul>
 */
public final class GgListsPanel {

    /** How often the live values are re-read while the tab is open. */
    private static final long POLL_MS = 1500L;
    /** The biggest window that is read with one block call. */
    private static final int CLUSTER_SPAN = 4096;
    /** The most windows that are read in one refresh. */
    private static final int MAX_CLUSTERS = 64;
    /** How long the undo bar stays on screen. */
    private static final long UNDO_MS = 9000L;

    /** The sort orders of the list. */
    private static final int SORT_ADDRESS_ASC = 0;
    private static final int SORT_ADDRESS_DESC = 1;
    private static final int SORT_NAME = 2;
    private static final int SORT_TYPE = 3;
    private static final int SORT_GROUP = 4;
    /** The filters of the list. */
    private static final int FILTER_ALL = 0;
    private static final int FILTER_FROZEN = 1;
    private static final int FILTER_WATCH = 2;

    /** The freeze intervals a group can use. */
    private static final int[] INTERVALS = {8, 16, 50, 100, 500};
    /** The names of the freeze intervals. */
    private static final String[] INTERVAL_NAMES = {"8 MS", "16 MS", "50 MS", "100 MS", "500 MS"};

    /**
     * The actions of one captured group.
     *
     * The panel lives in its own tab, so the MEMORY tab is the one that owns
     * the scan selection: the panel asks the service to select the members.
     * The value dialog is owned by the service too, because only the service
     * can host an overlay window.
     */
    public interface GroupListener {
        /** The user wants every member of the group in the MEMORY result. */
        boolean onSelectMembers(List<GgSavedLists.Entry> members);

        /** Opens the value dialog of one member. */
        void onEditValue(GgSavedLists.Entry entry, ValueSink sink);

        /** Opens the value dialog of many members (one value for all). */
        void onEditValues(List<GgSavedLists.Entry> entries, ValueSink sink);

        /** Receives the value that the user typed in the dialog. */
        interface ValueSink {
            void onValue(String value);
        }
    }

    /** The service hook that pushes a message into the scanner line. */
    public interface StatusSink {
        void onStatus(String message, int color);
    }

    private final Context context;
    private final AgentBridge bridge;
    private final String targetPackage;
    private final GroupListener listener;
    private final StatusSink statusSink;
    private final Ui ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Handler poller = new Handler(Looper.getMainLooper());
    private final WorkerPool bg = new WorkerPool();
    /** The checked members, keyed by address+type. */
    private final Set<String> selected = new LinkedHashSet<String>();
    /** The live value label of every row. */
    private final Map<String, TextView> valueViews = new LinkedHashMap<String, TextView>();
    /** The check box of every row. */
    private final Map<String, Tick> tickViews = new LinkedHashMap<String, Tick>();
    /** The freeze chip of every row. */
    private final Map<String, TextView> freezeViews = new LinkedHashMap<String, TextView>();
    /** The selection counter of every group header. */
    private final Map<String, TextView> groupCountViews = new LinkedHashMap<String, TextView>();
    /** The freeze chip of every group header. */
    private final Map<String, TextView> groupFreezeViews = new LinkedHashMap<String, TextView>();
    /** The value of every row before the last refresh (the comparison base). */
    private final Map<String, String> previousValues = new LinkedHashMap<String, String>();
    /** The entries of the last delete, so the undo can put them back. */
    private List<GgSavedLists.Entry> undoEntries;
    /** The group of the last delete (empty when loose entries were deleted). */
    private String undoGroup = "";
    /** The list of the last delete. */
    private String undoList = "";
    /** The group record of the last delete, so the undo puts it back. */
    private GgSavedLists.Group undoGroupRecord;
    /** The group records of a cleared list, so the undo puts them back. */
    private List<GgSavedLists.Group> undoGroups;
    private final FrameLayout root;
    private final LinearLayout listBox;
    private final LinearLayout tabsBox;
    private final LinearLayout undoBar;
    private final TextView status;
    private final EditText searchField;
    private String listId = GgSavedLists.DEFAULT_LIST_ID;
    private String query = "";
    private int sortMode = SORT_ADDRESS_ASC;
    private int filterMode = FILTER_ALL;
    private boolean live = true;
    private boolean alive = true;

    /** A toolbar row with consistent alignment and no child clipping. */
    private static LinearLayout toolRow(Context context) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);
        row.setClipChildren(false);
        row.setClipToPadding(false);
        return row;
    }

    /** Builds the panel and returns its root view. */
    public static View build(Context context, AgentBridge bridge, String targetPackage,
                             StatusSink statusSink, GroupListener listener) {
        return new GgListsPanel(context, bridge, targetPackage, statusSink, listener).root;
    }

    private GgListsPanel(Context context, AgentBridge bridge, String targetPackage,
                         StatusSink statusSink, GroupListener listener) {
        this.context = context;
        this.bridge = bridge;
        this.targetPackage = targetPackage;
        this.listener = listener;
        this.statusSink = statusSink;
        this.ui = new Ui(context, context.getResources().getDisplayMetrics().density);

        root = new FrameLayout(context);
        root.setClipChildren(false);
        root.setClipToPadding(false);
        root.setFocusable(false);
        root.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        // The worker thread must not outlive the panel.
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) {
                poller.postDelayed(poll, POLL_MS);
            }

            public void onViewDetachedFromWindow(View v) {
                poller.removeCallbacks(poll);
                bg.shutdown();
            }
        });

        final LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setClipChildren(false);
        body.setClipToPadding(false);
        body.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(14));

        status = ui.text("READY  •  SAVED LISTS", 9.5f, UiTheme.textMuted(), true);
        status.setGravity(Gravity.CENTER);
        body.addView(status, ui.lp(-1, -2, 0, 4, 0, 0));

        // ---------------- LISTS card (the tabs) ----------------
        final LinearLayout tabsCard = ui.cardBox();
        tabsCard.addView(ui.cardHead("LISTS",
                "Switch list  •  + creates a new list", null, null));
        tabsBox = new LinearLayout(context);
        tabsBox.setOrientation(LinearLayout.HORIZONTAL);
        final HorizontalScrollView tabsScroll = new HorizontalScrollView(context);
        tabsScroll.setHorizontalScrollBarEnabled(false);
        tabsScroll.addView(tabsBox, new HorizontalScrollView.LayoutParams(-2, -2));
        tabsCard.addView(tabsScroll);
        body.addView(tabsCard, ui.lp(-1, -2, 0, 8, 0, 0));

        // ---------------- TOOLBAR card ----------------
        final LinearLayout toolsCard = ui.cardBox();
        toolsCard.addView(ui.cardHead("TOOLS",
                "Search and organize saved values", "REFRESH", new Runnable() {
                    public void run() {
                        refresh(true);
                    }
                }));

        searchField = ui.edit("Search name, address or value", 14f);
        searchField.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent event) {
                return true;
            }
        });
        searchField.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            public void afterTextChanged(android.text.Editable s) {
                query = s.toString().trim().toLowerCase(Locale.US);
                render();
            }
        });
        toolsCard.addView(searchField, ui.lp(-1, ui.dp(56), 0, ui.dp(4), 0, 0));

        // Primary controls stay visible. Secondary commands are grouped under MORE.
        final TextView sortButton = ui.chip("SORT", false);
        final TextView filterButton = ui.chip("FILTER", false);
        final TextView liveButton = ui.chip("LIVE ON", true);
        final TextView selectAll = ui.chip("SELECT ALL", false);
        final TextView invert = ui.chip("INVERT", false);
        final TextView deleteSelected = ui.chip("DELETE SELECTED", false);
        final TextView freezeSelected = ui.chip("FREEZE SELECTED", false);
        final TextView groupSelected = ui.chip("GROUP SELECTED", false);
        final TextView exportButton = ui.chip("EXPORT", false);
        final TextView importButton = ui.chip("IMPORT", false);
        final TextView clearButton = ui.chip("CLEAR LIST", false);
        final TextView moreActions = ui.chip("MORE", false);

        TextView[] primaryActions = {sortButton, filterButton, liveButton, moreActions};
        for (int i = 0; i < primaryActions.length; i++) {
            primaryActions[i].setTextSize(11f);
            primaryActions[i].setMinHeight(ui.dp(52));
            primaryActions[i].setIncludeFontPadding(false);
            primaryActions[i].setSingleLine(true);
        }
        LinearLayout toolActions = toolRow(context);
        toolActions.addView(sortButton, ui.lp(0, 52, 0, 0, 5, 0));
        toolActions.addView(filterButton, ui.lp(0, 52, 0, 0, 5, 0));
        toolActions.addView(liveButton, ui.lp(0, 52, 0, 0, 5, 0));
        toolActions.addView(moreActions, ui.lp(0, 52, 0, 0, 0, 0));
        toolsCard.addView(toolActions, ui.lp(-1, -2, 0, 9, 0, 0));
        body.addView(toolsCard, ui.lp(-1, -2, 0, 8, 0, 0));

        // ---------------- toolbar actions ----------------
        sortButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final List<String> choices = new ArrayList<String>();
                choices.add("ADDRESS  •  LOW TO HIGH");
                choices.add("ADDRESS  •  HIGH TO LOW");
                choices.add("NAME");
                choices.add("DATA TYPE");
                choices.add("GROUP");
                GgSheet.choice(context, "SORT VALUES", "Choose how entries are ordered", choices,
                        new GgSheet.ChoiceCallback() {
                            public void onChoice(int index) {
                                if (index < 0 || index >= choices.size()) return;
                                sortMode = index;
                                render();
                                setStatus("SORT  •  " + sortName(), UiTheme.textMuted());
                            }
                        });
            }
        });
        filterButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final List<String> choices = new ArrayList<String>();
                choices.add("ALL VALUES");
                choices.add("FROZEN VALUES");
                choices.add("WATCHED VALUES");
                GgSheet.choice(context, "FILTER VALUES", "Show which saved entries?", choices,
                        new GgSheet.ChoiceCallback() {
                            public void onChoice(int index) {
                                if (index < 0 || index >= choices.size()) return;
                                filterMode = index;
                                render();
                                setStatus("FILTER  •  " + filterName(), UiTheme.textMuted());
                            }
                        });
            }
        });
        liveButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                live = !live;
                liveButton.setText(live ? "LIVE ON" : "LIVE OFF");
                liveButton.setTextColor(live ? UiTheme.onAccent() : UiTheme.textSecondary());
                GradientDrawable shape = new GradientDrawable();
                shape.setColor(live ? UiTheme.accentFill(UiTheme.selectedAccent(context))
                        : UiTheme.chipBg());
                shape.setCornerRadius(ui.dp(12));
                shape.setStroke(ui.dp(1), live
                        ? UiTheme.accentInk(UiTheme.selectedAccent(context)) : UiTheme.chipStroke());
                liveButton.setBackground(new RippleDrawable(
                        android.content.res.ColorStateList.valueOf(UiTheme.rippleSoft()),
                        shape, null));
                setStatus(live ? "LIVE VALUES ON" : "LIVE VALUES PAUSED", UiTheme.textMuted());
            }
        });
        selectAll.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                toggleAllVisible();
            }
        });
        invert.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                invertSelection();
            }
        });
        deleteSelected.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final List<GgSavedLists.Entry> targets = selectedEntries();
                if (targets.isEmpty()) {
                    setStatus("NOTHING SELECTED", UiTheme.warning());
                    return;
                }
                deleteEntries(targets, "");
            }
        });
        freezeSelected.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final List<GgSavedLists.Entry> targets = selectedEntries();
                if (targets.isEmpty()) {
                    setStatus("NOTHING SELECTED", UiTheme.warning());
                    return;
                }
                if (allFrozen(targets)) {
                    unfreezeMembers(targets);
                } else {
                    freezeMembers(targets, GgSavedLists.DEFAULT_INTERVAL_MS);
                }
            }
        });
        groupSelected.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                groupSelected();
            }
        });
        exportButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                exportList();
            }
        });
        importButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                importList();
            }
        });
        clearButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                GgSheet.confirm(context, "CLEAR THE LIST",
                        "EVERY VALUE OF THIS LIST LEAVES THE STORE", "CLEAR",
                        new GgSheet.ConfirmCallback() {
                            public void onConfirm() {
                                final List<GgSavedLists.Entry> entries =
                                        GgSavedLists.entriesOfList(context, listId);
                                rememberUndo(entries, "");
                                // Every group of the list goes with it, and the
                                // undo puts the records back.
                                final GgSavedLists.Store store = GgSavedLists.loadStore(context);
                                undoGroups = new ArrayList<GgSavedLists.Group>();
                                for (int i = 0; i < store.groups.size(); i++) {
                                    final GgSavedLists.Group g = store.groups.get(i);
                                    if (g == null) continue;
                                    final String id = g.list == null
                                            ? GgSavedLists.DEFAULT_LIST_ID : g.list;
                                    if (!id.equals(listId)) continue;
                                    final GgSavedLists.Group copy = new GgSavedLists.Group();
                                    copy.label = g.label;
                                    copy.list = g.list;
                                    copy.base = g.base;
                                    copy.packageName = g.packageName;
                                    copy.collapsed = g.collapsed;
                                    copy.intervalMs = g.intervalMs;
                                    for (int k = 0; k < g.template.size(); k++) {
                                        final GgSavedLists.Slot slot = g.template.get(k);
                                        if (slot != null) {
                                            copy.template.add(new GgSavedLists.Slot(
                                                    slot.offset, slot.type));
                                        }
                                    }
                                    undoGroups.add(copy);
                                }
                                GgSavedLists.clearList(context, listId);
                                selected.clear();
                                render();
                                showUndo("CLEARED  •  " + entries.size() + " VALUES");
                            }
                        });
            }
        });

        moreActions.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final List<String> options = new ArrayList<String>();
                options.add("SELECT ALL VISIBLE");
                options.add("INVERT SELECTION");
                options.add("DELETE SELECTED");
                options.add("FREEZE / UNFREEZE SELECTED");
                options.add("GROUP SELECTED");
                options.add("EXPORT CURRENT LIST");
                options.add("IMPORT LIST");
                options.add("CLEAR CURRENT LIST");
                GgSheet.choice(context, "LIST ACTIONS", "Choose what to do with this list", options,
                        new GgSheet.ChoiceCallback() {
                            public void onChoice(int index) {
                                switch (index) {
                                    case 0: selectAll.performClick(); break;
                                    case 1: invert.performClick(); break;
                                    case 2: deleteSelected.performClick(); break;
                                    case 3: freezeSelected.performClick(); break;
                                    case 4: groupSelected.performClick(); break;
                                    case 5: exportButton.performClick(); break;
                                    case 6: importButton.performClick(); break;
                                    case 7: clearButton.performClick(); break;
                                }
                            }
                        });
            }
        });

        // ---------------- PINNED VALUES card ----------------
        final LinearLayout listCard = ui.cardBox();
        listCard.addView(ui.cardHead("VALUES",
                "Tap a value to edit  •  ⋯ for more actions", null, null));
        listBox = new LinearLayout(context);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listCard.addView(listBox);

        // The undo bar lives inside the card: it is the last thing the user
        // looks at, so a delete can be taken back without a menu.
        undoBar = new LinearLayout(context);
        undoBar.setOrientation(LinearLayout.HORIZONTAL);
        undoBar.setGravity(Gravity.CENTER_VERTICAL);
        undoBar.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
        GradientDrawable undoBackground = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{UiTheme.metricTop(), UiTheme.metricBottom()});
        undoBackground.setCornerRadius(ui.dp(12));
        undoBackground.setStroke(ui.dp(1), UiTheme.accentInk(UiTheme.selectedAccent(context)));
        undoBar.setBackground(undoBackground);
        undoBar.setVisibility(View.GONE);
        listCard.addView(undoBar, ui.lp(-1, -2, 0, 6, 0, 0));

        body.addView(listCard, ui.lp(-1, -2, 0, 8, 0, 0));

        // ---------------- ADD MANUALLY card ----------------
        final LinearLayout addCard = ui.cardBox();
        // Give the manual-entry fields more horizontal room than the list card.
        addCard.setPadding(ui.dp(10), ui.dp(14), ui.dp(10), ui.dp(16));
        addCard.addView(ui.cardHead("ADD MANUALLY",
                "Enter the address and value, then choose a data type.", null, null));

        final EditText addressField = ui.edit("e.g. 0x7F1234 or 123456", 14f);
        final EditText valueField = ui.edit("e.g. 100 or 0x64", 14f);
        final String[] selectedType = new String[]{"dword"};
        final TextView typeField = ui.selectField("DWORD   ▼");

        addCard.addView(ui.fieldLabel("ADDRESS  •  HEX OR DECIMAL"), ui.lp(-1, ui.dp(20), 0, ui.dp(10), 0, 0));
        addCard.addView(addressField, ui.lp(-1, ui.dp(56), 0, ui.dp(3), 0, 0));
        addCard.addView(ui.fieldLabel("VALUE  •  DECIMAL OR HEX"), ui.lp(-1, ui.dp(20), 0, ui.dp(10), 0, 0));
        addCard.addView(valueField, ui.lp(-1, ui.dp(56), 0, ui.dp(3), 0, 0));
        addCard.addView(ui.fieldLabel("DATA TYPE"), ui.lp(-1, ui.dp(20), 0, ui.dp(10), 0, 0));
        addCard.addView(typeField, ui.lp(-1, ui.dp(56), 0, ui.dp(3), 0, 0));
        typeField.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final List<String> types = new ArrayList<String>();
                types.add("BYTE");
                types.add("WORD");
                types.add("DWORD");
                types.add("FLOAT");
                types.add("QWORD");
                types.add("DOUBLE");
                GgSheet.choice(context, "DATA TYPE", "Choose how this value is stored", types,
                        new GgSheet.ChoiceCallback() {
                            public void onChoice(int index) {
                                if (index < 0 || index >= types.size()) return;
                                selectedType[0] = types.get(index).toLowerCase(Locale.US);
                                typeField.setText(types.get(index) + "   ▼");
                            }
                        });
            }
        });

        final TextView addButton = ui.chip("ADD VALUE", true);
        addButton.setTextSize(14f);
        addButton.setMinHeight(ui.dp(64));
        addButton.setIncludeFontPadding(false);
        addCard.addView(addButton, ui.lp(-1, ui.dp(64), 0, ui.dp(14), 0, 0));
        body.addView(addCard, ui.lp(-1, -2, 0, 0, 0, 0));

        addButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final String address = addressField.getText().toString().trim();
                final String value = valueField.getText().toString().trim();
                final String type = selectedType[0];
                // The address is hex or decimal: "0x7F1234", "7F1234" and
                // "123456" all work.
                final long parsed = parseAddress(address);
                if (parsed == 0L) {
                    ui.setStatus(status, "BAD ADDRESS", UiTheme.warning());
                    return;
                }
                final GgSavedLists.Entry entry = new GgSavedLists.Entry();
                entry.label = "0x" + Long.toHexString(parsed);
                entry.address = parsed;
                entry.value = value.length() == 0 ? "0" : value;
                entry.type = type;
                entry.frozen = false;
                entry.list = listId;
                GgSavedLists.add(context, entry);
                addressField.setText("");
                valueField.setText("");
                ui.setStatus(status, "PINNED " + entry.label, UiTheme.positive());
                render();
            }
        });

        root.addView(body, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        listId = GgSavedLists.activeList(context);
        render();
        // The values of a capture are a snapshot: read the live ones at once.
        refresh(false);
    }

    /** The live refresh: the panel only reads the target while it is open. */
    private final Runnable poll = new Runnable() {
        public void run() {
            if (!alive) return;
            if (root.isShown() && live) refresh(false);
            poller.postDelayed(this, POLL_MS);
        }
    };

    /* ------------------------------------------------------------------ tabs */

    /** Builds the row of list tabs. */
    private void renderTabs() {
        tabsBox.removeAllViews();
        final GgSavedLists.Store store = GgSavedLists.loadStore(context);
        final List<GgSavedLists.ListDef> lists = store.lists;
        // The count of every list comes from the one store read: a file read
        // per tab would hammer the disk on every render.
        final Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        for (int i = 0; i < store.entries.size(); i++) {
            final GgSavedLists.Entry entry = store.entries.get(i);
            if (entry == null) continue;
            final String id = entry.list == null ? GgSavedLists.DEFAULT_LIST_ID : entry.list;
            final Integer count = counts.get(id);
            counts.put(id, count == null ? 1 : count + 1);
        }
        for (int i = 0; i < lists.size(); i++) {
            final GgSavedLists.ListDef def = lists.get(i);
            if (def == null || def.id == null) continue;
            final boolean active = def.id.equals(listId);
            final Integer counted = counts.get(def.id);
            final int count = counted == null ? 0 : counted;
            final String rawName = def.name == null ? "" : def.name.trim();
            final String safeName = rawName.length() == 0 ? "LIST " + (i + 1)
                    : rawName.toUpperCase(Locale.US);

            if (active) {
                // The active list is now an icon-only yellow switcher. Its label
                // stays available to accessibility and to the long-press menu.
                final ListActionIconView activeButton = new ListActionIconView(
                        context, ListActionIconView.ACTIVE_LIST);
                activeButton.setContentDescription(
                        "Switch saved list. Active list: " + safeName + ", " + count + " values");
                activeButton.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        showListSwitcher(lists, counts);
                    }
                });
                activeButton.setOnLongClickListener(new View.OnLongClickListener() {
                    public boolean onLongClick(View v) {
                        listMenu(def);
                        return true;
                    }
                });
                tabsBox.addView(activeButton, ui.lp(58, 58, 0, 0, 8, 0));
                continue;
            }

            final String tabLabel = safeName + "  ·  " + count;
            final TextView tab = ui.chip(tabLabel, false);
            // Re-apply the label styling after the chip background is built.
            // This avoids blank-looking pills on some Android font/theme combinations.
            tab.setText(tabLabel);
            tab.setTextSize(13f);
            tab.setTextColor(UiTheme.textPrimary());
            tab.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            tab.setGravity(Gravity.CENTER);
            tab.setIncludeFontPadding(false);
            tab.setSingleLine(true);
            tab.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tab.setAlpha(1f);
            tab.setVisibility(View.VISIBLE);
            tab.setMinHeight(ui.dp(58));
            tab.setMinWidth(ui.dp(104));
            tab.setMaxWidth(ui.dp(210));
            tab.setPadding(ui.dp(12), ui.dp(15), ui.dp(12), ui.dp(15));
            ui.applyCompactButtonShape(tab, false);
            tab.setContentDescription("Switch to " + safeName + ", " + count + " values");
            tab.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    listId = def.id;
                    GgSavedLists.setActiveList(context, listId);
                    selected.clear();
                    render();
                }
            });
            tab.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    listMenu(def);
                    return true;
                }
            });
            tabsBox.addView(tab, ui.lp(-2, 58, 0, 0, 8, 0));
        }
        final ListActionIconView add = new ListActionIconView(
                context, ListActionIconView.NEW_LIST);
        add.setContentDescription("Create a new list");
        add.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                GgSheet.input(context, "NEW LIST", "THE LIST GETS ITS OWN ENTRIES", null,
                        "list name", new GgSheet.TextCallback() {
                            public void onText(String text) {
                                if (text.length() == 0) return;
                                final String id = GgSavedLists.createList(context, text);
                                if (id.length() == 0) return;
                                listId = id;
                                GgSavedLists.setActiveList(context, listId);
                                selected.clear();
                                render();
                                setStatus("LIST CREATED  •  " + text.toUpperCase(Locale.US),
                                        UiTheme.positive());
                            }
                        });
            }
        });
        tabsBox.addView(add, ui.lp(58, 58, 0, 0, 0, 0));
    }

    /** Opens the saved-list switcher from the icon-only active-list control. */
    private void showListSwitcher(final List<GgSavedLists.ListDef> lists,
                                  final Map<String, Integer> counts) {
        final List<String> options = new ArrayList<String>();
        final List<GgSavedLists.ListDef> choices = new ArrayList<GgSavedLists.ListDef>();
        for (int i = 0; i < lists.size(); i++) {
            final GgSavedLists.ListDef def = lists.get(i);
            if (def == null || def.id == null) continue;
            final Integer counted = counts.get(def.id);
            final int count = counted == null ? 0 : counted;
            final String rawName = def.name == null ? "" : def.name.trim();
            final String safeName = rawName.length() == 0 ? "LIST " + (i + 1)
                    : rawName.toUpperCase(Locale.US);
            options.add(safeName + "  ·  " + count
                    + (def.id.equals(listId) ? "  ✓" : ""));
            choices.add(def);
        }
        if (options.isEmpty()) return;
        GgSheet.choice(context, "SAVED LISTS", "CHOOSE THE ACTIVE LIST", options,
                new GgSheet.ChoiceCallback() {
                    public void onChoice(int index) {
                        if (index < 0 || index >= choices.size()) return;
                        listId = choices.get(index).id;
                        GgSavedLists.setActiveList(context, listId);
                        selected.clear();
                        render();
                    }
                });
    }

    /** The menu of one list tab (long press). */
    private void listMenu(final GgSavedLists.ListDef def) {
        final String rawName = def.name == null ? "" : def.name.trim();
        final String safeName = rawName.length() == 0 ? "LIST"
                : rawName.toUpperCase(Locale.US);
        final List<String> options = new ArrayList<String>();
        options.add("RENAME LIST");
        options.add("DELETE LIST  •  KEEP THE ENTRIES");
        options.add("DELETE LIST  •  WITH THE ENTRIES");
        GgSheet.choice(context, safeName, "LIST ACTIONS", options,
                new GgSheet.ChoiceCallback() {
                    public void onChoice(int index) {
                        if (index == 0) {
                            GgSheet.input(context, "RENAME LIST", "THE NEW NAME OF THE TAB",
                                    rawName, "list name", new GgSheet.TextCallback() {
                                        public void onText(String text) {
                                            if (text.length() == 0) return;
                                            GgSavedLists.renameList(context, def.id, text);
                                            render();
                                        }
                                    });
                            return;
                        }
                        final boolean keep = index == 1;
                        GgSheet.confirm(context, "DELETE LIST",
                                safeName + "  •  "
                                        + (keep ? "THE ENTRIES MOVE TO THE DEFAULT LIST"
                                        : "THE ENTRIES GO WITH THE LIST"),
                                "DELETE", new GgSheet.ConfirmCallback() {
                                    public void onConfirm() {
                                        GgSavedLists.deleteList(context, def.id, keep);
                                        listId = GgSavedLists.activeList(context);
                                        selected.clear();
                                        render();
                                        setStatus("LIST DELETED", UiTheme.textMuted());
                                    }
                                });
                    }
                });
    }

    /* ----------------------------------------------------------------- render */

    /** Rebuilds the whole list from the store. */
    private void render() {
        renderTabs();
        // The store is read ONCE per render: the groups, the members and the
        // counters all come from that one read.
        final GgSavedLists.Store store = GgSavedLists.loadStore(context);
        final List<GgSavedLists.Entry> entries = new ArrayList<GgSavedLists.Entry>();
        final Map<String, List<GgSavedLists.Entry>> membersByGroup =
                new LinkedHashMap<String, List<GgSavedLists.Entry>>();
        for (int i = 0; i < store.entries.size(); i++) {
            final GgSavedLists.Entry entry = store.entries.get(i);
            if (entry == null) continue;
            final String id = entry.list == null ? GgSavedLists.DEFAULT_LIST_ID : entry.list;
            if (!id.equals(listId)) continue;
            entries.add(entry);
            final String label = entry.group == null ? "" : entry.group;
            if (label.length() == 0) continue;
            List<GgSavedLists.Entry> members = membersByGroup.get(label);
            if (members == null) {
                members = new ArrayList<GgSavedLists.Entry>();
                membersByGroup.put(label, members);
            }
            members.add(entry);
        }
        final List<GgSavedLists.Group> storeGroups = new ArrayList<GgSavedLists.Group>();
        for (int i = 0; i < store.groups.size(); i++) {
            final GgSavedLists.Group group = store.groups.get(i);
            if (group == null) continue;
            final String id = group.list == null ? GgSavedLists.DEFAULT_LIST_ID : group.list;
            if (!id.equals(listId)) continue;
            storeGroups.add(group);
        }
        listBox.removeAllViews();
        valueViews.clear();
        tickViews.clear();
        freezeViews.clear();
        groupCountViews.clear();
        groupFreezeViews.clear();

        if (entries.isEmpty()) {
            LinearLayout empty = new LinearLayout(context);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16));
            GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{UiTheme.metricTop(), UiTheme.metricBottom()});
            background.setCornerRadius(ui.dp(14));
            background.setStroke(ui.dp(1), UiTheme.hairline());
            empty.setBackground(background);
            empty.addView(ui.text("NO SAVED VALUES", 12, UiTheme.textPrimary(), true));
            empty.addView(ui.text("Open MEMORY, scan for a value, then save it here.",
                    10f, UiTheme.textMuted(), false));
            listBox.addView(empty, ui.lp(-1, -2, 0, 0, 0, 0));
            return;
        }

        // The groups of the list, in the order they were captured, and the
        // loose entries at the end.
        final List<GgSavedLists.Group> groups = storeGroups;
        final List<GgSavedLists.Entry> loose = new ArrayList<GgSavedLists.Entry>();
        final Map<String, List<GgSavedLists.Entry>> byGroup = membersByGroup;
        for (int i = 0; i < entries.size(); i++) {
            final GgSavedLists.Entry entry = entries.get(i);
            if (entry == null) continue;
            final String label = entry.group == null ? "" : entry.group;
            if (label.length() == 0) loose.add(entry);
        }

        for (int i = 0; i < groups.size(); i++) {
            final GgSavedLists.Group group = groups.get(i);
            if (group == null) continue;
            final List<GgSavedLists.Entry> members = byGroup.get(group.label);
            if (members == null || members.isEmpty()) continue;
            final List<GgSavedLists.Entry> visible = filter(members);
            if (visible.isEmpty()) continue;
            listBox.addView(groupHeader(group, visible), ui.lp(-1, -2, 0, 0, 0, 6));
            if (group.collapsed) continue;
            for (int k = 0; k < visible.size(); k++) {
                listBox.addView(row(visible.get(k)), ui.lp(-1, -2, 0, 0, 0, 5));
            }
        }

        // A group that is not in the group table (a file that was edited by
        // hand) still has to show its members.
        final List<String> known = new ArrayList<String>();
        for (int i = 0; i < groups.size(); i++) {
            if (groups.get(i) != null) known.add(groups.get(i).label);
        }
        for (Map.Entry<String, List<GgSavedLists.Entry>> pair : byGroup.entrySet()) {
            if (known.contains(pair.getKey())) continue;
            final List<GgSavedLists.Entry> visible = filter(pair.getValue());
            if (visible.isEmpty()) continue;
            final GgSavedLists.Group orphan = new GgSavedLists.Group();
            orphan.label = pair.getKey();
            orphan.list = listId;
            // The base and the package of the group are still on the members.
            for (int i = 0; i < pair.getValue().size(); i++) {
                final GgSavedLists.Entry member = pair.getValue().get(i);
                if (member == null) continue;
                orphan.base = member.base;
                orphan.packageName = member.packageName;
                break;
            }
            listBox.addView(groupHeader(orphan, visible), ui.lp(-1, -2, 0, 0, 0, 6));
            for (int k = 0; k < visible.size(); k++) {
                listBox.addView(row(visible.get(k)), ui.lp(-1, -2, 0, 0, 0, 5));
            }
        }

        if (!loose.isEmpty()) {
            final List<GgSavedLists.Entry> visible = filter(loose);
            if (!visible.isEmpty()) {
                listBox.addView(looseHeader(visible), ui.lp(-1, -2, 0, 0, 0, 6));
                for (int k = 0; k < visible.size(); k++) {
                    listBox.addView(row(visible.get(k)), ui.lp(-1, -2, 0, 0, 0, 5));
                }
            }
        }
    }

    /** The header of the loose (not captured) values. */
    private View looseHeader(final List<GgSavedLists.Entry> members) {
        final LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{UiTheme.metricTop(), UiTheme.metricBottom()});
        background.setCornerRadius(ui.dp(12));
        background.setStroke(ui.dp(1), UiTheme.hairline());
        card.setBackground(background);

        LinearLayout head = new LinearLayout(context);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(ui.text("PINNED VALUES", 10, UiTheme.textPrimary(), true),
                new LinearLayout.LayoutParams(0, -2, 1));
        final TextView count = ui.text(members.size() + " VALUES", 9.5f, UiTheme.textMuted(), true);
        head.addView(count, new LinearLayout.LayoutParams(-2, -2));
        card.addView(head, ui.lp(-1, -2, 0, 0, 0, 0));

        final TextView selection = ui.text("0 / " + members.size() + " SELECTED",
                9.5f, UiTheme.textMuted(), true);
        card.addView(selection, ui.lp(-1, -2, 0, 2, 0, 0));
        groupCountViews.put("", selection);

        final TextView actions = ui.chip("VALUE ACTIONS", false);
        actions.setTextSize(11f);
        actions.setMinHeight(ui.dp(50));
        card.addView(actions, ui.lp(-1, 50, 0, 8, 0, 0));
        actions.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final List<String> options = new ArrayList<String>();
                options.add("SELECT ALL VALUES");
                options.add("EDIT SELECTED VALUES");
                options.add("USE VALUES IN SCAN");
                GgSheet.choice(context, "PINNED VALUES", members.size() + " SAVED VALUES", options,
                        new GgSheet.ChoiceCallback() {
                            public void onChoice(int index) {
                                if (index == 0) {
                                    toggleAll(members);
                                } else if (index == 1) {
                                    final List<GgSavedLists.Entry> targets = targetsOf(members);
                                    if (targets.isEmpty()) setStatus("SELECT VALUES FIRST", UiTheme.warning());
                                    else editValues(targets);
                                } else if (index == 2) {
                                    useInScan(members);
                                }
                            }
                        });
            }
        });
        return card;
    }

    /**
     * The header of one captured group.
     *
     * The actions are the whole workflow of a group: check its members, edit
     * them at once, freeze the whole struct at its current values or throw
     * the group away.
     */
    private View groupHeader(final GgSavedLists.Group group, final List<GgSavedLists.Entry> members) {
        final LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{UiTheme.metricTop(), UiTheme.metricBottom()});
        background.setCornerRadius(ui.dp(12));
        background.setStroke(ui.dp(1), UiTheme.accentInk(UiTheme.selectedAccent(context)));
        card.setBackground(background);

        LinearLayout head = new LinearLayout(context);
        head.setGravity(Gravity.CENTER_VERTICAL);
        final TextView title = ui.text(group.label, 12f, UiTheme.textPrimary(), true);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        final TextView count = ui.text(members.size() + " VALUES", 7.5f, UiTheme.textFaint(), true);
        head.addView(count, new LinearLayout.LayoutParams(-2, -2));
        final ListActionIconView fold = new ListActionIconView(context,
                group.collapsed ? ListActionIconView.EXPAND : ListActionIconView.COLLAPSE);
        fold.setContentDescription(group.collapsed ? "Expand group" : "Collapse group");
        head.addView(fold, ui.lp(58, 58, 8, 0, 0, 0));
        card.addView(head, ui.lp(-1, -2, 0, 0, 0, 0));

        String info = "BASE  0x" + Long.toHexString(group.base);
        if (group.packageName != null && group.packageName.length() > 0) {
            info += "  •  " + group.packageName;
        }
        if (group.intervalMs > 0 && group.intervalMs != GgSavedLists.DEFAULT_INTERVAL_MS) {
            info += "  •  " + group.intervalMs + " MS";
        }
        card.addView(ui.text(info, 9f, UiTheme.textMuted(), false), ui.lp(-1, -2, 0, 3, 0, 0));

        final TextView selection = ui.text("0 / " + members.size() + " SELECTED",
                7.5f, UiTheme.textFaint(), true);
        card.addView(selection, ui.lp(-1, -2, 0, 2, 0, 0));
        groupCountViews.put(group.label, selection);

        // Keep the group card calm: one yellow icon opens the full group menu.
        final ListActionIconView groupActions = new ListActionIconView(
                context, ListActionIconView.GROUP_ACTIONS);
        groupActions.setContentDescription("Open actions for this saved group");
        final LinearLayout.LayoutParams groupActionParams = ui.lp(58, 58, 0, 8, 0, 0);
        groupActionParams.gravity = Gravity.END;
        card.addView(groupActions, groupActionParams);

        groupActions.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final List<String> options = new ArrayList<String>();
                options.add("SELECT ALL MEMBERS");
                options.add("EDIT SELECTED MEMBERS");
                options.add("USE MEMBERS IN SCAN");
                final List<GgSavedLists.Entry> chosenMembers = targetsOf(members);
                options.add(chosenMembers.isEmpty() ? "FREEZE SELECTED MEMBERS"
                        : (allFrozen(chosenMembers) ? "UNFREEZE SELECTED MEMBERS" : "FREEZE SELECTED MEMBERS"));
                options.add("MORE GROUP OPTIONS");
                GgSheet.choice(context, group.label.toUpperCase(Locale.US),
                        members.size() + " SAVED VALUES", options,
                        new GgSheet.ChoiceCallback() {
                            public void onChoice(int index) {
                                switch (index) {
                                    case 0:
                                        toggleAll(members);
                                        break;
                                    case 1: {
                                        final List<GgSavedLists.Entry> targets = targetsOf(members);
                                        if (targets.isEmpty()) setStatus("SELECT MEMBERS FIRST", UiTheme.warning());
                                        else editValues(targets);
                                        break;
                                    }
                                    case 2:
                                        useInScan(members);
                                        break;
                                    case 3: {
                                        final List<GgSavedLists.Entry> targets = targetsOf(members);
                                        if (targets.isEmpty()) {
                                            setStatus("SELECT MEMBERS FIRST", UiTheme.warning());
                                        } else if (allFrozen(targets)) {
                                            unfreezeMembers(targets);
                                        } else {
                                            freezeMembers(targets, intervalOf(group));
                                        }
                                        break;
                                    }
                                    case 4:
                                        groupMenu(group, members);
                                        break;
                                }
                            }
                        });
            }
        });

        fold.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                GgSavedLists.setCollapsed(context, listId, group.label, !group.collapsed);
                render();
            }
        });
        return card;
    }

    /** The menu of one group: everything that is not a daily action. */
    private void groupMenu(final GgSavedLists.Group group, final List<GgSavedLists.Entry> members) {
        final List<String> options = new ArrayList<String>();
        options.add("RENAME GROUP");
        options.add("FREEZE INTERVAL");
        options.add("POINTER SCAN  •  BASE");
        options.add("STRUCT TEMPLATE  •  SEARCH");
        options.add("STRUCT TEMPLATE  •  APPLY AT BASE");
        options.add("WATCH ALL  /  UNWATCH ALL");
        options.add("HEX VIEW  /  DECIMAL VIEW");
        options.add("COPY ADDRESSES");
        options.add("DELETE GROUP");
        GgSheet.choice(context, group.label.toUpperCase(Locale.US),
                members.size() + " MEMBERS  •  BASE 0x" + Long.toHexString(group.base),
                options, new GgSheet.ChoiceCallback() {
                    public void onChoice(int index) {
                        switch (index) {
                            case 0:
                                GgSheet.input(context, "RENAME GROUP", "THE NEW NAME OF THE STRUCT",
                                        group.label, "group name", new GgSheet.TextCallback() {
                                            public void onText(String text) {
                                                if (text.length() == 0) return;
                                                GgSavedLists.renameGroup(context, listId,
                                                        group.label, text);
                                                render();
                                            }
                                        });
                                break;
                            case 1:
                                intervalMenu(group);
                                break;
                            case 2:
                                pointerScan(group);
                                break;
                            case 3:
                                templateSearch(group);
                                break;
                            case 4:
                                templateApply(group);
                                break;
                            case 5:
                                watchToggle(members);
                                break;
                            case 6:
                                hexToggle(members);
                                break;
                            case 7:
                                copyAddresses(members);
                                break;
                            default:
                                deleteGroup(group);
                                break;
                        }
                    }
                });
    }

    /** The menu of the freeze interval of a group. */
    private void intervalMenu(final GgSavedLists.Group group) {
        final List<String> options = new ArrayList<String>();
        for (int i = 0; i < INTERVAL_NAMES.length; i++) {
            options.add(INTERVAL_NAMES[i] + (group.intervalMs == INTERVALS[i] ? "  ✓" : ""));
        }
        GgSheet.choice(context, "FREEZE INTERVAL",
                "HOW OFTEN THE GAME IS ALLOWED TO OVERWRITE THE VALUE",
                options, new GgSheet.ChoiceCallback() {
                    public void onChoice(int index) {
                        if (index < 0 || index >= INTERVALS.length) return;
                        GgSavedLists.setInterval(context, listId, group.label, INTERVALS[index]);
                        render();
                        setStatus("INTERVAL  •  " + INTERVAL_NAMES[index], UiTheme.textMuted());
                    }
                });
    }

    /* ------------------------------------------------------------------ rows */

    /** One pinned value or one member of a struct. */
    private View row(final GgSavedLists.Entry entry) {
        final String key = key(entry);
        final LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
        background.setCornerRadius(ui.dp(12));
        background.setStroke(ui.dp(1), UiTheme.hairline());
        row.setBackground(background);

        // The whole row opens the value dialog: the same card as WRITE in the
        // MEMORY tab, so the user does not learn two different flows.
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                editEntry(entry);
            }
        });

        LinearLayout head = new LinearLayout(context);
        head.setGravity(Gravity.CENTER_VERTICAL);
        final Tick tick = new Tick(selected.contains(key));
        tick.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                toggle(tick, entry);
            }
        });
        head.addView(tick, new LinearLayout.LayoutParams(ui.dp(42), ui.dp(42)));
        tickViews.put(key, tick);

        TextView label = ui.text(entry.label == null ? entry.addressHex() : entry.label,
                12f, UiTheme.textPrimary(), true);
        label.setPadding(ui.dp(10), 0, 0, 0);
        head.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        final String group = entry.group == null ? "" : entry.group;
        TextView type = ui.text(group.length() > 0
                        ? (entry.offsetHex() + "  •  " + typeOf(entry).toUpperCase(Locale.US))
                        : typeOf(entry).toUpperCase(Locale.US),
                9.5f, UiTheme.textMuted(), true);
        head.addView(type, new LinearLayout.LayoutParams(-2, -2));
        final TextView moreButton = ui.chip("⋯", false);
        moreButton.setTextSize(17f);
        moreButton.setMinWidth(ui.dp(48));
        moreButton.setMinHeight(ui.dp(48));
        head.addView(moreButton, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        row.addView(head, ui.lp(-1, -2, 0, 0, 0, 0));

        final TextView value = ui.text("VALUE  " + displayValue(entry),
                10.5f, UiTheme.textMuted(), false);
        value.setTypeface(Typeface.MONOSPACE);
        row.addView(value, ui.lp(-1, -2, ui.dp(52), ui.dp(2), 0, 0));
        valueViews.put(key, value);
        previousValues.put(key, entry.value == null ? "" : entry.value);
        freezeViews.put(key, moreButton);

        moreButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                rowMenu(entry);
            }
        });
        return row;
    }

    /** The menu of one row. */
    private void rowMenu(final GgSavedLists.Entry entry) {
        final List<String> options = new ArrayList<String>();
        options.add("EDIT VALUE");
        options.add(entry.frozen ? "UNFREEZE VALUE" : "FREEZE VALUE");
        options.add("RENAME");
        options.add("CHANGE TYPE");
        options.add("CHANGE ADDRESS");
        options.add(entry.hex ? "DECIMAL VIEW" : "HEX VIEW");
        options.add(entry.watch ? "STOP WATCHING" : "WATCH VALUE");
        options.add("USE IN SCAN");
        options.add("COPY ADDRESS");
        options.add("DELETE");
        GgSheet.choice(context, "0x" + Long.toHexString(entry.address),
                typeOf(entry).toUpperCase(Locale.US) + "  •  "
                        + (entry.group == null || entry.group.length() == 0
                        ? "LOOSE VALUE" : entry.group),
                options, new GgSheet.ChoiceCallback() {
                    public void onChoice(int index) {
                        switch (index) {
                            case 0:
                                editEntry(entry);
                                break;
                            case 1:
                                if (entry.frozen) unfreezeMembers(Collections.singletonList(entry));
                                else freezeMembers(Collections.singletonList(entry), intervalOfGroup(entry.group));
                                break;
                            case 2:
                                renameEntry(entry);
                                break;
                            case 3:
                                retypeEntry(entry);
                                break;
                            case 4:
                                moveEntry(entry);
                                break;
                            case 5:
                                GgSavedLists.setHex(context,
                                        Collections.singletonList(entry), !entry.hex);
                                render();
                                break;
                            case 6:
                                GgSavedLists.setWatch(context,
                                        Collections.singletonList(entry), !entry.watch);
                                render();
                                break;
                            case 7:
                                useInScan(Collections.singletonList(entry));
                                break;
                            case 8:
                                copyAddresses(Collections.singletonList(entry));
                                break;
                            default:
                                deleteEntries(Collections.singletonList(entry), entry.group);
                                break;
                        }
                    }
                });
    }

    /** Renames one entry. */
    private void renameEntry(final GgSavedLists.Entry entry) {
        GgSheet.input(context, "RENAME", "0x" + Long.toHexString(entry.address),
                entry.label == null ? entry.addressHex() : entry.label, "name",
                new GgSheet.TextCallback() {
                    public void onText(String text) {
                        if (text.length() == 0) return;
                        GgSavedLists.rename(context, listId, entry.group,
                                entry.address, entry.type, text);
                        render();
                        setStatus("RENAMED  •  " + text, UiTheme.positive());
                    }
                });
    }

    /** Changes the data type of one entry and reads the value it holds now. */
    private void retypeEntry(final GgSavedLists.Entry entry) {
        final List<String> types = new ArrayList<String>();
        final String[] names = {"BYTE", "WORD", "DWORD", "QWORD", "FLOAT", "DOUBLE"};
        for (int i = 0; i < names.length; i++) types.add(names[i]);
        GgSheet.choice(context, "CHANGE TYPE",
                "THE SAME BYTES, READ AS ANOTHER TYPE", types,
                new GgSheet.ChoiceCallback() {
                    public void onChoice(int index) {
                        if (index < 0 || index >= names.length) return;
                        final String type = names[index].toLowerCase(Locale.US);
                        readValueAt(entry.address, type, new ValueCallback() {
                            public void onValue(String value) {
                                GgSavedLists.retype(context, listId, entry.group,
                                        entry.address, entry.type, type, value);
                                render();
                                setStatus("TYPE  •  " + type.toUpperCase(Locale.US)
                                        + "  •  " + value, UiTheme.positive());
                            }
                        });
                    }
                });
    }

    /** Moves one entry to another address. */
    private void moveEntry(final GgSavedLists.Entry entry) {
        GgSheet.input(context, "CHANGE ADDRESS", "THE SAME VALUE AT ANOTHER ADDRESS",
                entry.addressHex(), "0x address", new GgSheet.TextCallback() {
                    public void onText(String text) {
                        final long address = parseAddress(text);
                        if (address == 0L) {
                            setStatus("BAD ADDRESS", UiTheme.warning());
                            return;
                        }
                        readValueAt(address, typeOf(entry), new ValueCallback() {
                            public void onValue(String value) {
                                GgSavedLists.moveAddress(context, listId, entry.group,
                                        entry.address, entry.type, address, value);
                                render();
                                setStatus("MOVED  •  0x" + Long.toHexString(address),
                                        UiTheme.positive());
                            }
                        });
                    }
                });
    }

    /** Watches or unwatches every member of a group. */
    private void watchToggle(List<GgSavedLists.Entry> members) {
        boolean anyUnwatched = false;
        for (int i = 0; i < members.size(); i++) {
            if (members.get(i) != null && !members.get(i).watch) {
                anyUnwatched = true;
                break;
            }
        }
        GgSavedLists.setWatch(context, members, anyUnwatched);
        render();
        setStatus(anyUnwatched ? "WATCHING " + members.size() + " VALUES" : "WATCH OFF",
                UiTheme.textMuted());
    }

    /** Switches every member of a group between the hex and the decimal view. */
    private void hexToggle(List<GgSavedLists.Entry> members) {
        boolean anyDecimal = false;
        for (int i = 0; i < members.size(); i++) {
            if (members.get(i) != null && !members.get(i).hex) {
                anyDecimal = true;
                break;
            }
        }
        GgSavedLists.setHex(context, members, anyDecimal);
        render();
        setStatus(anyDecimal ? "HEX VIEW" : "DECIMAL VIEW", UiTheme.textMuted());
    }

    /** Copies the addresses of the members into the clipboard. */
    private void copyAddresses(List<GgSavedLists.Entry> members) {
        if (members == null || members.isEmpty()) return;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < members.size(); i++) {
            if (members.get(i) == null) continue;
            if (b.length() > 0) b.append('\n');
            b.append(members.get(i).addressHex());
        }
        try {
            android.content.ClipboardManager clip = (android.content.ClipboardManager)
                    context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clip != null) {
                clip.setPrimaryClip(android.content.ClipData.newPlainText(
                        "Yinetsu addresses", b.toString()));
                setStatus("COPIED " + members.size() + " ADDRESSES", UiTheme.positive());
                return;
            }
        } catch (Throwable ignored) {
        }
        setStatus("CLIPBOARD UNAVAILABLE", UiTheme.warning());
    }

    /* --------------------------------------------------------------- deletes */

    /** Deletes a group after a confirmation, with an undo. */
    private void deleteGroup(final GgSavedLists.Group group) {
        final List<GgSavedLists.Entry> members =
                membersOf(group.label);
        GgSheet.confirm(context, "DELETE GROUP",
                group.label.toUpperCase(Locale.US) + "  •  " + members.size()
                        + " MEMBERS LEAVE THE LIST", "DELETE",
                new GgSheet.ConfirmCallback() {
                    public void onConfirm() {
                        rememberUndo(members, group.label);
                        GgSavedLists.removeGroup(context, listId, group.label);
                        selected.clear();
                        render();
                        showUndo("GROUP DELETED  •  " + members.size() + " MEMBERS");
                    }
                });
    }

    /** Deletes some entries after a confirmation, with an undo. */
    private void deleteEntries(final List<GgSavedLists.Entry> entries, final String group) {
        if (entries == null || entries.isEmpty()) return;
        GgSheet.confirm(context, "DELETE",
                entries.size() + " VALUE(S) LEAVE THE LIST", "DELETE",
                new GgSheet.ConfirmCallback() {
                    public void onConfirm() {
                        rememberUndo(entries, group);
                        for (int i = 0; i < entries.size(); i++) {
                            final GgSavedLists.Entry entry = entries.get(i);
                            if (entry == null) continue;
                            // The entry leaves with its own group: a member of
                            // a struct is not a loose value.
                            GgSavedLists.removeEntry(context, listId, entry);
                        }
                        selected.clear();
                        render();
                        showUndo("DELETED  •  " + entries.size() + " VALUE(S)");
                    }
                });
    }

    /** Keeps the deleted entries so the undo can put them back. */
    private void rememberUndo(List<GgSavedLists.Entry> entries, String group) {
        undoEntries = new ArrayList<GgSavedLists.Entry>();
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i) != null) undoEntries.add(entries.get(i));
        }
        undoGroup = group == null ? "" : group;
        undoList = listId;
        // The group record goes with the members: the undo puts it back, so
        // the struct keeps its base and its template.
        undoGroupRecord = null;
        undoGroups = null;
        if (undoGroup.length() > 0) {
            final GgSavedLists.Store store = GgSavedLists.loadStore(context);
            for (int i = 0; i < store.groups.size(); i++) {
                final GgSavedLists.Group g = store.groups.get(i);
                if (g == null || !undoGroup.equals(g.label)) continue;
                final String id = g.list == null ? GgSavedLists.DEFAULT_LIST_ID : g.list;
                if (!id.equals(undoList)) continue;
                undoGroupRecord = new GgSavedLists.Group();
                undoGroupRecord.label = g.label;
                undoGroupRecord.list = g.list;
                undoGroupRecord.base = g.base;
                undoGroupRecord.packageName = g.packageName;
                undoGroupRecord.collapsed = g.collapsed;
                undoGroupRecord.intervalMs = g.intervalMs;
                for (int k = 0; k < g.template.size(); k++) {
                    final GgSavedLists.Slot slot = g.template.get(k);
                    if (slot != null) {
                        undoGroupRecord.template.add(new GgSavedLists.Slot(slot.offset, slot.type));
                    }
                }
                break;
            }
        }
    }

    /** Shows the undo bar. */
    private void showUndo(String message) {
        undoBar.removeAllViews();
        final TextView label = ui.text(message, 8.5f, UiTheme.textPrimary(), true);
        undoBar.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        final TextView undo = ui.chip("UNDO", true);
        undo.setTextSize(9.5f);
        undoBar.addView(undo, ui.lp(-2, 38, 0, 0, 0, 0));
        undoBar.setVisibility(View.VISIBLE);
        undo.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                restoreUndo();
            }
        });
        main.postDelayed(new Runnable() {
            public void run() {
                undoBar.setVisibility(View.GONE);
            }
        }, UNDO_MS);
    }

    /** Puts the last delete back into the store. */
    private void restoreUndo() {
        if (undoEntries == null || undoEntries.isEmpty()) return;
        for (int i = 0; i < undoEntries.size(); i++) {
            final GgSavedLists.Entry entry = undoEntries.get(i);
            if (entry == null) continue;
            final GgSavedLists.Entry copy = new GgSavedLists.Entry();
            copy.label = entry.label;
            copy.address = entry.address;
            copy.value = entry.value;
            copy.type = entry.type;
            copy.frozen = false;
            copy.group = entry.group;
            copy.offset = entry.offset;
            copy.base = entry.base;
            copy.packageName = entry.packageName;
            copy.list = undoList;
            copy.hex = entry.hex;
            copy.watch = entry.watch;
            GgSavedLists.add(context, copy);
        }
        // The group record comes back too, so the struct shows its base and
        // its template again.
        if (undoGroupRecord != null) {
            GgSavedLists.putGroup(context, undoList, undoGroupRecord);
        }
        if (undoGroups != null) {
            for (int i = 0; i < undoGroups.size(); i++) {
                GgSavedLists.putGroup(context, undoList, undoGroups.get(i));
            }
        }
        undoEntries = null;
        undoGroupRecord = null;
        undoGroups = null;
        undoBar.setVisibility(View.GONE);
        render();
        setStatus("RESTORED", UiTheme.positive());
    }

    /* ------------------------------------------------------------ bulk actions */

    /** Checks or clears every member of a group. */
    private void toggleAll(List<GgSavedLists.Entry> members) {
        if (members == null || members.isEmpty()) return;
        final boolean all = allSelected(members);
        for (int i = 0; i < members.size(); i++) {
            final GgSavedLists.Entry member = members.get(i);
            final String key = key(member);
            if (all) {
                selected.remove(key);
            } else {
                selected.add(key);
            }
            Tick tick = tickViews.get(key);
            if (tick != null) tick.setChecked(!all);
        }
        updateGroupSelection(members.get(0).group);
        setStatus((all ? "CLEARED " : "SELECTED ") + members.size() + " MEMBERS",
                UiTheme.textMuted());
    }

    /** Checks or clears every entry of the list. */
    private void toggleAllVisible() {
        final List<GgSavedLists.Entry> entries = GgSavedLists.entriesOfList(context, listId);
        final List<GgSavedLists.Entry> visible = filter(entries);
        if (visible.isEmpty()) return;
        final boolean all = allSelected(visible);
        for (int i = 0; i < visible.size(); i++) {
            final String key = key(visible.get(i));
            if (all) {
                selected.remove(key);
            } else {
                selected.add(key);
            }
            Tick tick = tickViews.get(key);
            if (tick != null) tick.setChecked(!all);
        }
        render();
        setStatus((all ? "CLEARED " : "SELECTED ") + visible.size() + " VALUES",
                UiTheme.textMuted());
    }

    /** Inverts the selection of the whole list. */
    private void invertSelection() {
        final List<GgSavedLists.Entry> entries = GgSavedLists.entriesOfList(context, listId);
        for (int i = 0; i < entries.size(); i++) {
            final String key = key(entries.get(i));
            if (selected.contains(key)) {
                selected.remove(key);
            } else {
                selected.add(key);
            }
        }
        render();
        setStatus(selected.size() + " SELECTED", UiTheme.textMuted());
    }

    /** The checked entries of the whole list. */
    private List<GgSavedLists.Entry> selectedEntries() {
        final List<GgSavedLists.Entry> out = new ArrayList<GgSavedLists.Entry>();
        final List<GgSavedLists.Entry> entries = GgSavedLists.entriesOfList(context, listId);
        for (int i = 0; i < entries.size(); i++) {
            final GgSavedLists.Entry entry = entries.get(i);
            if (entry != null && selected.contains(key(entry))) out.add(entry);
        }
        return out;
    }

    /** Groups the checked entries into a new struct. */
    private void groupSelected() {
        final List<GgSavedLists.Entry> targets = selectedEntries();
        if (targets.isEmpty()) {
            setStatus("NOTHING SELECTED", UiTheme.warning());
            return;
        }
        GgSheet.input(context, "GROUP SELECTED", targets.size() + " VALUES BECOME ONE STRUCT",
                "STRUCT " + Long.toHexString(targets.get(0).address), "group name",
                new GgSheet.TextCallback() {
                    public void onText(String text) {
                        if (text.length() == 0) return;
                        long base = Long.MAX_VALUE;
                        String pkg = "";
                        for (int i = 0; i < targets.size(); i++) {
                            final GgSavedLists.Entry entry = targets.get(i);
                            if (entry == null) continue;
                            if (entry.address < base) base = entry.address;
                            if (pkg.length() == 0) pkg = packageOf(entry);
                        }
                        final List<GgSavedLists.Entry> members =
                                new ArrayList<GgSavedLists.Entry>();
                        for (int i = 0; i < targets.size(); i++) {
                            final GgSavedLists.Entry entry = targets.get(i);
                            if (entry == null) continue;
                            final GgSavedLists.Entry copy = new GgSavedLists.Entry();
                            copy.label = entry.label;
                            copy.address = entry.address;
                            copy.value = entry.value;
                            copy.type = entry.type;
                            copy.frozen = false;
                            copy.hex = entry.hex;
                            copy.watch = entry.watch;
                            copy.offset = entry.address - base;
                            members.add(copy);
                        }
                        GgSavedLists.addGroup(context, listId, text, base, pkg, members);
                        selected.clear();
                        render();
                        setStatus("GROUPED  •  " + text, UiTheme.positive());
                    }
                });
    }

    /* --------------------------------------------------------- pointer + AoB */

    /** The interval a group freezes with. */
    private int intervalOfGroup(String group) {
        if (group == null || group.length() == 0) return GgSavedLists.DEFAULT_INTERVAL_MS;
        final GgSavedLists.Store store = GgSavedLists.loadStore(context);
        for (int i = 0; i < store.groups.size(); i++) {
            final GgSavedLists.Group g = store.groups.get(i);
            if (g == null || !group.equals(g.label)) continue;
            final String id = g.list == null ? GgSavedLists.DEFAULT_LIST_ID : g.list;
            if (!id.equals(listId)) continue;
            return g.intervalMs <= 0 ? GgSavedLists.DEFAULT_INTERVAL_MS : g.intervalMs;
        }
        return GgSavedLists.DEFAULT_INTERVAL_MS;
    }

    private int intervalOf(GgSavedLists.Group group) {
        if (group == null || group.intervalMs <= 0) return GgSavedLists.DEFAULT_INTERVAL_MS;
        return group.intervalMs;
    }

    /**
     * Finds the pointers that point into the base of a group.
     *
     * The scan runs in the target process: the engine walks the mappings and
     * reports every slot whose value is the base address.
     */
    private void pointerScan(final GgSavedLists.Group group) {
        if (bridge == null) {
            setStatus("BRIDGE OFFLINE", UiTheme.warning());
            return;
        }
        if (group.base == 0L) {
            setStatus("THE GROUP HAS NO BASE", UiTheme.warning());
            return;
        }
        setStatus("SCANNING FOR POINTERS…", UiTheme.warning());
        bg.run(new Runnable() {
            public void run() {
                final AgentBridge.ScanResult result = bridge.searchPointer(
                        packageOfGroup(group), new long[]{group.base}, 0, 256, null, 180000L);
                main.post(new Runnable() {
                    public void run() {
                        if (result == null || !result.ok) {
                            setStatus("POINTER SCAN FAILED", UiTheme.warning());
                            return;
                        }
                        if (result.hits.isEmpty()) {
                            setStatus("NO POINTER TO 0x" + Long.toHexString(group.base),
                                    UiTheme.textMuted());
                            return;
                        }
                        final List<String> options = new ArrayList<String>();
                        for (int i = 0; i < result.hits.size() && i < 40; i++) {
                            final AgentBridge.Hit hit = result.hits.get(i);
                            options.add("0x" + Long.toHexString(hit.address) + "  →  " + hit.value);
                        }
                        GgSheet.choice(context, "POINTERS TO THE BASE",
                                result.hits.size() + " FOUND  •  TAP ONE TO SAVE IT",
                                options, new GgSheet.ChoiceCallback() {
                                    public void onChoice(int index) {
                                        if (index < 0 || index >= result.hits.size()) return;
                                        final AgentBridge.Hit hit = result.hits.get(index);
                                        final GgSavedLists.Entry entry = new GgSavedLists.Entry();
                                        entry.label = "PTR " + hit.value;
                                        entry.address = hit.address;
                                        entry.value = hit.value;
                                        entry.type = "qword";
                                        entry.frozen = false;
                                        entry.list = listId;
                                        entry.packageName = packageOfGroup(group);
                                        GgSavedLists.add(context, entry);
                                        render();
                                        setStatus("POINTER SAVED  •  0x"
                                                + Long.toHexString(hit.address), UiTheme.positive());
                                    }
                                });
                    }
                });
            }
        });
    }

    /**
     * Searches the memory for the shape of a group.
     *
     * The template is the byte pattern of the window around the base, with
     * the slots of the members masked out: the parts of the struct that do
     * not change are the fingerprint. Every hit is a new base of the same
     * struct.
     */
    private void templateSearch(final GgSavedLists.Group group) {
        if (bridge == null) {
            setStatus("BRIDGE OFFLINE", UiTheme.warning());
            return;
        }
        final List<GgSavedLists.Entry> members =
                membersOf(group.label);
        if (members.isEmpty()) {
            setStatus("THE GROUP HAS NO MEMBERS", UiTheme.warning());
            return;
        }
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (int i = 0; i < members.size(); i++) {
            final GgSavedLists.Entry member = members.get(i);
            if (member == null) continue;
            if (member.address < min) min = member.address;
            final long end = member.address + GgMemValues.width(typeOf(member));
            if (end > max) max = end;
        }
        final long start = Math.min(min, group.base);
        final int span = (int) Math.max(16L, Math.min(2048L, max - start));
        // The window of the template: the members live inside it, and the
        // bytes between them are the fingerprint of the struct.
        final long windowStart = start;
        setStatus("READING THE TEMPLATE…", UiTheme.warning());
        bg.run(new Runnable() {
            public void run() {
                final byte[] block = bridge.readBlock(packageOfGroup(group), windowStart, span);
                main.post(new Runnable() {
                    public void run() {
                        if (block == null || block.length == 0) {
                            setStatus("THE TEMPLATE COULD NOT BE READ", UiTheme.warning());
                            return;
                        }
                        // The slots of the members are masked out: only the
                        // bytes between them are the fingerprint.
                        final long[] offsets = new long[members.size()];
                        final int[] widths = new int[members.size()];
                        for (int i = 0; i < members.size(); i++) {
                            final GgSavedLists.Entry member = members.get(i);
                            if (member == null) continue;
                            offsets[i] = member.address - windowStart;
                            widths[i] = GgMemValues.width(typeOf(member));
                        }
                        final boolean[] masked = GgTemplate.mask(block, offsets, widths);
                        final String pattern = GgTemplate.pattern(block, masked);
                        if (GgTemplate.fixedBytes(pattern) < 4) {
                            setStatus("THE STRUCT HAS NO FIXED BYTES", UiTheme.warning());
                            return;
                        }
                        setStatus("SEARCHING THE PATTERN…", UiTheme.warning());
                        bg.run(new Runnable() {
                            public void run() {
                                final AgentBridge.ScanResult result = bridge.searchPattern(
                                        packageOfGroup(group), pattern, 64, null,
                                        180000L);
                                main.post(new Runnable() {
                                    public void run() {
                                        if (result == null || !result.ok) {
                                            setStatus("THE SEARCH FAILED", UiTheme.warning());
                                            return;
                                        }
                                        if (result.hits.isEmpty()) {
                                            setStatus("NO COPY OF THE STRUCT FOUND",
                                                    UiTheme.textMuted());
                                            return;
                                        }
                                        final List<String> options = new ArrayList<String>();
                                        for (int i = 0; i < result.hits.size() && i < 40; i++) {
                                            final long at = result.hits.get(i).address;
                                            options.add("BASE 0x" + Long.toHexString(
                                                    GgTemplate.baseAt(at, windowStart, group.base)));
                                        }
                                        GgSheet.choice(context, "COPIES OF THE STRUCT",
                                                result.hits.size() + " FOUND  •  TAP ONE TO CAPTURE IT",
                                                options, new GgSheet.ChoiceCallback() {
                                                    public void onChoice(int index) {
                                                        if (index < 0
                                                                || index >= result.hits.size()) return;
                                                        final long at = GgTemplate.baseAt(
                                                                result.hits.get(index).address,
                                                                windowStart, group.base);
                                                        captureAt(group, at);
                                                    }
                                                });
                                    }
                                });
                            }
                        });
                    }
                });
            }
        });
    }

    /**
     * Applies the template of a group at another base address.
     *
     * Every slot of the template is read at the new base and the result is a
     * new group: the same struct, somewhere else in the memory.
     */
    private void templateApply(final GgSavedLists.Group group) {
        final List<GgSavedLists.Entry> members =
                membersOf(group.label);
        if (members.isEmpty()) {
            setStatus("THE GROUP HAS NO MEMBERS", UiTheme.warning());
            return;
        }
        GgSheet.input(context, "APPLY THE TEMPLATE",
                "THE SAME SLOTS AT ANOTHER BASE", "0x" + Long.toHexString(group.base),
                "0x base", new GgSheet.TextCallback() {
                    public void onText(String text) {
                        final long base = parseAddress(text);
                        if (base == 0L) {
                            setStatus("BAD ADDRESS", UiTheme.warning());
                            return;
                        }
                        captureAt(group, base);
                    }
                });
    }

    /** Reads the members of a group at another base and stores them. */
    private void captureAt(final GgSavedLists.Group group, final long base) {
        if (bridge == null) {
            setStatus("BRIDGE OFFLINE", UiTheme.warning());
            return;
        }
        final List<GgSavedLists.Entry> members =
                membersOf(group.label);
        setStatus("READING THE STRUCT…", UiTheme.warning());
        bg.run(new Runnable() {
            public void run() {
                long min = Long.MAX_VALUE;
                long max = Long.MIN_VALUE;
                for (int i = 0; i < members.size(); i++) {
                    final GgSavedLists.Entry member = members.get(i);
                    if (member == null) continue;
                    final long at = base + member.offset;
                    if (at < min) min = at;
                    final long end = at + GgMemValues.width(typeOf(member));
                    if (end > max) max = end;
                }
                if (min == Long.MAX_VALUE) {
                    main.post(new Runnable() {
                        public void run() {
                            setStatus("THE GROUP HAS NO MEMBERS", UiTheme.warning());
                        }
                    });
                    return;
                }
                final int span = (int) Math.max(16L, max - min);
                final byte[] block = bridge.readBlock(packageOfGroup(group), min, span);
                final List<GgSavedLists.Entry> copies = new ArrayList<GgSavedLists.Entry>();
                if (block != null) {
                    for (int i = 0; i < members.size(); i++) {
                        final GgSavedLists.Entry member = members.get(i);
                        if (member == null) continue;
                        final int offset = (int) (base + member.offset - min);
                        final String value = GgMemValues.format(block, offset, typeOf(member));
                        if (value.length() == 0) continue;
                        final GgSavedLists.Entry copy = new GgSavedLists.Entry();
                        copy.label = member.label;
                        copy.address = base + member.offset;
                        copy.value = value;
                        copy.type = member.type;
                        copy.frozen = false;
                        copy.offset = member.offset;
                        copies.add(copy);
                    }
                }
                final int count = copies.size();
                main.post(new Runnable() {
                    public void run() {
                        if (count == 0) {
                            setStatus("THE NEW BASE COULD NOT BE READ", UiTheme.warning());
                            return;
                        }
                        final String label = group.label + " @ 0x" + Long.toHexString(base);
                        GgSavedLists.addGroup(context, listId, label, base,
                                packageOfGroup(group), copies);
                        render();
                        setStatus("CAPTURED  •  " + count + " VALUES  •  0x"
                                + Long.toHexString(base), UiTheme.positive());
                    }
                });
            }
        });
    }

    private String packageOfGroup(GgSavedLists.Group group) {
        if (group != null && group.packageName != null && group.packageName.length() > 0) {
            return group.packageName;
        }
        return targetPackage == null ? "" : targetPackage;
    }

    /* ---------------------------------------------------------- export/import */

    /** Writes the list to a file on the phone. */
    private void exportList() {
        final String stamp = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date());
        final String json = GgSavedLists.exportJson(context, listId);
        final String text = GgSavedLists.exportText(context, listId);
        final String name = "yinetsu-lists-" + stamp + ".json";
        final String textName = "yinetsu-lists-" + stamp + ".txt";
        final File folder = new File("/sdcard/Download/DSH-Go");
        if (!folder.isDirectory()) folder.mkdirs();
        String where = "";
        try {
            writeFile(new File(folder, name), json);
            writeFile(new File(folder, textName), text);
            where = folder.getAbsolutePath();
        } catch (Throwable failure) {
            try {
                final File fallback = context.getExternalFilesDir(null);
                if (fallback != null) {
                    writeFile(new File(fallback, name), json);
                    writeFile(new File(fallback, textName), text);
                    where = fallback.getAbsolutePath();
                }
            } catch (Throwable ignored) {
            }
        }
        if (where.length() == 0) {
            setStatus("EXPORT FAILED", UiTheme.warning());
            return;
        }
        setStatus("EXPORTED  •  " + where, UiTheme.positive());
    }

    private void writeFile(File file, String content) throws Exception {
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(content.getBytes("UTF-8"));
        } finally {
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Reads a list back from a file on the phone. */
    private void importList() {
        final List<File> files = new ArrayList<File>();
        collectFiles(new File("/sdcard/Download/DSH-Go"), files);
        try {
            final File fallback = context.getExternalFilesDir(null);
            if (fallback != null) collectFiles(fallback, files);
        } catch (Throwable ignored) {
        }
        final List<String> options = new ArrayList<String>();
        for (int i = 0; i < files.size() && i < 30; i++) {
            options.add(files.get(i).getName());
        }
        options.add("PASTE A FILE PATH");
        GgSheet.choice(context, "IMPORT", files.size() + " BACKUP FILE(S) FOUND",
                options, new GgSheet.ChoiceCallback() {
                    public void onChoice(int index) {
                        if (index == options.size() - 1) {
                            GgSheet.input(context, "IMPORT", "THE PATH OF THE BACKUP FILE",
                                    "/sdcard/Download/DSH-Go/", "/sdcard/...", new GgSheet.TextCallback() {
                                        public void onText(String text) {
                                            if (text.length() == 0) return;
                                            importFile(new File(text.trim()));
                                        }
                                    });
                            return;
                        }
                        if (index < 0 || index >= files.size()) return;
                        importFile(files.get(index));
                    }
                });
    }

    private void collectFiles(File folder, List<File> out) {
        if (folder == null || !folder.isDirectory()) return;
        File[] children = folder.listFiles();
        if (children == null) return;
        for (int i = 0; i < children.length; i++) {
            final File child = children[i];
            if (!child.isFile()) continue;
            final String name = child.getName().toLowerCase(Locale.US);
            if (!name.startsWith("yinetsu-lists-")) continue;
            if (!name.endsWith(".json") && !name.endsWith(".txt")) continue;
            out.add(child);
        }
    }

    private void importFile(File file) {
        if (file == null || !file.isFile()) {
            setStatus("THE FILE WAS NOT FOUND", UiTheme.warning());
            return;
        }
        try {
            final byte[] raw = readWholeFile(file);
            if (raw == null) {
                setStatus("THE FILE COULD NOT BE READ", UiTheme.warning());
                return;
            }
            final String content = new String(raw, "UTF-8");
            final int count = file.getName().toLowerCase(Locale.US).endsWith(".json")
                    ? GgSavedLists.importJson(context, content, listId)
                    : GgSavedLists.importText(context, content, listId);
            if (count < 0) {
                setStatus("THE FILE IS NOT A YINETSU BACKUP", UiTheme.warning());
                return;
            }
            render();
            setStatus("IMPORTED  •  " + count + " VALUES", UiTheme.positive());
        } catch (Throwable failure) {
            setStatus("THE IMPORT FAILED", UiTheme.warning());
        }
    }

    private byte[] readWholeFile(File file) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(file);
        try {
            final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            final byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            return out.toByteArray();
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /* --------------------------------------------------------------- actions */

    /** Opens the value dialog of one member. */
    private void editEntry(final GgSavedLists.Entry entry) {
        if (listener == null) {
            setStatus("EDITOR NOT AVAILABLE", UiTheme.warning());
            return;
        }
        listener.onEditValue(entry, new GroupListener.ValueSink() {
            public void onValue(String value) {
                writeValues(Collections.singletonList(entry), value);
            }
        });
    }

    /** Opens the value dialog of many members. */
    private void editValues(final List<GgSavedLists.Entry> entries) {
        if (entries == null || entries.isEmpty()) return;
        if (entries.size() == 1) {
            editEntry(entries.get(0));
            return;
        }
        // Two ways to edit a whole struct: one value for every member, or a
        // value for every member.
        final List<String> options = new ArrayList<String>();
        options.add("ONE VALUE FOR ALL");
        options.add("A VALUE FOR EACH MEMBER");
        GgSheet.choice(context, "EDIT " + entries.size() + " VALUES",
                "HOW THE VALUES ARE ENTERED", options, new GgSheet.ChoiceCallback() {
                    public void onChoice(int index) {
                        if (index == 1) {
                            editEachValue(entries);
                            return;
                        }
                        if (listener != null) {
                            listener.onEditValues(entries, new GroupListener.ValueSink() {
                                public void onValue(String value) {
                                    writeValues(entries, value);
                                }
                            });
                            return;
                        }
                        writeOneForAll(entries);
                    }
                });
    }

    /** One value for every member, typed in the service card. */
    private void writeOneForAll(final List<GgSavedLists.Entry> entries) {
        GgSheet.input(context, "EDIT " + entries.size() + " VALUES",
                "ONE VALUE FOR EVERY CHECKED MEMBER", null, "value",
                new GgSheet.TextCallback() {
                    public void onText(String text) {
                        if (text.length() == 0) return;
                        writeValues(entries, text);
                    }
                });
    }

    /** A value for every member: one field per member. */
    private void editEachValue(final List<GgSavedLists.Entry> entries) {
        final List<String> labels = new ArrayList<String>();
        final List<String> initial = new ArrayList<String>();
        for (int i = 0; i < entries.size(); i++) {
            final GgSavedLists.Entry entry = entries.get(i);
            if (entry == null) continue;
            labels.add((entry.label == null ? entry.addressHex() : entry.label)
                    + "  (" + typeOf(entry).toUpperCase(Locale.US) + ")");
            initial.add(entry.value);
        }
        GgSheet.multiInput(context, "EDIT " + entries.size() + " VALUES",
                "ONE FIELD FOR EVERY CHECKED MEMBER", labels, initial,
                new GgSheet.MultiCallback() {
                    public void onValues(String[] values) {
                        int written = 0;
                        for (int i = 0; i < values.length && i < entries.size(); i++) {
                            if (values[i] == null || values[i].length() == 0) continue;
                            writeValues(Collections.singletonList(entries.get(i)), values[i]);
                            written++;
                        }
                        setStatus("WRITING " + written + " VALUE(S)…", UiTheme.warning());
                    }
                });
    }

    /** Sends the members into the scan selection of the MEMORY tab. */
    private void useInScan(List<GgSavedLists.Entry> members) {
        if (listener == null) {
            setStatus("SELECTION NOT AVAILABLE", UiTheme.warning());
            return;
        }
        List<GgSavedLists.Entry> source = members == null
                ? new ArrayList<GgSavedLists.Entry>() : members;
        // A group header can be filtered by the search box. USE MEMBERS IN
        // SCAN still means the whole captured group, not only the visible
        // subset that happened to match the filter.
        if (members != null && !members.isEmpty()) {
            GgSavedLists.Entry first = members.get(0);
            if (first != null && first.group != null && first.group.length() > 0) {
                List<GgSavedLists.Entry> all = GgSavedLists.membersOf(context, listId, first.group);
                if (!all.isEmpty()) source = all;
            }
        }
        // The service owns the status line here: it knows whether the import
        // was rejected, filtered, or loaded into the MEMORY tab.
        listener.onSelectMembers(source);
    }

    /**
     * Writes one value into the target and into the store.
     *
     * This is the WRITE action of the MEMORY tab: the value goes into the
     * game first, and the store follows when the target accepted it.
     */
    private void writeValues(final List<GgSavedLists.Entry> entries, final String value) {
        if (bridge == null) {
            setStatus("BRIDGE OFFLINE", UiTheme.warning());
            return;
        }
        if (entries == null || entries.isEmpty()) return;
        setStatus("WRITING " + entries.size() + " VALUE(S)…", UiTheme.warning());
        bg.run(new Runnable() {
            public void run() {
                // Plan the aligned targets in memory first. The store is not
                // migrated until every target accepted the write.
                final GgSavedLists.Store plannedStore = GgSavedLists.loadStore(context);
                final boolean realigned = GgSavedLists.alignEntriesForWriteIn(plannedStore, entries);
                final List<GgSavedLists.Entry> written = new ArrayList<GgSavedLists.Entry>();
                String error = "";
                int failed = 0;
                for (int i = 0; i < entries.size(); i++) {
                    final GgSavedLists.Entry entry = entries.get(i);
                    if (entry == null) continue;
                    final String failure = bridge.writeValueMessage(packageOf(entry), entry.address,
                            value, typeOf(entry));
                    if (failure.length() == 0) {
                        entry.value = value;
                        written.add(entry);
                    } else {
                        error = failure;
                        failed++;
                    }
                }
                if (failed == 0 && !written.isEmpty()) {
                    // Target first, store second. The planned store carries the
                    // aligned base and the member addresses together.
                    if (realigned) GgSavedLists.saveStore(context, plannedStore);
                    GgSavedLists.updateValues(context, written);
                }
                final int count = written.size();
                final String failure = error;
                final boolean applied = realigned && failed == 0;
                main.post(new Runnable() {
                    public void run() {
                        if (applied) {
                            // The address changed, so the row identity changed
                            // too. A clean rebuild is safer than moving a
                            // stale TextView between the map keys.
                            render();
                        } else {
                            for (int i = 0; i < written.size(); i++) {
                                TextView view = valueViews.get(key(written.get(i)));
                                if (view != null) view.setText("VALUE  " + displayValue(written.get(i)));
                            }
                        }
                        if (count > 0) {
                            setStatus("WROTE " + count + " VALUE(S)  •  " + value, UiTheme.positive());
                        }
                        if (failure.length() > 0) {
                            setStatus(failure.toUpperCase(Locale.US)
                                    + (realigned ? "  •  STORE NOT MIGRATED" : ""), UiTheme.warning());
                        }
                    }
                });
            }
        });
    }

    /**
     * Freezes a list of members with the native freezeMany.
     *
     * The members do not share one type, so they are frozen type by type and
     * package by package. An old target that does not know freezeMany is
     * frozen one address at a time.
     */
    private void freezeMembers(final List<GgSavedLists.Entry> targets, final int intervalMs) {
        if (bridge == null) {
            setStatus("BRIDGE OFFLINE", UiTheme.warning());
            return;
        }
        if (targets == null || targets.isEmpty()) return;
        setStatus("FREEZING " + targets.size() + " VALUE(S)…", UiTheme.warning());
        bg.run(new Runnable() {
            public void run() {
                int index = 0;
                int frozen = 0;
                String error = "";
                final List<GgSavedLists.Entry> done = new ArrayList<GgSavedLists.Entry>();
                while (index < targets.size()) {
                    final String pkg = packageOf(targets.get(index));
                    final String type = typeOf(targets.get(index));
                    int end = index;
                    while (end < targets.size()
                            && packageOf(targets.get(end)).equals(pkg)
                            && typeOf(targets.get(end)).equals(type)) {
                        end++;
                    }
                    final long[] addresses = new long[end - index];
                    final String[] values = new String[end - index];
                    for (int i = index; i < end; i++) {
                        addresses[i - index] = targets.get(i).address;
                        values[i - index] = targets.get(i).value == null ? "0" : targets.get(i).value;
                    }
                    final int interval = intervalMs <= 0 ? GgSavedLists.DEFAULT_INTERVAL_MS : intervalMs;
                    final String failure = bridge.freezeMany(pkg, addresses, values, null, type,
                            interval, 6000L);
                    if (failure.length() > 0) {
                        // An old target: freeze the members one by one.
                        for (int i = index; i < end; i++) {
                            final String single = bridge.freezeMessage(pkg, targets.get(i).address,
                                    values[i - index], type, interval);
                            if (single.length() == 0) {
                                frozen++;
                                done.add(targets.get(i));
                            } else if (error.length() == 0) {
                                error = single;
                            }
                        }
                    } else {
                        frozen += end - index;
                        for (int i = index; i < end; i++) done.add(targets.get(i));
                    }
                    index = end;
                }
                // Only the members the target really holds are marked: a
                // failed write must not show as FROZEN.
                if (!done.isEmpty()) {
                    GgSavedLists.setFrozen(context, done, true);
                }
                final int count = frozen;
                final String failure = error;
                main.post(new Runnable() {
                    public void run() {
                        render();
                        if (count > 0) {
                            setStatus("FROZEN " + count + " VALUE(S)", UiTheme.positive());
                        }
                        if (failure.length() > 0) {
                            setStatus(failure.toUpperCase(Locale.US), UiTheme.warning());
                        }
                    }
                });
            }
        });
    }

    /** Releases the freeze of a list of members. */
    private void unfreezeMembers(final List<GgSavedLists.Entry> targets) {
        if (bridge == null) {
            setStatus("BRIDGE OFFLINE", UiTheme.warning());
            return;
        }
        if (targets == null || targets.isEmpty()) return;
        setStatus("RELEASING " + targets.size() + " VALUE(S)…", UiTheme.warning());
        bg.run(new Runnable() {
            public void run() {
                int released = 0;
                final List<GgSavedLists.Entry> done = new ArrayList<GgSavedLists.Entry>();
                for (int i = 0; i < targets.size(); i++) {
                    final GgSavedLists.Entry entry = targets.get(i);
                    if (entry == null) continue;
                    if (bridge.unfreeze(packageOf(entry), entry.address)) {
                        released++;
                        done.add(entry);
                    }
                }
                // One file write for the whole group, not one per member.
                if (!done.isEmpty()) GgSavedLists.setFrozen(context, done, false);
                final int count = released;
                main.post(new Runnable() {
                    public void run() {
                        render();
                        setStatus("RELEASED " + count + " VALUE(S)", UiTheme.positive());
                    }
                });
            }
        });
    }

    /* --------------------------------------------------------------- values */

    /**
     * Reads the live values of the saved entries.
     *
     * The members of one struct are close to each other, so they are read
     * with one block call instead of one call per member. The full refresh
     * rebuilds the list, the quiet one only moves the numbers.
     */
    private void refresh(final boolean full) {
        if (bridge == null) return;
        bg.run(new Runnable() {
            public void run() {
                // The store is read on the worker: the panel polls every
                // 1.5 s and the main thread must not touch the disk.
                final List<GgSavedLists.Entry> entries = GgSavedLists.entriesOfList(context, listId);
                if (entries.isEmpty()) return;
                final List<GgSavedLists.Entry> updates = new ArrayList<GgSavedLists.Entry>();
                final Map<String, List<GgSavedLists.Entry>> byPackage =
                        new LinkedHashMap<String, List<GgSavedLists.Entry>>();
                for (int i = 0; i < entries.size(); i++) {
                    final GgSavedLists.Entry entry = entries.get(i);
                    if (entry == null || entry.address == 0L) continue;
                    final String pkg = packageOf(entry);
                    List<GgSavedLists.Entry> list = byPackage.get(pkg);
                    if (list == null) {
                        list = new ArrayList<GgSavedLists.Entry>();
                        byPackage.put(pkg, list);
                    }
                    list.add(entry);
                }
                for (Map.Entry<String, List<GgSavedLists.Entry>> group : byPackage.entrySet()) {
                    final String pkg = group.getKey();
                    final List<List<GgSavedLists.Entry>> clusters = cluster(group.getValue());
                    for (int c = 0; c < clusters.size(); c++) {
                        final List<GgSavedLists.Entry> cluster = clusters.get(c);
                        long min = Long.MAX_VALUE;
                        long max = Long.MIN_VALUE;
                        for (int i = 0; i < cluster.size(); i++) {
                            final GgSavedLists.Entry entry = cluster.get(i);
                            if (entry.address < min) min = entry.address;
                            final long end = entry.address + GgMemValues.width(typeOf(entry));
                            if (end > max) max = end;
                        }
                        final int span = (int) Math.max(1L, max - min);
                        final byte[] block = bridge.readBlock(pkg, min, span);
                        if (block == null) continue;
                        for (int i = 0; i < cluster.size(); i++) {
                            final GgSavedLists.Entry entry = cluster.get(i);
                            final int offset = (int) (entry.address - min);
                            final String value = GgMemValues.format(block, offset, typeOf(entry));
                            if (value.length() == 0) continue;
                            final GgSavedLists.Entry update = new GgSavedLists.Entry();
                            update.address = entry.address;
                            update.type = typeOf(entry);
                            update.value = value;
                            // The list travels with the update: the same
                            // address can live in two lists.
                            update.list = listId;
                            updates.add(update);
                        }
                    }
                }
                if (updates.isEmpty()) return;
                GgSavedLists.updateValues(context, updates);
                main.post(new Runnable() {
                    public void run() {
                        if (full) {
                            render();
                            return;
                        }
                        for (int i = 0; i < updates.size(); i++) {
                            final GgSavedLists.Entry update = updates.get(i);
                            final TextView view = valueViews.get(key(update));
                            if (view == null) continue;
                            final String key = key(update);
                            final GgSavedLists.Entry entry = findEntry(entries, update);
                            final String before = previousValues.get(key);
                            final boolean changed = before != null && !before.equals(update.value);
                            previousValues.put(key, update.value);
                            // The hex view belongs to the entry, so a live
                            // read has to honour it.
                            final boolean hex = entry != null && entry.hex;
                            view.setText("VALUE  " + hexAware(update.value, typeOf(update), hex));
                            // A watched value that changed lights up.
                            if (changed && entry != null && entry.watch) {
                                view.setTextColor(UiTheme.accentInk(UiTheme.selectedAccent(context)));
                                view.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                            } else {
                                view.setTextColor(UiTheme.textMuted());
                                view.setTypeface(Typeface.MONOSPACE);
                            }
                        }
                    }
                });
            }
        });
    }

    private GgSavedLists.Entry findEntry(List<GgSavedLists.Entry> entries,
                                         GgSavedLists.Entry update) {
        for (int i = 0; i < entries.size(); i++) {
            final GgSavedLists.Entry entry = entries.get(i);
            if (entry == null) continue;
            if (entry.address == update.address && typeOf(entry).equals(typeOf(update))) return entry;
        }
        return null;
    }

    /** Splits the entries into windows that are close to each other. */
    private List<List<GgSavedLists.Entry>> cluster(List<GgSavedLists.Entry> list) {
        final List<GgSavedLists.Entry> sorted = new ArrayList<GgSavedLists.Entry>(list);
        Collections.sort(sorted, new Comparator<GgSavedLists.Entry>() {
            public int compare(GgSavedLists.Entry a, GgSavedLists.Entry b) {
                if (a.address < b.address) return -1;
                if (a.address > b.address) return 1;
                return 0;
            }
        });
        final List<List<GgSavedLists.Entry>> out = new ArrayList<List<GgSavedLists.Entry>>();
        List<GgSavedLists.Entry> current = null;
        long start = 0L;
        for (int i = 0; i < sorted.size(); i++) {
            final GgSavedLists.Entry entry = sorted.get(i);
            if (current == null || entry.address - start > CLUSTER_SPAN) {
                if (out.size() >= MAX_CLUSTERS) break;
                current = new ArrayList<GgSavedLists.Entry>();
                out.add(current);
                start = entry.address;
            }
            current.add(entry);
        }
        return out;
    }

    /* ------------------------------------------------------------ selection */

    /** Checks or unchecks one member. */
    private void toggle(Tick tick, GgSavedLists.Entry entry) {
        final String key = key(entry);
        if (selected.contains(key)) {
            selected.remove(key);
            tick.setChecked(false);
        } else {
            selected.add(key);
            tick.setChecked(true);
        }
        final String group = entry.group == null ? "" : entry.group;
        updateGroupSelection(group);
    }

    /** The checked members of a group, or every member when none is checked. */
    private List<GgSavedLists.Entry> targetsOf(List<GgSavedLists.Entry> members) {
        final List<GgSavedLists.Entry> checked = new ArrayList<GgSavedLists.Entry>();
        for (int i = 0; i < members.size(); i++) {
            final GgSavedLists.Entry member = members.get(i);
            if (member != null && selected.contains(key(member))) checked.add(member);
        }
        return checked.isEmpty() ? members : checked;
    }

    private boolean allSelected(List<GgSavedLists.Entry> members) {
        for (int i = 0; i < members.size(); i++) {
            if (members.get(i) != null && !selected.contains(key(members.get(i)))) return false;
        }
        return true;
    }

    private boolean allFrozen(List<GgSavedLists.Entry> members) {
        for (int i = 0; i < members.size(); i++) {
            if (members.get(i) != null && !members.get(i).frozen) return false;
        }
        return true;
    }

    /** Refreshes the counter of the header of a group. */
    private void updateGroupSelection(String group) {
        final TextView view = groupCountViews.get(group == null ? "" : group);
        if (view == null) return;
        final List<GgSavedLists.Entry> members = membersOf(group == null ? "" : group);
        int count = 0;
        for (int i = 0; i < members.size(); i++) {
            if (members.get(i) != null && selected.contains(key(members.get(i)))) count++;
        }
        view.setText(count + " / " + members.size() + " SELECTED");
    }

    /**
     * The members of one group of the current list.
     *
     * The store is read once per call, so the panel never keeps a stale
     * copy of it in a field.
     */
    private List<GgSavedLists.Entry> membersOf(String group) {
        final List<GgSavedLists.Entry> out = new ArrayList<GgSavedLists.Entry>();
        final GgSavedLists.Store store = GgSavedLists.loadStore(context);
        for (int i = 0; i < store.entries.size(); i++) {
            final GgSavedLists.Entry entry = store.entries.get(i);
            if (entry == null) continue;
            final String id = entry.list == null ? GgSavedLists.DEFAULT_LIST_ID : entry.list;
            if (!id.equals(listId)) continue;
            final String label = entry.group == null ? "" : entry.group;
            if (!label.equals(group == null ? "" : group)) continue;
            out.add(entry);
        }
        return out;
    }

    /* --------------------------------------------------------------- filter */

    /** Applies the search, the filter and the sort to a list of entries. */
    private List<GgSavedLists.Entry> filter(List<GgSavedLists.Entry> entries) {
        final List<GgSavedLists.Entry> out = new ArrayList<GgSavedLists.Entry>();
        if (entries == null) return out;
        for (int i = 0; i < entries.size(); i++) {
            final GgSavedLists.Entry entry = entries.get(i);
            if (entry == null) continue;
            if (filterMode == FILTER_FROZEN && !entry.frozen) continue;
            if (filterMode == FILTER_WATCH && !entry.watch) continue;
            if (query.length() > 0 && !matches(entry, query)) continue;
            out.add(entry);
        }
        Collections.sort(out, new Comparator<GgSavedLists.Entry>() {
            public int compare(GgSavedLists.Entry a, GgSavedLists.Entry b) {
                switch (sortMode) {
                    case SORT_ADDRESS_DESC:
                        return a.address < b.address ? 1 : (a.address > b.address ? -1 : 0);
                    case SORT_NAME: {
                        final String left = a.label == null ? "" : a.label;
                        final String right = b.label == null ? "" : b.label;
                        return left.compareToIgnoreCase(right);
                    }
                    case SORT_TYPE: {
                        final int byType = typeOf(a).compareTo(typeOf(b));
                        return byType != 0 ? byType
                                : (a.address < b.address ? -1 : (a.address > b.address ? 1 : 0));
                    }
                    case SORT_GROUP: {
                        final String left = a.group == null ? "" : a.group;
                        final String right = b.group == null ? "" : b.group;
                        final int byGroup = left.compareToIgnoreCase(right);
                        return byGroup != 0 ? byGroup
                                : (a.address < b.address ? -1 : (a.address > b.address ? 1 : 0));
                    }
                    default:
                        return a.address < b.address ? -1 : (a.address > b.address ? 1 : 0);
                }
            }
        });
        return out;
    }

    /** Does the entry match the search text? */
    private boolean matches(GgSavedLists.Entry entry, String needle) {
        if (entry == null) return false;
        if (entry.label != null && entry.label.toLowerCase(Locale.US).contains(needle)) return true;
        if (entry.addressHex().toLowerCase(Locale.US).contains(needle)) return true;
        if (entry.value != null && entry.value.toLowerCase(Locale.US).contains(needle)) return true;
        if (entry.group != null && entry.group.toLowerCase(Locale.US).contains(needle)) return true;
        if (typeOf(entry).contains(needle)) return true;
        return false;
    }

    /** The name of the current sort order. */
    private String sortName() {
        switch (sortMode) {
            case SORT_ADDRESS_DESC:
                return "ADDRESS DESC";
            case SORT_NAME:
                return "NAME";
            case SORT_TYPE:
                return "TYPE";
            case SORT_GROUP:
                return "GROUP";
            default:
                return "ADDRESS";
        }
    }

    /** The name of the current filter. */
    private String filterName() {
        switch (filterMode) {
            case FILTER_FROZEN:
                return "FROZEN";
            case FILTER_WATCH:
                return "WATCHED";
            default:
                return "ALL";
        }
    }

    /* --------------------------------------------------------------- helpers */

    private String key(GgSavedLists.Entry entry) {
        if (entry == null) return "";
        return entry.key();
    }

    private String typeOf(GgSavedLists.Entry entry) {
        if (entry == null || entry.type == null || entry.type.trim().length() == 0) return "dword";
        return entry.type.trim().toLowerCase(Locale.US);
    }

    private String packageOf(GgSavedLists.Entry entry) {
        if (entry != null && entry.packageName != null && entry.packageName.length() > 0) {
            return entry.packageName;
        }
        return targetPackage == null ? "" : targetPackage;
    }

    /** The value of an entry, in hex when the entry asks for it. */
    private String displayValue(GgSavedLists.Entry entry) {
        if (entry == null) return "";
        return hexAware(entry.value, typeOf(entry), entry.hex);
    }

    /**
     * The hex view of a value.
     *
     * The float and the double stay decimal: a hex float is not readable.
     */
    private String hexAware(String value, String type, boolean hex) {
        if (value == null) return "";
        if (!hex || !hexMode(type)) return value;
        try {
            final long number = Long.parseLong(value.trim());
            final int width = GgMemValues.width(type);
            final long mask = width >= 8 ? -1L : ((1L << (width * 8)) - 1L);
            return "0x" + Long.toHexString(number & mask).toUpperCase(Locale.US);
        } catch (Throwable ignored) {
            return value;
        }
    }

    private boolean hexMode(String type) {
        return "byte".equals(type) || "word".equals(type) || "dword".equals(type)
                || "qword".equals(type);
    }

    /** Reads the value one address holds right now. */
    private void readValueAt(final long address, final String type, final ValueCallback callback) {
        if (bridge == null) {
            setStatus("BRIDGE OFFLINE", UiTheme.warning());
            return;
        }
        bg.run(new Runnable() {
            public void run() {
                final byte[] block = bridge.readBlock(targetPackage == null ? "" : targetPackage,
                        address, GgMemValues.width(type));
                final String value = block == null ? ""
                        : GgMemValues.format(block, 0, type);
                main.post(new Runnable() {
                    public void run() {
                        if (value.length() == 0) {
                            setStatus("THE ADDRESS COULD NOT BE READ", UiTheme.warning());
                            return;
                        }
                        if (callback != null) callback.onValue(value);
                    }
                });
            }
        });
    }

    /** The callback of a value that was read from the target. */
    private interface ValueCallback {
        void onValue(String value);
    }

    /** Parses an address that can be hex or decimal. */
    private long parseAddress(String text) {
        return GgTemplate.parseAddress(text);
    }

    /** Shows a message in the panel and in the scanner line. */
    private void setStatus(String message, int color) {
        ui.setStatus(status, message, color);
        if (statusSink != null) {
            try {
                statusSink.onStatus(message, color);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * The check box of a row.
     *
     * No stock widget: the square is drawn, so it looks like the rest of the
     * Guardian and it never brings a system tint with it.
     */
    private final class Tick extends FrameLayout {
        private final TextView mark = ui.text("✓", 11f, UiTheme.onAccent(), true);
        private boolean checked;

        Tick(boolean checked) {
            super(context);
            this.checked = checked;
            mark.setGravity(Gravity.CENTER);
            addView(mark, new FrameLayout.LayoutParams(-1, -1));
            paint();
        }

        boolean isChecked() {
            return checked;
        }

        void setChecked(boolean value) {
            checked = value;
            paint();
        }

        private void paint() {
            final int accent = UiTheme.selectedAccent(context);
            GradientDrawable shape = new GradientDrawable();
            shape.setCornerRadius(ui.dp(7));
            shape.setStroke(ui.dp(1), checked ? UiTheme.accentInk(accent) : UiTheme.chipStroke());
            shape.setColor(checked ? UiTheme.accentFill(accent) : UiTheme.chipBg());
            setBackground(new RippleDrawable(
                    android.content.res.ColorStateList.valueOf(UiTheme.rippleSoft()), shape, null));
            mark.setVisibility(checked ? View.VISIBLE : View.INVISIBLE);
        }
    }

    /** Small helper that draws the shared Yinetsu look. */
    private static final class Ui {
        private final Context c;
        private final float d;

        Ui(Context context, float density) {
            this.c = context;
            this.d = density;
        }

        int dp(float value) {
            return (int) (value * d + 0.5f);
        }

        TextView text(String value, float size, int color, boolean bold) {
            TextView view = new TextView(c);
            view.setText(value);
            view.setTextSize(size);
            view.setTextColor(color);
            view.setGravity(Gravity.CENTER_VERTICAL);
            if (bold) view.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            return view;
        }

        EditText edit(String hint, float size) {
            EditText edit = new EditText(c);
            edit.setHint(hint);
            edit.setHintTextColor(UiTheme.textMuted());
            edit.setTextColor(UiTheme.textPrimary());
            edit.setTextSize(size);
            edit.setSingleLine(true);
            edit.setFocusable(true);
            edit.setFocusableInTouchMode(true);
            edit.setClickable(true);
            edit.setSelectAllOnFocus(false);
            edit.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                    | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            edit.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                    | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN);
            UiTheme.applyEditTextAccent(edit, c);
            edit.setTypeface(Typeface.MONOSPACE);
            edit.setOnClickListener(new View.OnClickListener() {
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
            GradientDrawable background = new GradientDrawable();
            background.setColor(UiTheme.chipBg());
            background.setCornerRadius(dp(12));
            background.setStroke(dp(1), UiTheme.chipStroke());
            edit.setBackground(background);
            edit.setPadding(dp(12), dp(8), dp(12), dp(8));
            return edit;
        }

        TextView fieldLabel(String label) {
            TextView view = text(label, 9.5f, UiTheme.textMuted(), true);
            view.setLetterSpacing(0.04f);
            return view;
        }

        void applyCompactButtonShape(TextView view, boolean primary) {
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(primary ? UiTheme.accentFill(UiTheme.selectedAccent(c)) : UiTheme.chipBg());
            shape.setCornerRadius(dp(6));
            shape.setStroke(dp(1), primary
                    ? UiTheme.accentInk(UiTheme.selectedAccent(c)) : UiTheme.chipStroke());
            view.setBackground(new RippleDrawable(
                    android.content.res.ColorStateList.valueOf(UiTheme.rippleSoft()), shape, null));
            view.setGravity(Gravity.CENTER);
            view.setTextColor(primary ? UiTheme.onAccent() : UiTheme.textPrimary());
            view.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            view.setIncludeFontPadding(true);
            view.setSingleLine(true);
            view.setMaxLines(1);
            view.setAlpha(1f);
            view.setVisibility(View.VISIBLE);
            view.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        }

        TextView selectField(String value) {
            TextView view = text(value, 14f, UiTheme.textPrimary(), true);
            view.setGravity(Gravity.CENTER_VERTICAL);
            view.setPadding(dp(16), dp(10), dp(16), dp(10));
            view.setMinHeight(dp(56));
            GradientDrawable background = new GradientDrawable();
            background.setColor(UiTheme.chipBg());
            background.setCornerRadius(dp(14));
            background.setStroke(dp(1), UiTheme.chipStroke());
            view.setBackground(new RippleDrawable(
                    android.content.res.ColorStateList.valueOf(UiTheme.rippleSoft()), background, null));
            view.setClickable(true);
            view.setFocusable(true);
            return view;
        }

        TextView chip(String label, boolean primary) {
            TextView view = text(label, 11f, primary ? UiTheme.onAccent() : UiTheme.textPrimary(), true);
            // Keep chip labels on the normal TextView text pipeline, but isolate
            // the clickable chip in a hardware layer for overlay-window rendering.
            // Do not replace or custom-paint TextView glyphs here.
            view.setLayerType(View.LAYER_TYPE_HARDWARE, null);
            view.setGravity(Gravity.CENTER);
            view.setPadding(dp(14), dp(11), dp(14), dp(11));
            view.setSingleLine(true);
            view.setMaxLines(1);
            view.setIncludeFontPadding(false);
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(primary ? UiTheme.accentFill(UiTheme.selectedAccent(c)) : UiTheme.chipBg());
            shape.setCornerRadius(dp(12));
            shape.setStroke(dp(1), primary ? UiTheme.accentInk(UiTheme.selectedAccent(c)) : UiTheme.chipStroke());
            view.setBackground(new RippleDrawable(
                    android.content.res.ColorStateList.valueOf(UiTheme.rippleSoft()), shape, null));
            view.setOnTouchListener(new View.OnTouchListener() {
                public boolean onTouch(View v, android.view.MotionEvent event) {
                    if (event.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                        v.animate().scaleX(.96f).scaleY(.96f).setDuration(90).start();
                    } else if (event.getAction() == android.view.MotionEvent.ACTION_UP) {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120)
                                .setInterpolator(new DecelerateInterpolator(1.6f)).start();
                    }
                    return false;
                }
            });
            return view;
        }

        LinearLayout cardBox() {
            LinearLayout card = new LinearLayout(c);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(14), dp(14), dp(14), dp(14));
            GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
            background.setCornerRadius(dp(16));
            background.setStroke(dp(1), UiTheme.hairline());
            card.setBackground(background);
            return card;
        }

        LinearLayout cardHead(String title, String subtitle, String action, final Runnable runnable) {
            LinearLayout head = new LinearLayout(c);
            head.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout labels = new LinearLayout(c);
            labels.setOrientation(LinearLayout.VERTICAL);
            labels.addView(text(title, 13, UiTheme.textPrimary(), true));
            if (subtitle != null) labels.addView(text(subtitle, 9f, UiTheme.textMuted(), false));
            head.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
            if (action != null && runnable != null) {
                TextView button = chip(action, false);
                button.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        runnable.run();
                    }
                });
                head.addView(button, new LinearLayout.LayoutParams(-2, dp(50)));
            }
            head.setLayoutParams(lp(-1, -2, 0, 0, 0, 8));
            return head;
        }

        LinearLayout.LayoutParams lp(int width, int height, int left, int top, int right, int bottom) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, height);
            params.setMargins(dp(left), dp(top), dp(right), dp(bottom));
            return params;
        }

        void setStatus(TextView status, String message, int color) {
            if (status == null) return;
            status.setText(message);
            status.setTextColor(color);
        }
    }
}
