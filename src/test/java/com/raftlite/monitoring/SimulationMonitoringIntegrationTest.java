package com.raftlite.monitoring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import com.raftlite.RaftCluster;
import com.raftlite.RaftConfig;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Checks that real simulator activity reaches the monitoring module. The
 * cluster runs on its virtual clock with a fixed seed, so every run is the same.
 */
class SimulationMonitoringIntegrationTest {

    private RaftCluster cluster;
    private SimulationMonitor monitor;

    @BeforeEach
    void setUp() {
        cluster = new RaftCluster(5, RaftConfig.defaults(), 21);
        monitor = cluster.getMonitor();
    }

    @Test
    void electionIsLoggedAndCountedFromTheRealSimulator() {

        cluster.electLeaderAndWait(3);

        StatisticsTracker statistics = monitor.getStatisticsTracker();
        EventLogger logger = monitor.getEventLogger();

        assertEquals(3, cluster.getCurrentLeaderId());
        assertEquals(1, statistics.getTotalElections());
        assertEquals(1, statistics.getSuccessfulElections());
        assertEquals(0, statistics.getFailedElections());
        assertEquals(1, statistics.getLeaderChanges());
        assertEquals(1, statistics.getElectionDurationSamples());

        // At least one AppendEntries to each follower, all accepted.
        assertTrue(statistics.getHeartbeatsSent() >= 4);
        assertEquals(statistics.getHeartbeatsSent(), statistics.getHeartbeatsReceived());

        List<SimulationEvent> started = logger.getEvents(SimulationEventType.ELECTION_STARTED);
        List<SimulationEvent> elected = logger.getEvents(SimulationEventType.LEADER_ELECTED);
        List<SimulationEvent> changed = logger.getEvents(SimulationEventType.LEADER_CHANGED);

        assertEquals(1, started.size());
        assertEquals(1, elected.size());
        assertEquals(1, changed.size());

        assertEquals(3, started.get(0).getNodeId());
        assertEquals(1, started.get(0).getTerm());
        assertTrue(elected.get(0).getDescription().contains("3 vote(s)"),
                elected.get(0).getDescription());
        assertTrue(changed.get(0).getDescription().contains("first leader"),
                changed.get(0).getDescription());

        assertEquals(SimulationEventType.ELECTION_STARTED, logger.getEvents().get(0).getType());

        // The leader's no-op entry was committed.
        assertEquals(1, logger.getEvents(SimulationEventType.ENTRY_COMMITTED).size());
        assertEquals(1, statistics.getEntriesCommitted());
    }

    @Test
    void leaderChangeIsDetectedAcrossRealElections() {

        cluster.electLeaderAndWait(3);
        cluster.electLeaderAndWait(1);

        StatisticsTracker statistics = monitor.getStatisticsTracker();

        assertEquals(1, cluster.getCurrentLeaderId());
        assertEquals(2, statistics.getTotalElections());
        assertEquals(2, statistics.getSuccessfulElections());
        assertEquals(2, statistics.getLeaderChanges());

        String description = monitor.getEventLogger()
                .getEvents(SimulationEventType.LEADER_CHANGED)
                .get(1)
                .getDescription();

        assertTrue(description.contains("to Node 1"), description);
        assertEquals(1, monitor.getEventLogger()
                .getEvents(SimulationEventType.LEADER_STEPPED_DOWN).size());
        assertNotNull(monitor.getStatistics().toDisplayString());
    }

    @Test
    void crashAndRecoveryAreLoggedOnlyOnce() {

        cluster.electLeaderAndWait(3);
        cluster.crashNode(2);

        StatisticsTracker statistics = monitor.getStatisticsTracker();

        assertEquals(1, statistics.getNodeFailures());

        cluster.crashNode(2);
        assertEquals(1, statistics.getNodeFailures());

        cluster.recoverNode(2);
        cluster.recoverNode(2);
        assertEquals(1, statistics.getNodeRecoveries());

        cluster.crashNode(99);
        cluster.recoverNode(99);

        assertEquals(1, statistics.getNodeFailures());
        assertEquals(1, statistics.getNodeRecoveries());
        assertEquals(1, monitor.getEventLogger().getEvents(SimulationEventType.NODE_FAILED).size());
        assertEquals(1, monitor.getEventLogger().getEvents(SimulationEventType.NODE_RECOVERED).size());
    }

