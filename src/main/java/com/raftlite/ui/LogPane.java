package com.raftlite.ui;

import com.raftlite.LogEntry;
import com.raftlite.NodeState;
import com.raftlite.RaftCluster;
import com.raftlite.RaftNode;

import java.util.List;
import java.util.stream.Collectors;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

/**
 * Every node's copy of the replicated log, lined up by index.
 *
 * Each cell is one entry, coloured by the term that created it. Committed
 * entries are solid; entries a node stores but has not committed yet are
 * faded with a dashed border. Because the columns line up, a follower that
 * lags behind or holds a conflicting entry is visible at a glance.
 */
final class LogPane extends BorderPane {

    /** Only the newest entries are drawn so the view stays readable. */
    private static final int MAX_COLUMNS = 40;

    private static final double CELL_WIDTH = 46;
    private static final double HEADER_WIDTH = 130;

    private static final String[] TERM_COLORS = {
            "#2563eb", "#16a34a", "#d97706", "#9333ea",
            "#0891b2", "#db2777", "#65a30d", "#dc2626"
    };

    private final VBox rows = new VBox(4);
    private final Label stateMachine = new Label();
    private final Label summary = new Label();
    private String lastSignature = "";

    LogPane() {

        Label hint = new Label("Colour = term · solid = committed · faded = stored, not yet committed · "
                + "hover a cell for details");
        hint.getStyleClass().add("muted");

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox toolbar = new HBox(10, hint, spacer, summary);
        toolbar.setAlignment(Pos.CENTER_LEFT);
        toolbar.setPadding(new Insets(0, 0, 8, 0));

        ScrollPane scroll = new ScrollPane(rows);
        scroll.setFitToHeight(false);
        scroll.getStyleClass().add("log-scroll");

        stateMachine.setWrapText(true);
        stateMachine.getStyleClass().add("state-machine");

        setTop(toolbar);
        setCenter(scroll);
        setBottom(stateMachine);
        BorderPane.setMargin(stateMachine, new Insets(8, 0, 0, 0));
        setPadding(new Insets(10));
    }

    void clear() {
        lastSignature = "";
        rows.getChildren().clear();
        stateMachine.setText("");
        summary.setText("");
    }

    /** Redraws the logs if anything changed since the last call. */
    void refresh(RaftCluster cluster, int selectedNodeId) {

        List<RaftNode> nodes = cluster.getNodes();
        int leaderId = cluster.getCurrentLeaderId();

        String signature = signature(nodes, leaderId, selectedNodeId);

        if (signature.equals(lastSignature)) {
            return;
        }

        lastSignature = signature;

        int longest = nodes.stream().mapToInt(RaftNode::getLastLogIndex).max().orElse(0);
        int first = Math.max(1, longest - MAX_COLUMNS + 1);

        rows.getChildren().setAll(indexHeader(first, longest));

        for (RaftNode node : nodes) {
            rows.getChildren().add(nodeRow(node, first, longest, node.getNodeId() == leaderId,
                    node.getNodeId() == selectedNodeId, nodes));
        }

        int committed = nodes.stream().mapToInt(RaftNode::getCommitIndex).max().orElse(0);
        summary.setText("Longest log: " + longest + " · highest commit index: " + committed
                + (first > 1 ? " · showing " + first + "–" + longest : ""));

        RaftNode selected = nodes.stream()
                .filter(n -> n.getNodeId() == selectedNodeId).findFirst().orElse(null);

        if (selected != null) {
            List<String> applied = selected.getAppliedCommands();
            stateMachine.setText("State machine of Node " + selectedNodeId + " (commands applied in order): "
                    + (applied.isEmpty() ? "nothing applied yet" : String.join("  →  ", applied)));
        }
    }

    private static String signature(List<RaftNode> nodes, int leaderId, int selectedNodeId) {

        StringBuilder sb = new StringBuilder().append(leaderId).append('|').append(selectedNodeId);

        for (RaftNode node : nodes) {
            sb.append('|').append(node.getState()).append(node.getCurrentTerm())
                    .append(':').append(node.getLog().hashCode())
                    .append(':').append(node.getCommitIndex());

            if (node.getNodeId() == leaderId) {
                for (RaftNode other : nodes) {
                    sb.append(',').append(node.getMatchIndex(other.getNodeId()));
                }
            }
        }

        return sb.toString();
    }

