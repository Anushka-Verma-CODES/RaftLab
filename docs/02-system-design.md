# 2. System Design

## 2.1 Architecture

RaftLite is a layered, single-process Java application. The simulation core never
depends on monitoring or storage. It only notifies *listeners*, which keeps each
module independent and testable.

Everything in the core runs on a **virtual clock** (`SimulationClock`). Messages,
election timers and heartbeat timers are events in one time-ordered queue. Tests
and the console demo advance the clock directly (`runFor`), and the dashboard
advances it in step with real time. A run with the same seed always produces the
same history.

```mermaid
flowchart TB
    Main["Main<br/>(console demo)"]
    UI["DashboardApp<br/>(JavaFX)"]

    subgraph Core["Simulation core: com.raftlite"]
        Cluster["RaftCluster<br/>fault injection, clock driver"]
        Clock["SimulationClock<br/>virtual time, seeded random"]
        EM["ElectionManager<br/>event hub, leader history, safety auditor"]
        Net["NetworkSimulator<br/>delayed delivery, link faults, loss"]
        Node["RaftNode × N<br/>elections, log, commit"]
    end

    subgraph Mon["Monitoring: com.raftlite.monitoring"]
        SM["SimulationMonitor"]
        Log["EventLogger"]
        Stats["StatisticsTracker"]
    end

    subgraph DB["Persistence: com.raftlite.persistence"]
        Repo["SimulationRepository"]
        DBM["DatabaseManager"]
        File[("raftlite.db<br/>SQLite")]
    end

    Main --> Cluster
    Cluster --> Clock
    Cluster --> Net
    Net --> Clock
    Net --> Node
    Node --> Clock
    Node -- "send" --> Net
    Node -- "report events" --> EM
    EM -. ElectionListener .-> SM
    Net -. SimulationListener .-> SM
    Cluster -. timeouts, crashes .-> SM
    SM --> Log
    SM --> Stats
    Main -- "save run results" --> Repo
    UI --> Cluster
    Net -. SimulationListener .-> UI
    EM -. ElectionListener .-> UI
    UI -- "save / list / delete runs" --> Repo
    Repo --> DBM --> File
```

| Layer | Responsibility |
|-------|----------------|
| `Main` | Runs a scripted fault scenario on a fixed seed, then stores and prints the run. |
| `ui` (JavaFX) | Interactive dashboard: draws and animates the cluster, injects faults, submits commands, shows logs, charts and stored runs. |
| Simulation core | Raft leader election and log replication, with Pre-Vote, CheckQuorum, leader stickiness and leadership transfer, over an asynchronous simulated network. |
| Monitoring | Turns listener callbacks into an event log and statistics. |
| Persistence | Stores runs in SQLite through JDBC and reads them back. |

## 2.2 Components

| Class | Role |
|-------|------|
| `SimulationClock` | Discrete-event scheduler: a priority queue of timed actions, cancellable timers, `runFor`, `runUntil`, and one seeded `Random` for every random choice. |
| `RaftConfig` | Timing (latency, heartbeat, election timeout), message loss rate, and switches for Pre-Vote, CheckQuorum and stickiness. `classic()` turns all three off. |
| `RaftNode` | One server. Persistent state: `currentTerm`, `votedFor`, `RaftLog`. Volatile state: role, leader, `commitIndex`, state machine. Leader state: `nextIndex`, `matchIndex`, last ack per follower. It is event driven and runs its own timers and elections. |
| `RaftLog`, `LogEntry` | The replicated log (1-based, entry 0 has term 0), conflict-aware append, and the "at least as up to date" comparison. |
| `ElectionTally` | Counts one pre-vote or election round. It is WON at a majority of yes votes, LOST once a majority is impossible, and PENDING otherwise. |
| Messages | `VoteRequest`/`VoteResponse` (with a `preVote` flag, a `transfer` flag and a `VoteRejectReason`), `AppendEntries`/`AppendEntriesResponse` (with a fast-backtracking `conflictIndex`), and `TimeoutNow`. All implement the sealed interface `RaftMessage`. |
| `NetworkSimulator` | Delivers each message after a random 10–40 ms delay. It drops messages from or to crashed nodes, over cut links, over one-way blocked directions, or at random (`lossRate`). Faults are re-checked on arrival, so a cut while a message is in flight drops it. |
| `ElectionManager` | Receives reports from nodes and forwards them to `ElectionListener`s. It keeps the leader of every term, and it checks four safety properties, throwing `SafetyViolationException` if one breaks: Election Safety, one vote per term, Leader Completeness and State Machine Safety. |
| `RaftCluster` | Creates everything and is the single lock around the simulation. It offers the real-time driver (`start`/`stop`/`setSpeed`), `runFor`, faults (`crashNode`, `disconnect…`, `blockDirection`), `electLeader` (forced), `expireTimer` (normal timeout), `submitCommand` and `transferLeadership`. |
| `SimulationMonitor` | Implements both listener interfaces and feeds `EventLogger` and `StatisticsTracker`. It also logs refused votes with their reason. |
| `EventLogger` | Thread-safe, chronological list of immutable `SimulationEvent`s with filters by type and node. |
| `StatisticsTracker` | Thread-safe counters and election-duration figures. Committed entries and rejection reasons are kept in memory only. |
| `DatabaseManager` | Opens or creates the SQLite file, enables foreign keys and applies `schema.sql`. |
| `SimulationRepository` | DAO: creates runs, saves results in one transaction, and queries runs, events, leaders and statistics. |

