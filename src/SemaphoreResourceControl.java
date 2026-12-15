import java.util.concurrent.*;

/**
 * Semaphore-based resource-bounded concurrency control.
 *
 * Direct implementation of the pattern recommended in the paper (Section 10.4):
 *
 *   private static final Semaphore DB_PERMITS = new Semaphore(50);
 *   if (!DB_PERMITS.tryAcquire(100, TimeUnit.MILLISECONDS)) {
 *       throw new RejectedExecutionException("Database capacity exceeded");
 *   }
 *
 * Virtual Threads separate task execution from resource management.
 * Without explicit concurrency limits, Virtual Threads will saturate every
 * downstream resource simultaneously.  This class demonstrates the difference:
 *
 *   • UNBOUNDED — no semaphore; all Virtual Threads rush the "DB" at once
 *   • BOUNDED    — semaphore limits concurrent DB ops; excess requests rejected fast
 *
 * Run as a standalone benchmark to see error rate and latency comparison.
 */
public class SemaphoreResourceControl {

    private static final int  VIRTUAL_REQUESTS    = 500;    // simulated burst
    private static final int  RESOURCE_CAPACITY   = 50;     // paper's recommendation
    private static final long OPERATION_DURATION_MS = 20;   // simulated DB query time
    private static final long ACQUISITION_TIMEOUT_MS = 100; // fail-fast threshold

    // ── semaphore gate ────────────────────────────────────────────────────────

    private static final Semaphore DB_PERMITS = new Semaphore(RESOURCE_CAPACITY);

    // ── bounded DB operation (from the paper's code listing) ─────────────────

    public static String executeQueryBounded(String id) throws InterruptedException {
        if (!DB_PERMITS.tryAcquire(ACQUISITION_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw new RejectedExecutionException("Database capacity exceeded for id=" + id);
        }
        try {
            Thread.sleep(OPERATION_DURATION_MS);    // simulate blocking JDBC
            return "result-" + id;
        } finally {
            DB_PERMITS.release();
        }
    }

    // ── unbounded DB operation (naive / no guard) ─────────────────────────────

    public static String executeQueryUnbounded(String id) throws InterruptedException {
        Thread.sleep(OPERATION_DURATION_MS);        // simulate blocking JDBC
        return "result-" + id;
    }

    // ── benchmark runner ──────────────────────────────────────────────────────

    public static BenchmarkResult[] runComparison() throws InterruptedException {
        BenchmarkResult bounded   = new BenchmarkResult("VT + Semaphore (bounded=" + RESOURCE_CAPACITY + ")");
        BenchmarkResult unbounded = new BenchmarkResult("VT + No semaphore (unbounded)");

        System.out.printf("  Sending %d concurrent Virtual Thread requests…%n", VIRTUAL_REQUESTS);

        // ── unbounded run ─────────────────────────────────────────────────────
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch latch = new CountDownLatch(VIRTUAL_REQUESTS);
            for (int i = 0; i < VIRTUAL_REQUESTS; i++) {
                final String id = String.valueOf(i);
                exec.submit(() -> {
                    long t0 = System.nanoTime();
                    try {
                        executeQueryUnbounded(id);
                        unbounded.recordSuccess(System.nanoTime() - t0);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        unbounded.recordFailure();
                    } finally {
                        latch.countDown();
                    }
                });
            }
            latch.await();
        }
        unbounded.finish();

        // Reset semaphore between runs
        // (new Semaphore created each run; DB_PERMITS is a static demo)

        // ── bounded run ───────────────────────────────────────────────────────
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch latch = new CountDownLatch(VIRTUAL_REQUESTS);
            for (int i = 0; i < VIRTUAL_REQUESTS; i++) {
                final String id = String.valueOf(i);
                exec.submit(() -> {
                    long t0 = System.nanoTime();
                    try {
                        executeQueryBounded(id);
                        bounded.recordSuccess(System.nanoTime() - t0);
                    } catch (RejectedExecutionException e) {
                        bounded.recordFailure();     // fast rejection = controlled degradation
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        bounded.recordFailure();
                    } finally {
                        latch.countDown();
                    }
                });
            }
            latch.await();
        }
        bounded.finish();

        return new BenchmarkResult[]{bounded, unbounded};
    }
}
