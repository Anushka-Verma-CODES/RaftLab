# 3. Functionality

## 3.1 Features

| # | Feature | Where |
|---|---------|-------|
| F1 | Create a cluster of N nodes, all FOLLOWER in term 0, on a seeded virtual clock | `RaftCluster(int)`, `RaftCluster(int, RaftConfig, long seed)` |
| F2 | Asynchronous network: random 10–40 ms delay per message, optional random loss | `NetworkSimulator`, `RaftConfig.lossRate` |
| F3 | Automatic elections from randomized election timeouts (1000–2000 ms) | `RaftNode` timers |
| F4 | Pre-Vote: a node only raises its term if a majority would vote for it | `RaftNode.startPreVote`, `VoteRequest.preVote` |
| F5 | Majority voting, one vote per term, stale-term rejection, log up-to-date check | `RaftNode.handleVoteRequest` |
| F6 | Leader stickiness: votes are refused while a leader is known to be alive | `RaftNode.handleVoteRequest` |
| F7 | Replicated log: client commands, AppendEntries consistency check, conflict truncation, fast backtracking | `RaftCluster.submitCommand`, `RaftLog`, `RaftNode.handleAppendEntries` |
| F8 | Safe commit rule (current-term entries only) and a no-op entry per term | `RaftNode.advanceCommitIndex`, `becomeLeader` |
| F9 | CheckQuorum: a leader that cannot reach a majority steps down | `RaftNode.onHeartbeatTimer` |
| F10 | Leadership transfer with TimeoutNow (aborted after one election timeout) | `RaftCluster.transferLeadership` |
| F11 | Crash and recover a node (term, vote and log survive; commit index is rebuilt) | `crashNode`, `recoverNode` |
| F12 | Cut and restore a link, isolate a node, or block one direction only | `disconnectNodes`, `disconnectNode`, `blockDirection` |
| F13 | Operator controls: force an election, or expire a node's timer | `electLeader`, `expireTimer` |
| F14 | Safety auditor: one leader per term, one vote per term, leader completeness, state machine safety | `ElectionManager` |
| F15 | Chronological event log of 18 event types, including the reason for each refused vote | `EventLogger`, `SimulationEventType` |
| F16 | Statistics: elections, success rate, leader changes, heartbeats, timeouts, failures, blocked messages, election duration, committed entries, rejection reasons | `StatisticsTracker` |
| F17 | Store every run in SQLite and query it later | `SimulationRepository` |
| F18 | Console demo with a fixed seed and a final report | `Main` |
| F19 | Interactive JavaFX dashboard with animated cluster, clock controls, fault buttons, client commands, live log, charts and run history | `com.raftlite.ui`, see [Dashboard guide](06-dashboard.md) |

## 3.2 Demo scenario (`Main`)

`mvn compile exec:java` runs this script on a 5-node cluster with seed 42.
Because of the virtual clock the whole run takes under a second and gives the
same output every time.

| Step | Action | Expected behaviour |
|------|--------|--------------------|
| 0 | Force an election for Node 3 | Node 3 becomes leader of term 1 and commits its no-op entry. |
| 1 | Crash Node 2 | Messages to Node 2 are blocked; the leader keeps a majority. |
| 2 | Recover Node 2 | Node 2 returns as FOLLOWER and catches up its commit index from the leader. |
| 3 | Cut the link 1–3 | Node 1 stops hearing the leader and runs a Pre-Vote, which the other followers refuse ("leader still alive"). The leader and the term stay the same. |
| 4 | Restore the link 1–3 | Node 1 hears the leader again. |
| 5 | Crash the current leader | The followers time out, win a Pre-Vote and elect a new leader. |
| 6 | Isolate the leader, then reconnect it | CheckQuorum makes the isolated leader step down within about one election timeout; the majority elects a new one. On reconnect the old leader simply follows. |
| 7 | Submit three commands | They are committed and applied in the same order on every live node. |
| 8 | Cut the leader off from one follower for 6 s | The partial partition from the 2020 Cloudflare outage: no new election, term unchanged. |
| 9 | Transfer leadership to another node | The leader sends TimeoutNow, the target wins the next term, and the old leader steps down. |
| End | Print history and statistics, save to the database | The leader per term, statistics and full event log are printed, then read back from SQLite. |

