import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import java.util.ArrayList;

/**
 * Scenario 7 — Structured Concurrency Benchmark  (Paper: Section 9.5, JEP 505)
 *
 * Demonstrates the fan-out / fan-in pattern that becomes ergonomic with
 * Virtual Threads + Structured Concurrency (JEP 505, finalized JDK 25).
 *
 * Pattern: each incoming request fans out to N parallel sub-calls (auth, DB,
 * cache, external API).  Results are merged and returned as a single response.
 *
 * Three strategies compared:
 *   1. SEQUENTIAL        — subtasks run one after another (worst case baseline)
 *   2. MANUAL_PARALLEL   — CompletableFuture fan-out (pre-JDK 25 workaround)
 *   3. VIRTUAL_PARALLEL  — Virtual Thread per subtask via ExecutorService (JDK 21+)
 *
 * On JDK 25 Strategy 3 would use StructuredTaskScope.ShutdownOnFailure for
 * automatic cancellation + error propagation, but on JDK 21 we use
 * ExecutorService.invokeAll() which delivers the same fan-out semantics.
 *
 * Key paper insight: virtual threads make fine-grained fan-out cheap — the
 * cost of spawning a virtual thread is ~1 µs vs ~1 ms for an OS thread.
 */
public class StructuredConcurrencyBenchmark {

    // ── config ────────────────────────────────────────────────────────────────
    private static final int  CONCURRENT_REQUESTS = 100;
    private static final int  FAN_OUT_WIDTH       = 4;    // sub-calls per request
    private static final int  WARMUP_SECONDS      = 3;
    private static final int  MEASURE_SECONDS     = 10;

    // Latencies for the 4 fan-out sub-calls (ms)
    private static final long[] SUB_CALL_LATENCIES = {5, 30, 10, 20};  // auth, db, cache, ext-api

    // ─────────────────────────────────────────────────────────────────────────

    private final BenchmarkResult result;

    public StructuredConcurrencyBenchmark(BenchmarkResult result) {
        this.result = result;
    }

    // ── subtask simulation ────────────────────────────────────────────────────

    private String executeSubtask(int subtaskIndex) throws InterruptedException {
        Thread.sleep(SUB_CALL_LATENCIES[subtaskIndex % SUB_CALL_LATENCIES.length]);
        return "subtask-" + subtaskIndex + "-done";
    }

    // ── Strategy 1: Sequential (naive baseline) ───────────────────────────────

    private void handleSequential() {
        long t0 = System.nanoTime();
        try {
            List<String> results = new ArrayList<>();
            for (int i = 0; i < FAN_OUT_WIDTH; i++) {
                results.add(executeSubtask(i));
            }
            if (results.size() != FAN_OUT_WIDTH) throw new IllegalStateException("missing subtask result");
            result.recordSuccess(System.nanoTime() - t0);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            result.recordFailure();
        } catch (Exception e) {
            result.recordFailure();
        }
    }

    // ── Strategy 2: Manual parallel (CompletableFuture) ──────────────────────

    private void handleCompletableFuture(ExecutorService exec) {
        long t0 = System.nanoTime();
        try {
            @SuppressWarnings("unchecked")
            CompletableFuture<String>[] futures = new CompletableFuture[FAN_OUT_WIDTH];
            for (int i = 0; i < FAN_OUT_WIDTH; i++) {
                final int idx = i;
                futures[i] = CompletableFuture.supplyAsync(() -> {
                    try {
                        return executeSubtask(idx);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new CompletionException(ie);
                    }
                }, exec);
            }
            // Wait for all subtasks (fan-in)
            CompletableFuture.allOf(futures).join();
            result.recordSuccess(System.nanoTime() - t0);
        } catch (Exception e) {
            result.recordFailure();
        }
    }

    // ── Strategy 3: Virtual Thread fan-out (invokeAll pattern) ───────────────
    // On JDK 25 this would use StructuredTaskScope.ShutdownOnFailure — identical
    // semantics, with automatic cancellation on first failure and proper scoping.

    private void handleVirtualFanOut(ExecutorService vtExec) {
        long t0 = System.nanoTime();
        try {
            List<Callable<String>> subtasks = new ArrayList<>();
            for (int i = 0; i < FAN_OUT_WIDTH; i++) {
                final int idx = i;
                subtasks.add(() -> executeSubtask(idx));
            }
            // invokeAll waits for all subtasks — mirrors ShutdownOnFailure semantics
            List<Future<String>> futures = vtExec.invokeAll(subtasks,
                                                            5, TimeUnit.SECONDS);
            for (Future<String> f : futures) {
                f.get();   // propagate exceptions
            }
            result.recordSuccess(System.nanoTime() - t0);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            result.recordFailure();
        } catch (Exception e) {
            result.recordFailure();
        }
    }

