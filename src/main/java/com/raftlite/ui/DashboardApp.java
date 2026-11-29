package com.raftlite.ui;

import com.raftlite.NodeState;
import com.raftlite.RaftCluster;
import com.raftlite.RaftConfig;
import com.raftlite.RaftNode;
import com.raftlite.monitoring.EventLogger;
import com.raftlite.persistence.DatabaseManager;
import com.raftlite.persistence.PersistenceException;
import com.raftlite.persistence.SimulationRepository;

import java.util.List;
import java.util.Random;

import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Slider;
import javafx.scene.control.Spinner;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputControl;
import javafx.scene.control.TitledPane;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.stage.Stage;
import javafx.util.Duration;

/**
 * JavaFX dashboard for RaftLite.
 *
 * Shows the cluster live, lets the user inject faults with buttons, and
 * displays the event log, statistics and the runs stored in SQLite.
 *
 * Run with {@code mvn javafx:run}. An optional first argument sets the
 * database file (default {@value DatabaseManager#DEFAULT_DATABASE_FILE}).
 */
public final class DashboardApp extends Application {

    private static final int DEFAULT_CLUSTER_SIZE = 5;

    // Database
    private String databaseFile;
    private DatabaseManager database;
    private SimulationRepository repository;
    private PersistenceException startupError;

    // Current run
    private RaftCluster cluster;
    private UiEventBridge bridge;
    private long runId = -1;
    private boolean runSaved;
    private long runStartMillis;
    private int eventsShown;
    private int selectedNodeId = 1;
    private long runSeed;
    private RaftConfig runConfig = RaftConfig.defaults();
    private int writeCounter;

    // Views
    private final ClusterView clusterView = new ClusterView();
    private final EventLogPane eventLog = new EventLogPane();
    private final StatisticsPane statisticsPane = new StatisticsPane();
    private final LogPane logPane = new LogPane();
    private RunHistoryPane historyPane;
    private TabPane tabs;
    private Tab eventLogTab;

    // Controls
    private final ComboBox<Integer> nodeChoice = new ComboBox<>();
    private final ComboBox<Integer> linkFrom = new ComboBox<>();
    private final ComboBox<Integer> linkTo = new ComboBox<>();
    private final ToggleButton heartbeatToggle = new ToggleButton("▶  Run clock");
    private final ComboBox<String> speedChoice = new ComboBox<>();
    private final TextField commandField = new TextField();
    private final Label commandResult = new Label();
    private boolean errorShown;
    private final Spinner<Integer> clusterSize = new Spinner<>(3, 9, DEFAULT_CLUSTER_SIZE);
    private final Button step100 = new Button("+100 ms");
    private final Button step1s = new Button("+1 s");

    // Settings for the next run
    private final CheckBox preVoteBox = new CheckBox("Pre-Vote");
    private final CheckBox checkQuorumBox = new CheckBox("CheckQuorum");
    private final CheckBox stickinessBox = new CheckBox("Leader stickiness");
    private final Slider lossSlider = new Slider(0, 30, 0);
    private final Label lossLabel = new Label();
    private final TextField seedField = new TextField();

    // Scenarios
    private final ComboBox<Scenario> scenarioChoice = new ComboBox<>();
    private final Label scenarioInfo = new Label();

    // Status bar
    private final Label runLabel = new Label();
    private final Label leaderLabel = new Label();
    private final Label termLabel = new Label();
    private final Label timeLabel = new Label();
    private final Label configLabel = new Label();
    private final Label dbLabel = new Label();

    private Timeline refresher;
    private int tick;

    public static void main(String[] args) {
        launch(args);
    }

    // ---------------------------------------------------------------
    // Lifecycle: init() -> start() -> stop()
    // ---------------------------------------------------------------

    @Override
    public void init() {

        List<String> args = getParameters().getRaw();
        databaseFile = args.isEmpty() ? DatabaseManager.DEFAULT_DATABASE_FILE : args.get(0);

        try {
            database = new DatabaseManager(databaseFile);
            repository = new SimulationRepository(database);
        } catch (PersistenceException e) {
            startupError = e;
        }
    }