    @Test
    void failedNodeTrafficIsBlockedAndCounted() {

        cluster.electLeaderAndWait(3);
        cluster.crashNode(2);
        cluster.broadcastHeartbeats();

        StatisticsTracker statistics = monitor.getStatisticsTracker();

        assertTrue(statistics.getMessagesBlocked() >= 1);
        assertEquals(statistics.getMessagesBlocked(),
                monitor.getEventLogger().getEvents(SimulationEventType.MESSAGE_BLOCKED).size());
    }

    @Test
    void failedNodeCannotStartAnElectionAndIsNotCounted() {

        cluster.electLeaderAndWait(3);
        cluster.crashNode(2);

        long electionsBefore = monitor.getStatisticsTracker().getTotalElections();
        int eventsBefore = monitor.getEventLogger().getEventCount();

        cluster.electLeader(2);

        assertEquals(electionsBefore, monitor.getStatisticsTracker().getTotalElections());
        assertEquals(eventsBefore, monitor.getEventLogger().getEventCount());
        assertEquals(3, cluster.getCurrentLeaderId());
    }

    @Test
    void refusedVotesAreLoggedWithTheirReason() {

        cluster.electLeaderAndWait(3);

        // Node 1's timer fires while the leader is healthy: Pre-Vote is refused.
        cluster.expireTimer(1);
        cluster.runFor(200);

        List<SimulationEvent> rejected =
                monitor.getEventLogger().getEvents(SimulationEventType.VOTE_REJECTED);

        assertFalse(rejected.isEmpty());
        assertTrue(rejected.stream().anyMatch(e -> e.getDescription().contains("leader still alive")),
                rejected.toString());
        assertTrue(monitor.getStatisticsTracker().getVoteRejections().get("LEADER_ALIVE") >= 3);
        assertEquals(1, monitor.getEventLogger().getEvents(SimulationEventType.PRE_VOTE_FAILED).size());
        assertEquals(3, cluster.getCurrentLeaderId());
    }

    @Test
    void disconnectAndReconnectAreLoggedFromTheRealNetwork() {

        cluster.disconnectNodes(1, 3);
        cluster.disconnectNodes(1, 3);

        assertEquals(1, monitor.getEventLogger()
                .getEvents(SimulationEventType.LINK_DISCONNECTED).size());

        cluster.reconnectNodes(1, 3);

        assertEquals(1, monitor.getEventLogger()
                .getEvents(SimulationEventType.LINK_RECONNECTED).size());
    }

    @Test
    void everyRecordedEventIsCompleteAndOrdered() {

        cluster.electLeaderAndWait(3);
        cluster.crashNode(2);
        cluster.electLeaderAndWait(1);

        List<SimulationEvent> events = monitor.getEventLogger().getEvents();

        assertFalse(events.isEmpty());

        for (SimulationEvent event : events) {
            assertNotNull(event.getTimestamp());
            assertNotNull(event.getType());
            assertFalse(event.getDescription().isBlank());
            assertTrue(event.getNodeId() >= 0);
            assertFalse(event.toLogLine().isBlank());
        }

        int startedIndex = events.indexOf(monitor.getEventLogger()
                .getEvents(SimulationEventType.ELECTION_STARTED).get(0));
        int firstHeartbeatIndex = events.indexOf(monitor.getEventLogger()
                .getEvents(SimulationEventType.HEARTBEAT_SENT).get(0));

        assertTrue(startedIndex < firstHeartbeatIndex);
    }
}