    // ── runner ────────────────────────────────────────────────────────────────

    public static BenchmarkResult[] runComparison() throws InterruptedException {
        BenchmarkResult seqResult = new BenchmarkResult("Sequential fan-out        ");
        BenchmarkResult cfResult  = new BenchmarkResult("CompletableFuture fan-out ");
        BenchmarkResult vtResult  = new BenchmarkResult("VT invokeAll fan-out      ");

        int jdkVersion = Runtime.version().feature();
        System.out.printf("  Fan-out width: %d subtasks/request, concurrent requests: %d%n",
                          FAN_OUT_WIDTH, CONCURRENT_REQUESTS);
        System.out.printf("  Subtask latencies: auth=%dms, db=%dms, cache=%dms, ext-api=%dms%n",
                          SUB_CALL_LATENCIES[0], SUB_CALL_LATENCIES[1],
                          SUB_CALL_LATENCIES[2], SUB_CALL_LATENCIES[3]);
        System.out.printf("  Sequential expected latency: ~%d ms, parallel expected: ~%d ms%n",
                          sumOf(SUB_CALL_LATENCIES), maxOf(SUB_CALL_LATENCIES));
        if (jdkVersion >= 25) {
            System.out.printf("  JDK %d: StructuredTaskScope available (JEP 505) — upgrade this%n", jdkVersion);
            System.out.printf("          benchmark to use ShutdownOnFailure for full JDK 25 demo.%n%n");
        } else {
            System.out.printf("  JDK %d: using invokeAll() as StructuredTaskScope substitute.%n%n", jdkVersion);
        }

        // Shared VT executor for CF and invokeAll strategies
        ExecutorService vtExec = Executors.newVirtualThreadPerTaskExecutor();
        // Platform executor for CompletableFuture baseline
        ExecutorService cfExec = Executors.newCachedThreadPool();

        try {
            // ── warm-up ───────────────────────────────────────────────────────
            System.out.printf("  Warming up for %d s…%n", WARMUP_SECONDS);
            BenchmarkResult w1 = new BenchmarkResult("w1"), w2 = new BenchmarkResult("w2"),
                            w3 = new BenchmarkResult("w3");
            runPhase(WARMUP_SECONDS, w1, w2, w3, vtExec, cfExec);

            // ── measurement ───────────────────────────────────────────────────
            System.out.printf("  Measuring for %d s…%n", MEASURE_SECONDS);
            runPhase(MEASURE_SECONDS, seqResult, cfResult, vtResult, vtExec, cfExec);

        } finally {
            vtExec.shutdown();
            cfExec.shutdown();
            vtExec.awaitTermination(30, TimeUnit.SECONDS);
            cfExec.awaitTermination(30, TimeUnit.SECONDS);
        }

        seqResult.finish();
        cfResult.finish();
        vtResult.finish();

        return new BenchmarkResult[]{seqResult, cfResult, vtResult};
    }

    private static void runPhase(int durationSeconds,
                                 BenchmarkResult seqResult,
                                 BenchmarkResult cfResult,
                                 BenchmarkResult vtResult,
                                 ExecutorService vtExec,
                                 ExecutorService cfExec) throws InterruptedException {
        long deadline = System.currentTimeMillis() + durationSeconds * 1_000L;
        Semaphore inFlight = new Semaphore(CONCURRENT_REQUESTS);

        while (System.currentTimeMillis() < deadline) {
            inFlight.acquire();
            vtExec.submit(() -> {
                try {
                    StructuredConcurrencyBenchmark seqBench = new StructuredConcurrencyBenchmark(seqResult);
                    seqBench.handleSequential();

                    StructuredConcurrencyBenchmark cfBench = new StructuredConcurrencyBenchmark(cfResult);
                    cfBench.handleCompletableFuture(cfExec);

                    StructuredConcurrencyBenchmark vtBench = new StructuredConcurrencyBenchmark(vtResult);
                    vtBench.handleVirtualFanOut(vtExec);
                } finally {
                    inFlight.release();
                }
            });
        }
        inFlight.acquire(CONCURRENT_REQUESTS);
        inFlight.release(CONCURRENT_REQUESTS);
    }

    private static long sumOf(long[] arr) {
        long s = 0;
        for (long v : arr) s += v;
        return s;
    }

    private static long maxOf(long[] arr) {
        long m = 0;
        for (long v : arr) if (v > m) m = v;
        return m;
    }
}
