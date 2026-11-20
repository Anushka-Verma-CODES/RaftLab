package com.raftlite;

import com.raftlite.monitoring.SimulationMonitor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * A simulated Raft cluster: the nodes, the network, the virtual clock and
 * the monitor.
 *
 * Time only moves when someone advances the clock: tests and the CLI call
 * {@link #runFor(long)}, while {@link #start()} lets a background driver
 * advance it in step with the wall clock (the dashboard's Run button).
 * Every public method holds this object's lock, so the driver and user
 * actions never change the simulation at the same time.
 */
public class RaftCluster implements NodeEnvironment {

    // How often the real-time driver advances the virtual clock.
    private static final long DRIVER_TICK_MILLIS = 20;

    private final RaftConfig config;
    private final SimulationClock clock;
    private final NetworkSimulator network;
    private final List<RaftNode> nodes = new CopyOnWriteArrayList<>();
    private final List<Integer> nodeIds = new ArrayList<>();

    // Logs and counts everything that happens in this cluster.
    private final SimulationMonitor monitor = new SimulationMonitor();

    // Observers added from outside (e.g. the dashboard). They receive the
    // cluster-level events below as well as the network events.
    private final List<SimulationListener> extraListeners = new CopyOnWriteArrayList<>();

    private final ElectionManager electionManager;

    private ScheduledExecutorService driver;
    private volatile double speed = 1.0;
    private long lastDriverNanos;
    private volatile RuntimeException lastError;

    public RaftCluster(int numberOfNodes) {
        this(numberOfNodes, RaftConfig.defaults(), System.nanoTime());
    }

    public RaftCluster(int numberOfNodes, RaftConfig config, long seed) {

        this.config = config;
        this.clock = new SimulationClock(seed);
        this.network = new NetworkSimulator(clock, config);

        for (int i = 1; i <= numberOfNodes; i++) {
            RaftNode node = new RaftNode(i, config, clock);
            nodes.add(node);
            nodeIds.add(i);
            network.registerNode(node);
        }

        electionManager = new ElectionManager(nodes);
        electionManager.addListener(monitor);
        network.addListener(monitor);

        for (RaftNode node : nodes) {
            node.attach(this);
            node.start();
        }
    }

    // ---------------------------------------------------------------
    // NodeEnvironment (used by the nodes)
    // ---------------------------------------------------------------

    @Override
    public void send(RaftMessage message) {
        network.send(message);
    }

    @Override
    public List<Integer> peersOf(int nodeId) {
        return nodeIds.stream().filter(id -> id != nodeId).toList();
    }

    @Override
    public int clusterSize() {
        return nodes.size();
    }

    @Override
    public ElectionManager elections() {
        return electionManager;
    }

    @Override
    public void notifySimulation(Consumer<SimulationListener> event) {
        notifyClusterListeners(event);
    }

    // ---------------------------------------------------------------
    // Time
    // ---------------------------------------------------------------

    /** Advances virtual time by {@code millis}, running everything due. */
    public synchronized void runFor(long millis) {
        clock.runFor(millis);
    }

    /** Advances virtual time until {@code condition} holds, for at most {@code maxMillis}. */
    public synchronized boolean runUntil(BooleanSupplier condition, long maxMillis) {
        return clock.runUntil(condition, maxMillis);
    }

    /** Current virtual time in milliseconds. */
    public long now() {
        return clock.now();
    }

    /** Starts advancing the virtual clock in real time (scaled by {@link #setSpeed}). */
    public synchronized void start() {

        if (driver != null) {
            return;
        }

        lastError = null;
        lastDriverNanos = System.nanoTime();
        driver = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "raft-clock");
            thread.setDaemon(true);
            return thread;
        });
        driver.scheduleAtFixedRate(this::driverTick, DRIVER_TICK_MILLIS,
                DRIVER_TICK_MILLIS, TimeUnit.MILLISECONDS);
    }

    /** Pauses the virtual clock. */
    public synchronized void stop() {
        if (driver != null) {
            driver.shutdownNow();
            driver = null;
        }
    }

    public synchronized boolean isRunning() {
        return driver != null;
    }

    /** Virtual milliseconds per real millisecond, e.g. 0.25 for slow motion. */
    public void setSpeed(double speed) {
        if (speed <= 0) {
            throw new IllegalArgumentException("speed must be positive");
        }
        this.speed = speed;
    }

    public double getSpeed() {
        return speed;
    }

    /** The safety violation that stopped the real-time driver, if any. */
    public RuntimeException getLastError() {
        return lastError;
    }

    private synchronized void driverTick() {

        long nowNanos = System.nanoTime();
        long elapsed = Math.round((nowNanos - lastDriverNanos) / 1_000_000.0 * speed);

        if (elapsed <= 0) {
            return;
        }

        lastDriverNanos = nowNanos;

        try {
            clock.runFor(elapsed);
        } catch (RuntimeException e) {
            lastError = e;
            System.out.println("Simulation stopped: " + e.getMessage());
            stop();
        }
    }

    /** Old name for {@link #start()}: heartbeats now run whenever the clock runs. */
    public void startHeartbeats() {
        start();
    }

    /** Old name for {@link #stop()}. */
    public void stopHeartbeats() {
        stop();
    }

    /** Runs long enough for every leader to send one round of heartbeats and get answers. */
    public synchronized void broadcastHeartbeats() {
        clock.runFor(config.heartbeatMillis() + 2 * config.maxLatencyMillis());
    }

    // ---------------------------------------------------------------
    // Elections, commands, transfers
    // ---------------------------------------------------------------

    /**
     * Operator action: makes the node campaign right now, without Pre-Vote
     * and without being blocked by a live leader. The election itself runs
     * as the clock advances.
     */
    public synchronized void electLeader(int candidateId) {

        RaftNode node = getNodeById(candidateId);

        if (node == null) {
            System.out.println("Election not started: Node " + candidateId + " does not exist.");
            return;
        }

        try {
            node.startElection();
        } catch (ElectionException e) {
            System.out.println("Election not started: " + e.getMessage());
        }
    }

    /**
     * Forces an election and runs the clock until it is decided (or a
     * minimum election timeout passes), then lets one heartbeat round
     * replicate the new leader's no-op entry.
     *
     * @return true if the node became leader
     */
    public synchronized boolean electLeaderAndWait(int candidateId) {

        electLeader(candidateId);

        RaftNode node = getNodeById(candidateId);

        if (node == null || node.getState() == NodeState.FAILED) {
            return false;
        }

        clock.runUntil(() -> node.getState() != NodeState.CANDIDATE,
                config.minElectionTimeout() - 1);

        if (node.getState() == NodeState.LEADER) {
            broadcastHeartbeats();
        }

        return node.getState() == NodeState.LEADER;
    }

    /** Makes a node's election timer fire now; Pre-Vote and stickiness still apply. */
    public synchronized void expireTimer(int nodeId) {
        RaftNode node = getNodeById(nodeId);
        if (node != null) {
            node.expireElectionTimer();
        }
    }

    /**
     * Sends a client command to the current leader.
     *
     * @return the log index, or -1 if there is no leader to accept it
     */
    public synchronized int submitCommand(String command) {

        int leaderId = getCurrentLeaderId();
        return leaderId == -1 ? -1 : getNodeById(leaderId).submit(command);
    }

    /**
     * Asks the current leader to hand over to {@code targetId}.
     *
     * @return false if there is no leader or the target is invalid
     */
    public synchronized boolean transferLeadership(int targetId) {

        int leaderId = getCurrentLeaderId();
        return leaderId != -1 && getNodeById(leaderId).transferLeadership(targetId);
    }

    // ---------------------------------------------------------------
    // Faults
    // ---------------------------------------------------------------

    public synchronized void crashNode(int nodeId) {

        RaftNode node = getNodeById(nodeId);

        if (node == null) {
            System.out.println("Cannot crash: Node " + nodeId + " not found.");
            return;
        }

        boolean wasAlreadyFailed = node.getState() == NodeState.FAILED;
        node.fail();

        if (!wasAlreadyFailed) {
            notifyClusterListeners(listener -> listener.onNodeFailed(nodeId));
        }
    }

    public synchronized void recoverNode(int nodeId) {

        RaftNode node = getNodeById(nodeId);

        if (node == null) {
            System.out.println("Cannot recover: Node " + nodeId + " not found.");
            return;
        }

        boolean wasFailed = node.getState() == NodeState.FAILED;
        node.recover();

        if (wasFailed) {
            notifyClusterListeners(listener -> listener.onNodeRecovered(nodeId));
        }
    }

    public synchronized void disconnectNodes(int nodeA, int nodeB) {

        if (getNodeById(nodeA) == null || getNodeById(nodeB) == null) {
            System.out.println("Cannot disconnect: node not found.");
            return;
        }

        network.disconnectNodes(nodeA, nodeB);
    }

    public synchronized void reconnectNodes(int nodeA, int nodeB) {

        if (getNodeById(nodeA) == null || getNodeById(nodeB) == null) {
            System.out.println("Cannot reconnect: node not found.");
            return;
        }

        network.reconnectNodes(nodeA, nodeB);
    }

    public synchronized void disconnectNode(int nodeId) {
        network.disconnectNode(nodeId);
    }

    public synchronized void reconnectNode(int nodeId) {
        network.reconnectNode(nodeId);
    }

    /** One-way fault: messages from {@code fromId} to {@code toId} are dropped. */
    public synchronized void blockDirection(int fromId, int toId) {
        network.blockDirection(fromId, toId);
    }

    public synchronized void unblockDirection(int fromId, int toId) {
        network.unblockDirection(fromId, toId);
    }

    // ---------------------------------------------------------------
    // Queries
    // ---------------------------------------------------------------

    public synchronized void displayClusterStatus() {

        System.out.println("\n===== RAFT-LITE CLUSTER (t = " + clock.now() + " ms) =====");

        for (RaftNode node : nodes) {
            node.displayStatus();
        }

        System.out.println("=============================\n");
    }

    /**
     * Id of the leader with the highest term, or -1. During a partition an
     * old leader can still believe it leads an older term; it is ignored.
     */
    public int getCurrentLeaderId() {

        RaftNode best = null;

        for (RaftNode node : nodes) {
            if (node.getState() == NodeState.LEADER &&
                    (best == null || node.getCurrentTerm() > best.getCurrentTerm())) {
                best = node;
            }
        }

        return best == null ? -1 : best.getNodeId();
    }

    public ElectionManager getElectionManager() {
        return electionManager;
    }

    /** The event log and statistics for this cluster. */
    public SimulationMonitor getMonitor() {
        return monitor;
    }

    public RaftConfig getConfig() {
        return config;
    }

    /** Sends a cluster-level event to the monitor and to extra listeners. */
    private void notifyClusterListeners(Consumer<SimulationListener> event) {

        event.accept(monitor);

        for (SimulationListener listener : extraListeners) {
            event.accept(listener);
        }
    }

    /** Read-only view of the nodes, in id order (used by the dashboard). */
    public List<RaftNode> getNodes() {
        return Collections.unmodifiableList(nodes);
    }

    /** True if nodes A and B can currently exchange messages over their link. */
    public boolean isLinkConnected(int nodeA, int nodeB) {
        return !network.isLinkDisconnected(nodeA, nodeB) &&
                !network.isDirectionBlocked(nodeA, nodeB) &&
                !network.isDirectionBlocked(nodeB, nodeA);
    }

    /** True if the link between the two nodes is cut in both directions. */
    public boolean isLinkCut(int nodeA, int nodeB) {
        return network.isLinkDisconnected(nodeA, nodeB);
    }

    /** True if messages from {@code fromId} to {@code toId} are dropped by a one-way fault. */
    public boolean isDirectionBlocked(int fromId, int toId) {
        return network.isDirectionBlocked(fromId, toId);
    }

    /** Registers an extra observer of network traffic, timeouts and faults. */
    public void addSimulationListener(SimulationListener listener) {
        network.addListener(listener);
        extraListeners.add(listener);
    }

    /** Registers an extra observer of elections. */
    public void addElectionListener(ElectionListener listener) {
        electionManager.addListener(listener);
    }

    /** Number of nodes in the cluster. */
    public int getClusterSize() {
        return nodes.size();
    }

    // Package-private so tests in this package can inspect a node.
    RaftNode getNodeById(int nodeId) {

        for (RaftNode node : nodes) {
            if (node.getNodeId() == nodeId) {
                return node;
            }
        }

        return null;
    }
}
