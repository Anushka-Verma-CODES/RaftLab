package com.raftlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The majority rule, the leader history and the safety checks. */
class ElectionManagerTest {

    private RaftCluster cluster;
    private ElectionManager elections;
    private final List<String> calls = new ArrayList<>();

    @BeforeEach
    void setUp() {

        cluster = new RaftCluster(5, RaftConfig.defaults(), 11);
        elections = cluster.getElectionManager();

        elections.addListener(new ElectionListener() {
            @Override
            public void onElectionStarted(int candidateId, int term) {
                calls.add("started " + candidateId + " t" + term);
            }

            @Override
            public void onLeaderElected(int leaderId, int term, int votes, long durationMillis) {
                calls.add("elected " + leaderId + " t" + term);
            }

            @Override
            public void onElectionFailed(int candidateId, int term, int votes, int majority) {
                calls.add("failed " + candidateId + " t" + term + " v" + votes + "/" + majority);
            }
        });
    }

    @Test
    void majorityIsMoreThanHalfOfTheCluster() {

        assertEquals(1, ElectionManager.majorityOf(1));
        assertEquals(2, ElectionManager.majorityOf(3));
        assertEquals(3, ElectionManager.majorityOf(4));
        assertEquals(3, ElectionManager.majorityOf(5));
        assertEquals(3, elections.getMajority());
    }

    @Test
    void candidateWithAMajorityBecomesLeader() {

        assertTrue(cluster.electLeaderAndWait(2));

        assertEquals(2, elections.getLeaderForTerm(1).orElseThrow());
        assertEquals(List.of("started 2 t1", "elected 2 t1"), calls);

        for (int id : new int[] {1, 3, 4, 5}) {
            assertEquals(1, cluster.getNodeById(id).getCurrentTerm());
        }
    }

    @Test
    void electionSucceedsWithExactlyAMajorityAlive() {

        cluster.crashNode(4);
        cluster.crashNode(5);

        assertTrue(cluster.electLeaderAndWait(1));
    }

    @Test
    void electionFailsAsSoonAsAMajorityIsImpossible() {

        cluster.crashNode(3);
        cluster.crashNode(4);
        cluster.crashNode(5);

        // Two live nodes cannot answer "no" three times, so the round stays
        // undecided until the timer fires: a split vote, reported as failed.
        cluster.electLeader(1);
        cluster.runFor(RaftConfig.defaults().maxElectionTimeout());

        assertEquals(NodeState.FOLLOWER, cluster.getNodeById(1).getState(),
                "after the failed round node 1 is back to Pre-Vote, which keeps it a follower");
        assertTrue(elections.getLeaderForTerm(1).isEmpty());
        assertTrue(calls.contains("failed 1 t1 v2/3"), calls.toString());
    }

    @Test
    void historyRecordsTheLeaderOfEveryTerm() {

        cluster.electLeaderAndWait(1);
        cluster.electLeaderAndWait(3);
        cluster.electLeaderAndWait(5);

        assertEquals(3, elections.getElectionAttempts());
        assertEquals(1, elections.getLeaderHistory().get(1));
        assertEquals(3, elections.getLeaderHistory().get(2));
        assertEquals(5, elections.getLeaderHistory().get(3));

        assertEquals(NodeState.FOLLOWER, cluster.getNodeById(1).getState());
        assertEquals(NodeState.FOLLOWER, cluster.getNodeById(3).getState());
        assertEquals(NodeState.LEADER, cluster.getNodeById(5).getState());
    }

    @Test
    void leaderHistoryCannotBeModifiedFromOutside() {

        cluster.electLeaderAndWait(1);

        assertThrows(UnsupportedOperationException.class,
                () -> elections.getLeaderHistory().put(2, 2));
    }

    // ---------------------------------------------------------------
    // Safety checks: a deliberately broken event must be caught
    // ---------------------------------------------------------------

    @Test
    void votingTwiceInOneTermIsAViolation() {

        elections.voteCast(4, 2, 3);
        elections.voteCast(4, 2, 3);   // repeating the same vote is fine

        assertThrows(SafetyViolationException.class, () -> elections.voteCast(4, 2, 5));
    }

    @Test
    void twoLeadersInOneTermIsAViolation() {

        cluster.electLeaderAndWait(1);

        assertThrows(SafetyViolationException.class,
                () -> elections.leaderElected(cluster.getNodeById(2), 1, 3, 0));
    }

    @Test
    void applyingDifferentEntriesAtOneIndexIsAViolation() {

        elections.entryApplied(1, new LogEntry(1, 1, "a"));
        elections.entryApplied(2, new LogEntry(1, 1, "a"));

        assertThrows(SafetyViolationException.class,
                () -> elections.entryApplied(3, new LogEntry(1, 2, "b")));
    }

    @Test
    void leaderWithoutACommittedEntryIsAViolation() {

        cluster.electLeaderAndWait(1);
        cluster.submitCommand("x");
        cluster.runFor(500);

        // A follower that holds every committed entry passes the check...
        elections.leaderElected(cluster.getNodeById(3), 7, 3, 0);

        // ...but a node with an empty log could never be a legal leader.
        RaftNode empty = new RaftNode(9, RaftConfig.defaults(), new SimulationClock(0));
        assertThrows(SafetyViolationException.class, () -> elections.leaderElected(empty, 8, 3, 0));
    }
}
