package com.raftlite;

import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Counts the answers of one voting round (a pre-vote or a real election).
 *
 * The round is WON as soon as a majority of the whole cluster said yes, and
 * LOST as soon as so many said no that a majority is no longer possible.
 * Until then it is PENDING; if it is still pending when the election timer
 * fires, the round was a split vote.
 */
public final class ElectionTally {

    public enum Outcome { PENDING, WON, LOST }

    private final int clusterSize;
    private final int majority;

    // Sets, so a duplicated answer from one voter is counted once.
    private final Set<Integer> yes = new HashSet<>();
    private final Set<Integer> no = new HashSet<>();
    private final Map<VoteRejectReason, Integer> reasons = new EnumMap<>(VoteRejectReason.class);

    public ElectionTally(int clusterSize) {
        this.clusterSize = clusterSize;
        this.majority = ElectionManager.majorityOf(clusterSize);
    }

    public Outcome record(int voterId, boolean granted, VoteRejectReason reason) {

        if (!yes.contains(voterId) && !no.contains(voterId)) {

            if (granted) {
                yes.add(voterId);
            } else {
                no.add(voterId);
                if (reason != null) {
                    reasons.merge(reason, 1, Integer::sum);
                }
            }
        }

        return outcome();
    }

    public Outcome outcome() {

        if (yes.size() >= majority) {
            return Outcome.WON;
        }

        if (no.size() > clusterSize - majority) {
            return Outcome.LOST;
        }

        return Outcome.PENDING;
    }

    public int votesFor() {
        return yes.size();
    }

    public int votesAgainst() {
        return no.size();
    }

    public int majority() {
        return majority;
    }

    public Map<VoteRejectReason, Integer> rejectionReasons() {
        return Map.copyOf(reasons);
    }
}
