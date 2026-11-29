package com.raftlite;

/**
 * Unchecked exception thrown when the simulation breaks one of Raft's
 * safety properties. It always means there is a bug in the protocol code.
 *
 * The {@link ElectionManager} checks:
 * <ul>
 *   <li>Election Safety: at most one leader per term</li>
 *   <li>One vote per term: a node never votes for two candidates in one term</li>
 *   <li>Leader Completeness: a new leader holds every committed entry</li>
 *   <li>State Machine Safety: no two nodes apply different entries at one index</li>
 * </ul>
 */
public class SafetyViolationException extends RuntimeException {

    public SafetyViolationException(String message) {
        super(message);
    }
}
