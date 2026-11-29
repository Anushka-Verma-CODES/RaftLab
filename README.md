# RaftLite

RaftLite is a Java simulator of the **Raft consensus algorithm**: leader
election and log replication. It runs a cluster of nodes inside one JVM on a
virtual clock with an asynchronous network, and lets you inject faults (node
crashes, cut links, one-way link failures, isolated leaders, message loss) to
watch the cluster recover. A JavaFX dashboard shows all of this live, and every
run is logged, measured and stored in a SQLite database.

![RaftLite dashboard during a network partition](docs/images/dashboard-partition.png)

## Features

- **Leader election**: randomized election timeouts (1–2 s), one vote per node
  per term, majority rule, a log up-to-date check, and step-down on a higher term.
- **Robust elections** (from Ongaro's Raft thesis):
  - **Pre-Vote**: a node raises its term only if a majority would vote for it.
  - **Leader stickiness**: votes are refused while a leader is alive.
  - **CheckQuorum**: a leader that cannot reach a majority steps down.
  - **Leadership transfer**: handing over with TimeoutNow.

  Together they keep the cluster stable in the partial partitions that make
  plain Raft livelock (Howard & Abraham 2020, the 2020 Cloudflare etcd outage).
- **Replicated log**: client commands, AppendEntries with a consistency check
  and fast backtracking, the safe commit rule (current-term entries only), and a
  no-op entry per term.
- **Asynchronous network on a virtual clock**: every message is delayed 10–40 ms,
  can be lost, and races other messages. The same seed always gives the same run,
  and tests simulate minutes in milliseconds.
- **Fault simulation**: crash and recover nodes, cut and restore links, block
  one direction only, isolate a node, random message loss.
- **Safety auditor**: every run is checked for one leader per term, one vote per
  term, leader completeness and state machine safety
  (`SafetyViolationException`). The database repeats the first rule with a
  primary key on `(run_id, term)`.
- **Monitoring**: a chronological event log (including why each vote was
  refused) and statistics.
- **Database integration**: each run, its full event log, its leader history and
  its statistics are saved to SQLite in one transaction and can be queried later.
- **JavaFX dashboard**: animated cluster view (pre-votes, votes, AppendEntries,
  commits, step-downs, election timers), clock speed control and single-step,
  fault buttons (including one-way link faults), one-click scenarios (leader
  crash, isolated leader, minority partition, one-way failure), client commands,
  a replicated-log view that lines up every node's log by index, a searchable
  event log with CSV export, charts, the run history, per-run settings (Raft
  extensions on/off, message loss, seed) and keyboard shortcuts.
- **Tests**: 140 JUnit 5 tests, including scenarios from the Raft literature run
  with and without the extensions.

## Requirements

| Tool  | Version                                      |
|-------|----------------------------------------------|
| JDK   | 26 (set in `pom.xml` via `maven.compiler.release`) |
| Maven | 3.9 or newer                                 |

Nothing else needs to be installed: Maven downloads JavaFX (OpenJFX 26) and
the `sqlite-jdbc` driver, and the database file is created on first run.

## Quick start

Build and run all tests:

```bash
mvn clean test
```

Open the **dashboard** (recommended for demos):

```bash
mvn compile javafx:run
```

Or run the scripted **console demo**. It writes to `raftlite.db` in the current folder:

```bash
mvn compile exec:java
```

Use a different database file:

```bash
mvn compile exec:java -Dexec.args="runs/my-run.db"
```

```bash
mvn compile javafx:run -Djavafx.args="runs/my-run.db"
```

Each run appends to the database, so running the demo several times builds up a
history of runs. The demo uses a fixed seed on the virtual clock, so it
simulates about 25 seconds of cluster time in under a second and prints the same
result every time.

## Project structure

```
src/main/java/com/raftlite/
├── Main.java                 Demo scenario + saves the run to the database
├── RaftCluster.java          Owns nodes, network, clock; fault, command and transfer API
├── SimulationClock.java      Virtual time: ordered event queue, seeded random
├── RaftConfig.java           Timing, loss rate, Pre-Vote / CheckQuorum / stickiness switches
├── RaftNode.java             One server: elections, Pre-Vote, log replication, commit
├── RaftLog.java, LogEntry.java          The replicated log
├── ElectionTally.java        Counts one pre-vote or election round
├── ElectionManager.java      Event hub, leader history, safety auditor
├── NetworkSimulator.java     Delayed delivery, cut links, one-way blocks, loss
├── RaftMessage.java          Sealed interface for VoteRequest, VoteResponse,
│                             AppendEntries, AppendEntriesResponse, TimeoutNow
├── VoteRejectReason.java     Why a vote was refused
├── NodeState.java            FOLLOWER, CANDIDATE, LEADER, FAILED
├── NodeEnvironment.java      What a node needs from its cluster
├── ElectionListener.java, SimulationListener.java   Observer interfaces
├── ElectionException.java, SafetyViolationException.java
├── monitoring/               Event log and statistics
│   ├── SimulationMonitor.java, EventLogger.java, StatisticsTracker.java
│   └── SimulationEvent.java, SimulationEventType.java, SimulationStatistics.java
├── persistence/              SQLite storage (JDBC)
│   ├── DatabaseManager.java, SimulationRepository.java
│   └── SimulationRun.java, PersistenceException.java
└── ui/                       JavaFX dashboard
    ├── DashboardApp.java     Application: window, controls, refresh loop, run lifecycle
    ├── ClusterView.java      Animated drawing of nodes, links and messages
    ├── EventLogPane.java, StatisticsPane.java, RunHistoryPane.java
    └── UiEventBridge.java, UiEvent.java, Dialogs.java
src/main/resources/db/schema.sql                  Database schema
src/main/resources/com/raftlite/ui/dashboard.css  Dashboard styles
src/test/java/...                   JUnit 5 tests
docs/                               Project documentation
```

## Documentation

| Document | Contents |
|----------|----------|
| [Problem definition](docs/01-problem-definition.md) | Background, problem statement, objectives, scope |
| [System design](docs/02-system-design.md) | Architecture, class and sequence diagrams, virtual clock, design decisions, sources |
| [Functionality](docs/03-functionality.md) | Features, demo scenario, sample output |
| [Database integration](docs/04-database.md) | Schema, ER diagram, data flow, example SQL queries |
| [Testing](docs/05-testing.md) | Test strategy, test inventory, results, bug found by testing |
| [Dashboard guide](docs/06-dashboard.md) | Using the JavaFX dashboard, demo walkthrough, how it is built |

## Team

| Module | Contributor |
|--------|-------------|
| Project setup, cluster and heartbeat mechanism, election engine (`RaftNode`, `ElectionManager`) | Anushka Verma |
| Communication and fault simulation (`NetworkSimulator`, timeouts, crash/recovery) | Rajat |
| Monitoring, event logging, statistics and tests (`monitoring` package) | Jahanvi Wadhwa |