    @Override
    public void start(Stage stage) {

        if (startupError != null) {
            Dialogs.error("Could not open database " + databaseFile, startupError);
            Platform.exit();
            return;
        }

        historyPane = new RunHistoryPane(repository, id -> id == runId && !runSaved);

        eventLogTab = new Tab("Event log", eventLog);
        tabs = new TabPane(
                eventLogTab,
                new Tab("Replicated logs", logPane),
                new Tab("Statistics", statisticsPane),
                new Tab("Run history (database)", historyPane));
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        tabs.getSelectionModel().selectedItemProperty().addListener((obs, old, tab) -> {
            if (tab != null && tab.getContent() == historyPane) {
                historyPane.reload();
            }
        });

        HBox.setHgrow(clusterView, Priority.ALWAYS);
        HBox top = new HBox(clusterView, buildControls());

        SplitPane split = new SplitPane(top, tabs);
        split.setOrientation(Orientation.VERTICAL);
        split.setDividerPositions(0.58);

        BorderPane root = new BorderPane(split);
        root.setTop(buildHeader());

        clusterView.setOnNodeClicked(this::selectNode);

        Scene scene = new Scene(root, 1320, 920);
        scene.getStylesheets().add(
                DashboardApp.class.getResource("dashboard.css").toExternalForm());
        scene.addEventFilter(KeyEvent.KEY_PRESSED, this::onKey);

        stage.setTitle("RaftLite Dashboard – Raft consensus simulator");
        stage.setMinWidth(1000);
        stage.setMinHeight(700);
        stage.setScene(scene);

        startNewRun(DEFAULT_CLUSTER_SIZE);

        refresher = new Timeline(new KeyFrame(Duration.millis(100), e -> onTick()));
        refresher.setCycleCount(Timeline.INDEFINITE);
        refresher.play();

        stage.show();
    }

    @Override
    public void stop() {

        if (refresher != null) {
            refresher.stop();
        }

        try {
            finishCurrentRun();
        } catch (PersistenceException e) {
            System.err.println("Could not save the last run: " + e.getMessage());
        }

        if (database != null) {
            database.close();
        }
    }

    // ---------------------------------------------------------------
    // Layout
    // ---------------------------------------------------------------

    private HBox buildHeader() {

        Label title = new Label("RaftLite");
        title.getStyleClass().add("app-title");

        Label subtitle = new Label("Raft consensus simulator");
        subtitle.getStyleClass().add("app-subtitle");

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Label[] chips = {runLabel, configLabel, leaderLabel, termLabel, timeLabel, dbLabel};

        title.setMinWidth(Region.USE_PREF_SIZE);

        for (Label label : chips) {
            label.setMinWidth(Region.USE_PREF_SIZE);   // never truncate to "..."
            label.getStyleClass().add("status-chip");
        }

        dbLabel.setTooltip(new Tooltip(new java.io.File(databaseFile).getAbsolutePath()));
        timeLabel.setTooltip(new Tooltip("Virtual time since the run started"));

        HBox header = new HBox(10, title, subtitle, spacer);
        header.getChildren().addAll(chips);
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("header");
        return header;
    }

