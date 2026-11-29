package com.raftlite;

import java.util.ArrayList;
import java.util.List;

/**
 * A node's copy of the replicated log.
 *
 * Indexes start at 1. Index 0 is an imaginary entry with term 0, so the
 * consistency check for the very first entry needs no special case.
 */
public final class RaftLog {

    private final List<LogEntry> entries = new ArrayList<>();

    public int lastIndex() {
        return entries.size();
    }

    public int lastTerm() {
        return termAt(lastIndex());
    }

    /** Term of the entry at {@code index}: 0 for index 0, -1 if there is no such entry. */
    public int termAt(int index) {

        if (index == 0) {
            return 0;
        }

        if (index < 0 || index > entries.size()) {
            return -1;
        }

        return entries.get(index - 1).term();
    }

    public LogEntry entryAt(int index) {
        return entries.get(index - 1);
    }

    /** Leader side: adds a new entry at the end. */
    public LogEntry append(int term, String command) {
        LogEntry entry = new LogEntry(entries.size() + 1, term, command);
        entries.add(entry);
        return entry;
    }

    /**
     * Follower side: stores entries sent by the leader. An existing entry that
     * conflicts (same index, different term) is deleted together with
     * everything after it; entries that already match are left alone, so a
     * late, duplicated AppendEntries cannot delete newer entries.
     */
    public void storeFromLeader(List<LogEntry> fromLeader) {

        for (LogEntry entry : fromLeader) {

            int existingTerm = termAt(entry.index());

            if (existingTerm == entry.term()) {
                continue;
            }

            if (existingTerm != -1) {
                truncateFrom(entry.index());
            }

            if (entry.index() != entries.size() + 1) {
                throw new IllegalStateException("gap in log at index " + entry.index());
            }

            entries.add(entry);
        }
    }

    /** Removes the entry at {@code index} and every entry after it. */
    public void truncateFrom(int index) {
        while (entries.size() >= index) {
            entries.remove(entries.size() - 1);
        }
    }

    /** Copy of the entries from {@code index} to the end, at most {@code limit} of them. */
    public List<LogEntry> entriesFrom(int index, int limit) {

        int from = Math.max(index, 1) - 1;
        int to = Math.min(entries.size(), from + limit);

        return from >= to ? List.of() : List.copyOf(entries.subList(from, to));
    }

    /** First index that holds an entry of the same term as the entry at {@code index}. */
    public int firstIndexOfTermAt(int index) {

        int term = termAt(index);
        int first = index;

        while (first > 1 && termAt(first - 1) == term) {
            first--;
        }

        return first;
    }

    /**
     * Raft's "at least as up-to-date" rule (paper section 5.4.1): true if a
     * log ending at (otherLastTerm, otherLastIndex) is at least as up to date
     * as this one. The later last term wins; with equal terms the longer log
     * wins.
     */
    public boolean otherIsUpToDate(int otherLastTerm, int otherLastIndex) {
        return otherLastTerm != lastTerm()
                ? otherLastTerm > lastTerm()
                : otherLastIndex >= lastIndex();
    }

    public List<LogEntry> snapshot() {
        return List.copyOf(entries);
    }
}
