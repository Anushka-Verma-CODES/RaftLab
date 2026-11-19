package com.raftlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The voting and log rules of a single node, tested without a network. */
class RaftNodeTest {

    private SimulationClock clock;
    private FakeEnvironment env;
    private RaftNode node;

    @BeforeEach
    void setUp() {
        clock = new SimulationClock(1);
        env = new FakeEnvironment(5);
        node = FakeEnvironment.node(1, env, clock);
    }

    private static VoteRequest vote(int candidate, int term, int lastIndex, int lastTerm) {
        return new VoteRequest(candidate, 1, term, lastIndex, lastTerm, false, false);
    }

    private static VoteRequest preVote(int candidate, int term) {
        return new VoteRequest(candidate, 1, term, 0, 0, true, false);
    }

    private static VoteResponse yes(int voter, int term) {
        return new VoteResponse(voter, 1, term, term, true, null, false);
    }

    private static AppendEntries append(int leader, int term, int prevIndex, int prevTerm,
                                        List<LogEntry> entries, int commit) {
        return new AppendEntries(leader, 1, term, prevIndex, prevTerm, entries, commit);
    }

    /** Makes the node leader of term 1 with votes from nodes 2 and 3. */
    private int electNode() throws ElectionException {
        int term = node.startElection();
        node.handleVoteResponse(yes(2, term));
        node.handleVoteResponse(yes(3, term));
        return term;
    }

    // ---------------------------------------------------------------
    // Basics and elections
    // ---------------------------------------------------------------

    @Test
    void newNodeIsFollowerInTermZeroWithAnEmptyLog() {

        assertEquals(NodeState.FOLLOWER, node.getState());
        assertEquals(0, node.getCurrentTerm());
        assertNull(node.getVotedFor());
        assertTrue(node.getLeaderId().isEmpty());
        assertEquals(0, node.getLastLogIndex());
        assertEquals(0, node.getCommitIndex());
    }

    @Test
    void electionTimeoutIsInsideTheConfiguredRange() {

        long timeout = node.getElectionTimeout();

        assertTrue(timeout >= RaftConfig.defaults().minElectionTimeout(), "timeout " + timeout);
        assertTrue(timeout < RaftConfig.defaults().maxElectionTimeout(), "timeout " + timeout);
    }

    @Test
    void forcedElectionRaisesTermVotesForItselfAndAsksEveryPeer() throws ElectionException {

        int term = node.startElection();

        assertEquals(1, term);
        assertEquals(NodeState.CANDIDATE, node.getState());
        assertEquals(1, node.getVotedFor());
        assertEquals(1, node.getVotesReceived());

        List<VoteRequest> requests = env.sentOfType(VoteRequest.class);
        assertEquals(4, requests.size());
        assertTrue(requests.stream().allMatch(r -> !r.preVote() && r.transfer() && r.term() == 1));
    }

    @Test
    void timeoutStartsAPreVoteWithoutChangingTheTerm() {

        clock.runFor(RaftConfig.defaults().maxElectionTimeout());

        assertTrue(node.isPreCandidate());
        assertEquals(0, node.getCurrentTerm(), "pre-vote must not raise the term");
        assertNull(node.getVotedFor());

        List<VoteRequest> requests = env.sentOfType(VoteRequest.class);
        assertEquals(4, requests.size());
        assertTrue(requests.stream().allMatch(r -> r.preVote() && r.term() == 1));
    }

    @Test
    void preVoteMajorityStartsTheRealElection() {

        clock.runFor(RaftConfig.defaults().maxElectionTimeout());

        node.handleVoteResponse(new VoteResponse(2, 1, 0, 1, true, null, true));
        node.handleVoteResponse(new VoteResponse(3, 1, 0, 1, true, null, true));

        assertEquals(NodeState.CANDIDATE, node.getState());
        assertEquals(1, node.getCurrentTerm());
        assertFalse(node.isPreCandidate());
    }

