import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Scenario 2 — JDBC / connection-pool benchmark (simulated).
 *
 * Demonstrates the paper's core finding: Virtual Threads move the bottleneck
 * from the servlet-thread pool to the downstream resource (database connection pool).
 *
 * A {@link FakeConnectionPool} stands in for HikariCP.  Its permit count is the
 * independent variable varied between platform and virtual runs, exactly as the
 * paper specifies:
 *   Platform Threads pool: 20 connections
 *   Virtual  Threads pool: 50 connections
 *
 * Each "query" holds a connection for QUERY_DURATION_MS, mirroring a real
 * blocking JDBC call.  The key insight the paper makes:
 *   • Both configs eventually saturate their connection pool.
 *   • Error rates end up similar (~37%) despite Virtual Threads doubling throughput.
 *   • The bottleneck has simply moved: thread availability → connection availability.
 *
 * To drive actual PostgreSQL queries, replace FakeConnectionPool.acquire/release
 * with a real DataSource and swap Thread.sleep() for jdbcTemplate.queryForObject().
 */
public class JdbcBenchmark {

    // ── configuration ─────────────────────────────────────────────────────────
    private static final int  PLATFORM_POOL_SIZE   = 20;    // matches paper
    private static final int  VIRTUAL_POOL_SIZE    = 50;    // matches paper
    private static final int  PLATFORM_THREADS     = 200;   // servlet thread pool size
    private static final long QUERY_DURATION_MS    = 50;    // simulated DB round-trip
    private static final int  WARMUP_SECONDS       = 5;
    private static final int  MEASURE_SECONDS      = 15;
    private static final long CONNECTION_TIMEOUT_MS = 100;  // fail-fast like HikariCP default

    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Minimal connection-pool simulation backed by a Semaphore.
     * Tracks active connections and pending acquisition attempts.
     */
    static class FakeConnectionPool {
        private final int maxSize;
        private final Semaphore semaphore;
        private final AtomicInteger active  = new AtomicInteger();
        private final AtomicInteger pending = new AtomicInteger();

        FakeConnectionPool(int maxSize) {
            this.maxSize   = maxSize;
            this.semaphore = new Semaphore(maxSize);
        }

        /** @return true if a connection was acquired within the timeout */
        boolean acquire() throws InterruptedException {
            pending.incrementAndGet();
            try {
                boolean got = semaphore.tryAcquire(CONNECTION_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (got) active.incrementAndGet();
                return got;
            } finally {
                pending.decrementAndGet();
            }
        }

        void release() {
            active.decrementAndGet();
            semaphore.release();
        }

        int getActive()  { return active.get(); }
        int getPending() { return pending.get(); }
        int getMaxSize() { return maxSize; }
    }

    // ─────────────────────────────────────────────────────────────────────────

    private final BenchmarkResult result;
    private final FakeConnectionPool pool;

    public JdbcBenchmark(BenchmarkResult result, FakeConnectionPool pool) {
        this.result = result;
        this.pool   = pool;
    }

    private void executeQuery() throws InterruptedException {
        long t0 = System.nanoTime();
        boolean acquired = false;
        try {
            acquired = pool.acquire();
            if (!acquired) {
                result.recordFailure();   // connection timeout → maps to paper's error rate
                return;
            }
            // Simulate blocking JDBC query
            Thread.sleep(QUERY_DURATION_MS);
            result.recordSuccess(System.nanoTime() - t0);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (acquired) result.recordFailure();
            throw ie;
        } finally {
            if (acquired) pool.release();
        }
    }

    private void runPhase(ExecutorService executor, int durationSeconds, JdbcBenchmark bench)
            throws InterruptedException {

        long deadline = System.currentTimeMillis() + durationSeconds * 1_000L;
        // Drive more concurrency than the pool can satisfy to expose contention
        Semaphore inFlight = new Semaphore(PLATFORM_THREADS * 3);
        while (System.currentTimeMillis() < deadline) {
            inFlight.acquire();
            executor.submit(() -> {
                try {
                    bench.executeQuery();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    inFlight.release();
                }
            });
        }
        inFlight.acquire(PLATFORM_THREADS * 3);
        inFlight.release(PLATFORM_THREADS * 3);
    }

    public BenchmarkResult run(ExecutorService executor, String phase) throws InterruptedException {
        System.out.printf("  [%s] warming up for %d s (pool=%d)…%n",
                          phase, WARMUP_SECONDS, pool.getMaxSize());
        BenchmarkResult warmupResult = new BenchmarkResult("warmup-jdbc-" + phase);
        JdbcBenchmark warmup = new JdbcBenchmark(warmupResult, pool);
        runPhase(executor, WARMUP_SECONDS, warmup);

        System.out.printf("  [%s] measuring for %d s…%n", phase, MEASURE_SECONDS);
        runPhase(executor, MEASURE_SECONDS, this);

        result.finish();

        // Print live pool stats
        System.out.printf("  [%s] pool stats at end: active=%d pending=%d max=%d%n",
                          phase, pool.getActive(), pool.getPending(), pool.getMaxSize());
        return result;
    }

    // ── static factory helpers ────────────────────────────────────────────────

    public static BenchmarkResult runPlatformThreads() throws InterruptedException {
        FakeConnectionPool pool = new FakeConnectionPool(PLATFORM_POOL_SIZE);
        BenchmarkResult result  = new BenchmarkResult("Platform Threads (JDBC pool=" + PLATFORM_POOL_SIZE + ")");
        JdbcBenchmark bench     = new JdbcBenchmark(result, pool);
        ExecutorService exec    = Executors.newFixedThreadPool(PLATFORM_THREADS);
        try {
            return bench.run(exec, "platform");
        } finally {
            exec.shutdown();
            exec.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    public static BenchmarkResult runVirtualThreads() throws InterruptedException {
        FakeConnectionPool pool = new FakeConnectionPool(VIRTUAL_POOL_SIZE);
        BenchmarkResult result  = new BenchmarkResult("Virtual  Threads (JDBC pool=" + VIRTUAL_POOL_SIZE + ")");
        JdbcBenchmark bench     = new JdbcBenchmark(result, pool);
        ExecutorService exec    = Executors.newVirtualThreadPerTaskExecutor();
        try {
            return bench.run(exec, "virtual");
        } finally {
            exec.shutdown();
            exec.awaitTermination(30, TimeUnit.SECONDS);
        }
    }
}
