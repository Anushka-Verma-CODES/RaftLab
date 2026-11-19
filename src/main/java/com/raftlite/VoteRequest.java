package com.raftlite;

/**
 * Sent by a candidate (or pre-candidate) to ask another node for its vote.
 *
 * @param senderId     the candidate
 * @param receiverId   the voter
 * @param term         the candidate's term; for a pre-vote, the term it
 *                     <em>would</em> use, which it has not adopted yet
 * @param lastLogIndex index of the candidate's last log entry
 * @param lastLogTerm  term of the candidate's last log entry
 * @param preVote      true for the Pre-Vote round (thesis ch. 9)
 * @param transfer     true when the current leader asked for this election
 *                     (leadership transfer), so voters must not refuse just
 *                     because they recently heard from that leader
 */
public record VoteRequest(
        int senderId,
        int receiverId,
        int term,
        int lastLogIndex,
        int lastLogTerm,
        boolean preVote,
        boolean transfer) implements RaftMessage {

    /** Real vote request from a candidate with an empty log (handy in tests). */
    public VoteRequest(int term, int candidateId) {
        this(candidateId, 0, term, 0, 0, false, false);
    }

    public int candidateId() {
        return senderId;
    }
}
