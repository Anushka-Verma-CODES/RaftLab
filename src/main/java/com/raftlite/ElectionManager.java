package com.raftlite;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Watches every election and every committed entry in the cluster.
 *
 * Nodes run their own elections (see {@link RaftNode}); they report what
 * happens here. This class:
 * <ul>
 *   <li>forwards the events to the {@link ElectionListener}s (monitor, UI)</li>
 *   <li>keeps the leader of every term</li>
 *   <li>checks Raft's safety properties on every event and throws a
 *       {@link SafetyViolationException} the moment one is broken. A real
 *       node cannot see the whole cluster, so these checks are a test oracle
 *       that only a simulator can run, similar to what Jepsen does offline.</li>
 * </ul>
 */
public class ElectionManager {

    private final List<RaftNode> nodes;

    private final Map<Integer, Integer> leaderByTerm = new HashMap<>();

    // term -> (voter -> candidate)
    private final Map<Integer, Map<Integer, Integer>> votesByTerm = new HashMap<>();

    // index -> the entry every node must apply at that index
    private final Map<Integer, LogEntry> committed = new HashMap<>();

    // target -> leader that asked it to take over
    private final Map<Integer, Integer> pendingTransfers = new HashMap<>();

    private final List<ElectionListener> listeners = new CopyOnWriteArrayList<>();

    private int electionAttempts = 0;

    public ElectionManager(List<RaftNode> nodes) {
        this.nodes = nodes;
    }

    /** Smallest number of votes that is more than half of the cluster. */
    public static int majorityOf(int clusterSize) {
        return clusterSize / 2 + 1;
    }

    public int getMajority() {
        return majorityOf(nodes.size());
    }

    public void addListener(ElectionListener listener) {
        listeners.add(listener);
    }

    // ---------------------------------------------------------------
    // Reports from nodes
    // ---------------------------------------------------------------

    synchronized void preVoteStarted(int candidateId, int proposedTerm) {
        listeners.forEach(l -> l.onPreVoteStarted(candidateId, proposedTerm));
    }

    synchronized void preVoteFailed(int candidateId, int proposedTerm, int votes, int majority) {
        listeners.forEach(l -> l.onPreVoteFailed(candidateId, proposedTerm, votes, majority));
    }

    synchronized void electionStarted(int candidateId, int term) {
        electionAttempts++;
        System.out.println("Node " + candidateId + " became CANDIDATE for term " + term);
        listeners.forEach(l -> l.onElectionStarted(candidateId, term));
    }

    synchronized void electionFailed(int candidateId, int term, int votes, int majority) {
        System.out.println("Election for term " + term + " by Node " + candidateId +
                " failed with " + votes + "/" + majority + " votes.");
        listeners.forEach(l -> l.onElectionFailed(candidateId, term, votes, majority));
    }

    /** Records a granted vote and checks that the voter never voted twice in a term. */
    synchronized void voteCast(int term, int voterId, int candidateId) {

        Integer earlier = votesByTerm
                .computeIfAbsent(term, t -> new HashMap<>())
                .putIfAbsent(voterId, candidateId);

        if (earlier != null && earlier != candidateId) {
            throw new SafetyViolationException("Node " + voterId + " voted for both Node " +
                    earlier + " and Node " + candidateId + " in term " + term + ".");
        }
    }

    synchronized void leaderElected(RaftNode leader, int term, int votes, long durationMillis) {

        int leaderId = leader.getNodeId();
        recordLeader(term, leaderId);
        checkLeaderCompleteness(leader, term);

        System.out.println("Node " + leaderId + " became LEADER for term " + term +
                " with " + votes + " votes.");

        listeners.forEach(l -> l.onLeaderElected(leaderId, term, votes, durationMillis));

        Integer from = pendingTransfers.remove(leaderId);
        if (from != null) {
            listeners.forEach(l -> l.onLeadershipTransfer(from, leaderId, term, true));
        }
    }

    synchronized void leaderSteppedDown(int leaderId, int term, String reason) {
        System.out.println("Leader Node " + leaderId + " stepped down in term " + term + ": " + reason);
        listeners.forEach(l -> l.onLeaderSteppedDown(leaderId, term, reason));
    }

    synchronized void transferStarted(int fromId, int toId, int term) {
        pendingTransfers.put(toId, fromId);
    }

    synchronized void transferAborted(int fromId, int toId, int term) {
        pendingTransfers.remove(toId);
        listeners.forEach(l -> l.onLeadershipTransfer(fromId, toId, term, false));
    }

    synchronized void entryCommitted(int leaderId, LogEntry entry) {
        listeners.forEach(l -> l.onEntryCommitted(leaderId, entry.index(), entry.term(), entry.command()));
    }

    /** State Machine Safety: every node applies the same entry at a given index. */
    synchronized void entryApplied(int nodeId, LogEntry entry) {

        LogEntry expected = committed.putIfAbsent(entry.index(), entry);

        if (expected != null && !expected.equals(entry)) {
            throw new SafetyViolationException("Node " + nodeId + " applied " + entry +
                    " but " + expected + " was already applied at index " + entry.index() + ".");
        }
    }

    // ---------------------------------------------------------------
    // Safety checks
    // ---------------------------------------------------------------

    /** Election Safety: at most one leader per term. */
    private void recordLeader(int term, int leaderId) {

        Integer existing = leaderByTerm.putIfAbsent(term, leaderId);

        if (existing != null && existing != leaderId) {
            throw new SafetyViolationException("Election safety violated in term " + term +
                    ": Node " + existing + " is already leader, but Node " +
                    leaderId + " was also elected.");
        }
    }

    /** Leader Completeness: a new leader's log holds every entry committed so far. */
    private void checkLeaderCompleteness(RaftNode leader, int term) {

        List<LogEntry> log = leader.getLog();

        for (LogEntry entry : committed.values()) {
            if (entry.index() > log.size() || !log.get(entry.index() - 1).equals(entry)) {
                throw new SafetyViolationException("Leader completeness violated: Node " +
                        leader.getNodeId() + " became leader of term " + term +
                        " without committed entry " + entry + ".");
            }
        }
    }

    // ---------------------------------------------------------------
    // Queries
    // ---------------------------------------------------------------

    public synchronized Optional<Integer> getLeaderForTerm(int term) {
        return Optional.ofNullable(leaderByTerm.get(term));
    }

    /** Copy of the term -> leader history, safe to read from other classes. */
    public synchronized Map<Integer, Integer> getLeaderHistory() {
        return Collections.unmodifiableMap(new HashMap<>(leaderByTerm));
    }

    /** Number of real elections started (pre-votes are not counted). */
    public synchronized int getElectionAttempts() {
        return electionAttempts;
    }

    /** Number of entries known to be committed. */
    public synchronized int getCommittedCount() {
        return committed.size();
    }
}