    @Test
    void preVoteRejectionWithHigherTermMakesThePreCandidateAdoptIt() {

        clock.runFor(RaftConfig.defaults().maxElectionTimeout());

        node.handleVoteResponse(new VoteResponse(2, 1, 7, 1, false, VoteRejectReason.STALE_TERM, true));

        assertFalse(node.isPreCandidate());
        assertEquals(NodeState.FOLLOWER, node.getState());
        assertEquals(7, node.getCurrentTerm());
    }

    @Test
    void sameVoterIsCountedOnlyOnceAndMajorityMakesLeader() throws ElectionException {

        int term = node.startElection();

        node.handleVoteResponse(yes(2, term));
        node.handleVoteResponse(yes(2, term));
        assertEquals(2, node.getVotesReceived());
        assertEquals(NodeState.CANDIDATE, node.getState());

        node.handleVoteResponse(yes(3, term));
        assertEquals(NodeState.LEADER, node.getState());
        assertEquals(1, node.getLeaderId().orElseThrow());
    }

    @Test
    void rejectedAndOldRoundVotesAreNotCounted() throws ElectionException {

        int term = node.startElection();

        node.handleVoteResponse(new VoteResponse(2, 1, term, term, false,
                VoteRejectReason.ALREADY_VOTED, false));
        node.handleVoteResponse(new VoteResponse(3, 1, term, term - 1, true, null, false));

        assertEquals(1, node.getVotesReceived());
    }

    @Test
    void becomeLeaderNeedsAMajorityForThatTerm() throws ElectionException {

        assertFalse(node.becomeLeader(1), "a follower cannot become leader");

        int term = node.startElection();
        assertFalse(node.becomeLeader(term), "one vote out of five is not a majority");
    }

    @Test
    void newLeaderAppendsANoOpAndReplicatesIt() throws ElectionException {

        electNode();

        assertEquals(1, node.getLastLogIndex());
        assertTrue(node.getLog().get(0).isNoOp());

        List<AppendEntries> appends = env.sentOfType(AppendEntries.class);
        assertEquals(4, appends.size());
        assertTrue(appends.stream().allMatch(a -> a.entries().size() == 1 && a.prevLogIndex() == 0));
    }

    @Test
    void failedNodeCannotStartAnElection() {

        node.fail();

        assertThrows(ElectionException.class, node::startElection);
    }

    // ---------------------------------------------------------------
    // Granting votes
    // ---------------------------------------------------------------

    @Test
    void grantsOnlyOneVotePerTerm() {

        VoteResponse first = node.handleVoteRequest(vote(2, 1, 0, 0));
        VoteResponse second = node.handleVoteRequest(vote(3, 1, 0, 0));

        assertTrue(first.granted());
        assertFalse(second.granted());
        assertEquals(VoteRejectReason.ALREADY_VOTED, second.reason());
        assertEquals(2, node.getVotedFor());
    }

    @Test
    void repeatedRequestFromSameCandidateIsGrantedAgain() {

        node.handleVoteRequest(vote(2, 1, 0, 0));

        assertTrue(node.handleVoteRequest(vote(2, 1, 0, 0)).granted());
    }

    @Test
    void rejectsVoteRequestWithStaleTerm() {

        node.handleVoteRequest(vote(2, 3, 0, 0));

        VoteResponse response = node.handleVoteRequest(vote(4, 2, 0, 0));

        assertFalse(response.granted());
        assertEquals(VoteRejectReason.STALE_TERM, response.reason());
        assertEquals(3, response.term());
    }

    @Test
    void higherTermMakesCandidateStepDownAndVote() throws ElectionException {

        node.startElection();

        VoteResponse response = node.handleVoteRequest(vote(2, 5, 0, 0));

        assertTrue(response.granted());
        assertEquals(NodeState.FOLLOWER, node.getState());
        assertEquals(5, node.getCurrentTerm());
    }

