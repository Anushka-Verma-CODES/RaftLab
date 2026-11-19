package com.raftlite;

import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.function.BooleanSupplier;

/**
 * Virtual clock that drives the whole simulation.
 *
 * Nothing in Raft-Lite runs on its own thread. Message deliveries, election
 * timers and heartbeat timers are events in one queue, ordered by virtual
 * time. Advancing the clock runs the due events one by one, so a run with the
 * same seed always produces the same history, and a test can jump ten
 * seconds ahead instantly.
 *
 * The clock is not thread-safe on its own: {@link RaftCluster} holds its lock
 * whenever it advances the clock or changes the simulation.
 */
public final class SimulationClock {

    /** A scheduled event that can be cancelled before it runs. */
    public static final class Timer {

        private boolean cancelled;

        public void cancel() {
            cancelled = true;
        }

        public boolean isCancelled() {
            return cancelled;
        }
    }

    private record Event(long time, long sequence, Runnable action, Timer timer) {
    }

    private final PriorityQueue<Event> queue = new PriorityQueue<>(
            Comparator.comparingLong(Event::time).thenComparingLong(Event::sequence));

    private final Random random;

    // Read by the JavaFX thread to draw timer progress, hence volatile.
    private volatile long now;
    private long nextSequence;

    public SimulationClock(long seed) {
        this.random = new Random(seed);
    }

    /** Current virtual time in milliseconds since the simulation started. */
    public long now() {
        return now;
    }

    /** Shared random source, so one seed fixes every random choice in a run. */
    public Random random() {
        return random;
    }

    /** Runs {@code action} after {@code delayMillis} of virtual time. */
    public Timer schedule(long delayMillis, Runnable action) {

        if (delayMillis < 0) {
            throw new IllegalArgumentException("delay must not be negative");
        }

        Timer timer = new Timer();
        queue.add(new Event(now + delayMillis, nextSequence++, action, timer));
        return timer;
    }

    /** Random whole number in [min, max). */
    public long randomBetween(long min, long max) {
        return max <= min ? min : min + (long) (random.nextDouble() * (max - min));
    }

    /** Moves the clock forward by {@code millis}, running every event due on the way. */
    public void runFor(long millis) {

        long end = now + millis;

        while (!queue.isEmpty() && queue.peek().time() <= end) {
            runNext();
        }

        now = end;
    }

    /**
     * Runs events until {@code condition} holds or {@code maxMillis} of virtual
     * time have passed.
     *
     * @return true if the condition became true
     */
    public boolean runUntil(BooleanSupplier condition, long maxMillis) {

        long end = now + maxMillis;

        while (!condition.getAsBoolean()) {

            if (queue.isEmpty() || queue.peek().time() > end) {
                now = end;
                return condition.getAsBoolean();
            }

            runNext();
        }

        return true;
    }

    /** Number of events still waiting, including cancelled ones. */
    public int pendingEvents() {
        return queue.size();
    }

    private void runNext() {

        Event event = queue.poll();
        now = event.time();

        if (!event.timer().isCancelled()) {
            event.action().run();
        }
    }
}
