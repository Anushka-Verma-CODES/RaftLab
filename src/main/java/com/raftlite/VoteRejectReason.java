package com.raftlite;

/** Why a node refused a vote or pre-vote. Shown in the event log and dashboard. */
public enum VoteRejectReason {

    /** The request's term is older than the voter's. */
    STALE_TERM("stale term"),

    /** The voter heard from a live leader less than a minimum election timeout ago. */
    LEADER_ALIVE("leader still alive"),

    /** The voter already voted for another candidate in this term. */
    ALREADY_VOTED("already voted"),

    /** The candidate's log is missing entries the voter has. */
    LOG_BEHIND("candidate log behind"),

    /** The voter is crashed. */
    NODE_FAILED("node failed");

    private final String description;

    VoteRejectReason(String description) {
        this.description = description;
    }

    public String description() {
        return description;
    }
}