    private ScrollPane buildControls() {

        // --- Selected node ------------------------------------------
        nodeChoice.setOnAction(e -> {
            if (nodeChoice.getValue() != null) {
                selectNode(nodeChoice.getValue());
            }
        });

        Button elect = button("Force election",
                "Make this node campaign now, skipping Pre-Vote (like an operator command)",
                this::startElection);
        elect.getStyleClass().add("primary");
        Button crash = button("Crash", "Stop this node: it no longer sends or receives", this::crash);
        crash.getStyleClass().add("danger");
        Button recover = button("Recover", "Restart a crashed node as a follower", this::recover);
        Button isolate = button("Isolate", "Cut every link of this node (network partition)", this::isolate);
        Button reconnect = button("Reconnect", "Restore every link of this node", this::reconnect);
        Button expire = button("Expire timer",
                "Fire this node's election timer now: it runs Pre-Vote, which followers of a live leader refuse",
                this::expireTimer);
        Button transfer = button("Make leader",
                "Ask the current leader to hand leadership to this node (TimeoutNow)",
                this::transferHere);

        GridPane nodeButtons = new GridPane();
        nodeButtons.setHgap(6);
        nodeButtons.setVgap(6);
        nodeButtons.add(elect, 0, 0, 2, 1);
        nodeButtons.addRow(1, crash, recover);
        nodeButtons.addRow(2, isolate, reconnect);
        nodeButtons.addRow(3, expire, transfer);
        stretch(elect, crash, recover, isolate, reconnect, expire, transfer);

        VBox nodeBox = new VBox(8, new Label("Node (or click it in the view)"), nodeChoice, nodeButtons);
        nodeChoice.setMaxWidth(Double.MAX_VALUE);

        // --- Single link -------------------------------------------
        Button cut = button("Cut link", "Messages between the two nodes are dropped", this::cutLink);
        Button restore = button("Restore link", "Reconnect the two nodes in both directions", this::restoreLink);
        Button block = button("Block A → B",
                "One-way fault: messages from the first node to the second are dropped, "
                        + "the other direction still works", this::blockDirection);
        Button unblock = button("Unblock A → B", "Remove the one-way fault", this::unblockDirection);
        Button heal = button("Heal network", "Restore every link and remove every one-way fault (H)",
                this::healNetwork);
        stretch(cut, restore, block, unblock, heal, linkFrom, linkTo);

        GridPane linkGrid = new GridPane();
        linkGrid.setHgap(6);
        linkGrid.setVgap(6);
        linkGrid.addRow(0, labelled("A", linkFrom), labelled("B", linkTo));
        linkGrid.addRow(1, cut, restore);
        linkGrid.addRow(2, block, unblock);
        linkGrid.add(heal, 0, 3, 2, 1);

        // --- Scenarios ---------------------------------------------
        scenarioChoice.getItems().setAll(buildScenarios());
        scenarioChoice.setMaxWidth(Double.MAX_VALUE);
        scenarioChoice.setOnAction(e -> {
            Scenario scenario = scenarioChoice.getValue();
            scenarioInfo.setText(scenario == null ? "" : scenario.description());
        });
        scenarioChoice.getSelectionModel().selectFirst();
        scenarioInfo.setText(scenarioChoice.getValue().description());
        scenarioInfo.setWrapText(true);
        scenarioInfo.getStyleClass().add("muted");

        Button runScenario = button("Run scenario", "Apply this scenario to the current cluster and run the clock",
                this::runScenario);
        runScenario.getStyleClass().add("primary");
        runScenario.setMaxWidth(Double.MAX_VALUE);
        VBox scenarioBox = new VBox(8, scenarioChoice, scenarioInfo, runScenario);

        // --- Client commands ---------------------------------------
        commandField.setPromptText("e.g. x = 5");
        commandField.setOnAction(e -> submitCommand());
        Button submit = button("Submit to leader", "Append the command to the leader's log", this::submitCommand);
        submit.setMaxWidth(Double.MAX_VALUE);
        commandResult.setWrapText(true);
        VBox clientBox = new VBox(8, commandField, submit, commandResult);

        // --- Simulation --------------------------------------------
        heartbeatToggle.setMaxWidth(Double.MAX_VALUE);
        heartbeatToggle.setTooltip(new Tooltip(
                "Advance the virtual clock. Leaders send AppendEntries every 150 ms; followers that "
                        + "hear nothing for 1–2 s run Pre-Vote and then an election"));
        heartbeatToggle.setOnAction(e -> setHeartbeatsRunning(heartbeatToggle.isSelected()));

        speedChoice.getItems().setAll("0.1×", "0.25×", "0.5×", "1×", "2×");
        speedChoice.setValue("0.5×");
        speedChoice.setMaxWidth(Double.MAX_VALUE);
        speedChoice.setOnAction(e -> applySpeed());

        clusterSize.setMaxWidth(Double.MAX_VALUE);
        Button newRun = button("Save run & start new", "Store this run in the database and reset the cluster",
                () -> startNewRun(clusterSize.getValue()));
        newRun.setMaxWidth(Double.MAX_VALUE);

        step100.setTooltip(new Tooltip("Advance the paused clock by 100 ms (S)"));
        step100.setOnAction(e -> step(100));
        step1s.setTooltip(new Tooltip("Advance the paused clock by one second"));
        step1s.setOnAction(e -> step(1000));
        HBox stepRow = new HBox(6, step100, step1s);
        stretch(step100, step1s);
        HBox.setHgrow(step100, Priority.ALWAYS);
        HBox.setHgrow(step1s, Priority.ALWAYS);

        VBox simulationBox = new VBox(8,
                heartbeatToggle,
                stepRow,
                new Label("Clock speed"), speedChoice);

        VBox controls = new VBox(10,
                section("Scenarios", scenarioBox, true),
                section("Node actions", nodeBox, true),
                section("Network", linkGrid, true),
                section("Client command", clientBox, true),
                section("Clock", simulationBox, true),
                section("Next run", buildRunSettings(newRun), true),
                section("Legend", buildLegend(), false),
                section("Keyboard shortcuts", buildShortcuts(), false));
        controls.setPadding(new Insets(10));
        controls.setPrefWidth(290);

        ScrollPane scroll = new ScrollPane(controls);
        scroll.setFitToWidth(true);
        scroll.setMinWidth(310);
        scroll.getStyleClass().add("controls");
        return scroll;
    }

