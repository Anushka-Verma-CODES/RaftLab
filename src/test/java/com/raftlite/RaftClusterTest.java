package com.raftlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import com.raftlite.monitoring.SimulationEvent;
import com.raftlite.monitoring.SimulationEventType;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Fault-tolerance scenarios on a whole 5-node cluster, on the virtual clock. */
class RaftClusterTest {

    private RaftCluster cluster;

    @BeforeEach
    void setUp() {
        cluster = new RaftCluster(5, RaftConfig.defaults(), 5);
    }

    @AfterEach
    void tearDown() {
        cluster.stop();
    }

    private NodeState stateOf(int id) {
        return cluster.getNodeById(id).getState();
    }

    @Test
    void initialElectionProducesOneLeaderThatEveryoneFollows() {

        assertTrue(cluster.electLeaderAndWait(3));

        assertEquals(3, cluster.getCurrentLeaderId());
        assertEquals(5, cluster.getClusterSize());

        for (int id = 1; id <= 5; id++) {
            assertEquals(3, cluster.getNodeById(id).getLeaderId().orElseThrow(),
                    "node " + id + " should follow node 3");
        }
    }

    @Test
    void clusterElectsALeaderOnItsOwnFromTimeouts() {

        assertTrue(cluster.runUntil(() -> cluster.getCurrentLeaderId() != -1, 10_000));
    }

    @Test
    void newLeaderIsElectedAfterTheLeaderCrashes() {

        cluster.electLeaderAndWait(1);
        cluster.crashNode(1);

        assertEquals(-1, cluster.getCurrentLeaderId());

        assertTrue(cluster.electLeaderAndWait(2));
        assertEquals(NodeState.FAILED, stateOf(1));
    }

    @Test
    void timeoutElectsANewLeaderWhenTheLeaderIsCrashed() {

        cluster.electLeaderAndWait(1);
        cluster.crashNode(1);

        assertTrue(cluster.runUntil(() -> cluster.getCurrentLeaderId() != -1, 10_000));
        assertNotEquals(1, cluster.getCurrentLeaderId());
        assertTrue(cluster.getMonitor().getStatistics().electionTimeouts() >= 1);
    }

    @Test
    void crashedNodeRecoversAsFollowerAndAcceptsTheCurrentLeader() {

        cluster.electLeaderAndWait(1);
        cluster.crashNode(3);
        cluster.recoverNode(3);

        assertEquals(NodeState.FOLLOWER, stateOf(3));

        cluster.broadcastHeartbeats();

        assertEquals(1, cluster.getNodeById(3).getLeaderId().orElseThrow());
    }

    @Test
    void minorityPartitionCannotElectALeader() {

        cluster.electLeaderAndWait(1);

        // Nodes 4 and 5 are cut off from 1, 2 and 3.
        for (int inside : new int[] {4, 5}) {
            for (int outside : new int[] {1, 2, 3}) {
                cluster.disconnectNodes(inside, outside);
            }
        }

        assertTrue(!cluster.electLeaderAndWait(4));

        cluster.runFor(10_000);

        assertEquals(NodeState.LEADER, stateOf(1));
        assertTrue(stateOf(4) != NodeState.LEADER && stateOf(5) != NodeState.LEADER);
    }

    /**
     * An isolated old leader is reconnected while a newer leader exists. It
     * must step down, and no follower may accept it as leader of the new term.
     * Here CheckQuorum is off, so the old leader really is still LEADER when
     * it comes back.
     */
    @Test
    void reconnectedOldLeaderDoesNotTakeOverFollowersOfTheNewTerm() {

        cluster = new RaftCluster(5, RaftConfig.defaults().withCheckQuorum(false), 5);

        cluster.electLeaderAndWait(1);           // term 1: leader 1
        cluster.disconnectNode(1);
        cluster.electLeaderAndWait(3);           // term 2: leader 3
        cluster.reconnectNode(1);

        assertEquals(NodeState.LEADER, stateOf(1));

        cluster.broadcastHeartbeats();

        assertEquals(NodeState.FOLLOWER, stateOf(1));
        assertEquals(NodeState.LEADER, stateOf(3));

        List<SimulationEvent> acceptedFromOldLeader = cluster.getMonitor()
                .getEventLogger()
                .getEvents(SimulationEventType.HEARTBEAT_RECEIVED)
                .stream()
                .filter(e -> e.getTerm() == 2 && e.getDescription().endsWith("from Node 1"))
                .toList();

        assertEquals(List.of(), acceptedFromOldLeader);

        for (int id : new int[] {1, 2, 4, 5}) {
            assertEquals(3, cluster.getNodeById(id).getLeaderId().orElseThrow(),
                    "node " + id + " should follow node 3");
        }
    }

    @Test
    void extraListenersReceiveClusterAndElectionEvents() {

        List<String> seen = new java.util.ArrayList<>();

        cluster.addSimulationListener(new SimulationListener() {
            @Override
            public void onNodeFailed(int nodeId) {
                seen.add("failed " + nodeId);
            }

            @Override
            public void onNodeRecovered(int nodeId) {
                seen.add("recovered " + nodeId);
            }
        });

        cluster.addElectionListener(new ElectionListener() {
            @Override
            public void onLeaderElected(int leaderId, int term, int votes, long durationMillis) {
                seen.add("leader " + leaderId);
            }
        });

        cluster.electLeaderAndWait(2);
        cluster.crashNode(4);
        cluster.recoverNode(4);

        assertEquals(List.of("leader 2", "failed 4", "recovered 4"), seen);
        assertTrue(cluster.isLinkConnected(1, 2));
        cluster.disconnectNodes(1, 2);
        assertTrue(!cluster.isLinkConnected(2, 1));
    }

    @Test
    void operationsOnUnknownNodesAreIgnored() {

        cluster.electLeaderAndWait(1);

        cluster.crashNode(42);
        cluster.recoverNode(42);
        cluster.disconnectNodes(1, 42);
        cluster.electLeader(42);
        cluster.expireTimer(42);

        assertEquals(1, cluster.getCurrentLeaderId());
        assertEquals(0, cluster.getMonitor().getStatistics().nodeFailures());
    }

    @Test
    void sameSeedGivesTheSameHistory() {

        RaftCluster a = new RaftCluster(5, RaftConfig.defaults(), 99);
        RaftCluster b = new RaftCluster(5, RaftConfig.defaults(), 99);

        a.runFor(20_000);
        b.runFor(20_000);

        assertEquals(a.getElectionManager().getLeaderHistory(), b.getElectionManager().getLeaderHistory());
        assertEquals(a.getMonitor().getEventLogger().getEventCount(),
                b.getMonitor().getEventLogger().getEventCount());
    }

    @Test
    void realTimeDriverAdvancesTheClock() throws InterruptedException {

        cluster.setSpeed(20);
        cluster.start();
        Thread.sleep(300);
        cluster.stop();

        assertTrue(cluster.now() > 1000, "virtual time " + cluster.now());
    }
}