## 2.3 Class diagram

```mermaid
classDiagram
    class RaftCluster {
        -SimulationClock clock
        -NetworkSimulator network
        -ElectionManager electionManager
        -SimulationMonitor monitor
        +runFor(long)
        +start() / stop()
        +electLeader(int)
        +electLeaderAndWait(int) boolean
        +expireTimer(int)
        +submitCommand(String) int
        +transferLeadership(int) boolean
        +crashNode(int)
        +disconnectNodes(int,int)
        +blockDirection(int,int)
    }
    class RaftNode {
        -int currentTerm
        -Integer votedFor
        -RaftLog log
        -int commitIndex
        -Map nextIndex, matchIndex
        +receive(RaftMessage) RaftMessage
        +handleVoteRequest(VoteRequest) VoteResponse
        +handleAppendEntries(AppendEntries) AppendEntriesResponse
        +startElection() int
        +submit(String) int
        +transferLeadership(int) boolean
        +fail() / recover()
    }
    class RaftLog {
        +append(int,String) LogEntry
        +storeFromLeader(List)
        +otherIsUpToDate(int,int) boolean
    }
    class ElectionTally {
        +record(int,boolean,VoteRejectReason) Outcome
    }
    class ElectionManager {
        +majorityOf(int)$ int
        +getLeaderHistory() Map
        ~voteCast(term,voter,candidate)
        ~leaderElected(node,term,...)
        ~entryApplied(node,entry)
    }
    class NetworkSimulator {
        +send(RaftMessage) boolean
        +disconnectNodes(int,int)
        +blockDirection(int,int)
    }
    class SimulationClock {
        +schedule(long,Runnable) Timer
        +runFor(long)
        +runUntil(condition,long) boolean
    }
    class RaftMessage {
        <<sealed interface>>
    }
    class NodeEnvironment {
        <<interface>>
    }

    RaftCluster ..|> NodeEnvironment
    RaftCluster "1" *-- "N" RaftNode
    RaftCluster *-- NetworkSimulator
    RaftCluster *-- ElectionManager
    RaftCluster *-- SimulationClock
    RaftNode *-- RaftLog
    RaftNode --> ElectionTally
    RaftNode --> NodeEnvironment
    NetworkSimulator --> RaftNode
    NetworkSimulator --> SimulationClock
    RaftMessage <|.. VoteRequest
    RaftMessage <|.. VoteResponse
    RaftMessage <|.. AppendEntries
    RaftMessage <|.. AppendEntriesResponse
    RaftMessage <|.. TimeoutNow
```

## 2.4 Node state machine

A *pre-candidate* is a follower that is running a Pre-Vote round. Its term and
vote do not change until a majority says it would vote for it.

```mermaid
stateDiagram-v2
    [*] --> FOLLOWER
    FOLLOWER --> PRE_CANDIDATE: election timeout (term unchanged)
    PRE_CANDIDATE --> FOLLOWER: pre-vote lost / AppendEntries / higher term
    PRE_CANDIDATE --> CANDIDATE: pre-vote majority (term+1)
    FOLLOWER --> CANDIDATE: TimeoutNow or forced election
    CANDIDATE --> PRE_CANDIDATE: timeout, split vote
    CANDIDATE --> LEADER: majority of votes
    CANDIDATE --> FOLLOWER: AppendEntries of same term / higher term
    LEADER --> FOLLOWER: higher term seen
    LEADER --> FOLLOWER: CheckQuorum: no majority heard for one election timeout
    FOLLOWER --> FAILED: crash
    CANDIDATE --> FAILED: crash
    LEADER --> FAILED: crash
    FAILED --> FOLLOWER: recover (term, vote, log kept)
```

## 2.5 Election and replication sequence

```mermaid
sequenceDiagram
    participant C as Candidate
    participant N as NetworkSimulator
    participant F as Follower
    participant EM as ElectionManager

    Note over C: election timer fires
    C->>N: VoteRequest(preVote, term+1, lastLog)
    N-->>F: delivered after 10–40 ms
    F->>N: VoteResponse(granted or reason), no state change
    N-->>C: delivered
    Note over C: pre-vote majority
    C->>C: term+1, vote for self
    C->>EM: electionStarted
    C->>N: VoteRequest(term, lastLog)
    F->>F: check term, stickiness, one vote per term, log up to date
    F->>N: VoteResponse
    N-->>C: delivered
    C->>EM: leaderElected (audited)
    C->>C: append no-op entry
    loop every 150 ms
        C->>N: AppendEntries(prev, entries, commit)
        F->>N: AppendEntriesResponse(success, matchIndex or conflictIndex)
        Note over C: commit index N once a majority has N and log[N] is from the current term
    end
```

