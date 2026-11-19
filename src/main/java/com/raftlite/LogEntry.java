package com.raftlite;

/**
 * One entry of the replicated log.
 *
 * @param index   position in the log, starting at 1
 * @param term    term of the leader that created the entry
 * @param command client command, or {@link #NO_OP} for the entry a new leader
 *                appends to commit everything before it (thesis ch. 6)
 */
public record LogEntry(int index, int term, String command) {

    public static final String NO_OP = "<no-op>";

    public LogEntry {
        if (index < 1 || term < 1 || command == null) {
            throw new IllegalArgumentException("invalid log entry");
        }
    }

    public boolean isNoOp() {
        return NO_OP.equals(command);
    }

    @Override
    public String toString() {
        return index + ":t" + term + ":" + command;
    }
}
