package com.raftlite;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/**
 * Stand-in cluster for testing one {@link RaftNode} on its own: it records
 * every message the node sends instead of delivering it.
 */
final class FakeEnvironment implements NodeEnvironment {

    final List<RaftMessage> sent = new ArrayList<>();
    final ElectionManager elections;
    private final int clusterSize;

    FakeEnvironment(int clusterSize) {
        this.clusterSize = clusterSize;
        this.elections = new ElectionManager(List.of());
    }

    /** A started node with id {@code nodeId} in a cluster of {@code clusterSize}. */
    static RaftNode node(int nodeId, FakeEnvironment env, SimulationClock clock) {
        RaftNode node = new RaftNode(nodeId, RaftConfig.defaults(), clock);
        node.attach(env);
        node.start();
        return node;
    }

    @Override
    public void send(RaftMessage message) {
        sent.add(message);
    }

    @Override
    public List<Integer> peersOf(int nodeId) {
        return IntStream.rangeClosed(1, clusterSize).filter(id -> id != nodeId).boxed().toList();
    }

    @Override
    public int clusterSize() {
        return clusterSize;
    }

    @Override
    public ElectionManager elections() {
        return elections;
    }

    @Override
    public void notifySimulation(Consumer<SimulationListener> event) {
    }

    <T extends RaftMessage> List<T> sentOfType(Class<T> type) {
        return sent.stream().filter(type::isInstance).map(type::cast).toList();
    }
}
