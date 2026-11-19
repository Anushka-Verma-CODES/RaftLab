package com.raftlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Delivery, delays and faults of the simulated network. */
class NetworkSimulatorTest {

    private SimulationClock clock;
    private NetworkSimulator network;
    private final RaftNode[] nodes = new RaftNode[4];
    private final List<String> events = new ArrayList<>();

    @BeforeEach
    void setUp() {

        clock = new SimulationClock(3);
        RaftConfig config = RaftConfig.defaults();
        network = new NetworkSimulator(clock, config);
        FakeEnvironment env = new FakeEnvironment(3);

        for (int id = 1; id <= 3; id++) {
            nodes[id] = new RaftNode(id, config, clock);
            nodes[id].attach(env);
            network.registerNode(nodes[id]);
        }

        network.addListener(new SimulationListener() {
            @Override
            public void onLinkDisconnected(int a, int b) {
                events.add("cut " + a + "-" + b);
            }

            @Override
            public void onLinkReconnected(int a, int b) {
                events.add("restored " + a + "-" + b);
            }

            @Override
            public void onMessageBlocked(int from, int to, String reason) {
                events.add("blocked " + from + "->" + to + ": " + reason);
            }

            @Override
            public void onHeartbeatReceived(int leaderId, int followerId, int term) {
                events.add("heartbeat " + leaderId + "->" + followerId);
            }

            @Override
            public void onVoteRequested(int candidateId, int voterId, int term) {
                events.add("vote? " + candidateId + "->" + voterId + " t" + term);
            }

            @Override
            public void onVoteResponded(int voterId, int candidateId, int term,
                                        boolean granted, VoteRejectReason reason) {
                events.add((granted ? "yes " : "no ") + voterId + "->" + candidateId +
                        (reason == null ? "" : " " + reason));
            }
        });
    }

    private static AppendEntries heartbeat(int from, int to, int term) {
        return AppendEntries.heartbeat(from, to, term);
    }

    @Test
    void messagesArriveOnlyAfterTheirLatency() {

        assertTrue(network.send(heartbeat(1, 2, 1)));
        assertTrue(nodes[2].getLeaderId().isEmpty(), "not delivered yet");

        clock.runFor(RaftConfig.defaults().maxLatencyMillis());

        assertEquals(1, nodes[2].getLeaderId().orElseThrow());
        assertEquals(List.of("heartbeat 1->2"), events);
    }

    @Test
    void voteRequestIsAnsweredWithAReason() {

        nodes[2].handleVoteRequest(new VoteRequest(1, 3));   // node 2 already voted for 3

        network.send(new VoteRequest(1, 2, 1, 0, 0, false, false));
        clock.runFor(200);

        assertEquals(List.of("vote? 1->2 t1", "no 2->1 ALREADY_VOTED"), events);
    }

    @Test
    void messageToUnknownNodeIsBlocked() {

        assertFalse(network.send(heartbeat(1, 7, 1)));
        assertEquals(List.of("blocked 1->7: node not found"), events);
    }

    @Test
    void messageToFailedNodeIsBlocked() {

        nodes[2].fail();

        assertFalse(network.send(heartbeat(1, 2, 1)));
        assertEquals(List.of("blocked 1->2: a node has failed"), events);
    }

    @Test
    void cutLinkBlocksBothDirectionsUntilRestored() {

        network.disconnectNodes(1, 2);

        assertFalse(network.send(heartbeat(1, 2, 1)));
        assertFalse(network.send(heartbeat(2, 1, 1)));
        assertTrue(network.send(heartbeat(1, 3, 1)), "other links still work");

        network.reconnectNodes(1, 2);

        assertTrue(network.send(heartbeat(1, 2, 1)));
    }

    @Test
    void linkCutWhileAMessageIsInFlightDropsIt() {

        network.send(heartbeat(1, 2, 1));
        network.disconnectNodes(1, 2);
        clock.runFor(200);

        assertTrue(nodes[2].getLeaderId().isEmpty());
        assertTrue(events.contains("blocked 1->2: link is disconnected (in flight)"), events.toString());
    }

    @Test
    void oneWayBlockOnlyDropsOneDirection() {

        network.blockDirection(2, 1);

        assertFalse(network.send(heartbeat(2, 1, 1)));
        assertTrue(network.send(heartbeat(1, 2, 1)));
        assertTrue(network.isDirectionBlocked(2, 1));
        assertFalse(network.isLinkDisconnected(1, 2));

        network.unblockDirection(2, 1);
        assertTrue(network.send(heartbeat(2, 1, 1)));
    }

    @Test
    void lossRateOfOneDropsEverything() {

        NetworkSimulator lossy = new NetworkSimulator(clock, RaftConfig.defaults().withLossRate(1.0));
        lossy.registerNode(nodes[1]);
        lossy.registerNode(nodes[2]);

        lossy.send(heartbeat(1, 2, 1));
        clock.runFor(200);

        assertTrue(nodes[2].getLeaderId().isEmpty());
    }

    @Test
    void linkChangesAreReportedOnlyWhenTheyChangeSomething() {

        network.disconnectNodes(1, 2);
        network.disconnectNodes(2, 1);
        network.reconnectNodes(1, 2);
        network.reconnectNodes(1, 2);

        assertEquals(List.of("cut 1-2", "restored 1-2"), events);
    }

    @Test
    void isolatingANodeCutsAllItsLinks() {

        network.disconnectNode(2);

        assertEquals(List.of("cut 2-1", "cut 2-3"), events.stream().sorted().toList());
        assertTrue(network.send(heartbeat(1, 3, 1)));

        network.reconnectNode(2);

        assertTrue(network.send(heartbeat(1, 2, 1)));
    }

    @Test
    void replyWithHigherTermMakesAStaleLeaderStepDown() {

        nodes[2].handleVoteRequest(new VoteRequest(4, 3));   // node 2 is in term 4

        network.send(heartbeat(1, 2, 1));
        clock.runFor(200);

        assertTrue(nodes[2].getLeaderId().isEmpty(), "node 2 must not accept the old leader");
        assertEquals(4, nodes[1].getCurrentTerm());
        assertEquals(NodeState.FOLLOWER, nodes[1].getState());
    }
}
