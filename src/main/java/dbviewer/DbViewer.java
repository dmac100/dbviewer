package dbviewer;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.SashForm;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.graphics.GC;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.MessageBox;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;

/** Main application window: menu bar, schema table tree, query tabs and status bar. */
public final class DbViewer {

    private final Display display;
    private final Shell shell;
    private final DatabaseService database = new DatabaseService();
    private final TabWorkspace tabs;

    private Tree tableTree;
    private Text tableFilter;
    private Button runButton;
    private Button stopButton;
    private Label connectionLabel;
    private Label statusLabel;
    private Composite statusBar;

    private MenuItem disconnectMenuItem;
    private Menu tableContextMenu;
    private MenuItem closeTabMenuItem;
    private MenuItem runMenuItem;
    private MenuItem stopMenuItem;
    private MenuItem exportCsvMenuItem;
    private MenuItem refreshMenuItem;

    /** Only one query runs at a time; both flags are accessed on the UI thread. */
    private volatile boolean queryRunning;
    private volatile QueryCancel activeCancel;

    private Font monoFont;
    private Font boldTreeFont;
    private TreeIcons treeIcons;
    private List<TableInfo> allTables = List.of();
    /** Optional database spec passed on the command line. */
    private final String startupDatabase;
    private List<TableInfo> visibleTables = List.of();
    private String defaultDatabase;
    private boolean defaultDatabaseIsSchema;
    /** Foreign-key choices made without a constraint, kept until the connection changes. */
    private final Map<String, ForeignKeyReference> rememberedForeignKeys = new HashMap<>();
    private String connectionText = "Not connected";
    private String statusText = "";

    public DbViewer(Display display) {
        this(display, null);
    }

    public DbViewer(Display display, String startupDatabase) {
        this.startupDatabase = startupDatabase;
        this.display = display;
        this.shell = new Shell(display);
        shell.setText("DB Viewer");
        shell.setSize(1150, 760);
        shell.setLayout(new GridLayout(1, false));

        FontData fontData = display.getSystemFont().getFontData()[0];
        fontData.setName("Monospace");
        fontData.setStyle(SWT.NORMAL);
        monoFont = new Font(display, fontData);
        FontData boldFontData = display.getSystemFont().getFontData()[0];
        boldFontData.setStyle(SWT.BOLD);
        boldTreeFont = new Font(display, boldFontData);
        treeIcons = new TreeIcons(display);

        shell.addListener(SWT.Dispose, e -> {
            QueryCancel cancel = activeCancel;
            if (cancel != null) {
                cancel.cancel();
            }
            database.disconnect();
            if (monoFont != null && !monoFont.isDisposed()) {
                monoFont.dispose();
            }
            if (boldTreeFont != null && !boldTreeFont.isDisposed()) {
                boldTreeFont.dispose();
            }
            if (treeIcons != null) {
                treeIcons.dispose();
            }
        });

        createMenuBar();

        SashForm outer = new SashForm(shell, SWT.HORIZONTAL);
        outer.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        createLeftPane(outer);

        Composite workPane = new Composite(outer, SWT.NONE);
        workPane.setLayout(new GridLayout(1, false));
        createQueryToolbar(workPane);
        tabs = new TabWorkspace(this, workPane);
        tabs.newTab();
        outer.setWeights(new int[] {22, 78});

        createStatusBar();
    }

    public static void main(String[] args) {
        String startup = null;
        for (String arg : args) {
            if (arg == null || arg.isBlank()) {
                continue;
            }
            if (arg.startsWith("-")) {
                continue;
            }
            startup = arg;
            break;
        }
        Display display = new Display();
        CrashDialog.install(display);
        try {
            new DbViewer(display, startup).run();
        } finally {
            if (!display.isDisposed()) {
                display.dispose();
            }
        }
    }

