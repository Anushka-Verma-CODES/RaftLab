package com.raftlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

class RaftLogTest {

    @Test
    void emptyLogHasSentinelEntryZero() {

        RaftLog log = new RaftLog();

        assertEquals(0, log.lastIndex());
        assertEquals(0, log.lastTerm());
        assertEquals(0, log.termAt(0));
        assertEquals(-1, log.termAt(1));
    }

    @Test
    void appendNumbersEntriesFromOne() {

        RaftLog log = new RaftLog();
        log.append(1, "a");
        LogEntry b = log.append(2, "b");

        assertEquals(2, b.index());
        assertEquals(2, log.lastTerm());
        assertEquals("a", log.entryAt(1).command());
    }

    @Test
    void entriesFromRespectsTheLimit() {

        RaftLog log = new RaftLog();
        for (int i = 0; i < 5; i++) {
            log.append(1, "c" + i);
        }

        assertEquals(List.of("c1", "c2"), log.entriesFrom(2, 2).stream().map(LogEntry::command).toList());
        assertEquals(List.of(), log.entriesFrom(6, 10));
    }

    @Test
    void storeFromLeaderReplacesOnlyConflictingSuffix() {

        RaftLog log = new RaftLog();
        log.append(1, "a");
        log.append(1, "b");
        log.append(1, "c");

        log.storeFromLeader(List.of(new LogEntry(2, 1, "b"), new LogEntry(3, 2, "x")));

        assertEquals(3, log.lastIndex());
        assertEquals("b", log.entryAt(2).command());
        assertEquals("x", log.entryAt(3).command());
    }

    @Test
    void storeFromLeaderRejectsGaps() {

        RaftLog log = new RaftLog();

        assertThrows(IllegalStateException.class,
                () -> log.storeFromLeader(List.of(new LogEntry(3, 1, "x"))));
    }

    @Test
    void firstIndexOfTermWalksBackToTheStartOfTheTerm() {

        RaftLog log = new RaftLog();
        log.append(1, "a");
        log.append(2, "b");
        log.append(2, "c");
        log.append(2, "d");

        assertEquals(2, log.firstIndexOfTermAt(4));
        assertEquals(1, log.firstIndexOfTermAt(1));
    }

    @Test
    void upToDateComparesLastTermFirstThenLength() {

        RaftLog log = new RaftLog();
        log.append(1, "a");
        log.append(2, "b");

        assertTrue(log.otherIsUpToDate(3, 1), "later last term wins even if shorter");
        assertTrue(log.otherIsUpToDate(2, 2), "identical log");
        assertFalse(log.otherIsUpToDate(2, 1), "same term, shorter");
        assertFalse(log.otherIsUpToDate(1, 9), "older last term loses even if longer");
    }
}
