package com.raftlite;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Asynchronous network between the nodes.
 *
 * Each message is delivered after a random delay on the {@link SimulationClock},
 * so messages overlap, arrive out of order and can race each other, as on a
 * real network. A message can be lost because:
 * <ul>
 *   <li>a node involved has crashed</li>
 *   <li>the link is cut in both directions ({@link #disconnectNodes})</li>
 *   <li>only one direction is cut ({@link #blockDirection}), modelling the
 *       partial faults that break plain Raft (e.g. the 2020 Cloudflare etcd outage)</li>
 *   <li>random loss ({@link RaftConfig#lossRate()})</li>
 * </ul>
 * Faults are checked when a message is sent and again when it arrives, so a
 * link cut while a message is in flight drops it.
 */
public class NetworkSimulator {

    private final SimulationClock clock;
    private final RaftConfig config;

    private final Map<Integer, RaftNode> nodes = new ConcurrentHashMap<>();

    // "a-b" with a < b: both directions cut.
    private final Set<String> disconnectedLinks = ConcurrentHashMap.newKeySet();

    // "a>b": only messages from a to b are dropped.
    private final Set<String> blockedDirections = ConcurrentHashMap.newKeySet();

    // Observers such as the monitoring module. They are only told about
    // messages that were actually sent, delivered or blocked.
    private final List<SimulationListener> listeners = new CopyOnWriteArrayList<>();

    public NetworkSimulator(SimulationClock clock, RaftConfig config) {
        this.clock = clock;
        this.config = config;
    }

    public void addListener(SimulationListener listener) {
        listeners.add(Objects.requireNonNull(listener, "listener must not be null"));
    }

    public void removeListener(SimulationListener listener) {
        listeners.remove(listener);
    }

    public void registerNode(RaftNode node) {
        nodes.put(node.getNodeId(), node);
    }

    // ---------------------------------------------------------------
    // Sending and delivering
    // ---------------------------------------------------------------

    /**
     * Puts a message on the wire.
     *
     * @return true if the message left the sender; it can still be lost on the way
     */
    public boolean send(RaftMessage message) {

        String problem = deliveryProblem(message);

        if (problem != null) {
            notifyBlocked(message, problem);
            return false;
        }

        if (message instanceof AppendEntries append) {
            listeners.forEach(l -> l.onHeartbeatSent(append.senderId(), append.receiverId(), append.term()));
        }

        if (config.lossRate() > 0 && clock.random().nextDouble() < config.lossRate()) {
            notifyBlocked(message, "message lost");
            return true;
        }

        long delay = clock.randomBetween(config.minLatencyMillis(), config.maxLatencyMillis() + 1);
        clock.schedule(delay, () -> deliver(message));
        return true;
    }

    private void deliver(RaftMessage message) {

        String problem = deliveryProblem(message);

        if (problem != null) {
            notifyBlocked(message, problem + " (in flight)");
            return;
        }

        RaftNode receiver = nodes.get(message.receiverId());

        if (message instanceof VoteRequest request) {
            listeners.forEach(l -> {
                if (request.preVote()) {
                    l.onPreVoteRequested(request.senderId(), request.receiverId(), request.term());
                } else {
                    l.onVoteRequested(request.senderId(), request.receiverId(), request.term());
                }
            });
        }

        if (message instanceof VoteResponse response) {
            listeners.forEach(l -> {
                if (response.preVote()) {
                    l.onPreVoteResponded(response.senderId(), response.receiverId(),
                            response.roundTerm(), response.granted(), response.reason());
                } else {
                    l.onVoteResponded(response.senderId(), response.receiverId(),
                            response.term(), response.granted(), response.reason());
                }
            });
        }

        RaftMessage reply = receiver.receive(message);

        if (message instanceof AppendEntries append &&
                reply instanceof AppendEntriesResponse answer && answer.accepted()) {
            listeners.forEach(l -> l.onHeartbeatReceived(append.senderId(), append.receiverId(), append.term()));
        }

        if (reply != null) {
            send(reply);
        }
    }

    /** Why the message cannot travel right now, or null if it can. */
    private String deliveryProblem(RaftMessage message) {

        RaftNode sender = nodes.get(message.senderId());
        RaftNode receiver = nodes.get(message.receiverId());

        if (sender == null || receiver == null) {
            return "node not found";
        }

        if (sender.getState() == NodeState.FAILED || receiver.getState() == NodeState.FAILED) {
            return "a node has failed";
        }

        if (disconnectedLinks.contains(linkKey(message.senderId(), message.receiverId()))) {
            return "link is disconnected";
        }

        if (blockedDirections.contains(directionKey(message.senderId(), message.receiverId()))) {
            return "direction is blocked";
        }

        return null;
    }

    private void notifyBlocked(RaftMessage message, String reason) {
        listeners.forEach(l -> l.onMessageBlocked(message.senderId(), message.receiverId(), reason));
    }

    // ---------------------------------------------------------------
    // Links
    // ---------------------------------------------------------------

    public void disconnectNodes(int nodeA, int nodeB) {

        if (!nodes.containsKey(nodeA) || !nodes.containsKey(nodeB) || nodeA == nodeB) {
            return;
        }

        if (!disconnectedLinks.add(linkKey(nodeA, nodeB))) {
            return;
        }

        System.out.println("Connection disconnected between Node " + nodeA + " and Node " + nodeB);
        listeners.forEach(l -> l.onLinkDisconnected(nodeA, nodeB));
    }

    public void reconnectNodes(int nodeA, int nodeB) {

        if (!disconnectedLinks.remove(linkKey(nodeA, nodeB))) {
            return;
        }

        System.out.println("Connection restored between Node " + nodeA + " and Node " + nodeB);
        listeners.forEach(l -> l.onLinkReconnected(nodeA, nodeB));
    }

    public void disconnectNode(int nodeId) {

        if (!nodes.containsKey(nodeId)) {
            return;
        }

        for (Integer other : nodes.keySet()) {
            if (other != nodeId) {
                disconnectNodes(nodeId, other);
            }
        }
    }

    public void reconnectNode(int nodeId) {

        if (!nodes.containsKey(nodeId)) {
            return;
        }

        for (Integer other : nodes.keySet()) {
            if (other != nodeId) {
                reconnectNodes(nodeId, other);
            }
        }
    }

    /** Drops every message from {@code fromId} to {@code toId}; the other direction still works. */
    public void blockDirection(int fromId, int toId) {
        if (nodes.containsKey(fromId) && nodes.containsKey(toId) && fromId != toId) {
            blockedDirections.add(directionKey(fromId, toId));
        }
    }

    public void unblockDirection(int fromId, int toId) {
        blockedDirections.remove(directionKey(fromId, toId));
    }

    /** True if the direct link between the two nodes is currently cut in both directions. */
    public boolean isLinkDisconnected(int nodeA, int nodeB) {
        return disconnectedLinks.contains(linkKey(nodeA, nodeB));
    }

    public boolean isDirectionBlocked(int fromId, int toId) {
        return blockedDirections.contains(directionKey(fromId, toId));
    }

    private static String linkKey(int nodeA, int nodeB) {
        return Math.min(nodeA, nodeB) + "-" + Math.max(nodeA, nodeB);
    }

    private static String directionKey(int fromId, int toId) {
        return fromId + ">" + toId;
    }
}
