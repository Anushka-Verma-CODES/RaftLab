package com.raftlite.ui;

import com.raftlite.ElectionListener;
import com.raftlite.SimulationListener;
import com.raftlite.VoteRejectReason;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Listens to the simulator (from any thread) and queues {@link UiEvent}s.
 * The dashboard drains the queue on the JavaFX thread, because JavaFX
 * nodes may only be changed from that thread.
 */
final class UiEventBridge implements SimulationListener, ElectionListener {

    private final Queue<UiEvent> queue = new ConcurrentLinkedQueue<>();

    /** Removes and returns everything queued so far, oldest first. */
    List<UiEvent> drain() {

        List<UiEvent> events = new ArrayList<>();
        UiEvent event;

        while ((event = queue.poll()) != null) {
            events.add(event);
        }

        return events;
    }

    private void add(UiEvent.Kind kind, int from, int to) {
        queue.add(new UiEvent(kind, from, to));
    }

    @Override
    public void onHeartbeatSent(int leaderId, int followerId, int term) {
        add(UiEvent.Kind.HEARTBEAT, leaderId, followerId);
    }

    @Override
    public void onVoteRequested(int candidateId, int voterId, int term) {
        add(UiEvent.Kind.VOTE_REQUEST, candidateId, voterId);
    }

    @Override
    public void onVoteResponded(int voterId, int candidateId, int term, boolean granted) {
        add(granted ? UiEvent.Kind.VOTE_GRANTED : UiEvent.Kind.VOTE_REJECTED,
                voterId, candidateId);
    }

    @Override
    public void onPreVoteRequested(int candidateId, int voterId, int proposedTerm) {
        add(UiEvent.Kind.PRE_VOTE_REQUEST, candidateId, voterId);
    }

    @Override
    public void onPreVoteResponded(int voterId, int candidateId, int proposedTerm,
                                   boolean granted, VoteRejectReason reason) {
        add(granted ? UiEvent.Kind.VOTE_GRANTED : UiEvent.Kind.VOTE_REJECTED,
                voterId, candidateId);
    }

    @Override
    public void onLeaderSteppedDown(int leaderId, int term, String reason) {
        add(UiEvent.Kind.LEADER_STEPPED_DOWN, leaderId, leaderId);
    }

    @Override
    public void onEntryCommitted(int leaderId, int index, int term, String command) {
        add(UiEvent.Kind.ENTRY_COMMITTED, leaderId, leaderId);
    }

    @Override
    public void onMessageBlocked(int senderId, int receiverId, String reason) {
        add(UiEvent.Kind.MESSAGE_BLOCKED, senderId, receiverId);
    }

    @Override
    public void onElectionTimeout(int nodeId, long timeoutMillis) {
        add(UiEvent.Kind.ELECTION_TIMEOUT, nodeId, nodeId);
    }

    @Override
    public void onElectionStarted(int candidateId, int term) {
        add(UiEvent.Kind.ELECTION_STARTED, candidateId, candidateId);
    }

    @Override
    public void onLeaderElected(int leaderId, int term, int votes, long durationMillis) {
        add(UiEvent.Kind.LEADER_ELECTED, leaderId, leaderId);
    }
}
