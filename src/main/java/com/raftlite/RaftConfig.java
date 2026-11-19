package com.raftlite;

/**
 * Timing and feature settings for one simulated cluster.
 *
 * The defaults follow the timing rule from Ongaro's thesis (ch. 3):
 * broadcastTime is much smaller than electionTimeout, which is much smaller
 * than the time between failures. One message takes 10-40 ms, a leader sends
 * heartbeats every 150 ms, and a follower waits 1000-2000 ms before it
 * campaigns. The timeout range is as wide as its minimum, which ch. 9 found
 * keeps split votes rare. The values are slower than a real LAN so the
 * dashboard stays readable; only the ratios matter.
 *
 * The three flags let tests compare plain Raft with the extensions.
 *
 * @param minLatencyMillis       shortest one-way message delay
 * @param maxLatencyMillis       longest one-way message delay
 * @param lossRate               chance that a message is silently lost (0 to 1)
 * @param heartbeatMillis        how often a leader sends AppendEntries
 * @param minElectionTimeout     lower end of the random election timeout
 * @param maxElectionTimeout     upper end (exclusive) of the random election timeout
 * @param preVote                run a Pre-Vote round before raising the term
 * @param checkQuorum            leader steps down when it loses contact with a majority
 * @param leaderStickiness       ignore vote requests while a leader is known to be alive
 */
public record RaftConfig(
        long minLatencyMillis,
        long maxLatencyMillis,
        double lossRate,
        long heartbeatMillis,
        long minElectionTimeout,
        long maxElectionTimeout,
        boolean preVote,
        boolean checkQuorum,
        boolean leaderStickiness) {

    public RaftConfig {

        if (minLatencyMillis < 0 || maxLatencyMillis < minLatencyMillis) {
            throw new IllegalArgumentException("invalid latency range");
        }

        if (lossRate < 0 || lossRate > 1) {
            throw new IllegalArgumentException("lossRate must be between 0 and 1");
        }

        if (heartbeatMillis <= 0 || minElectionTimeout <= heartbeatMillis ||
                maxElectionTimeout <= minElectionTimeout) {
            throw new IllegalArgumentException(
                    "need 0 < heartbeat < minElectionTimeout < maxElectionTimeout");
        }
    }

    public static RaftConfig defaults() {
        return new RaftConfig(10, 40, 0.0, 150, 1000, 2000, true, true, true);
    }

    /** Plain Raft from the original paper: no Pre-Vote, CheckQuorum or stickiness. */
    public static RaftConfig classic() {
        return defaults().withPreVote(false).withCheckQuorum(false).withLeaderStickiness(false);
    }

    public RaftConfig withPreVote(boolean enabled) {
        return new RaftConfig(minLatencyMillis, maxLatencyMillis, lossRate, heartbeatMillis,
                minElectionTimeout, maxElectionTimeout, enabled, checkQuorum, leaderStickiness);
    }

    public RaftConfig withCheckQuorum(boolean enabled) {
        return new RaftConfig(minLatencyMillis, maxLatencyMillis, lossRate, heartbeatMillis,
                minElectionTimeout, maxElectionTimeout, preVote, enabled, leaderStickiness);
    }

    public RaftConfig withLeaderStickiness(boolean enabled) {
        return new RaftConfig(minLatencyMillis, maxLatencyMillis, lossRate, heartbeatMillis,
                minElectionTimeout, maxElectionTimeout, preVote, checkQuorum, enabled);
    }

    public RaftConfig withLossRate(double rate) {
        return new RaftConfig(minLatencyMillis, maxLatencyMillis, rate, heartbeatMillis,
                minElectionTimeout, maxElectionTimeout, preVote, checkQuorum, leaderStickiness);
    }
}
