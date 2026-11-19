package com.raftlite;

/**
 * Leadership transfer (thesis ch. 3): the leader tells an up-to-date
 * follower to start an election right away, without waiting for its timer
 * and without a Pre-Vote round.
 */
public record TimeoutNow(int senderId, int receiverId, int term) implements RaftMessage {
}
