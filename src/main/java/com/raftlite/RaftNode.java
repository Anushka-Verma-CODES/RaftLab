package com.raftlite;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One server in the Raft-Lite cluster.
 *
 * The node is event driven: it only acts when the {@link SimulationClock}
 * fires one of its timers or the network delivers a message to it. It
 * implements, following Ongaro's thesis:
 * <ul>
 *   <li>leader election with randomized timeouts and one vote per term (ch. 3)</li>
 *   <li>the replicated log: AppendEntries consistency check, conflict
 *       truncation, commit only by counting current-term entries, a no-op
 *       entry at the start of each term (ch. 3, ch. 6)</li>
 *   <li>Pre-Vote: a trial round that does not raise the term (ch. 9)</li>
 *   <li>leader stickiness: ignore vote requests while a leader is alive (ch. 4)</li>
 *   <li>CheckQuorum: a leader that cannot reach a majority steps down (ch. 6)</li>
 *   <li>leadership transfer with TimeoutNow (ch. 3)</li>
 * </ul>
 *
 * All methods are synchronized: the simulation calls them from the clock
 * thread and the dashboard reads the getters from the JavaFX thread.
 */
public class RaftNode {

    // Upper bound on entries per AppendEntries, so a far-behind follower
    // catches up in several rounds instead of one huge message.
    private static final int MAX_ENTRIES_PER_MESSAGE = 32;

    private final int nodeId;
    private final RaftConfig config;
    private final SimulationClock clock;
    private NodeEnvironment env;

    // --- persistent state (survives a crash, as if stored on disk) ---
    private int currentTerm;
    private Integer votedFor;
    private final RaftLog log = new RaftLog();

    // --- volatile state (lost on a crash) ---
    private NodeState state = NodeState.FOLLOWER;
    private Integer leaderId;
    private int commitIndex;
    private int lastApplied;
    private final List<LogEntry> applied = new ArrayList<>();
    private long lastLeaderContact = Long.MIN_VALUE / 2;

    // --- elections ---
    private boolean preCandidate;
    private ElectionTally tally;
    private long electionStartedAt;
    private long electionTimeout;
    private long electionTimerStartedAt;
    private SimulationClock.Timer electionTimer;

    // --- leader only ---
    private final Map<Integer, Integer> nextIndex = new HashMap<>();
    private final Map<Integer, Integer> matchIndex = new HashMap<>();
    private final Map<Integer, Long> lastAck = new HashMap<>();
    private SimulationClock.Timer heartbeatTimer;
    private Integer transferTarget;
    private SimulationClock.Timer transferTimer;

    public RaftNode(int nodeId, RaftConfig config, SimulationClock clock) {
        this.nodeId = nodeId;
        this.config = config;
        this.clock = clock;
    }

    /** Connects the node to its cluster. Must be called before {@link #start()}. */
    synchronized void attach(NodeEnvironment environment) {
        this.env = environment;
    }

    /** Arms the first election timer. */
    public synchronized void start() {
        if (state != NodeState.FAILED) {
            resetElectionTimer();
        }
    }

    // ---------------------------------------------------------------
    // Getters (also used by the dashboard)
    // ---------------------------------------------------------------

    public int getNodeId() {
        return nodeId;
    }

    public synchronized NodeState getState() {
        return state;
    }

    public synchronized int getCurrentTerm() {
        return currentTerm;
    }

    public synchronized Integer getVotedFor() {
        return votedFor;
    }

    /** Yes votes in the current pre-vote or election round, including its own. */
    public synchronized int getVotesReceived() {
        return tally == null ? 0 : tally.votesFor();
    }

    public synchronized Optional<Integer> getLeaderId() {
        return Optional.ofNullable(leaderId);
    }

    public synchronized boolean isPreCandidate() {
        return preCandidate;
    }

    public synchronized boolean isTransferringLeadership() {
        return transferTarget != null;
    }

    public synchronized long getElectionTimeout() {
        return electionTimeout;
    }

    /** How far the election timer has run, from 0 (just reset) to 1 (fired). 0 for leaders. */
    public synchronized double getElectionTimerProgress() {

        if (state == NodeState.LEADER || state == NodeState.FAILED || electionTimeout == 0) {
            return 0;
        }

        return Math.min(1.0, (clock.now() - electionTimerStartedAt) / (double) electionTimeout);
    }

