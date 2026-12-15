import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Scenario 6 — Virtual Thread Pinning Benchmark  (Paper: Section 7.3, JEP 491)
 *
 * When a Virtual Thread executes a synchronized block it "pins" to its carrier
 * OS thread for the duration of the block.  This negates the core benefit of VTs:
 * the carrier cannot be reclaimed to run other virtual threads during blocking I/O
 * inside the synchronized section.
 *
 * JEP 491 (JDK 24+) removes this restriction for most cases. On JDK 21 this
 * benchmark demonstrates the pinning overhead clearly.
 *
 * Three strategies compared:
 *   1. SYNCHRONIZED — legacy approach, pins carrier thread on every I/O inside lock
 *   2. REENTRANTLOCK — VT-safe alternative; unmounts carrier during lock wait
 *   3. NO_LOCK — baseline: no synchronization (best-case throughput reference)
 *
 * To observe pinning on JDK 21 run with:
 *   java -Djdk.tracePinnedThreads=full --enable-preview -cp out Main --pinning
 *
 * On JDK 24+ pinning is largely eliminated and all three strategies should perform
 * similarly (the paper's JEP 491 finding).
 */
public class PinningDetector {

    private static final int  VIRTUAL_REQUESTS    = 100;
    private static final int  WARMUP_ITERATIONS   = 20;
    private static final long SIMULATED_IO_MS     = 20;   // I/O inside the critical section

    // Shared "resource" that simulates something requiring mutual exclusion
    private volatile long sharedCounter = 0;

    // ── lock variants ─────────────────────────────────────────────────────────

    private final Object          syncLock     = new Object();
    private final ReentrantLock   reentrantLock = new ReentrantLock();

    // ─────────────────────────────────────────────────────────────────────────

    /**
     * SYNCHRONIZED path — on JDK 21 this pins the carrier thread for the full
     * SIMULATED_IO_MS duration, starving other virtual threads of carrier capacity.
     */
    private void doWorkSynchronized(BenchmarkResult result) {
        long t0 = System.nanoTime();
        try {
            synchronized (syncLock) {
                Thread.sleep(SIMULATED_IO_MS);   // ← pins carrier on JDK < 24
                sharedCounter++;
            }
            result.recordSuccess(System.nanoTime() - t0);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            result.recordFailure();
        }
    }

    /**
     * REENTRANTLOCK path — VT-safe. During lock.lock() and during the sleep,
     * the carrier is released and can run other virtual threads.
     */
    private void doWorkReentrantLock(BenchmarkResult result) {
        long t0 = System.nanoTime();
        try {
            reentrantLock.lock();
            try {
                Thread.sleep(SIMULATED_IO_MS);   // ← does NOT pin carrier
                sharedCounter++;
            } finally {
                reentrantLock.unlock();
            }
            result.recordSuccess(System.nanoTime() - t0);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            result.recordFailure();
        }
    }

    /**
     * NO_LOCK path — reference baseline, no contention overhead.
     */
    private void doWorkNoLock(BenchmarkResult result) {
        long t0 = System.nanoTime();
        try {
            Thread.sleep(SIMULATED_IO_MS);
            sharedCounter++;   // intentionally racy — just for throughput baseline
            result.recordSuccess(System.nanoTime() - t0);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            result.recordFailure();
        }
    }

    // ── runner ────────────────────────────────────────────────────────────────

    public static BenchmarkResult[] runComparison() throws InterruptedException {
        BenchmarkResult syncResult   = new BenchmarkResult("VT + synchronized (pins carrier)");
        BenchmarkResult rlResult     = new BenchmarkResult("VT + ReentrantLock (VT-safe)  ");
        BenchmarkResult noLockResult = new BenchmarkResult("VT + no lock (baseline)       ");
        PinningDetector detector     = new PinningDetector();

        System.out.printf("  Sending %d VT requests per strategy (I/O=%d ms inside lock)…%n",
                          VIRTUAL_REQUESTS, SIMULATED_IO_MS);
        System.out.printf("  TIP: add -Djdk.tracePinnedThreads=full to see pinning events%n%n");

        int jdkVersion = Runtime.version().feature();
        if (jdkVersion < 24) {
            System.out.printf("  NOTE: JDK %d detected — synchronized will pin carrier threads.%n", jdkVersion);
            System.out.printf("        JDK 24+ (JEP 491) eliminates most pinning.%n%n");
        } else {
            System.out.printf("  NOTE: JDK %d detected — JEP 491 active, pinning largely eliminated.%n%n", jdkVersion);
        }

        // Warm up all three paths
        runStrategy(detector, "sync-warmup",    new BenchmarkResult("w"), WARMUP_ITERATIONS,
                    r -> detector.doWorkSynchronized(r));
        runStrategy(detector, "rl-warmup",      new BenchmarkResult("w"), WARMUP_ITERATIONS,
                    r -> detector.doWorkReentrantLock(r));
        runStrategy(detector, "nolock-warmup",  new BenchmarkResult("w"), WARMUP_ITERATIONS,
                    r -> detector.doWorkNoLock(r));

        // Measure
        runStrategy(detector, "synchronized",  syncResult,   VIRTUAL_REQUESTS, r -> detector.doWorkSynchronized(r));
        runStrategy(detector, "reentrantlock", rlResult,     VIRTUAL_REQUESTS, r -> detector.doWorkReentrantLock(r));
        runStrategy(detector, "no-lock",       noLockResult, VIRTUAL_REQUESTS, r -> detector.doWorkNoLock(r));

        syncResult.finish();
        rlResult.finish();
        noLockResult.finish();

        return new BenchmarkResult[]{syncResult, rlResult, noLockResult};
    }

    @FunctionalInterface
    interface RequestHandler {
        void handle(BenchmarkResult result);
    }

    private static void runStrategy(PinningDetector detector, String label,
                                    BenchmarkResult result, int requests,
                                    RequestHandler handler) throws InterruptedException {
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch latch = new CountDownLatch(requests);
            for (int i = 0; i < requests; i++) {
                exec.submit(() -> {
                    try {
                        handler.handle(result);
                    } finally {
                        latch.countDown();
                    }
                });
            }
            latch.await();
        }
    }
}
