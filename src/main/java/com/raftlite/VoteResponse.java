package com.raftlite;

/**
 * A voter's answer to a {@link VoteRequest}.
 *
 * @param senderId   the voter
 * @param receiverId the candidate
 * @param term       the voter's current term, so an out-of-date candidate
 *                   learns that a newer term exists
 * @param roundTerm  the term the request was for; lets the candidate ignore
 *                   late answers from an older round
 * @param granted    whether the vote was given
 * @param reason     why the vote was refused, or null if it was granted
 * @param preVote    true if this answers a pre-vote
 */
public record VoteResponse(
        int senderId,
        int receiverId,
        int term,
        int roundTerm,
        boolean granted,
        VoteRejectReason reason,
        boolean preVote) implements RaftMessage {

    public int voterId() {
        return senderId;
    }
}