    public synchronized List<LogEntry> getLog() {
        return log.snapshot();
    }

    public synchronized int getLastLogIndex() {
        return log.lastIndex();
    }

    public synchronized int getCommitIndex() {
        return commitIndex;
    }

    /** Commands applied to this node's state machine, in order (no-op entries skipped). */
    public synchronized List<String> getAppliedCommands() {
        return applied.stream().filter(e -> !e.isNoOp()).map(LogEntry::command).toList();
    }

    /** Leader only: highest log index known to be stored on {@code followerId}. */
    public synchronized int getMatchIndex(int followerId) {
        return matchIndex.getOrDefault(followerId, 0);
    }

    public synchronized void displayStatus() {
        System.out.println(
                "Node " + nodeId +
                " | State: " + state +
                " | Term: " + currentTerm +
                " | Voted for: " + (votedFor == null ? "-" : votedFor) +
                " | Leader: " + (leaderId == null ? "-" : leaderId) +
                " | Log: " + log.lastIndex() +
                " | Commit: " + commitIndex);
    }

    // ---------------------------------------------------------------
    // Message dispatch
    // ---------------------------------------------------------------

    /**
     * Handles a message delivered by the network.
     *
     * @return the direct reply to send back, or null if there is none
     */
    public synchronized RaftMessage receive(RaftMessage message) {

        if (state == NodeState.FAILED) {
            return null;
        }

        return switch (message) {
            case VoteRequest request -> handleVoteRequest(request);
            case VoteResponse response -> {
                handleVoteResponse(response);
                yield null;
            }
            case AppendEntries append -> handleAppendEntries(append);
            case AppendEntriesResponse response -> {
                handleAppendEntriesResponse(response);
                yield null;
            }
            case TimeoutNow timeoutNow -> {
                handleTimeoutNow(timeoutNow);
                yield null;
            }
        };
    }

    // ---------------------------------------------------------------
    // Election timer, Pre-Vote and elections
    // ---------------------------------------------------------------

    private void resetElectionTimer() {

        cancel(electionTimer);

        electionTimeout = clock.randomBetween(config.minElectionTimeout(), config.maxElectionTimeout());
        electionTimerStartedAt = clock.now();
        electionTimer = clock.schedule(electionTimeout, this::onElectionTimeout);
    }

    /** Makes the election timer fire now, as if no leader had been heard from. */
    public synchronized void expireElectionTimer() {
        if (state != NodeState.FAILED && state != NodeState.LEADER) {
            onElectionTimeout();
        }
    }

    private synchronized void onElectionTimeout() {

        if (state == NodeState.FAILED || state == NodeState.LEADER) {
            return;
        }

        long timeout = electionTimeout;
        env.notifySimulation(l -> l.onElectionTimeout(nodeId, timeout));

        // A round that is still undecided when the timer fires was a split vote.
        if (tally != null && tally.outcome() == ElectionTally.Outcome.PENDING) {
            if (preCandidate) {
                env.elections().preVoteFailed(nodeId, currentTerm + 1, tally.votesFor(), tally.majority());
            } else if (state == NodeState.CANDIDATE) {
                env.elections().electionFailed(nodeId, currentTerm, tally.votesFor(), tally.majority());
            }
        }

        if (config.preVote()) {
            startPreVote();
        } else {
            startElection(false);
        }
    }

    private void startPreVote() {

        // A pre-candidate is still a follower: its term and vote are unchanged.
        state = NodeState.FOLLOWER;
        preCandidate = true;
        tally = new ElectionTally(env.clusterSize());
        tally.record(nodeId, true, null);
        resetElectionTimer();

        int proposedTerm = currentTerm + 1;
        env.elections().preVoteStarted(nodeId, proposedTerm);

        if (tally.outcome() == ElectionTally.Outcome.WON) {
            startElection(false);
            return;
        }

        for (int peer : env.peersOf(nodeId)) {
            env.send(new VoteRequest(nodeId, peer, proposedTerm,
                    log.lastIndex(), log.lastTerm(), true, false));
        }
    }

    /**
     * Makes this node campaign immediately, skipping Pre-Vote. Used for
     * operator-forced elections; voters treat it like a leadership transfer,
     * so a live leader does not block it.
     *
     * @return the term of the new election
     * @throws ElectionException if the node has failed
     */
    public synchronized int startElection() throws ElectionException {

        if (state == NodeState.FAILED) {
            throw new ElectionException(
                    "Node " + nodeId + " has failed and cannot start an election.");
        }

        startElection(true);
        return currentTerm;
    }

