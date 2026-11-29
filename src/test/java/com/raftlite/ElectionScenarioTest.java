package com.raftlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import com.raftlite.monitoring.SimulationEventType;

import org.junit.jupiter.api.Test;

/**
 * Partial-network-failure scenarios from the literature, each run with the
 * Raft-Lite defaults (Pre-Vote + CheckQuorum + stickiness) and, where it
 * makes the point, with those extensions switched off.
 *
 * Sources: Ongaro, "Consensus: Bridging Theory and Practice" (2014), ch. 4,
 * 6, 9; Howard &amp; Abraham, "Raft does not Guarantee Liveness in the face of
 * Network Faults" (2020); Cloudflare, "A Byzantine failure in the real
 * world" (2020).
 */
class ElectionScenarioTest {

    private static final long SEED = 31;

    private static int highestTerm(RaftCluster cluster) {
        return cluster.getNodes().stream().mapToInt(RaftNode::getCurrentTerm).max().orElse(0);
    }

    private static void cutAllExcept(RaftCluster cluster, int node, Set<Integer> keep) {
        for (int other = 1; other <= cluster.getClusterSize(); other++) {
            if (other != node && !keep.contains(other)) {
                cluster.disconnectNodes(node, other);
            }
        }
    }

    // ---------------------------------------------------------------
    // Pre-Vote: an isolated node must not disrupt the cluster on rejoin
    // ---------------------------------------------------------------

    @Test
    void isolatedNodeRejoinsWithoutRaisingTheTerm() {

        RaftCluster cluster = new RaftCluster(5, RaftConfig.defaults(), SEED);
        cluster.electLeaderAndWait(1);
        int term = cluster.getNodeById(1).getCurrentTerm();

        cluster.disconnectNode(5);
        cluster.runFor(10_000);

        assertEquals(term, cluster.getNodeById(5).getCurrentTerm(),
                "Pre-Vote keeps a partitioned node from raising its term");

        cluster.reconnectNode(5);
        cluster.runFor(3000);

        assertEquals(1, cluster.getCurrentLeaderId());
        assertEquals(term, highestTerm(cluster));
    }

    @Test
    void withoutPreVoteTheRejoiningNodeDeposesTheLeader() {

        RaftCluster cluster = new RaftCluster(5, RaftConfig.classic(), SEED);
        cluster.electLeaderAndWait(1);
        int term = cluster.getNodeById(1).getCurrentTerm();

        cluster.disconnectNode(5);
        cluster.runFor(10_000);

        assertTrue(cluster.getNodeById(5).getCurrentTerm() > term + 3,
                "plain Raft: the isolated node keeps raising its term");

        cluster.reconnectNode(5);
        cluster.runFor(3000);

        assertTrue(highestTerm(cluster) > term, "its higher term forced a new election");
    }

    // ---------------------------------------------------------------
    // Howard & Abraham scenario A: two half-connected nodes
    // ---------------------------------------------------------------

    /** Nodes 1, 2, 3 fully connected; node 4 reaches only 2, node 5 only 3. */
    private static RaftCluster scenarioA(RaftConfig config) {

        RaftCluster cluster = new RaftCluster(5, config, SEED);
        cluster.electLeaderAndWait(3);

        cutAllExcept(cluster, 4, Set.of(2));
        cutAllExcept(cluster, 5, Set.of(3));
        return cluster;
    }

    @Test
    void scenarioAKeepsAStableLeaderWithPreVote() {

        RaftCluster cluster = scenarioA(RaftConfig.defaults());
        int term = highestTerm(cluster);

        cluster.runFor(30_000);

        assertEquals(3, cluster.getCurrentLeaderId());
        assertEquals(term, highestTerm(cluster), "no election was able to start");
    }

    @Test
    void scenarioAChurnsTermsInPlainRaft() {

        RaftCluster cluster = scenarioA(RaftConfig.classic());
        int term = highestTerm(cluster);

        cluster.runFor(30_000);

        assertTrue(highestTerm(cluster) >= term + 5,
                "terms went from " + term + " to " + highestTerm(cluster));
    }

    // ---------------------------------------------------------------
    // Howard & Abraham scenario B: a leader that reaches only one follower
    // ---------------------------------------------------------------

    /** Node 5 is down; leader 4 can only reach node 2. */
    private static RaftCluster scenarioB(RaftConfig config) {

        RaftCluster cluster = new RaftCluster(5, config, SEED);
        cluster.crashNode(5);
        cluster.electLeaderAndWait(4);

        cluster.disconnectNodes(4, 1);
        cluster.disconnectNodes(4, 3);
        return cluster;
    }

    @Test
    void scenarioBRecoversThanksToCheckQuorum() {

        RaftCluster cluster = scenarioB(RaftConfig.defaults());

        assertTrue(cluster.runUntil(() -> List.of(1, 2, 3).contains(cluster.getCurrentLeaderId()), 10_000));
        assertNotEquals(NodeState.LEADER, cluster.getNodeById(4).getState());
        assertEquals(1, cluster.getMonitor().getEventLogger()
                .getEvents(SimulationEventType.LEADER_STEPPED_DOWN).stream()
                .filter(e -> e.getDescription().contains("majority")).count());
    }

    @Test
    void scenarioBLivelocksWithPreVoteButNoCheckQuorum() {

        RaftCluster cluster = scenarioB(RaftConfig.defaults().withCheckQuorum(false));

        cluster.runFor(20_000);

        assertEquals(4, cluster.getCurrentLeaderId(), "the useless leader is never replaced");

        int index = cluster.submitCommand("x");
        cluster.runFor(2000);

        assertTrue(cluster.getNodeById(4).getCommitIndex() < index, "and it cannot commit anything");
    }