    private VBox buildRunSettings(Button newRun) {

        preVoteBox.setSelected(true);
        checkQuorumBox.setSelected(true);
        stickinessBox.setSelected(true);
        preVoteBox.setTooltip(new Tooltip("A node raises its term only if a majority would vote for it"));
        checkQuorumBox.setTooltip(new Tooltip("A leader that cannot reach a majority steps down"));
        stickinessBox.setTooltip(new Tooltip("Followers refuse votes while they hear from a live leader"));

        Button robust = button("Robust", "Turn on all three extensions", () -> setExtensions(true));
        Button classic = button("Classic", "Plain Raft from the original paper: all extensions off",
                () -> setExtensions(false));
        HBox presets = new HBox(6, robust, classic);
        stretch(robust, classic);
        HBox.setHgrow(robust, Priority.ALWAYS);
        HBox.setHgrow(classic, Priority.ALWAYS);

        lossSlider.setMajorTickUnit(10);
        lossSlider.setShowTickMarks(true);
        lossSlider.setBlockIncrement(1);
        lossSlider.valueProperty().addListener((obs, old, now) -> updateLossLabel());
        updateLossLabel();

        seedField.setPromptText("random");
        seedField.setTooltip(new Tooltip(
                "The same seed and actions replay the same run. Leave empty for a random seed."));

        clusterSize.setTooltip(new Tooltip("Number of nodes (3–9)"));

        return new VBox(8,
                new Label("Raft extensions"), presets, preVoteBox, checkQuorumBox, stickinessBox,
                lossLabel, lossSlider,
                new Label("Cluster size"), clusterSize,
                new Label("Random seed"), seedField,
                newRun);
    }

    private void setExtensions(boolean enabled) {
        preVoteBox.setSelected(enabled);
        checkQuorumBox.setSelected(enabled);
        stickinessBox.setSelected(enabled);
    }

    private void updateLossLabel() {
        lossLabel.setText(String.format("Message loss: %.0f%%", lossSlider.getValue()));
    }

    private static VBox buildShortcuts() {

        String[][] keys = {
                {"Space", "Run / pause clock"}, {"S", "Step 100 ms"},
                {"1 – 9", "Select node"}, {"E", "Force election"},
                {"C / R", "Crash / recover"}, {"I / U", "Isolate / reconnect"},
                {"T", "Expire timer"}, {"L", "Make leader"},
                {"W", "Submit a write"}, {"H", "Heal network"},
                {"Ctrl+F", "Search event log"}
        };

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(4);

        for (int i = 0; i < keys.length; i++) {
            Label key = new Label(keys[i][0]);
            key.getStyleClass().add("kbd");
            grid.addRow(i, key, new Label(keys[i][1]));
        }

        return new VBox(grid);
    }

    private static VBox labelled(String text, Region control) {
        VBox box = new VBox(2, new Label(text), control);
        box.setMaxWidth(Double.MAX_VALUE);
        GridPane.setHgrow(box, Priority.ALWAYS);
        return box;
    }

    private VBox buildLegend() {

        VBox legend = new VBox(5);
        legend.getStyleClass().add("legend");

        legend.getChildren().addAll(
                legendRow(ClusterView.FOLLOWER, "Follower"),
                legendRow(ClusterView.CANDIDATE, "Candidate / vote request"),
                legendRow(ClusterView.PRE_VOTE_REQUEST, "Pre-vote request"),
                legendRow(ClusterView.LEADER, "Leader / heartbeat"),
                legendRow(ClusterView.FAILED, "Failed node / blocked message"),
                legendRow(Color.web("#2563eb"), "Vote granted"),
                legendRow(Color.web("#9333ea"), "Vote rejected"),
                legendRow(Color.web("#f97316"), "One-way link fault"),
                new Label("Grey arc = election timer.\nDashed red line = cut link.\n"
                        + "Dashed orange line = one-way fault.\n"
                        + "Blue pulse = entry committed.\nRed pulse = leader stepped down.\n"
                        + "Rejection reasons are in the event log."));

        return legend;
    }