    /** Opens the window, runs the SWT event loop, and exits when the window closes. */
    public void run() {
        updateConnectionUi();
        setStatus("Ready. Connect to a database to begin.", false);
        shell.open();
        if (startupDatabase != null && !startupDatabase.isBlank()) {
            try {
                connectStartup(startupDatabase);
            } catch (RuntimeException | Error e) {
                CrashDialog.report(display, e);
            }
        }
        while (!shell.isDisposed()) {
            try {
                if (!display.readAndDispatch()) {
                    display.sleep();
                }
            } catch (RuntimeException | Error e) {
                CrashDialog.report(display, e);
            }
        }
        if (!display.isDisposed()) {
            display.dispose();
        }
        // Closing the window is an application exit, not just the end of the event loop.
        System.exit(0);
    }

    private void createMenuBar() {
        Menu bar = new Menu(shell, SWT.BAR);
        shell.setMenuBar(bar);

        Menu fileMenu = new Menu(shell, SWT.DROP_DOWN);
        MenuItem fileHeader = new MenuItem(bar, SWT.CASCADE);
        fileHeader.setText("File");
        fileHeader.setMenu(fileMenu);
        menuAction(fileMenu, "Connect...\tCtrl+O", SWT.CONTROL | 'O', this::connect);
        disconnectMenuItem = menuAction(fileMenu, "Disconnect", 0, this::disconnect);
        new MenuItem(fileMenu, SWT.SEPARATOR);
        menuAction(fileMenu, "Exit\tCtrl+Q", SWT.CONTROL | 'Q', shell::close);

        Menu queryMenu = new Menu(shell, SWT.DROP_DOWN);
        MenuItem queryHeader = new MenuItem(bar, SWT.CASCADE);
        queryHeader.setText("Query");
        queryHeader.setMenu(queryMenu);
        menuAction(queryMenu, "New Tab\tCtrl+T", SWT.CONTROL | 'T', this::newTab);
        closeTabMenuItem = menuAction(queryMenu, "Close Tab\tCtrl+W", SWT.CONTROL | 'W', this::closeActiveTab);
        new MenuItem(queryMenu, SWT.SEPARATOR);
        runMenuItem = menuAction(queryMenu, "Run Query\tF5", SWT.F5, this::runQuery);
        stopMenuItem = menuAction(queryMenu, "Stop Query", 0, this::stopQuery);
        new MenuItem(queryMenu, SWT.SEPARATOR);
        exportCsvMenuItem = menuAction(queryMenu, "Export Results as CSV...", 0, this::exportResultsCsv);
        refreshMenuItem = menuAction(queryMenu, "Refresh Tables\tCtrl+R", SWT.CONTROL | 'R', this::refreshTables);
        menuAction(queryMenu, "Clear Results", 0, this::clearResultsUi);
        menuAction(queryMenu, "Clear Editor", 0, this::clearEditor);

        Menu helpMenu = new Menu(shell, SWT.DROP_DOWN);
        MenuItem helpHeader = new MenuItem(bar, SWT.CASCADE);
        helpHeader.setText("Help");
        helpHeader.setMenu(helpMenu);
        menuAction(helpMenu, "About", 0, this::about);
    }

    private MenuItem menuAction(Menu menu, String text, int accelerator, Runnable action) {
        MenuItem item = new MenuItem(menu, SWT.PUSH);
        item.setText(text);
        if (accelerator != 0) {
            item.setAccelerator(accelerator);
        }
        item.addListener(SWT.Selection, e -> action.run());
        return item;
    }

