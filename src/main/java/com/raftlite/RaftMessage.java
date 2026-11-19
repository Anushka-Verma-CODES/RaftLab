package com.raftlite;

/**
 * A message travelling through the simulated network.
 *
 * Every Raft message carries the sender's term, so a node that receives
 * a message with a newer term knows it is out of date.
 */
public sealed interface RaftMessage
        permits VoteRequest, VoteResponse, AppendEntries, AppendEntriesResponse, TimeoutNow {

    int senderId();

    int receiverId();

    int term();
}