    private static HBox legendRow(Color color, String text) {
        HBox row = new HBox(8, new Circle(6, color), new Label(text));
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private static TitledPane section(String title, javafx.scene.Node content, boolean expanded) {
        TitledPane pane = new TitledPane(title, content);
        pane.setExpanded(expanded);
        pane.setAnimated(false);
        return pane;
    }

    private static Button button(String text, String tooltip, Runnable action) {
        Button button = new Button(text);
        button.setTooltip(new Tooltip(tooltip));
        button.setOnAction(e -> action.run());
        return button;
    }

    private static void stretch(Region... regions) {
        for (Region region : regions) {
            region.setMaxWidth(Double.MAX_VALUE);
            GridPane.setHgrow(region, Priority.ALWAYS);
        }
    }

    // ---------------------------------------------------------------
    // Runs
    // ---------------------------------------------------------------

    private void startNewRun(int size) {

        try {
            finishCurrentRun();

            runConfig = RaftConfig.defaults()
                    .withPreVote(preVoteBox.isSelected())
                    .withCheckQuorum(checkQuorumBox.isSelected())
                    .withLeaderStickiness(stickinessBox.isSelected())
                    .withLossRate(Math.round(lossSlider.getValue()) / 100.0);
            runSeed = readSeed();

            cluster = new RaftCluster(size, runConfig, runSeed);
            bridge = new UiEventBridge();
            cluster.addSimulationListener(bridge);
            cluster.addElectionListener(bridge);

            runId = repository.startRun(size, "Dashboard · " + describeConfig(runConfig) + " · seed " + runSeed);
            runSaved = false;
            runStartMillis = System.currentTimeMillis();
            eventsShown = 0;

        } catch (PersistenceException e) {
            Dialogs.error("Could not start a new run", e);
            return;
        }

        List<Integer> ids = cluster.getNodes().stream().map(RaftNode::getNodeId).toList();
        nodeChoice.getItems().setAll(ids);
        linkFrom.getItems().setAll(ids);
        linkTo.getItems().setAll(ids);
        linkFrom.setValue(ids.get(0));
        linkTo.setValue(ids.get(1));

        heartbeatToggle.setSelected(false);
        applySpeed();
        setHeartbeatsRunning(false);
        errorShown = false;
        writeCounter = 0;
        commandResult.setText("");

        clusterView.setCluster(cluster);
        selectNode(ids.get(0));

        eventLog.clear();
        eventLog.setNodes(ids);
        logPane.clear();
        logPane.refresh(cluster, selectedNodeId);
        statisticsPane.clear();
        statisticsPane.showStatistics(cluster.getMonitor().getStatistics());
        updateStatusBar();

        if (historyPane != null) {
            historyPane.reload();
        }
    }

    /** The seed typed by the user, or a fresh random one (shown in the header so a run can be replayed). */
    private long readSeed() {

        String text = seedField.getText() == null ? "" : seedField.getText().trim();

        if (!text.isEmpty()) {
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                Dialogs.warning("Invalid seed", "\"" + text + "\" is not a whole number; using a random seed.");
            }
        }

        return new Random().nextInt(1_000_000);
    }

    private static String describeConfig(RaftConfig config) {

        String variant;

        if (config.preVote() && config.checkQuorum() && config.leaderStickiness()) {
            variant = "Robust Raft";
        } else if (!config.preVote() && !config.checkQuorum() && !config.leaderStickiness()) {
            variant = "Classic Raft";
        } else {
            List<String> on = new java.util.ArrayList<>();
            if (config.preVote()) {
                on.add("Pre-Vote");
            }
            if (config.checkQuorum()) {
                on.add("CheckQuorum");
            }
            if (config.leaderStickiness()) {
                on.add("stickiness");
            }
            variant = on.isEmpty() ? "Classic Raft" : "Raft + " + String.join(", ", on);
        }

        return config.lossRate() > 0
                ? variant + String.format(" · %.0f%% loss", config.lossRate() * 100)
                : variant;
    }

    /**
     * Stores the current run. A run in which nothing happened is removed
     * instead, so the history only lists runs worth looking at.
     */
    private void finishCurrentRun() {

        if (cluster == null || runSaved) {
            return;
        }

        cluster.stopHeartbeats();

        EventLogger log = cluster.getMonitor().getEventLogger();

        if (log.isEmpty()) {
            repository.deleteRun(runId);
        } else {
            repository.saveRunResults(
                    runId,
                    log.getEvents(),
                    cluster.getElectionManager().getLeaderHistory(),
                    cluster.getMonitor().getStatistics());
        }

        runSaved = true;
    }

    // ---------------------------------------------------------------
    // Actions (with input validation)
    // ---------------------------------------------------------------

    private void selectNode(int nodeId) {
        selectedNodeId = nodeId;
        nodeChoice.setValue(nodeId);
        clusterView.setSelectedNode(nodeId);

        if (cluster != null) {
            logPane.refresh(cluster, nodeId);
        }
    }

    private NodeState selectedState() {
        return cluster.getNodes().stream()
                .filter(n -> n.getNodeId() == selectedNodeId)
                .findFirst().orElseThrow().getState();
    }

    private void startElection() {

        if (selectedState() == NodeState.FAILED) {
            Dialogs.warning("Node " + selectedNodeId + " has failed",
                    "A crashed node cannot start an election. Recover it first.");
            return;
        }

        if (selectedState() == NodeState.LEADER) {
            Dialogs.warning("Node " + selectedNodeId + " is already the leader",
                    "Starting an election would just move it to the next term. Pick another node.");
            return;
        }

        cluster.electLeader(selectedNodeId);
    }

    private void expireTimer() {

        NodeState state = selectedState();

        if (state == NodeState.FAILED || state == NodeState.LEADER) {
            Dialogs.warning("Timer not running",
                    "Only a running follower or candidate has an election timer.");
            return;
        }

        cluster.expireTimer(selectedNodeId);
    }