    // ---------------------------------------------------------------
    // Cloudflare 2020: one degraded link in a three-node cluster
    // ---------------------------------------------------------------

    @Test
    void cloudflareTriangleKeepsTheLeaderAndKeepsCommitting() {

        RaftCluster cluster = new RaftCluster(3, RaftConfig.defaults(), SEED);
        cluster.electLeaderAndWait(3);
        int term = highestTerm(cluster);

        cluster.disconnectNodes(1, 3);
        cluster.runFor(20_000);

        assertEquals(3, cluster.getCurrentLeaderId());
        assertEquals(term, highestTerm(cluster));

        cluster.submitCommand("write");
        cluster.runFor(500);

        assertEquals(List.of("write"), cluster.getNodeById(2).getAppliedCommands());
    }

    @Test
    void cloudflareTriangleChurnsInPlainRaft() {

        RaftCluster cluster = new RaftCluster(3, RaftConfig.classic(), SEED);
        cluster.electLeaderAndWait(3);
        int term = highestTerm(cluster);

        cluster.disconnectNodes(1, 3);
        cluster.runFor(20_000);

        assertTrue(highestTerm(cluster) >= term + 3,
                "terms went from " + term + " to " + highestTerm(cluster));
    }

    // ---------------------------------------------------------------
    // CheckQuorum
    // ---------------------------------------------------------------

    @Test
    void isolatedLeaderStepsDownWithinAboutOneElectionTimeout() {

        RaftCluster cluster = new RaftCluster(5, RaftConfig.defaults(), SEED);
        cluster.electLeaderAndWait(1);
        cluster.disconnectNode(1);

        RaftConfig config = cluster.getConfig();
        cluster.runFor(config.minElectionTimeout() + 2 * config.heartbeatMillis());

        assertEquals(NodeState.FOLLOWER, cluster.getNodeById(1).getState());
        assertTrue(cluster.runUntil(() -> cluster.getCurrentLeaderId() > 1, 10_000));
    }

    @Test
    void leaderThatCanSendButNotHearStepsDown() {

        RaftCluster cluster = new RaftCluster(5, RaftConfig.defaults(), SEED);
        cluster.electLeaderAndWait(1);

        for (int follower = 2; follower <= 5; follower++) {
            cluster.blockDirection(follower, 1);
        }

        assertTrue(cluster.runUntil(() -> cluster.getNodeById(1).getState() != NodeState.LEADER, 3000));
        assertTrue(cluster.runUntil(() -> cluster.getCurrentLeaderId() > 1, 10_000));
    }

    // ---------------------------------------------------------------
    // Split votes
    // ---------------------------------------------------------------

    @Test
    void simultaneousTimeoutsStillEndWithOneLeader() {

        for (long seed = 1; seed <= 50; seed++) {

            RaftCluster cluster = new RaftCluster(5, RaftConfig.defaults(), seed);

            for (int id = 1; id <= 5; id++) {
                cluster.expireTimer(id);   // everybody campaigns at the same instant
            }

            assertTrue(cluster.runUntil(() -> cluster.getCurrentLeaderId() != -1, 15_000),
                    "seed " + seed + " found no leader");

            long leaders = cluster.getNodes().stream()
                    .filter(n -> n.getState() == NodeState.LEADER).count();
            assertEquals(1, leaders, "seed " + seed);
        }
    }

    // ---------------------------------------------------------------
    // Leadership transfer
    // ---------------------------------------------------------------

    @Test
    void transferSucceedsEvenThoughFollowersAreSticky() {

        RaftCluster cluster = new RaftCluster(5, RaftConfig.defaults(), SEED);
        cluster.electLeaderAndWait(1);

        assertTrue(cluster.transferLeadership(4));
        assertTrue(cluster.runUntil(() -> cluster.getCurrentLeaderId() == 4, 1000));

        assertTrue(cluster.getMonitor().getEventLogger()
                .getEvents(SimulationEventType.LEADERSHIP_TRANSFER).stream()
                .anyMatch(e -> e.getDescription().startsWith("Leadership moved from Node 1 to Node 4")));
    }

    @Test
    void transferToAnUnreachableNodeIsAbortedAndTheLeaderResumes() {

        RaftCluster cluster = new RaftCluster(5, RaftConfig.defaults(), SEED);
        cluster.electLeaderAndWait(1);
        cluster.disconnectNodes(1, 4);

        assertTrue(cluster.transferLeadership(4));
        assertEquals(-1, cluster.submitCommand("x"));

        cluster.runFor(cluster.getConfig().minElectionTimeout() + 100);

        assertEquals(1, cluster.getCurrentLeaderId());
        assertTrue(cluster.submitCommand("x") > 0, "commands are accepted again");
        assertTrue(cluster.getMonitor().getEventLogger()
                .getEvents(SimulationEventType.LEADERSHIP_TRANSFER).stream()
                .anyMatch(e -> e.getDescription().contains("aborted")));
    }

    @Test
    void expiringAFollowerTimerDoesNotDisturbAHealthyLeader() {

        RaftCluster cluster = new RaftCluster(5, RaftConfig.defaults(), SEED);
        cluster.electLeaderAndWait(2);
        int term = highestTerm(cluster);

        for (int id : new int[] {1, 3, 4, 5}) {
            cluster.expireTimer(id);
        }
        cluster.runFor(1000);

        assertEquals(2, cluster.getCurrentLeaderId());
        assertEquals(term, highestTerm(cluster));
    }
}
