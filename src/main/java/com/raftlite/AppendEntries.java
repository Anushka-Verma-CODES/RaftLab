package com.raftlite;

import java.util.List;

/**
 * Sent by the leader to replicate log entries. With no entries it is a
 * heartbeat that keeps followers from starting an election.
 *
 * @param prevLogIndex index of the entry just before {@code entries}
 * @param prevLogTerm  term of that entry; the follower refuses if its log
 *                     does not hold the same entry (consistency check)
 * @param entries      new entries, possibly none
 * @param leaderCommit the leader's commit index
 */
public record AppendEntries(
        int senderId,
        int receiverId,
        int term,
        int prevLogIndex,
        int prevLogTerm,
        List<LogEntry> entries,
        int leaderCommit) implements RaftMessage {

    public AppendEntries {
        entries = List.copyOf(entries);
    }

    /** Empty AppendEntries with no log information (handy in tests). */
    public static AppendEntries heartbeat(int leaderId, int followerId, int term) {
        return new AppendEntries(leaderId, followerId, term, 0, 0, List.of(), 0);
    }

    public boolean isHeartbeat() {
        return entries.isEmpty();
    }

    public int leaderId() {
        return senderId;
    }
}