## 3.3 Sample output (shortened)

```
Recording simulation run #1 in raftlite.db

===== INITIAL LEADER ELECTION =====
Node 3 became CANDIDATE for term 1
Node 3 became LEADER for term 1 with 3 votes.
...
===== TEST 6: ISOLATE AND RECONNECT LEADER =====
Leader Node 5 stepped down in term 2: lost contact with a majority
Node 1 became LEADER for term 3 with 3 votes.
...
===== TEST 7: REPLICATE CLIENT COMMANDS =====
Submitted "x = 1" at index 4
Submitted "y = 2" at index 5
Submitted "x = x + y" at index 6
Node 1 applied [x = 1, y = 2, x = x + y]
Node 2 applied [x = 1, y = 2, x = x + y]
Node 3 applied []                      <- crashed in test 5
...
===== TEST 8: PARTIAL PARTITION =====
Leader 1 cut off from Node 2 for 6 s: leader now Node 1, term 3 -> 3

===== TEST 9: LEADERSHIP TRANSFER =====
Transfer from Node 1 to Node 5 started: true
Leader Node 1 stepped down in term 3: saw higher term 4
Node 5 became LEADER for term 4 with 3 votes.

===== LEADER OF EACH TERM =====
Term 1 -> Node 3
Term 2 -> Node 5
Term 3 -> Node 1
Term 4 -> Node 5
Total election attempts: 4

===== SIMULATION STATISTICS =====
Elections started       : 4
Elections won           : 4
Elections failed        : 0
Election success rate   : 100.0%
Leader changes          : 4
Election timeouts       : 12
Heartbeats sent         : 442
Heartbeats received     : 442
Node failures           : 2
Node recoveries         : 1
Messages blocked        : 233
Election duration (ms)  : avg=44.5 min=40 max=52 last=40 (samples=4)
Entries committed       : 7
Vote rejections         : {LEADER_ALIVE=14, STALE_TERM=5}
```

Election durations are now virtual milliseconds: two network round trips of
10–40 ms each (a pre-vote and a vote).

## 3.4 Using the simulator from code

```java
RaftCluster cluster = new RaftCluster(5, RaftConfig.defaults(), 7);   // seed 7

cluster.runUntil(() -> cluster.getCurrentLeaderId() != -1, 10_000);   // elect on timeouts
cluster.submitCommand("x = 1");
cluster.runFor(500);                                                   // replicate and commit

int leader = cluster.getCurrentLeaderId();
cluster.disconnectNode(leader);      // CheckQuorum: it steps down, the others elect a new leader
cluster.runFor(5_000);
cluster.reconnectNode(leader);       // it rejoins as a follower and catches up
cluster.runFor(1_000);

cluster.getMonitor().printReport(System.out);
```

`RaftConfig.classic()` turns off Pre-Vote, CheckQuorum and stickiness to show
how plain Raft behaves in the same scenario.

## 3.5 Error handling

| Situation | Behaviour |
|-----------|-----------|
| Election for a node that does not exist or has failed | `ElectionException`; the cluster prints "Election not started" and continues. |
| A Raft safety property is broken | `SafetyViolationException`, an unchecked error that signals a bug. The dashboard stops the clock and shows the message. |
| Command submitted with no leader, or during a leadership transfer | `submitCommand` returns -1. |
| Operation on an unknown node id | Ignored with a console message; no state change. |
| Database cannot be opened or written | `PersistenceException` with the SQL cause. The demo prints it and exits with code 1, and a failed save is rolled back. |