    private void createLeftPane(Composite parent) {
        Composite pane = new Composite(parent, SWT.NONE);
        pane.setLayout(new GridLayout(1, false));

        Label header = new Label(pane, SWT.NONE);
        header.setText("Tables by schema");
        header.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, false, false));

        Composite filterRow = new Composite(pane, SWT.NONE);
        filterRow.setLayout(new GridLayout(2, false));
        filterRow.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        tableFilter = new Text(filterRow, SWT.BORDER | SWT.SEARCH);
        tableFilter.setMessage("Filter tables...");
        tableFilter.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        tableFilter.addListener(SWT.Modify, e -> populateTableList());

        Button refreshButton = new Button(filterRow, SWT.PUSH);
        refreshButton.setText("Refresh");
        refreshButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, false, false));
        refreshButton.addListener(SWT.Selection, e -> loadTables());

        tableTree = new Tree(pane, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL | SWT.H_SCROLL);
        tableTree.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        // TreeItem has no tooltip API in this SWT version, so show the hovered item's info
        // on the tree control itself.
        tableTree.addListener(SWT.MouseMove, e -> {
            TreeItem hovered = tableTree.getItem(new Point(e.x, e.y));
            String tooltip = hovered == null ? null : (String) hovered.getData("tooltip");
            tableTree.setToolTipText(tooltip == null ? "" : tooltip);
        });
        // SWT does not move the selection on right-click, so do it before the context menu opens.
        tableTree.addListener(SWT.MouseDown, e -> {
            if (e.button == 3) {
                TreeItem clicked = tableTree.getItem(new Point(e.x, e.y));
                if (clicked != null) {
                    tableTree.setSelection(new TreeItem[] {clicked});
                }
            }
        });
        tableTree.addListener(SWT.DefaultSelection, e -> {
            if (e.item instanceof TreeItem item && item.getItemCount() > 0) {
                boolean expand = !item.getExpanded();
                if (expand && item.getData("table") instanceof TableInfo table
                        && !Boolean.TRUE.equals(item.getData("columnsLoaded"))) {
                    loadColumns(item, table);
                }
                item.setExpanded(expand);
            }
        });
        tableTree.addListener(SWT.Expand, e -> {
            if (e.item instanceof TreeItem item
                    && item.getData("table") instanceof TableInfo table
                    && !Boolean.TRUE.equals(item.getData("columnsLoaded"))) {
                loadColumns(item, table);
            }
        });
        createTableContextMenu();
    }

    private void createTableContextMenu() {
        tableContextMenu = new Menu(tableTree);
        tableTree.setMenu(tableContextMenu);
        tableContextMenu.addListener(SWT.Show, e -> rebuildTableContextMenu());
    }

    /** Rebuilds the menu so "Use as default" only exists for a real catalog or schema group. */
    private void rebuildTableContextMenu() {
        for (MenuItem item : tableContextMenu.getItems()) {
            item.dispose();
        }
        TreeItem group = selectedDatabaseGroup();
        String scope = group == null ? null : (String) group.getData("databaseScope");
        if (database.isConnected() && !queryRunning && scope != null && !scope.isBlank()) {
            menuAction(tableContextMenu, "Use as default", 0, this::useSelectedDatabaseAsDefault);
            new MenuItem(tableContextMenu, SWT.SEPARATOR);
        }
        menuAction(tableContextMenu, "Select All", 0, this::selectAll);
        new MenuItem(tableContextMenu, SWT.SEPARATOR);
        menuAction(tableContextMenu, "Refresh Tables", 0, this::refreshTables);
    }

    private TreeItem selectedDatabaseGroup() {
        TreeItem[] selection = tableTree.getSelection();
        if (selection.length != 1 || selection[0].getParentItem() != null) {
            return null;
        }
        return selection[0];
    }

    /** Marks the selected database as bold and selects it for unqualified query table names. */
    private void useSelectedDatabaseAsDefault() {
        TreeItem group = selectedDatabaseGroup();
        if (group == null || !database.isConnected()) {
            return;
        }
        String scope = (String) group.getData("databaseScope");
        if (scope == null || scope.isBlank()) {
            return;
        }
        boolean schema = Boolean.TRUE.equals(group.getData("databaseIsSchema"));
        try {
            database.useDatabase(scope, schema);
            defaultDatabase = scope;
            defaultDatabaseIsSchema = schema;
            applyDefaultDatabaseFont();
            setStatus("Using " + scope + " as the default for queries.", false);
        } catch (SQLException e) {
            reportError("Could not select the default database", e);
            setStatus("Could not select " + scope + ": " + messageOf(e), true);
        }
    }

    private void applyDefaultDatabaseFont() {
        for (TreeItem group : tableTree.getItems()) {
            boolean isDefault = defaultDatabase != null
                    && defaultDatabase.equalsIgnoreCase((String) group.getData("databaseScope"))
                    && defaultDatabaseIsSchema == Boolean.TRUE.equals(
                            group.getData("databaseIsSchema"));
            group.setFont(isDefault ? boldTreeFont : null);
        }
    }

    private void createQueryToolbar(Composite parent) {
        Composite toolbar = new Composite(parent, SWT.NONE);
        toolbar.setLayout(new GridLayout(5, false));
        toolbar.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        Label header = new Label(toolbar, SWT.NONE);
        header.setText("SQL Query");
        header.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        Button newTabButton = new Button(toolbar, SWT.PUSH);
        newTabButton.setText("New Tab");
        newTabButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, false, false));
        newTabButton.addListener(SWT.Selection, e -> newTab());

        runButton = new Button(toolbar, SWT.PUSH);
        runButton.setText("Run Query  (Ctrl+Enter)");
        runButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, false, false));
        runButton.addListener(SWT.Selection, e -> runQuery());

        stopButton = new Button(toolbar, SWT.PUSH);
        stopButton.setText("Stop Query");
        stopButton.setToolTipText("Stop the query that is currently running");
        stopButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, false, false));
        stopButton.setEnabled(false);
        stopButton.addListener(SWT.Selection, e -> stopQuery());

        Button clearButton = new Button(toolbar, SWT.PUSH);
        clearButton.setText("Clear");
        clearButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, false, false));
        clearButton.addListener(SWT.Selection, e -> clearEditor());
    }

    private void newTab() {
        tabs.newTab();
    }

    private void closeActiveTab() {
        tabs.closeActiveTab();
    }

    private QueryTab activeTab() {
        return tabs.activeTab();
    }

    private void createStatusBar() {
        statusBar = new Composite(shell, SWT.NONE);
        statusBar.setLayout(new GridLayout(2, false));
        statusBar.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        connectionLabel = new Label(statusBar, SWT.BORDER);
        connectionLabel.setLayoutData(statusCellData());
        statusLabel = new Label(statusBar, SWT.BORDER);
        statusLabel.setLayoutData(statusCellData());
        statusBar.addListener(SWT.Resize, e -> refreshStatusText());
    }

    /** A cell with no natural width: both labels share the bar and are ellipsized on resize. */
    private static GridData statusCellData() {
        GridData data = new GridData(SWT.FILL, SWT.CENTER, true, false);
        data.widthHint = 0;
        data.minimumWidth = 0;
        return data;
    }

    private void refreshStatusText() {
        if (statusLabel == null || statusLabel.isDisposed() || statusBar == null) {
            return;
        }
        int width = Math.max(60, statusBar.getSize().x / 2 - 10);
        GC gc = new GC(statusBar);
        try {
            gc.setFont(display.getSystemFont());
            connectionLabel.setText(ellipsize(gc, connectionText, width));
            statusLabel.setText(ellipsize(gc, statusText, width));
        } finally {
            gc.dispose();
        }
        connectionLabel.setToolTipText(connectionText);
        statusLabel.setToolTipText(statusText);
    }

    private static String ellipsize(GC gc, String text, int width) {
        if (text == null) {
            return "";
        }
        if (gc.textExtent(text).x <= width) {
            return text;
        }
        String shortened = text;
        while (shortened.length() > 1 && gc.textExtent(shortened + "…").x > width) {
            shortened = shortened.substring(0, shortened.length() - 1);
        }
        return shortened + "…";
    }

    /** Connects to a database given on the command line, prompting if credentials are needed. */
    private void connectStartup(String spec) {
        ConnectionProfile profile = profileFromSpec(spec);
        try {
            database.connect(profile);
            rememberedForeignKeys.clear();
            defaultDatabase = null;
            defaultDatabaseIsSchema = false;
            setStatus("Connected to " + profile.name() + ".", false);
            loadTables();
            updateConnectionUi();
            return;
        } catch (SQLException firstError) {
            // The first attempt used no credentials; ask the user for them.
        }
        ConnectionProfile chosen = new ConnectionDialog(shell, spec).open();
        if (chosen == null) {
            updateConnectionUi();
            return;
        }
        try {
            database.connect(chosen);
            rememberedForeignKeys.clear();
            defaultDatabase = null;
            defaultDatabaseIsSchema = false;
            setStatus("Connected to " + chosen.name() + ".", false);
            loadTables();
        } catch (SQLException e) {
            reportError("Connection failed", e);
            setStatus("Connection failed: " + messageOf(e), true);
        }
        updateConnectionUi();
    }

    /** Builds a connection profile from a file path or JDBC URL, detecting the format. */
    static ConnectionProfile profileFromSpec(String spec) {
        String trimmed = spec.trim();
        String url;
        String dbType;
        String driverClass;
        if (trimmed.toLowerCase().startsWith("jdbc:")) {
            url = trimmed;
            String lower = url.toLowerCase();
            if (lower.startsWith("jdbc:sqlite:")) {
                dbType = "SQLite";
                driverClass = "org.sqlite.JDBC";
            } else if (lower.startsWith("jdbc:mysql:")) {
                dbType = "MySQL";
                driverClass = "com.mysql.cj.jdbc.Driver";
            } else if (lower.startsWith("jdbc:postgresql:")) {
                dbType = "PostgreSQL";
                driverClass = "org.postgresql.Driver";
            } else {
                dbType = "Generic JDBC";
                driverClass = "";
            }
        } else {
            url = "jdbc:sqlite:" + trimmed;
            dbType = "SQLite";
            driverClass = "org.sqlite.JDBC";
        }
        String name = dbType;
        return new ConnectionProfile(name, dbType, url, "", "", driverClass);
    }

    private void connect() {
        ConnectionProfile profile = new ConnectionDialog(shell).open();
        if (profile == null) {
            return;
        }
        try {
            database.connect(profile);
            rememberedForeignKeys.clear();
            defaultDatabase = null;
            defaultDatabaseIsSchema = false;
            setStatus("Connected to " + profile.name() + ".", false);
            loadTables();
        } catch (SQLException e) {
            reportError("Connection failed", e);
            setStatus("Connection failed: " + messageOf(e), true);
        }
        updateConnectionUi();
    }

    private void disconnect() {
        database.disconnect();
        rememberedForeignKeys.clear();
        defaultDatabase = null;
        defaultDatabaseIsSchema = false;
        allTables = List.of();
        populateTableList();
        for (QueryTab tab : tabs.allTabs()) {
            tab.clearResults();
        }
        setStatus("Disconnected.", false);
        updateConnectionUi();
    }

    private void refreshTables() {
        loadTables();
    }

    private void loadTables() {
        if (!database.isConnected()) {
            allTables = List.of();
            populateTableList();
            return;
        }
        try {
            allTables = database.listTables();
            populateTableList();
            setStatus("Loaded " + allTables.size() + " table(s)/view(s).", false);
        } catch (SQLException e) {
            reportError("Could not load tables", e);
            setStatus("Could not load tables: " + messageOf(e), true);
        }
    }

    private void populateTableList() {
        String filter = tableFilter.getText().trim().toLowerCase();
        visibleTables = allTables.stream()
                .filter(t -> filter.isEmpty()
                        || t.name().toLowerCase().contains(filter)
                        || t.schema().toLowerCase().contains(filter))
                .toList();

        // Databases that expose schemas (PostgreSQL) group by schema; those that don't
        // (MySQL, SQLite) group by catalog instead.
        boolean groupBySchema = allTables.stream().anyMatch(t -> !t.schema().isBlank());
        Map<String, List<TableInfo>> grouped = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (TableInfo table : visibleTables) {
            grouped.computeIfAbsent(groupLabel(table, groupBySchema), key -> new ArrayList<>()).add(table);
        }

        tableTree.removeAll();
        for (Map.Entry<String, List<TableInfo>> entry : grouped.entrySet()) {
            TableInfo first = entry.getValue().get(0);
            String scope = groupBySchema ? first.schema() : first.catalog();
            TreeItem groupItem = new TreeItem(tableTree, SWT.NONE);
            groupItem.setText(entry.getKey() + "  (" + entry.getValue().size() + ")");
            groupItem.setImage(treeIcons.forGroup());
            groupItem.setData("tooltip", groupBySchema ? "Schema" : "Database");
            groupItem.setData("databaseScope", scope.isBlank() ? null : scope);
            groupItem.setData("databaseIsSchema", groupBySchema);
            for (TableInfo table : entry.getValue()) {
                TreeItem tableItem = new TreeItem(groupItem, SWT.NONE);
                tableItem.setText(table.name());
                tableItem.setImage(treeIcons.forTable(table));
                if (!table.type().isBlank()) {
                    tableItem.setData("tooltip", table.type());
                }
                tableItem.setData("table", table);
                tableItem.setData("columnsLoaded", Boolean.FALSE);
                new TreeItem(tableItem, SWT.NONE).setText("Loading columns...");
            }
            groupItem.setExpanded(false);
        }
        applyDefaultDatabaseFont();
    }

    /** Replaces the placeholder under a table item with its JDBC column metadata. */
    private void loadColumns(TreeItem item, TableInfo table) {
        boolean expanded = item.getExpanded();
        item.removeAll();
        try {
            List<ColumnInfo> columns = database.listColumns(table);
            if (columns.isEmpty()) {
                new TreeItem(item, SWT.NONE).setText("(no columns)");
            }
            for (ColumnInfo column : columns) {
                TreeItem columnItem = new TreeItem(item, SWT.NONE);
                columnItem.setText(column.name());
                columnItem.setImage(treeIcons.forColumn(column));
                StringBuilder tooltip = new StringBuilder(column.type());
                if (column.primaryKey()) {
                    if (tooltip.length() > 0) {
                        tooltip.append(", ");
                    }
                    tooltip.append("primary key");
                }
                if (tooltip.length() > 0) {
                    columnItem.setData("tooltip", tooltip.toString());
                }
                columnItem.setData("column", column);
                columnItem.setData("table", table);
            }
        } catch (SQLException e) {
            new TreeItem(item, SWT.NONE).setText("(could not load columns)");
            reportError("Could not load columns for " + table.name(), e);
        }
        item.setData("columnsLoaded", Boolean.TRUE);
        item.setExpanded(expanded);
    }

    private static String groupLabel(TableInfo table, boolean groupBySchema) {
        String group = groupBySchema ? table.schema() : table.catalog();
        if (!group.isBlank()) {
            return group;
        }
        String fallback = groupBySchema ? table.catalog() : table.schema();
        return fallback.isBlank() ? "(default)" : fallback;
    }

    /** "Select All": run a SELECT that shows every row of each chosen table. */
    private void selectAll() {
        if (!database.isConnected()) {
            showInfo("Connect to a database first.");
            return;
        }
        List<TableInfo> targets = new ArrayList<>();
        for (TreeItem item : tableTree.getSelection()) {
            if (item.getData("table") instanceof TableInfo table) {
                targets.add(table);
            }
        }
        for (int i = 0; i < targets.size(); i++) {
            runTableQuery(targets.get(i), i > 0);
        }
    }

    private void runTableQuery(TableInfo table, boolean newTab) {
        if (newTab) {
            newTab();
        }
        QueryTab tab = activeTab();
        if (tab == null) {
            return;
        }
        String sql = "SELECT * FROM " + table.qualifiedName(database.profile().dbType());
        tab.insertQuery(sql);
        tab.runAll();
    }

    /** Finds declared foreign keys first, then remembered choices, then likely target tables. */
    ForeignKeyLookup foreignKeyLookup(QueryResult.SourceTable source, String column) {
        if (source == null || source.table().isBlank() || column == null || column.isBlank()) {
            return new ForeignKeyLookup(List.of(), false, false);
        }
        TableInfo table = new TableInfo(source.catalog(), source.schema(), source.table(), "TABLE");
        List<ForeignKeyReference> declared = List.of();
        try {
            declared = database.importedKeys(table).stream()
                    .filter(ref -> ref.hasColumn(column)).toList();
        } catch (SQLException ignored) {
            // Some drivers expose no constraint metadata; fall back to name matching.
        }
        if (!declared.isEmpty()) {
            return new ForeignKeyLookup(declared, false, false);
        }
        ForeignKeyReference remembered = rememberedForeignKeys.get(foreignKeyKey(source, column));
        if (remembered != null) {
            return new ForeignKeyLookup(List.of(remembered), false, true);
        }
        try {
            return new ForeignKeyLookup(database.candidateReferences(table, column), true, false);
        } catch (SQLException e) {
            setStatus("Could not read table metadata: " + messageOf(e), true);
            return new ForeignKeyLookup(List.of(), false, false);
        }
    }

    /** Opens the rows a foreign-key value points at in a fresh query tab. */
    void openForeignKeyRows(QueryResult.SourceTable source, String column, Object[] row,
            ForeignKeyLookup lookup) {
        if (!database.isConnected()) {
            showInfo("Connect to a database first.");
            return;
        }
        if (lookup.options().isEmpty()) {
            showInfo("No foreign key or matching primary key was found for " + column + ".");
            return;
        }

        ForeignKeyReference target = lookup.options().get(0);
        boolean remember = false;
        if (!lookup.remembered() && (lookup.inferred() || lookup.options().size() > 1)) {
            ConnectionProfile profile = database.profile();
            String dbType = profile == null ? "" : profile.dbType();
            ForeignKeyChoiceDialog dialog = new ForeignKeyChoiceDialog(shell);
            target = dialog.open(column, dbType, lookup.options(), lookup.inferred());
            if (target == null) {
                return;
            }
            remember = dialog.remember();
        }
        if (lookup.inferred() && remember && source != null) {
            rememberedForeignKeys.put(foreignKeyKey(source, column), target);
        }

        try {
            String sql = database.referencedRowsSql(target, source, row);
            tabs.newTab();
            QueryTab tab = activeTab();
            if (tab == null) {
                return;
            }
            tab.insertQuery(sql);
            tab.runAll();
        } catch (SQLException e) {
            reportError("Could not open referenced rows", e);
            setStatus("Could not open referenced rows: " + messageOf(e), true);
        }
    }

    private static String foreignKeyKey(QueryResult.SourceTable source, String column) {
        return (source.catalog() + '\u0000' + source.schema() + '\u0000'
                + source.table() + '\u0000' + column).toLowerCase(Locale.ROOT);
    }

    private void runQuery() {
        QueryTab tab = activeTab();
        if (tab != null) {
            tab.runAll();
        }
    }

    /** Interrupts the query currently running in any tab. */
    private void stopQuery() {
        QueryCancel cancel = activeCancel;
        if (cancel == null) {
            return;
        }
        cancel.cancel();
        stopButton.setEnabled(false);
        stopMenuItem.setEnabled(false);
        setStatus("Stopping query...", false);
    }

    private void exportResultsCsv() {
        QueryTab tab = activeTab();
        if (tab != null) {
            tab.exportCsv();
        }
    }

    void beginQuery(QueryCancel cancel) {
        queryRunning = true;
        activeCancel = cancel;
        if (!shell.isDisposed()) {
            shell.setCursor(display.getSystemCursor(SWT.CURSOR_WAIT));
        }
        updateConnectionUi();
    }

    void endQuery() {
        queryRunning = false;
        activeCancel = null;
        if (!shell.isDisposed()) {
            shell.setCursor(null);
            updateConnectionUi();
        }
    }

    boolean isQueryRunning() {
        return queryRunning;
    }

    private void clearResultsUi() {
        QueryTab tab = activeTab();
        if (tab != null) {
            tab.clearResults();
        }
    }

    private void clearEditor() {
        QueryTab tab = activeTab();
        if (tab != null) {
            tab.clearEditor();
        }
    }

    void updateConnectionUi() {
        boolean connected = database.isConnected();
        connectionText = connected
                ? "Connected: " + database.profile().name() + " — " + database.profile().jdbcUrl()
                : "Not connected";
        refreshStatusText();

        QueryTab tab = activeTab();
        boolean hasTab = tab != null;
        boolean canRun = connected && hasTab && !queryRunning;
        disconnectMenuItem.setEnabled(connected && !queryRunning);
        runMenuItem.setEnabled(canRun);
        stopMenuItem.setEnabled(queryRunning);
        stopButton.setEnabled(queryRunning);
        exportCsvMenuItem.setEnabled(hasTab && tab.hasResults());
        refreshMenuItem.setEnabled(connected && !queryRunning);
        runButton.setEnabled(canRun);
        closeTabMenuItem.setEnabled(tabs.tabCount() > 1);
    }

    void setStatus(String message, boolean error) {
        statusText = message;
        statusLabel.setForeground(display.getSystemColor(error ? SWT.COLOR_RED : SWT.COLOR_BLACK));
        refreshStatusText();
    }

    private void about() {
        showInfo("DB Viewer\n\nSWT + JDBC database viewer.\n"
                + "Collapsed catalog/schema table tree, draggable/splittable query tabs, "
                + "SQL highlighting, Ctrl+Enter for the current statement and result context menus.\n"
                + "Queries can be stopped; results can be exported as CSV (Ctrl+C copies selected "
                + "rows as CSV).\n"
                + "Supports SQLite, MySQL, PostgreSQL and generic JDBC URLs.");
    }

    Display display() {
        return display;
    }

    Shell shell() {
        return shell;
    }

    DatabaseService database() {
        return database;
    }

    Font monoFont() {
        return monoFont;
    }

    void showInfo(String message) {
        MessageBox box = new MessageBox(shell, SWT.ICON_INFORMATION | SWT.OK);
        box.setText("DB Viewer");
        box.setMessage(message);
        box.open();
    }

    /** Shows a warning dialog, used when an action is rejected. */
    void showWarning(String message) {
        MessageBox box = new MessageBox(shell, SWT.ICON_WARNING | SWT.OK);
        box.setText("DB Viewer");
        box.setMessage(message);
        box.open();
    }

    /** Shows a Yes/No confirmation dialog for destructive actions. */
    boolean confirm(String question, String detail) {
        return confirm("Confirm Delete", question, detail);
    }

    /** Shows a Yes/No confirmation dialog with a caller-supplied title. */
    boolean confirm(String title, String question, String detail) {
        MessageBox box = new MessageBox(shell, SWT.ICON_QUESTION | SWT.YES | SWT.NO);
        box.setText(title);
        box.setMessage(question + "\n\n" + detail);
        return box.open() == SWT.YES;
    }

    void reportError(String title, Exception e) {
        e.printStackTrace();
        MessageBox box = new MessageBox(shell, SWT.ICON_ERROR | SWT.OK);
        box.setText(title);
        box.setMessage(messageOf(e));
        box.open();
    }

    static String messageOf(Exception e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
