package com.raftlite;

/**
 * A follower's answer to {@link AppendEntries}.
 *
 * @param term          the follower's term
 * @param accepted      false only if the request had a stale term; the
 *                      leader uses accepted answers for CheckQuorum
 * @param success       true if the entries were stored
 * @param matchIndex    on success, the last index the follower now shares
 *                      with the leader
 * @param conflictIndex on a failed consistency check, where the leader
 *                      should retry from: the follower's log end if its log
 *                      is too short, otherwise the first index of the
 *                      conflicting term (fast backtracking, thesis ch. 3)
 */
public record AppendEntriesResponse(
        int senderId,
        int receiverId,
        int term,
        boolean accepted,
        boolean success,
        int matchIndex,
        int conflictIndex) implements RaftMessage {
}
