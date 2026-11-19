package com.raftlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Log replication: commit, catch-up, and overwriting uncommitted entries. */
class ReplicationTest {

    private RaftCluster cluster;

    @BeforeEach
    void setUp() {
        cluster = new RaftCluster(5, RaftConfig.defaults(), 17);
        assertTrue(cluster.electLeaderAndWait(1));
    }

    private List<String> applied(int nodeId) {
        return cluster.getNodeById(nodeId).getAppliedCommands();
    }

    @Test
    void commandsAreCommittedAndAppliedInTheSameOrderEverywhere() {

        for (String command : List.of("a", "b", "c")) {
            assertTrue(cluster.submitCommand(command) > 0);
        }

        cluster.runFor(1000);

        for (int id = 1; id <= 5; id++) {
            assertEquals(List.of("a", "b", "c"), applied(id), "node " + id);
        }

        assertEquals(4, cluster.getElectionManager().getCommittedCount(), "no-op + three commands");
    }

    @Test
    void commandsCommitWithOnlyAMajorityAlive() {

        cluster.crashNode(4);
        cluster.crashNode(5);

        cluster.submitCommand("x");
        cluster.runFor(1000);

        assertEquals(List.of("x"), applied(1));
        assertEquals(List.of("x"), applied(2));
        assertEquals(List.of("x"), applied(3));
    }

    @Test
    void crashedFollowerCatchesUpAfterRecovery() {

        cluster.crashNode(5);

        for (int i = 0; i < 40; i++) {
            cluster.submitCommand("c" + i);
        }
        cluster.runFor(500);

        cluster.recoverNode(5);
        cluster.runFor(2000);

        assertEquals(applied(1), applied(5));
        assertEquals(40, applied(5).size());
    }

    @Test
    void leaderCutOffFromTheMajorityCommitsNothingAndItsEntriesAreReplaced() {

        // Leader 1 can only reach node 2.
        for (int other : new int[] {3, 4, 5}) {
            cluster.disconnectNodes(1, other);
        }

        int index = cluster.getNodeById(1).submit("lost");
        cluster.runFor(300);

        int commitBefore = cluster.getNodeById(1).getCommitIndex();
        assertTrue(commitBefore < index, "two copies out of five is not a majority");

        // The majority side elects a new leader and writes something else.
        assertTrue(cluster.runUntil(() -> {
            int leader = cluster.getCurrentLeaderId();
            return leader >= 3;
        }, 10_000));
        cluster.submitCommand("kept");
        cluster.runFor(500);

        for (int other : new int[] {3, 4, 5}) {
            cluster.reconnectNodes(1, other);
        }
        cluster.runFor(2000);

        for (int id = 1; id <= 5; id++) {
            assertEquals(List.of("kept"), applied(id), "node " + id);
            assertTrue(cluster.getNodeById(id).getLog().stream()
                    .noneMatch(e -> e.command().equals("lost")), "node " + id);
        }
    }

    @Test
    void commandsStillCommitOnALossyNetwork() {

        RaftCluster lossy = new RaftCluster(5, RaftConfig.defaults().withLossRate(0.2), 23);
        assertTrue(lossy.runUntil(() -> lossy.getCurrentLeaderId() != -1, 20_000));

        lossy.submitCommand("y");

        assertTrue(lossy.runUntil(() -> lossy.getNodes().stream()
                .filter(n -> n.getAppliedCommands().contains("y")).count() >= 3, 10_000));
    }

    @Test
    void handingOverLeadershipKeepsEveryCommittedEntry() {

        cluster.submitCommand("before");
        assertTrue(cluster.transferLeadership(4));
        assertEquals(-1, cluster.submitCommand("during"), "commands wait while leadership moves");

        assertTrue(cluster.runUntil(() -> cluster.getCurrentLeaderId() == 4, 2000));

        cluster.submitCommand("after");
        cluster.runFor(1000);

        for (int id = 1; id <= 5; id++) {
            assertEquals(List.of("before", "after"), applied(id), "node " + id);
        }
    }
}