    private void startElection(boolean transfer) {

        if (state == NodeState.LEADER) {
            stopLeading();
        }

        currentTerm++;
        state = NodeState.CANDIDATE;
        preCandidate = false;
        votedFor = nodeId;
        leaderId = null;
        lastLeaderContact = Long.MIN_VALUE / 2;
        electionStartedAt = clock.now();

        tally = new ElectionTally(env.clusterSize());
        tally.record(nodeId, true, null);

        env.elections().voteCast(currentTerm, nodeId, nodeId);
        env.elections().electionStarted(nodeId, currentTerm);
        resetElectionTimer();

        if (tally.outcome() == ElectionTally.Outcome.WON) {
            becomeLeader(currentTerm);
            return;
        }

        for (int peer : env.peersOf(nodeId)) {
            env.send(new VoteRequest(nodeId, peer, currentTerm,
                    log.lastIndex(), log.lastTerm(), false, transfer));
        }
    }

    /** True if this node is a leader, or heard from one less than a minimum election timeout ago. */
    private boolean leaderRecentlyActive() {
        return state == NodeState.LEADER ||
                (leaderId != null &&
                 clock.now() - lastLeaderContact < config.minElectionTimeout());
    }

    /** Decides whether to grant a vote or pre-vote. */
    public synchronized VoteResponse handleVoteRequest(VoteRequest request) {

        if (state == NodeState.FAILED) {
            return reply(request, false, VoteRejectReason.NODE_FAILED);
        }

        boolean logOk = log.otherIsUpToDate(request.lastLogTerm(), request.lastLogIndex());

        if (request.preVote()) {

            // Pre-Vote never changes the voter's state (thesis ch. 9).
            if (request.term() <= currentTerm) {
                return reply(request, false, VoteRejectReason.STALE_TERM);
            }
            if (!request.transfer() && leaderRecentlyActive()) {
                return reply(request, false, VoteRejectReason.LEADER_ALIVE);
            }
            if (!logOk) {
                return reply(request, false, VoteRejectReason.LOG_BEHIND);
            }
            return reply(request, true, null);
        }

        if (request.term() < currentTerm) {
            return reply(request, false, VoteRejectReason.STALE_TERM);
        }

        // Leader stickiness (thesis ch. 4): while a leader is alive, refuse
        // without even adopting the newer term, so a disruptive server
        // cannot depose it.
        if (config.leaderStickiness() && !request.transfer() &&
                !Integer.valueOf(request.candidateId()).equals(leaderId) &&
                leaderRecentlyActive()) {
            return reply(request, false, VoteRejectReason.LEADER_ALIVE);
        }

        if (request.term() > currentTerm) {
            stepDown(request.term(), "saw higher term " + request.term());
        }

        if (votedFor != null && votedFor != request.candidateId()) {
            return reply(request, false, VoteRejectReason.ALREADY_VOTED);
        }

        if (!logOk) {
            return reply(request, false, VoteRejectReason.LOG_BEHIND);
        }

        votedFor = request.candidateId();
        env.elections().voteCast(currentTerm, nodeId, votedFor);

        // Granting a vote counts as hearing from a live candidate.
        resetElectionTimer();

        return reply(request, true, null);
    }

    private VoteResponse reply(VoteRequest request, boolean granted, VoteRejectReason reason) {
        return new VoteResponse(nodeId, request.senderId(), currentTerm, request.term(),
                granted, reason, request.preVote());
    }

    /** Counts an answer to this node's pre-vote or election. */
    public synchronized void handleVoteResponse(VoteResponse response) {

        if (state == NodeState.FAILED) {
            return;
        }

        if (response.term() > currentTerm) {
            // Covers the pre-vote case too: a pre-candidate that learns of a
            // newer term adopts it and stays a follower.
            if (tally != null) {
                reportRoundLost();
            }
            stepDown(response.term(), "saw higher term " + response.term());
            return;
        }

        if (response.preVote()) {

            if (!preCandidate || response.roundTerm() != currentTerm + 1) {
                return;
            }

            switch (tally.record(response.voterId(), response.granted(), response.reason())) {
                case WON -> startElection(false);
                case LOST -> {
                    env.elections().preVoteFailed(nodeId, currentTerm + 1, tally.votesFor(), tally.majority());
                    preCandidate = false;
                    tally = null;
                }
                case PENDING -> { }
            }
            return;
        }

        if (state != NodeState.CANDIDATE || response.roundTerm() != currentTerm) {
            return;
        }

        switch (tally.record(response.voterId(), response.granted(), response.reason())) {
            case WON -> becomeLeader(currentTerm);
            case LOST -> env.elections().electionFailed(nodeId, currentTerm, tally.votesFor(), tally.majority());
            case PENDING -> { }
        }
    }

