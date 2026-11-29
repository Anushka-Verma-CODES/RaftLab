# 5. Testing

## 5.1 Strategy

| Level | What is tested | How |
|-------|----------------|-----|
| Unit | Raft rules of one node (votes, Pre-Vote, stickiness, AppendEntries, commit rule), the log, majority maths, message delivery, event and statistics classes | A node attached to a `FakeEnvironment` that records sent messages |
| Integration | Whole cluster: elections, replication, crashes, partitions, reconnection; monitoring fed by the real simulator | `RaftCluster` on the virtual clock with a fixed seed, so every run is identical and minutes of simulated time take milliseconds |
| Scenarios from the literature | Partial partitions where plain Raft livelocks, CheckQuorum, one-way faults, split votes, leadership transfer | `ElectionScenarioTest`, run with the defaults and with `RaftConfig.classic()` |
| Safety oracle | One leader per term, one vote per term, leader completeness, state machine safety | Checked by `ElectionManager` on every event of every test; deliberate violations must throw |
| Real time | The dashboard's clock driver advances virtual time | One short test with a real 300 ms sleep |
| Database | Round trip, filters, aggregates, transactions, rollback, cascade delete, reopening the file | In-memory SQLite, plus a real file in a JUnit `@TempDir` |
| End to end | A real simulation saved and read back equals the in-memory monitor | `SimulationRepositoryTest.realSimulationIsStoredAndMatchesTheMonitor` |
| Manual | Full demo scenario | `mvn compile exec:java`, output checked against [section 3.2](03-functionality.md#32-demo-scenario-main) |
| GUI | Dashboard scenario: election, heartbeats, isolate and reconnect leader, statistics, save and reload a run | Scripted JavaFX run that fires the buttons and saves snapshots of the window; checked by eye (see [section 5.6](#56-dashboard-gui-testing)) |

Framework: **JUnit 5.13** through the Maven Surefire plugin.

## 5.2 Running the tests

```bash
mvn clean test
```

Reports are written to `target/surefire-reports/`.

## 5.3 Test inventory

| Test class | Tests | Covers |
|------------|------:|--------|
| `RaftNodeTest` | 29 | Initial state, timeout range, forced election, Pre-Vote start/majority/higher-term, duplicate and old-round votes, becoming leader and the no-op, one vote per term, stale terms, log up-to-date check, **stickiness and the transfer flag**, pre-vote leaves the voter unchanged, AppendEntries consistency hints, conflict truncation, late duplicates, **Figure 8 commit rule**, crash keeps term/vote/log, submit |
| `RaftLogTest` | 7 | Sentinel entry, append, limits, conflict replacement, gaps, first index of a term, up-to-date comparison |
| `ElectionManagerTest` | 10 | Majority formula, winning with a majority, failing without one, leader history, and **each safety check throwing on a deliberate violation** |
| `NetworkSimulatorTest` | 11 | Latency, vote answers with reasons, blocking for unknown or failed nodes, cut links, **drop in flight**, **one-way blocks**, message loss, idempotent link events, isolation, stale leader step-down |
| `RaftClusterTest` | 11 | One leader followed by all, election from timeouts alone, re-election after a crash, recovery, minority partition, **split-brain regression**, listeners, unknown ids, **same seed gives same history**, real-time driver |
| `ReplicationTest` | 6 | Commit and identical apply order, commit with a bare majority, catch-up after recovery, **uncommitted entries of a cut-off leader are replaced**, lossy network, transfer keeps committed entries |
| `ElectionScenarioTest` | 14 | Isolated node rejoins (with and without Pre-Vote), **Howard & Abraham scenarios A and B**, **Cloudflare triangle**, isolated leader steps down, leader that can send but not hear, 50 seeds of simultaneous timeouts, transfer success and abort, expiring timers under a healthy leader |
| `SimulationRepositoryTest` | 12 | Create run, exact round trip, NULL terms, filter and count by type, multiple runs, double save, unknown run, **transaction rollback**, cascade delete, argument validation, persistence across reopen, real simulation saved |
| `EventLoggerTest` | 9 | Logging, ordering, filtering, snapshots, clear |
| `SimulationEventTest` | 7 | Validation, factories, equality, log line format |
| `SimulationMonitorTest` | 8 | Each listener callback produces the right event and counter |
| `StatisticsTrackerTest` | 8 | Counters, durations, success rate, snapshot, reset |
| `SimulationMonitoringIntegrationTest` | 8 | Monitoring driven by the real cluster, including refused votes with their reason |
| **Total** | **140** | |

## 5.4 Results

```
[INFO] Tests run: 140, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

What the scenario tests show (fixed seed, 20–30 s of simulated time each):

| Scenario | Plain Raft (`classic()`) | Raft-Lite defaults |
|----------|--------------------------|--------------------|
| Node isolated for 10 s, then rejoins | Its term grows by more than 3; on rejoin it forces a new election | Term unchanged, leader unchanged |
| Scenario A: nodes 4 and 5 each reach only one other node | Terms keep rising (at least 5 extra terms in 30 s) | Same leader and term for 30 s |
| Scenario B: leader reaches only one follower, one node down | (Pre-Vote without CheckQuorum) the useless leader stays forever and commits nothing | Leader steps down; a new leader is elected among the connected nodes |
| Cloudflare triangle: link 1–3 cut in a 3-node cluster | Terms keep rising | Same leader and term for 20 s, writes still commit |

Run with JDK 26.0.2 and Maven 3.10.0 on Windows 11.

## 5.5 Defect found by testing

While checking the stored event log of a demo run, two nodes were seen sending
heartbeats in the **same term**. This is a split-brain situation.

**Cause.** In `RaftCluster.broadcastHeartbeats()`, a leader sends one heartbeat
per follower. If a follower's reply showed a newer term, the leader stepped down
to FOLLOWER of that term but **kept looping**, and it stamped the remaining
heartbeats with its new term. Followers of that term accepted it as their leader.

**Fix.** The leader's term is captured before the loop and used for every
heartbeat in the round. The loop also stops as soon as the node is no longer
leader of that term.

**Regression test.** `RaftClusterTest.reconnectedOldLeaderDoesNotTakeOverFollowersOfTheNewTerm`
isolates leader 1, elects leader 3 in term 2, reconnects node 1, and sends one
heartbeat round. It asserts that no node accepted a term-2 heartbeat from node 1.
On the original code the test fails, because Nodes 4 and 5 accepted it. With the
fix it passes.

## 5.6 Dashboard (GUI) testing

The dashboard was driven by a script that fires its buttons and saves snapshots
of the window after each step:

| Step | Checked |
|------|---------|
| Start election on Node 1 | Vote requests (amber) and granted votes (blue) animate; Node 1 turns green |
| Start heartbeats | Green heartbeat dots flow from the leader; followers' timer arcs reset |
| Isolate Node 1 | Its links turn dashed red; messages stop halfway in red; follower timers run out |
| Wait | A follower times out (orange pulse) and becomes leader of term 2. The header shows the new leader and flags Node 1 as a stale leader of term 1 |
| Reconnect Node 1 | Node 1 sees term 2 and becomes a follower |
| Statistics tab | Term-over-time line steps from 1 to 2; counters match the event log |
| Save run & start new, then Run history | Run 1 is listed as saved, and its leaders per term are read back from SQLite |

The warning dialogs for invalid input (crashing a failed node, recovering a
running node, cutting a link from a node to itself, electing a crashed node)
were not part of the script, because a modal dialog blocks it. They should be
checked by hand during the demo.

Two defects were found and fixed this way: an exception when a new run started
while animations were still playing, and a status bar that named the isolated
stale leader as the current leader.

The dashboard table above was recorded before the virtual clock, the log and
the new controls (Run clock, speed, Expire timer, Make leader, Submit command)
were added. These have not yet been re-checked by hand in the GUI.

## 5.7 Limitations

- Each scenario test uses one fixed seed. It shows the behaviour, but it is not
  a proof for every timing. `simultaneousTimeoutsStillEndWithOneLeader` is the
  exception and runs 50 seeds.
- Term, vote and log are kept in memory across a simulated crash; they are not
  written to SQLite. A real restart of the program loses them.
- Messages are never duplicated, and network delay does not depend on load.