    private void transferHere() {

        int leader = cluster.getCurrentLeaderId();

        if (leader == -1) {
            Dialogs.warning("No leader", "There is no leader to hand over from. Run the clock first.");
            return;
        }

        if (leader == selectedNodeId || selectedState() == NodeState.FAILED) {
            Dialogs.warning("Choose another node",
                    "Pick a running follower to receive leadership from Node " + leader + ".");
            return;
        }

        if (!cluster.transferLeadership(selectedNodeId)) {
            Dialogs.warning("Transfer not started",
                    "Node " + leader + " is already handing over leadership.");
            return;
        }

        if (!cluster.isRunning()) {
            commandResult.setText("Transfer started: run the clock to let it finish.");
        }
    }

    private void submitCommand() {

        String command = commandField.getText() == null ? "" : commandField.getText().trim();

        if (command.isEmpty()) {
            Dialogs.warning("Empty command", "Type a command to append to the log.");
            return;
        }

        int index = cluster.submitCommand(command);

        if (index == -1) {
            commandResult.setText("Rejected: no leader, or the leader is handing over.");
        } else {
            commandResult.setText("Appended at index " + index + " on Node "
                    + cluster.getCurrentLeaderId() + "; it commits once a majority stores it.");
            commandField.clear();
        }
    }

    private void applySpeed() {
        String value = speedChoice.getValue();
        if (cluster != null && value != null) {
            cluster.setSpeed(Double.parseDouble(value.replace("×", "")));
        }
    }

    private void crash() {

        if (selectedState() == NodeState.FAILED) {
            Dialogs.warning("Already crashed", "Node " + selectedNodeId + " has already failed.");
            return;
        }

        cluster.crashNode(selectedNodeId);
    }

    private void recover() {

        if (selectedState() != NodeState.FAILED) {
            Dialogs.warning("Nothing to recover", "Node " + selectedNodeId + " is running.");
            return;
        }

        cluster.recoverNode(selectedNodeId);
    }

    private void isolate() {
        cluster.disconnectNode(selectedNodeId);
    }

    private void reconnect() {
        cluster.reconnectNode(selectedNodeId);
    }

    private void cutLink() {

        Integer a = linkFrom.getValue();
        Integer b = linkTo.getValue();

        if (a == null || b == null || a.equals(b)) {
            Dialogs.warning("Choose two different nodes", "A link connects two different nodes.");
            return;
        }

        if (!cluster.isLinkConnected(a, b)) {
            Dialogs.warning("Link already cut", "Nodes " + a + " and " + b + " are already disconnected.");
            return;
        }

        cluster.disconnectNodes(a, b);
    }

    private void restoreLink() {

        Integer a = linkFrom.getValue();
        Integer b = linkTo.getValue();

        if (a == null || b == null || a.equals(b)) {
            Dialogs.warning("Choose two different nodes", "A link connects two different nodes.");
            return;
        }

        cluster.reconnectNodes(a, b);
    }

    private void blockDirection() {

        Integer a = linkFrom.getValue();
        Integer b = linkTo.getValue();

        if (a == null || b == null || a.equals(b)) {
            Dialogs.warning("Choose two different nodes", "A link connects two different nodes.");
            return;
        }

        cluster.blockDirection(a, b);
    }

    private void unblockDirection() {

        Integer a = linkFrom.getValue();
        Integer b = linkTo.getValue();

        if (a != null && b != null) {
            cluster.unblockDirection(a, b);
        }
    }

    /** Restores every link and removes every one-way fault. Crashed nodes stay crashed. */
    private void healNetwork() {

        List<Integer> ids = cluster.getNodes().stream().map(RaftNode::getNodeId).toList();

        for (int a : ids) {
            cluster.reconnectNode(a);
            for (int b : ids) {
                if (a != b) {
                    cluster.unblockDirection(a, b);
                }
            }
        }
    }

    /** Advances the paused clock, so a single heartbeat or vote can be followed step by step. */
    private void step(long millis) {

        if (cluster.isRunning()) {
            return;
        }

        try {
            cluster.runFor(millis);
        } catch (RuntimeException e) {
            Dialogs.warning("Raft safety violation", e.getMessage());
        }

        onTick();
    }

    private void runClock() {
        heartbeatToggle.setSelected(true);
        setHeartbeatsRunning(true);
    }

    /** Id of the current leader, or -1 after telling the user that the scenario needs one. */
    private int requireLeader() {

        int leader = cluster.getCurrentLeaderId();

        if (leader == -1) {
            Dialogs.warning("No leader yet",
                    "This scenario starts from a cluster with a leader. Run \"Elect a leader\" "
                            + "(or run the clock) first.");
        }

        return leader;
    }