    private void reportRoundLost() {
        if (preCandidate) {
            env.elections().preVoteFailed(nodeId, currentTerm + 1, tally.votesFor(), tally.majority());
        } else if (state == NodeState.CANDIDATE && tally.outcome() == ElectionTally.Outcome.PENDING) {
            env.elections().electionFailed(nodeId, currentTerm, tally.votesFor(), tally.majority());
        }
    }

    // ---------------------------------------------------------------
    // Becoming and being leader
    // ---------------------------------------------------------------

    /**
     * Makes this node leader of {@code electionTerm}, but only if it is still
     * the candidate of that term with a majority of votes.
     *
     * @return true if the node became leader
     */
    public synchronized boolean becomeLeader(int electionTerm) {

        if (state != NodeState.CANDIDATE || currentTerm != electionTerm ||
                tally == null || tally.outcome() != ElectionTally.Outcome.WON) {
            return false;
        }

        cancel(electionTimer);

        state = NodeState.LEADER;
        leaderId = nodeId;

        nextIndex.clear();
        matchIndex.clear();
        lastAck.clear();

        for (int peer : env.peersOf(nodeId)) {
            nextIndex.put(peer, log.lastIndex() + 1);
            matchIndex.put(peer, 0);
            // A fresh leader gets one full election timeout before CheckQuorum applies.
            lastAck.put(peer, clock.now());
        }

        env.elections().leaderElected(this, currentTerm, tally.votesFor(),
                clock.now() - electionStartedAt);

        // Commit a no-op so entries from earlier terms get committed too (thesis ch. 6).
        log.append(currentTerm, LogEntry.NO_OP);
        advanceCommitIndex();

        replicateToAll();
        heartbeatTimer = clock.schedule(config.heartbeatMillis(), this::onHeartbeatTimer);

        return true;
    }

    private synchronized void onHeartbeatTimer() {

        if (state != NodeState.LEADER) {
            return;
        }

        if (config.checkQuorum() && !hasRecentQuorum()) {
            stepDownLostQuorum();
            return;
        }

        replicateToAll();
        heartbeatTimer = clock.schedule(config.heartbeatMillis(), this::onHeartbeatTimer);
    }

    /** CheckQuorum: did a majority (including this node) answer within a minimum election timeout? */
    private boolean hasRecentQuorum() {

        long now = clock.now();
        int reachable = 1;

        for (long ack : lastAck.values()) {
            if (now - ack < config.minElectionTimeout()) {
                reachable++;
            }
        }

        return reachable >= ElectionManager.majorityOf(env.clusterSize());
    }

    private void stepDownLostQuorum() {

        int term = currentTerm;
        stopLeading();

        state = NodeState.FOLLOWER;
        leaderId = null;
        lastLeaderContact = Long.MIN_VALUE / 2;
        resetElectionTimer();

        env.elections().leaderSteppedDown(nodeId, term, "lost contact with a majority");
    }

    private void stopLeading() {

        cancel(heartbeatTimer);
        heartbeatTimer = null;

        if (transferTarget != null) {
            finishTransfer(false);
        }

        nextIndex.clear();
        matchIndex.clear();
        lastAck.clear();
    }

    private void replicateToAll() {
        for (int peer : env.peersOf(nodeId)) {
            replicateTo(peer);
        }
    }

    private void replicateTo(int peer) {

        int next = nextIndex.getOrDefault(peer, log.lastIndex() + 1);
        int prev = next - 1;

        env.send(new AppendEntries(nodeId, peer, currentTerm, prev, log.termAt(prev),
                log.entriesFrom(next, MAX_ENTRIES_PER_MESSAGE), commitIndex));
    }

