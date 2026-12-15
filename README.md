# Virtual Threads Benchmark Suite — JDK 25

A self-contained Java benchmark suite that replicates all major performance experiments from the paper:

> **"Virtual Threads in JDK 24 and JDK 25: Performance, Scalability, and Production Migration for Enterprise Spring Boot Applications"**
> Pradeep Kumar / Bharadwaj, 2026

Covers 7 scenarios — ThreadLocal overhead, JDBC pool saturation, ScopedValue context propagation, semaphore resource control, HTTP load simulation, carrier-thread pinning, and structured concurrency fan-out. No external dependencies. Runs on JDK 21+ with `--enable-preview`.

---

## Requirements

| Item | Version |
|---|---|
| JDK | 21+ (25 recommended for ScopedValue GA + JEP 491 pinning fix) |
| OS | macOS / Linux / Windows (bash for `run.sh`) |

---

## Quick Start

```bash
# 1. Compile
javac --release 21 --enable-preview src/*.java -d out

# 2. Run all 7 scenarios
java --enable-preview -cp out Main --all

# or use the shell script (auto-detects JDK version)
chmod +x run.sh && ./run.sh
```

Results are printed to the console and exported to `benchmark-results.csv`.

---

## Run Flags

| Flag | Scenario |
|---|---|
| `--all` | Run all 7 scenarios (default) |
| `--threadlocal` | Scenario 1 — ThreadLocal benchmark |
| `--jdbc` | Scenario 2 — JDBC / connection pool |
| `--scoped` | Scenario 3 — ScopedValue vs ThreadLocal |
| `--semaphore` | Scenario 4 — Semaphore resource control |
| `--http` | Scenario 5 — HTTP load simulation |
| `--pinning` | Scenario 6 — Carrier-thread pinning |
| `--structured` | Scenario 7 — Structured concurrency fan-out |

```bash
java --enable-preview -cp out Main --jdbc
```

To trace pinning events on JDK 21–23 (Scenario 6):
```bash
java --enable-preview -Djdk.tracePinnedThreads=full -cp out Main --pinning
```

---

## Scenarios

### Scenario 1 — ThreadLocal Benchmark *(Paper: Table 8.1 / 8.2)*

Platform thread pool (50 threads) vs virtual-thread-per-task executor under 500 concurrent requests. Each request uses a `ThreadLocal<SimpleDateFormat>` and simulates 10 ms of I/O.

**Key finding:** Virtual Threads create a new `ThreadLocal` initializer on every request because each VT is a fresh thread — causing orders-of-magnitude more initializations than a reused platform thread pool.

| Strategy | Throughput | p99 Latency | ThreadLocal Inits |
|---|---|---|---|
| Platform Threads (pool=50) | 3,188 req/s | 15 ms | 50 |
| Virtual Threads | 31,375 req/s | 15 ms | 628,423 |
| **Delta** | **+884%** | **—** | **+12,568x** |

> Paper reference: +107% throughput, +2,216x ThreadLocal inits

---

### Scenario 2 — JDBC / Connection-Pool Benchmark *(Paper: Table 8.4)*

Simulates HikariCP-style connection pooling with a `Semaphore`-backed `FakeConnectionPool`. Platform run uses pool=20, virtual run uses pool=50. Each query holds the connection for 50 ms.

**Key finding:** Virtual Threads move the bottleneck from the servlet-thread pool to the connection pool. Throughput improves significantly but error rates (pool exhaustion timeouts) remain similar — the bottleneck moves, it doesn't disappear.

| Strategy | Throughput | Error Rate |
|---|---|---|
| Platform Threads (pool=20) | 279 req/s | 82.2% |
| Virtual Threads (pool=50) | 712 req/s | 83.8% |
| **Delta** | **+155%** | **~same** |

> Paper reference: +147% throughput

---

### Scenario 3 — ScopedValue vs ThreadLocal *(Paper: Section 9.6, JEP 506)*

Both strategies run on Virtual Threads. Each request propagates a `RequestContext` (userId, traceId, tenantId) using either `ScopedValue.where(...).call(...)` or `ThreadLocal.set() / remove()`.

**Key finding:** `ScopedValue` (JEP 506, finalized JDK 25) is immutable and automatically scoped to the callsite — no `remove()` required, no memory leak risk, and faster due to simpler lifecycle.

| Strategy | Throughput | Avg Latency |
|---|---|---|
| VT + ScopedValue (JEP 506) | 8,090 req/s | 6.1 ms |
| VT + ThreadLocal (baseline) | 6,233 req/s | 6.1 ms |
| **Delta** | **+30%** | **—** |

---

### Scenario 4 — Semaphore Resource Control *(Paper: Section 10.4)*

500 virtual threads burst against a simulated DB resource. Bounded strategy uses `Semaphore.tryAcquire(100ms)` with capacity 50 — excess requests are rejected immediately. Unbounded strategy has no guard.

**Key finding:** Without explicit resource limits, Virtual Threads will saturate every downstream resource simultaneously. A semaphore provides predictable, fast-fail degradation under overload.

```java
// Paper's recommended pattern
private static final Semaphore DB_PERMITS = new Semaphore(50);

if (!DB_PERMITS.tryAcquire(100, TimeUnit.MILLISECONDS)) {
    throw new RejectedExecutionException("Database capacity exceeded");
}
```