    private void submitWrites(int count) {

        int last = -1;

        for (int i = 0; i < count; i++) {
            writeCounter++;
            last = cluster.submitCommand("x = " + writeCounter);
        }

        commandResult.setText(last == -1
                ? "Rejected: no leader, or the leader is handing over."
                : "Submitted " + count + " write(s) up to index " + last
                        + "; see the \"Replicated logs\" tab.");
    }

    // ---------------------------------------------------------------
    // Scenarios: one-click setups of classic Raft situations
    // ---------------------------------------------------------------

    private record Scenario(String name, String description, Runnable action) {
        @Override
        public String toString() {
            return name;
        }
    }

    private List<Scenario> buildScenarios() {
        return List.of(
                new Scenario("Elect a leader",
                        "Runs the clock. Followers hear no leader, time out after 1–2 s, run Pre-Vote "
                                + "and elect one leader by majority.",
                        this::runClock),
                new Scenario("Replicate writes",
                        "Sends five client writes to the leader. Watch them spread in the "
                                + "\"Replicated logs\" tab and turn solid once a majority stores them.",
                        () -> {
                            if (requireLeader() != -1) {
                                submitWrites(5);
                                runClock();
                            }
                        }),
                new Scenario("Leader crash",
                        "Crashes the leader. After an election timeout the survivors elect a new "
                                + "leader in a higher term. Recover the old one to see it rejoin as a follower.",
                        () -> {
                            int leader = requireLeader();
                            if (leader != -1) {
                                cluster.crashNode(leader);
                                selectNode(leader);
                                runClock();
                            }
                        }),
                new Scenario("Isolated leader",
                        "Cuts every link of the leader. The majority elects a new leader; the old one "
                                + "steps down through CheckQuorum (or keeps believing it leads in classic Raft). "
                                + "Heal the network to watch it catch up.",
                        () -> {
                            int leader = requireLeader();
                            if (leader != -1) {
                                cluster.disconnectNode(leader);
                                selectNode(leader);
                                runClock();
                            }
                        }),
                new Scenario("Minority partition",
                        "Splits the cluster so the leader keeps only a minority, then sends it a write. "
                                + "That write can never commit; the majority side elects a new leader and "
                                + "overwrites it after healing.",
                        this::minorityPartition),
                new Scenario("One-way link failure",
                        "Blocks messages from the leader to one follower, while the follower can still "
                                + "reach everybody. Compare Robust and Classic Raft: without Pre-Vote and "
                                + "stickiness the follower keeps disrupting the cluster.",
                        () -> {
                            int leader = requireLeader();
                            if (leader != -1) {
                                int victim = firstOtherThan(leader);
                                cluster.blockDirection(leader, victim);
                                linkFrom.setValue(leader);
                                linkTo.setValue(victim);
                                selectNode(victim);
                                runClock();
                            }
                        }),
                new Scenario("Heal everything",
                        "Restores every link, removes one-way faults and recovers crashed nodes.",
                        () -> {
                            healNetwork();
                            for (RaftNode node : cluster.getNodes()) {
                                if (node.getState() == NodeState.FAILED) {
                                    cluster.recoverNode(node.getNodeId());
                                }
                            }
                            runClock();
                        }));
    }

    private void runScenario() {
        Scenario scenario = scenarioChoice.getValue();
        if (scenario != null) {
            scenario.action().run();
        }
    }

    private void minorityPartition() {

        int leader = requireLeader();

        if (leader == -1) {
            return;
        }

        List<Integer> ids = cluster.getNodes().stream().map(RaftNode::getNodeId).toList();
        int minoritySize = (ids.size() - 1) / 2;   // leader + followers, still short of a majority

        List<Integer> minority = new java.util.ArrayList<>(List.of(leader));
        for (int id : ids) {
            if (minority.size() < minoritySize && id != leader) {
                minority.add(id);
            }
        }

        for (int a : minority) {
            for (int b : ids) {
                if (!minority.contains(b)) {
                    cluster.disconnectNodes(a, b);
                }
            }
        }

        writeCounter++;
        int index = cluster.submitCommand("lost = " + writeCounter);
        commandResult.setText("Partition " + minority + " | rest. Write sent to the old leader at index "
                + index + ": it cannot commit without a majority.");
        selectNode(leader);
        runClock();
    }

    private int firstOtherThan(int nodeId) {
        return cluster.getNodes().stream()
                .map(RaftNode::getNodeId)
                .filter(id -> id != nodeId && cluster.getNodes().get(id - 1).getState() != NodeState.FAILED)
                .findFirst().orElse(nodeId == 1 ? 2 : 1);
    }