    /**
     * Appends a client command to the leader's log.
     *
     * @return the entry's index, or -1 if this node is not leader or is
     *         handing over leadership
     */
    public synchronized int submit(String command) {

        if (state != NodeState.LEADER || transferTarget != null) {
            return -1;
        }

        LogEntry entry = log.append(currentTerm, command);
        advanceCommitIndex();
        replicateToAll();
        return entry.index();
    }

    private synchronized void handleAppendEntriesResponse(AppendEntriesResponse response) {

        if (response.term() > currentTerm) {
            stepDown(response.term(), "saw higher term " + response.term());
            return;
        }

        if (state != NodeState.LEADER || response.term() != currentTerm) {
            return;
        }

        int peer = response.senderId();
        lastAck.put(peer, clock.now());

        if (response.success()) {

            int match = Math.max(matchIndex.getOrDefault(peer, 0), response.matchIndex());
            matchIndex.put(peer, match);
            nextIndex.put(peer, match + 1);

            advanceCommitIndex();

            if (Integer.valueOf(peer).equals(transferTarget) && match == log.lastIndex()) {
                env.send(new TimeoutNow(nodeId, peer, currentTerm));
            } else if (match < log.lastIndex()) {
                replicateTo(peer);
            }

        } else if (response.accepted()) {

            int next = nextIndex.getOrDefault(peer, 1);
            nextIndex.put(peer, Math.max(1, Math.min(next - 1, response.conflictIndex())));
            replicateTo(peer);
        }
    }

    /**
     * Commit rule (paper section 5.4.2, "Figure 8"): an entry is committed
     * once a majority stores it, but the leader only counts replicas for
     * entries of its own term. Older entries become committed indirectly.
     */
    private void advanceCommitIndex() {

        int majority = ElectionManager.majorityOf(env.clusterSize());

        for (int n = log.lastIndex(); n > commitIndex; n--) {

            if (log.termAt(n) != currentTerm) {
                break;
            }

            int replicas = 1;
            for (int match : matchIndex.values()) {
                if (match >= n) {
                    replicas++;
                }
            }

            if (replicas >= majority) {
                commitIndex = n;
                applyCommitted();
                return;
            }
        }
    }

    private void applyCommitted() {

        while (lastApplied < commitIndex) {

            lastApplied++;
            LogEntry entry = log.entryAt(lastApplied);
            applied.add(entry);

            env.elections().entryApplied(nodeId, entry);

            if (state == NodeState.LEADER) {
                env.elections().entryCommitted(nodeId, entry);
            }
        }
    }

    // ---------------------------------------------------------------
    // Followers: AppendEntries
    // ---------------------------------------------------------------

    /** Follower side of log replication and heartbeats. */
    public synchronized AppendEntriesResponse handleAppendEntries(AppendEntries request) {

        if (state == NodeState.FAILED || request.term() < currentTerm) {
            return new AppendEntriesResponse(nodeId, request.senderId(), currentTerm,
                    false, false, 0, 0);
        }

        if (request.term() > currentTerm) {
            stepDown(request.term(), "saw higher term " + request.term());
        } else if (state == NodeState.LEADER) {
            // Two leaders in one term would break Election Safety.
            System.out.println("Node " + nodeId + " received AppendEntries from Node " +
                    request.leaderId() + " in its own term " + currentTerm + ": leader conflict.");
            return new AppendEntriesResponse(nodeId, request.senderId(), currentTerm,
                    false, false, 0, 0);
        } else if (state == NodeState.CANDIDATE || preCandidate) {
            // Someone else already won this term.
            if (state == NodeState.CANDIDATE && tally != null &&
                    tally.outcome() == ElectionTally.Outcome.PENDING) {
                env.elections().electionFailed(nodeId, currentTerm, tally.votesFor(), tally.majority());
            }
            state = NodeState.FOLLOWER;
            preCandidate = false;
            tally = null;
        }

        leaderId = request.leaderId();
        lastLeaderContact = clock.now();
        resetElectionTimer();

        int prev = request.prevLogIndex();

        if (prev > log.lastIndex()) {
            return new AppendEntriesResponse(nodeId, request.senderId(), currentTerm,
                    true, false, 0, log.lastIndex() + 1);
        }

        if (log.termAt(prev) != request.prevLogTerm()) {
            return new AppendEntriesResponse(nodeId, request.senderId(), currentTerm,
                    true, false, 0, log.firstIndexOfTermAt(prev));
        }

        log.storeFromLeader(request.entries());

        int lastNew = prev + request.entries().size();

        if (request.leaderCommit() > commitIndex) {
            commitIndex = Math.max(commitIndex, Math.min(request.leaderCommit(), lastNew));
            applyCommitted();
        }

        return new AppendEntriesResponse(nodeId, request.senderId(), currentTerm,
                true, true, lastNew, 0);
    }