| Strategy | Throughput | Error Rate | Avg Latency |
|---|---|---|---|
| VT + Semaphore (bounded=50) | 1,809 req/s | 50% fast-reject | 66 ms |
| VT + No semaphore (unbounded) | 17,985 req/s | 0% | 24 ms |

---

### Scenario 5 — HTTP Load Simulation *(Paper: Fig. 8-1)*

Simulates a full Tomcat request pipeline under 2,000 concurrent clients. Each request executes: auth check (5 ms) + cache lookup (3 ms) + DB query (30 ms) = 38 ms I/O.

Platform model: `Executors.newFixedThreadPool(200)` — mirrors Tomcat's `maxThreads` default.
Virtual Thread model: `Executors.newVirtualThreadPerTaskExecutor()` — mirrors Spring Boot 3.2+ VT configuration.

| Strategy | Throughput | Avg Latency |
|---|---|---|
| Platform Threads (pool=200) | 3,389 req/s | 43.6 ms |
| Virtual Threads (unlimited) | 35,455 req/s | 42.2 ms |
| **Delta** | **+946%** | **-3%** |

> Paper reference: +107% throughput, -64% p99 latency (measured against real Tomcat/Spring Boot)

---

### Scenario 6 — Carrier-Thread Pinning *(Paper: Section 7.3, JEP 491)*

Demonstrates the pinning problem introduced when a Virtual Thread executes a `synchronized` block containing blocking I/O. On JDK 21–23, the carrier OS thread is held for the full I/O duration, negating the VT benefit. `ReentrantLock` is the VT-safe alternative. JEP 491 (JDK 24+) eliminates most pinning.

| Strategy | Avg Latency | Note |
|---|---|---|
| VT + `synchronized` | 263 ms | Carrier pinned on JDK 21 |
| VT + `ReentrantLock` | 1,167 ms | Carrier free — but serialized by lock |
| VT + no lock (baseline) | 25 ms | Reference |
| **Pinning overhead** | **+948%** vs baseline | |

> On JDK 24+ all three strategies perform similarly (JEP 491 active).

**Migration tip:** Replace `synchronized` on hot paths with `ReentrantLock` before adopting Virtual Threads:

```java
// Before — pins carrier on JDK < 24
synchronized (lock) {
    result = jdbcTemplate.queryForObject(...);
}

// After — VT-safe
lock.lock();
try {
    result = jdbcTemplate.queryForObject(...);
} finally {
    lock.unlock();
}
```

---

### Scenario 7 — Structured Concurrency Fan-out *(Paper: Section 9.5, JEP 505)*

Each request fans out to 4 parallel subtasks (auth=5ms, DB=30ms, cache=10ms, ext-API=20ms) and merges results. Three strategies: sequential, `CompletableFuture.allOf()`, and `ExecutorService.invokeAll()` on virtual threads (equivalent to `StructuredTaskScope.ShutdownOnFailure` on JDK 25).

| Strategy | Avg Latency | vs Sequential |
|---|---|---|
| Sequential | 71.7 ms | — |
| CompletableFuture | 35.3 ms | -51% |
| VT invokeAll | 30.5 ms | **-57%** |

> Sequential expected ~65 ms (sum of all subtasks), parallel expected ~30 ms (longest subtask). VT invokeAll matches theoretical optimum.

**On JDK 25**, upgrade `invokeAll` to `StructuredTaskScope.ShutdownOnFailure` for automatic cancellation and structured error propagation:

```java
try (var scope = new StructuredTaskScope.ShutdownOnFailure()) {
    var auth  = scope.fork(() -> authService.check(userId));
    var db    = scope.fork(() -> db.query(id));
    var cache = scope.fork(() -> cache.get(key));
    scope.join().throwIfFailed();
    return merge(auth.get(), db.get(), cache.get());
}
```

---

## Project Structure

```
benchMarking-virtualThreads-jdk25/
├── src/
│   ├── Main.java                        # Entry point
│   ├── BenchmarkRunner.java             # Orchestrator — wires all scenarios
│   ├── BenchmarkResult.java             # Metrics accumulator (throughput, p99, histogram)
│   ├── BenchmarkReport.java             # Formatted table + CSV export
│   ├── ThreadLocalBenchmark.java        # Scenario 1
│   ├── JdbcBenchmark.java               # Scenario 2
│   ├── ScopedValuesBenchmark.java       # Scenario 3
│   ├── SemaphoreResourceControl.java    # Scenario 4
│   ├── HttpLoadSimulator.java           # Scenario 5
│   ├── PinningDetector.java             # Scenario 6
│   └── StructuredConcurrencyBenchmark.java  # Scenario 7
├── run.sh                               # Build + run script (auto-detects JDK 21/25)
└── benchmark-results.csv               # Generated on each run (gitignored)
```

---

## JDK Version Notes

| JDK | Status |
|---|---|
| 21 | Supported. ScopedValue via `--enable-preview`. Pinning present (JEP 491 not yet active). |
| 24 | JEP 491 active — `synchronized` pinning eliminated for most cases. |
| 25 | Recommended. ScopedValue GA (JEP 506). StructuredTaskScope GA (JEP 505). |

---

## Reference

- JEP 491 — Synchronize Virtual Threads without Pinning (JDK 24)
- JEP 505 — Structured Concurrency (JDK 25)
- JEP 506 — Scoped Values (JDK 25)
- Paper: *Virtual Threads in JDK 24 and JDK 25* — Pradeep Kumar / Bharadwaj, 2026