    // ---------------------------------------------------------------
    // Keyboard shortcuts
    // ---------------------------------------------------------------

    private void onKey(KeyEvent event) {

        if (event.isShortcutDown() && event.getCode() == KeyCode.F) {
            tabs.getSelectionModel().select(eventLogTab);
            eventLog.focusSearch();
            event.consume();
            return;
        }

        // Typing in a text field must not trigger shortcuts.
        if (event.getTarget() instanceof TextInputControl || event.isShortcutDown() || event.isAltDown()) {
            return;
        }

        if (event.getCode() == KeyCode.ESCAPE) {
            return;
        }

        String text = event.getText();

        if (text != null && text.length() == 1 && Character.isDigit(text.charAt(0))) {
            int id = text.charAt(0) - '0';
            if (id >= 1 && id <= cluster.getClusterSize()) {
                selectNode(id);
                event.consume();
            }
            return;
        }

        Runnable action = switch (event.getCode()) {
            case SPACE -> () -> {
                heartbeatToggle.setSelected(!heartbeatToggle.isSelected());
                setHeartbeatsRunning(heartbeatToggle.isSelected());
            };
            case S -> () -> step(100);
            case E -> this::startElection;
            case C -> this::crash;
            case R -> this::recover;
            case I -> this::isolate;
            case U -> this::reconnect;
            case T -> this::expireTimer;
            case L -> this::transferHere;
            case H -> this::healNetwork;
            case W -> () -> submitWrites(1);
            default -> null;
        };

        if (action != null) {
            action.run();
            event.consume();
        }
    }

    private void setHeartbeatsRunning(boolean running) {

        if (running) {
            cluster.start();
            heartbeatToggle.setText("⏸  Pause clock");
        } else {
            cluster.stop();
            heartbeatToggle.setText("▶  Run clock");
        }

        clusterView.setTimersVisible(running);
        step100.setDisable(running);
        step1s.setDisable(running);
    }

    // ---------------------------------------------------------------
    // Refresh loop (JavaFX thread, every 100 ms)
    // ---------------------------------------------------------------

    private void onTick() {

        if (cluster == null) {
            return;
        }

        for (UiEvent event : bridge.drain()) {
            clusterView.animate(event);
        }

        if (cluster.getLastError() != null && !errorShown) {
            errorShown = true;
            heartbeatToggle.setSelected(false);
            setHeartbeatsRunning(false);
            Dialogs.warning("Raft safety violation", cluster.getLastError().getMessage());
        }

        clusterView.refresh();
        logPane.refresh(cluster, selectedNodeId);
        timeLabel.setText(String.format("t = %.1f s", cluster.now() / 1000.0));

        EventLogger log = cluster.getMonitor().getEventLogger();
        int total = log.getEventCount();

        if (total > eventsShown) {
            eventLog.append(log.getRecentEvents(total - eventsShown));
            eventsShown = total;
        }

        if (++tick % 5 == 0) {

            statisticsPane.showStatistics(cluster.getMonitor().getStatistics());

            int highestTerm = cluster.getNodes().stream()
                    .mapToInt(RaftNode::getCurrentTerm).max().orElse(0);
            statisticsPane.addTermSample(
                    (System.currentTimeMillis() - runStartMillis) / 1000.0, highestTerm);

            updateStatusBar();
        }
    }

    private void updateStatusBar() {

        int term = cluster.getNodes().stream().mapToInt(RaftNode::getCurrentTerm).max().orElse(0);

        // During a partition an isolated old leader may still believe it
        // leads an older term; the real leader is the one with the newest term.
        List<RaftNode> leaders = cluster.getNodes().stream()
                .filter(n -> n.getState() == NodeState.LEADER)
                .sorted(java.util.Comparator.comparingInt(RaftNode::getCurrentTerm).reversed())
                .toList();

        int leader = leaders.isEmpty() ? -1 : leaders.get(0).getNodeId();

        String leaderText = leader == -1 ? "No leader" : "Leader: Node " + leader;

        if (leaders.size() > 1) {
            leaderText += "  (stale: " + leaders.stream().skip(1)
                    .map(n -> "Node " + n.getNodeId() + ", term " + n.getCurrentTerm())
                    .collect(java.util.stream.Collectors.joining("; ")) + ")";
        }

        runLabel.setText("Run #" + runId + " · seed " + runSeed);
        configLabel.setText(describeConfig(runConfig));
        leaderLabel.setText(leaderText);
        leaderLabel.getStyleClass().removeAll("chip-ok", "chip-warn");
        leaderLabel.getStyleClass().add(leader == -1 ? "chip-warn" : "chip-ok");
        termLabel.setText("Term " + term);
        dbLabel.setText("DB: " + new java.io.File(databaseFile).getName());
    }
}