    /** Convenience for tests: an empty heartbeat from {@code senderId}. */
    public boolean receiveHeartbeat(int leaderTerm, int senderId) {
        AppendEntriesResponse response = handleAppendEntries(
                AppendEntries.heartbeat(senderId, nodeId, leaderTerm));
        return response.accepted();
    }

    // ---------------------------------------------------------------
    // Leadership transfer
    // ---------------------------------------------------------------

    /**
     * Starts handing leadership to {@code targetId} (thesis ch. 3): stop
     * accepting commands, bring the target's log up to date, then tell it to
     * campaign with TimeoutNow. Gives up after one minimum election timeout.
     *
     * @return false if this node is not leader or the target is invalid
     */
    public synchronized boolean transferLeadership(int targetId) {

        if (state != NodeState.LEADER || targetId == nodeId ||
                !nextIndex.containsKey(targetId) || transferTarget != null) {
            return false;
        }

        transferTarget = targetId;
        env.elections().transferStarted(nodeId, targetId, currentTerm);
        transferTimer = clock.schedule(config.minElectionTimeout(), this::onTransferTimeout);

        if (matchIndex.getOrDefault(targetId, 0) == log.lastIndex()) {
            env.send(new TimeoutNow(nodeId, targetId, currentTerm));
        } else {
            replicateTo(targetId);
        }

        return true;
    }

    private synchronized void onTransferTimeout() {
        if (state == NodeState.LEADER && transferTarget != null) {
            finishTransfer(false);
        }
    }

    private void finishTransfer(boolean succeeded) {

        cancel(transferTimer);
        int target = transferTarget;
        transferTarget = null;

        if (!succeeded) {
            env.elections().transferAborted(nodeId, target, currentTerm);
        }
    }

    private void handleTimeoutNow(TimeoutNow message) {
        if (message.term() >= currentTerm && state != NodeState.LEADER) {
            startElection(true);
        }
    }

    // ---------------------------------------------------------------
    // Terms
    // ---------------------------------------------------------------

    /** Moves to a newer term as a follower with no vote cast yet. */
    private void stepDown(int newTerm, String reason) {

        NodeState oldState = state;
        int oldTerm = currentTerm;

        if (oldState == NodeState.LEADER) {
            // A transfer that ends with the leader seeing a newer term succeeded.
            if (transferTarget != null) {
                cancel(transferTimer);
                transferTarget = null;
            }
            stopLeading();
        }

        currentTerm = newTerm;
        state = NodeState.FOLLOWER;
        votedFor = null;
        leaderId = null;
        preCandidate = false;
        tally = null;

        if (oldState == NodeState.LEADER) {
            env.elections().leaderSteppedDown(nodeId, oldTerm, reason);
            resetElectionTimer();
        } else if (electionTimer == null || electionTimer.isCancelled()) {
            resetElectionTimer();
        }
    }

    // ---------------------------------------------------------------
    // Crash / recovery
    // ---------------------------------------------------------------

    /**
     * Crashes the node. Term, vote and log are kept, as in real Raft where
     * they are on disk; the commit index and state machine are volatile and
     * are rebuilt from the leader after recovery (thesis ch. 3).
     */
    public synchronized void fail() {

        if (state == NodeState.FAILED) {
            return;
        }

        if (state == NodeState.LEADER) {
            stopLeading();
        }

        cancel(electionTimer);
        cancel(heartbeatTimer);

        state = NodeState.FAILED;
        leaderId = null;
        preCandidate = false;
        tally = null;
        commitIndex = 0;
        lastApplied = 0;
        applied.clear();

        System.out.println("Node " + nodeId + " has FAILED.");
    }

    public synchronized void recover() {

        if (state != NodeState.FAILED) {
            return;
        }

        state = NodeState.FOLLOWER;
        lastLeaderContact = Long.MIN_VALUE / 2;
        resetElectionTimer();

        System.out.println("Node " + nodeId + " has RECOVERED as a FOLLOWER.");
    }

    private static void cancel(SimulationClock.Timer timer) {
        if (timer != null) {
            timer.cancel();
        }
    }
}