    @Test
    void candidateWithShorterOrOlderLogIsRejected() {

        // Node 1 stores two entries from leader 9 in term 2.
        node.handleAppendEntries(append(9, 2, 0, 0, List.of(
                new LogEntry(1, 1, "a"), new LogEntry(2, 2, "b")), 0));

        // Wait out leader stickiness so only the log rule decides.
        clock.runFor(RaftConfig.defaults().minElectionTimeout());

        assertEquals(VoteRejectReason.LOG_BEHIND,
                node.handleVoteRequest(vote(3, 3, 1, 2)).reason(), "shorter log, same last term");
        assertEquals(VoteRejectReason.LOG_BEHIND,
                node.handleVoteRequest(vote(4, 3, 5, 1)).reason(), "longer log, older last term");
        assertTrue(node.handleVoteRequest(vote(5, 3, 2, 2)).granted(), "equal log is up to date");
    }

    @Test
    void stickinessRefusesVotesWhileTheLeaderIsAliveWithoutAdoptingTheTerm() {

        assertTrue(node.receiveHeartbeat(1, 2));

        VoteResponse response = node.handleVoteRequest(vote(3, 2, 0, 0));

        assertFalse(response.granted());
        assertEquals(VoteRejectReason.LEADER_ALIVE, response.reason());
        assertEquals(1, node.getCurrentTerm(), "a disruptive request must not raise the term");
        assertEquals(2, node.getLeaderId().orElseThrow());
    }

    @Test
    void transferFlagBypassesStickiness() {

        node.receiveHeartbeat(1, 2);

        VoteResponse response = node.handleVoteRequest(
                new VoteRequest(3, 1, 2, 0, 0, false, true));

        assertTrue(response.granted());
        assertEquals(2, node.getCurrentTerm());
    }

    @Test
    void votesAreGrantedAgainOnceTheLeaderIsSilentForAMinimumTimeout() {

        node.receiveHeartbeat(1, 2);
        clock.runFor(RaftConfig.defaults().minElectionTimeout());

        assertTrue(node.handleVoteRequest(vote(3, 2, 0, 0)).granted());
    }

    @Test
    void preVoteNeverChangesTheVoter() {

        VoteResponse granted = node.handleVoteRequest(preVote(2, 4));

        assertTrue(granted.granted());
        assertEquals(0, node.getCurrentTerm());
        assertNull(node.getVotedFor());

        node.receiveHeartbeat(1, 3);

        VoteResponse refused = node.handleVoteRequest(preVote(2, 4));
        assertEquals(VoteRejectReason.LEADER_ALIVE, refused.reason());
        assertEquals(1, node.getCurrentTerm());
    }

    // ---------------------------------------------------------------
    // AppendEntries
    // ---------------------------------------------------------------

    @Test
    void candidateBecomesFollowerOnAppendEntriesOfSameTerm() throws ElectionException {

        int term = node.startElection();

        assertTrue(node.receiveHeartbeat(term, 4));
        assertEquals(NodeState.FOLLOWER, node.getState());
        assertEquals(4, node.getLeaderId().orElseThrow());
    }

    @Test
    void leaderRejectsAppendEntriesFromAnotherLeaderOfSameTerm() throws ElectionException {

        int term = electNode();

        assertFalse(node.handleAppendEntries(append(2, term, 0, 0, List.of(), 0)).success());
        assertEquals(NodeState.LEADER, node.getState());
    }

    @Test
    void staleAppendEntriesIsNotAccepted() {

        node.handleVoteRequest(vote(2, 4, 0, 0));

        assertFalse(node.receiveHeartbeat(3, 5));
    }

    @Test
    void consistencyCheckGivesConflictHints() {

        node.handleAppendEntries(append(9, 1, 0, 0, List.of(
                new LogEntry(1, 1, "a"), new LogEntry(2, 1, "b")), 0));

        AppendEntriesResponse tooShort = node.handleAppendEntries(append(9, 1, 5, 1, List.of(), 0));
        assertFalse(tooShort.success());
        assertEquals(3, tooShort.conflictIndex(), "retry from the end of the follower's log");

        AppendEntriesResponse wrongTerm = node.handleAppendEntries(append(9, 2, 2, 2, List.of(), 0));
        assertFalse(wrongTerm.success());
        assertEquals(1, wrongTerm.conflictIndex(), "retry from the first entry of the conflicting term");
    }

