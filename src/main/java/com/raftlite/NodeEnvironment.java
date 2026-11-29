package com.raftlite;

import java.util.List;
import java.util.function.Consumer;

/**
 * What a {@link RaftNode} needs from the cluster around it: a way to send
 * messages, the list of peers, and somewhere to report events. Implemented by
 * {@link RaftCluster}; tests can supply their own.
 */
interface NodeEnvironment {

    void send(RaftMessage message);

    List<Integer> peersOf(int nodeId);

    int clusterSize();

    ElectionManager elections();

    void notifySimulation(Consumer<SimulationListener> event);
}