    private static HBox indexHeader(int first, int last) {

        Label corner = new Label("index →");
        corner.getStyleClass().add("muted");
        corner.setMinWidth(HEADER_WIDTH);
        corner.setPrefWidth(HEADER_WIDTH);

        HBox header = new HBox(2, corner);
        header.getStyleClass().add("log-row");   // same padding as the node rows, so columns line up

        for (int i = first; i <= last; i++) {
            Label index = new Label(Integer.toString(i));
            index.getStyleClass().add("log-index");
            index.setMinWidth(CELL_WIDTH);
            index.setPrefWidth(CELL_WIDTH);
            index.setAlignment(Pos.CENTER);
            header.getChildren().add(index);
        }

        return header;
    }

    private static HBox nodeRow(RaftNode node, int first, int last, boolean leader,
                                boolean selected, List<RaftNode> all) {

        NodeState state = node.getState();
        String stateText = leader ? "★ leader" : state.name().toLowerCase();

        Label name = new Label("Node " + node.getNodeId());
        name.getStyleClass().add("log-node-name");
        Label detail = new Label(stateText + " · t" + node.getCurrentTerm() + " · c" + node.getCommitIndex());
        detail.getStyleClass().add("muted");

        VBox header = new VBox(0, name, detail);
        header.setMinWidth(HEADER_WIDTH);
        header.setPrefWidth(HEADER_WIDTH);
        header.setAlignment(Pos.CENTER_LEFT);

        HBox row = new HBox(2, header);
        row.setAlignment(Pos.CENTER_LEFT);
        row.getStyleClass().add("log-row");

        if (selected) {
            row.getStyleClass().add("log-row-selected");
        }

        if (state == NodeState.FAILED) {
            row.getStyleClass().add("log-row-failed");
        }

        List<LogEntry> log = node.getLog();

        for (int i = first; i <= last; i++) {
            row.getChildren().add(i <= log.size()
                    ? entryCell(log.get(i - 1), i <= node.getCommitIndex())
                    : emptyCell());
        }

        if (leader) {
            String match = all.stream()
                    .filter(n -> n.getNodeId() != node.getNodeId())
                    .map(n -> n.getNodeId() + "→" + node.getMatchIndex(n.getNodeId()))
                    .collect(Collectors.joining("  "));
            Label matchLabel = new Label("  matchIndex  " + match);
            matchLabel.getStyleClass().add("muted");
            matchLabel.setTooltip(new Tooltip(
                    "Highest index the leader knows each follower stores. "
                            + "An entry commits once a majority has it."));
            row.getChildren().add(matchLabel);
        }

        return row;
    }

    private static Label entryCell(LogEntry entry, boolean committed) {

        String text = entry.isNoOp() ? "·" : shorten(entry.command());

        Label cell = new Label(text);
        cell.setMinSize(CELL_WIDTH, 30);
        cell.setPrefSize(CELL_WIDTH, 30);
        cell.setAlignment(Pos.CENTER);
        cell.getStyleClass().add("log-cell");
        cell.setStyle("-fx-background-color: " + TERM_COLORS[(entry.term() - 1) % TERM_COLORS.length] + ";");

        if (!committed) {
            cell.getStyleClass().add("log-cell-pending");
        }

        cell.setTooltip(new Tooltip("Index " + entry.index() + " · term " + entry.term() + "\n"
                + (entry.isNoOp() ? "no-op (appended by a new leader)" : entry.command()) + "\n"
                + (committed ? "committed on this node" : "stored, not committed yet on this node")));
        return cell;
    }

    private static Region emptyCell() {
        Region cell = new Region();
        cell.setMinSize(CELL_WIDTH, 30);
        cell.setPrefSize(CELL_WIDTH, 30);
        cell.getStyleClass().add("log-cell-empty");
        return cell;
    }

    private static String shorten(String command) {
        String compact = command.replace(" ", "");
        return compact.length() <= 6 ? compact : compact.substring(0, 5) + "…";
    }
}