    @Test
    void conflictingEntriesAreReplacedAndCommitFollowsTheLeader() {

        node.handleAppendEntries(append(9, 1, 0, 0, List.of(
                new LogEntry(1, 1, "a"), new LogEntry(2, 1, "stale")), 0));

        AppendEntriesResponse response = node.handleAppendEntries(append(8, 2, 1, 1, List.of(
                new LogEntry(2, 2, "b"), new LogEntry(3, 2, "c")), 2));

        assertTrue(response.success());
        assertEquals(3, response.matchIndex());
        assertEquals(List.of("1:t1:a", "2:t2:b", "3:t2:c"),
                node.getLog().stream().map(LogEntry::toString).toList());
        assertEquals(2, node.getCommitIndex());
        assertEquals(List.of("a", "b"), node.getAppliedCommands());
    }

    @Test
    void lateDuplicateAppendEntriesDoesNotTruncateNewerEntries() {

        node.handleAppendEntries(append(9, 1, 0, 0, List.of(
                new LogEntry(1, 1, "a"), new LogEntry(2, 1, "b")), 0));

        node.handleAppendEntries(append(9, 1, 0, 0, List.of(new LogEntry(1, 1, "a")), 0));

        assertEquals(2, node.getLastLogIndex());
    }

    /** Raft paper Figure 8: a leader must not commit an older-term entry by counting replicas. */
    @Test
    void leaderCommitsOlderTermEntriesOnlyThroughACurrentTermEntry() throws ElectionException {

        node.handleAppendEntries(append(9, 1, 0, 0, List.of(new LogEntry(1, 1, "old")), 0));
        clock.runFor(RaftConfig.defaults().minElectionTimeout());

        int term = electNode();   // appends its no-op at index 2

        // Nodes 2 and 3 store only the old entry: a majority, but of term 1.
        node.receive(new AppendEntriesResponse(2, 1, term, true, true, 1, 0));
        node.receive(new AppendEntriesResponse(3, 1, term, true, true, 1, 0));
        assertEquals(0, node.getCommitIndex());

        // Once the current-term no-op is on a majority, both entries commit.
        node.receive(new AppendEntriesResponse(2, 1, term, true, true, 2, 0));
        node.receive(new AppendEntriesResponse(3, 1, term, true, true, 2, 0));
        assertEquals(2, node.getCommitIndex());
        assertEquals(List.of("old"), node.getAppliedCommands());
    }

    // ---------------------------------------------------------------
    // Crash and recovery
    // ---------------------------------------------------------------

    @Test
    void crashKeepsTermVoteAndLogButLosesCommitIndex() {

        node.handleAppendEntries(append(2, 3, 0, 0, List.of(new LogEntry(1, 3, "a")), 1));
        assertEquals(1, node.getCommitIndex());

        node.fail();

        assertEquals(NodeState.FAILED, node.getState());
        assertFalse(node.receiveHeartbeat(4, 2), "failed node ignores messages");
        assertEquals(VoteRejectReason.NODE_FAILED, node.handleVoteRequest(vote(2, 4, 1, 3)).reason());
        assertNull(node.receive(AppendEntries.heartbeat(2, 1, 4)));

        node.recover();

        assertEquals(NodeState.FOLLOWER, node.getState());
        assertEquals(3, node.getCurrentTerm(), "term survives a crash");
        assertEquals(1, node.getLastLogIndex(), "log survives a crash");
        assertEquals(0, node.getCommitIndex(), "commit index is volatile");
        assertEquals(List.of(), node.getAppliedCommands());
    }

    @Test
    void submitIsOnlyAcceptedByALeader() throws ElectionException {

        assertEquals(-1, node.submit("x"));

        electNode();

        assertEquals(2, node.submit("x"));
    }
}
