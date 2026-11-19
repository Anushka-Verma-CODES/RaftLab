# 6. Dashboard Guide

The JavaFX dashboard shows the Raft cluster working in real time. You can click
to crash nodes, cut links or submit commands, and watch the cluster elect a new
leader and replicate its log. The simulation runs on a virtual clock: press
**Run clock** to let time pass, and slow it down with the speed choice.

```bash
mvn compile javafx:run
```

![Dashboard during a partition](images/dashboard-partition.png)

## 6.1 Screen layout

| Area | What it shows |
|------|---------------|
| **Header** | Current run number, the leader (and any *stale* leader still cut off in an older term), the highest term, and the database file |
| **Cluster view** (centre) | Nodes in a ring, coloured by state, with term, vote, log length and commit index under each. Click a node to select it |
| **Controls** (right) | Node actions, link actions, client command, clock run/pause and speed, new run |
| **Event log** tab | Every event in a table, filterable by type. Heartbeats are hidden unless "Show heartbeats" is ticked |
| **Statistics** tab | Live counters, a *term over time* line chart, and a bar chart of elections and faults |
| **Run history** tab | Runs stored in SQLite. Select one to see its leader per term and statistics; delete runs you no longer need |

### Reading the cluster view

| Visual | Meaning |
|--------|---------|
| Grey / amber / green / red node | Follower / candidate / leader / failed |
| ★ LEADER | The node believes it is the leader of its term (★ HANDING OVER during a leadership transfer) |
| PRE-VOTE | The node's timer fired and it is asking whether others would vote for it. Its term has not changed |
| `log n / commit c` | Entries in the node's log / entries known to be committed |
| Grey arc around a node | Election timer: it fills up while the node hears nothing from a leader, and turns orange near the end |
| Pale amber dot | Pre-vote request |
| Amber dot | Vote request from a candidate |
| Blue / purple dot | Vote granted / rejected |
| Small green dot | AppendEntries from the leader (heartbeat or new entries) |
| Red dot that stops halfway | Message dropped (crashed node or cut link) |
| Dashed red line | Cut network link |
| Expanding ring | Amber: election started · orange: timeout · green: leader elected · blue: entry committed · red: leader stepped down |

## 6.2 Controls

| Control | Action | Validation |
|---------|--------|------------|
| Force election | The selected node campaigns now, skipping Pre-Vote, like an operator command | Warns if the node has failed or is already leader |
| Expire timer | Fires the selected node's election timer now. Pre-Vote and stickiness apply, so a healthy leader's followers refuse | Warns if the node is a leader or failed |
| Make leader | The current leader hands leadership to the selected node (TimeoutNow) | Warns if there is no leader, or the node is the leader or failed |
| Crash / Recover | Stop or restart the selected node | Warns if it is already failed or still running |
| Isolate / Reconnect | Cut or restore all links of the selected node | |
| Cut link / Restore link | Cut or restore the link between the two chosen nodes | Warns if both are the same node or the link is already cut |
| Submit to leader | Appends the typed command to the leader's log; it commits once a majority stores it | Warns on an empty command; reports when there is no leader |
| Run / Pause clock | Advance or freeze virtual time | |
| Clock speed | 0.1× to 2× real time | |
| Save run & start new | Save the current run to the database and build a new cluster of the chosen size (3 to 9) | |

Closing the window saves the current run automatically. A run in which nothing
happened is not stored.

## 6.3 Suggested demo (about 2 minutes)

1. Set the speed to **0.25×** and press **Run clock**. The first timer to fill
   starts a pre-vote (pale amber), then a real vote (amber); blue votes come back
   and that node turns green. Green AppendEntries dots flow every 150 ms.
2. Type a command and **Submit to leader**. A blue pulse marks the commit, and
   every node's `log / commit` numbers go up.
3. Select a follower and **Expire timer**. It shows PRE-VOTE, the others refuse
   (the event log says *leader still alive*), and the term does not change.
4. **Isolate** the leader. After about one second it steps down by itself (red
   pulse, CheckQuorum), and the majority elects a new leader.
5. **Reconnect** it. It rejoins as a follower and catches up its log.
6. Select a follower and **Make leader**. Leadership moves to it in one step.
7. Cut the links so that **two nodes are separated from three**. The minority can
   never elect a leader, because it can't reach 3 of 5 votes.
8. Open **Statistics** to see the term chart step up at each election.
9. **Save run & start new**, then open **Run history** to see the run read back
   from SQLite.

## 6.4 How it is built

| Class | Responsibility |
|-------|----------------|
| `DashboardApp` | `Application` lifecycle. `init()` opens the database, `start()` builds the `Stage` and `Scene` (`BorderPane`, `SplitPane`, `TabPane`) and starts a 100 ms `Timeline`, and `stop()` saves the run and closes the database |
| `ClusterView` | A `Pane` with layers for links, messages, nodes and effects; uses `TranslateTransition`, `FadeTransition` and `ScaleTransition` for the animations |
| `UiEventBridge` | Implements `SimulationListener` and `ElectionListener`; queues events in a `ConcurrentLinkedQueue` because the clock thread may not touch JavaFX nodes |
| `EventLogPane` | `TableView` over a `FilteredList`, plus `ComboBox` and `CheckBox` filters and coloured rows |
| `StatisticsPane` | `GridPane` of counters, a `LineChart` and a `BarChart` |
| `RunHistoryPane` | `TableView` of runs, with a `ListView` and `TextArea` for details and delete with a confirmation `Alert`; all data comes from `SimulationRepository` |
| `Dialogs` | Warning and error `Alert`s for input validation and database errors |
| `dashboard.css` | Colours and fonts |

The dashboard drives the simulation only through `RaftCluster`: `start()` /
`stop()` / `setSpeed()` for the clock, the fault and command methods, and the
listener hooks. If a safety check fails while the clock runs, the clock stops and
the dashboard shows the violation.
