package com.raftlite;

/**
 * Lets other modules (logger, statistics, UI) react to elections and
 * replication without changing the protocol code. Every method has an empty
 * default, so an implementation only overrides what it needs.
 */
public interface ElectionListener {

    default void onElectionStarted(int candidateId, int term) {
    }

    default void onLeaderElected(int leaderId, int term, int votes, long durationMillis) {
    }

    /** A real election was lost, or ended undecided (split vote). */
    default void onElectionFailed(int candidateId, int term, int votes, int majority) {
    }

    /** A node started a Pre-Vote round for {@code proposedTerm}; its term is unchanged. */
    default void onPreVoteStarted(int candidateId, int proposedTerm) {
    }

    /** A Pre-Vote round did not reach a majority, so the node did not raise its term. */
    default void onPreVoteFailed(int candidateId, int proposedTerm, int votes, int majority) {
    }

    /** A leader gave up leadership, e.g. after seeing a higher term or losing its quorum. */
    default void onLeaderSteppedDown(int leaderId, int term, String reason) {
    }

    /** A leadership transfer finished: {@code succeeded} is false if it was aborted. */
    default void onLeadershipTransfer(int fromId, int toId, int term, boolean succeeded) {
    }

    /** The leader committed a log entry (a majority stores it). */
    default void onEntryCommitted(int leaderId, int index, int term, String command) {
    }
}