## 2.6 Concurrency model

- All protocol code runs inside clock events, so it executes on **one thread at a
  time**. `RaftCluster` holds its own lock while it advances the clock and in
  every public method. User actions and the real-time driver therefore never
  change the simulation at the same time.
- The dashboard's driver is one daemon thread (`raft-clock`). Every 20 ms it
  advances virtual time by the elapsed real time × speed. If a safety check
  fails, the driver stops and the dashboard shows the violation.
- `RaftNode` getters are `synchronized`, so the JavaFX thread can read node
  state safely while the clock runs.
- Listener lists and the event log use `CopyOnWriteArrayList`; statistics use
  atomic counters.
- The JavaFX dashboard never touches its controls from the clock thread.
  `UiEventBridge` (a listener) puts events in a `ConcurrentLinkedQueue`, and a
  100 ms `Timeline` on the JavaFX thread drains the queue and redraws.
- Database writes happen **once, at the end of a run**.

## 2.7 Design decisions

| Decision | Reason |
|----------|--------|
| Virtual clock instead of threads and sleeps | Messages overlap and race as on a real network, but every run is reproducible from its seed and tests can simulate minutes in milliseconds. Before this change every message was delivered instantly, so split votes could not happen. |
| Timing: latency 10–40 ms, heartbeat 150 ms, election timeout 1000–2000 ms | Follows the thesis rule *broadcastTime ≪ electionTimeout ≪ MTBF*. The timeout range is as wide as its minimum, which ch. 9 found keeps split votes rare. The values are slower than a real LAN so the animation stays readable; only the ratios matter. |
| Pre-Vote (thesis ch. 9) | A node that cannot reach a majority never raises its term, so it cannot depose a healthy leader when it rejoins. |
| Pre-Vote **together with** CheckQuorum (thesis ch. 6) | Pre-Vote alone can livelock: a leader that only reaches one follower keeps that follower loyal, so nobody can win a pre-vote (Howard & Abraham 2020, scenario B). CheckQuorum makes such a leader step down. |
| Leader stickiness (thesis ch. 4) | A RequestVote that arrives within a minimum election timeout of hearing from the leader is refused without adopting its term. The `transfer` flag exempts leadership transfers. |
| Log up-to-date check and commit only by counting current-term entries | These are needed for safety. Without them a node missing committed entries could win, or an entry could be committed and later overwritten (Raft paper Figure 8). |
| No-op entry at the start of each term (thesis ch. 6) | Commits all earlier entries promptly and gives the new leader a known commit index. |
| Fast backtracking via `conflictIndex` (thesis ch. 3) | A follower that is far behind catches up in one round per conflicting term instead of one per entry. |
| Forced election skips Pre-Vote | `electLeader` is an operator action, like a leadership transfer. `expireTimer` shows what a normal timeout does. |
| Failed nodes still count toward the cluster size | A majority is of the configured cluster, so a minority partition can never elect a leader. |
| Term, vote and log survive a crash; commit index does not | In real Raft the first three are on stable storage, while `commitIndex` and the state machine are volatile (thesis ch. 3). |
| Safety auditor in `ElectionManager` | No real node can see the whole cluster. A simulator can, so every run checks the safety properties, the way Jepsen checks real systems offline. |
| Observer pattern (`ElectionListener`, `SimulationListener`) | The core does not depend on monitoring or storage, and tests can plug in their own listeners. |
| SQLite via JDBC | Zero installation and a single-file database that any SQLite viewer can open. |
| Save the whole run in one transaction | A run in the database is either complete or absent; it is never half written. |
| One leader per term enforced in the schema | `PRIMARY KEY (run_id, term)` on `leader_history` repeats the safety rule at the data level. |

## 2.8 Sources

- D. Ongaro, *Consensus: Bridging Theory and Practice*, PhD thesis, Stanford, 2014:
  ch. 3 (basic Raft, leadership transfer, timing), ch. 4 (disruptive servers),
  ch. 6 (no-op entry, leader stepping down, ReadIndex and leases), ch. 9 (Pre-Vote,
  election timeout experiments).
- D. Ongaro and J. Ousterhout, *In Search of an Understandable Consensus Algorithm
  (Extended Version)*, 2014, §5.4 (election restriction, Figure 8).
- H. Howard and I. Abraham, *Raft does not Guarantee Liveness in the face of
  Network Faults*, Decentralized Thoughts, 2020 (scenarios A and B in
  `ElectionScenarioTest`).
- H. Howard and R. Mortier, *Paxos vs Raft: Have we reached consensus on
  distributed consensus?*, PaPoC 2020.
- Cloudflare, *A Byzantine failure in the real world*, 2020 (the three-node
  partial partition in `ElectionScenarioTest`).
- etcd-io/raft README (CheckQuorum-style step-down, leadership transfer).

Not implemented, and documented as future work: SQLite persistence of term, vote
and log; ReadIndex and lease-based reads; membership changes and non-voting
learners; log compaction.
