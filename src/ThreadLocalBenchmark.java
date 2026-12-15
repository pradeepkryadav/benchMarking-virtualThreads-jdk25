import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Scenario 1 — ThreadLocal benchmark.
 *
 * Replicates the benchmark described in the paper (Pradeep Kumar):
 *   • Platform Threads:  200   ThreadLocal initializations  → low allocation pressure
 *   • Virtual Threads:   443k+ ThreadLocal initializations  → high allocation pressure
 *
 * Each simulated "request" calls a service that uses ThreadLocal<SimpleDateFormat>
 * to format a date.  The initialization counter is incremented every time
 * ThreadLocal.withInitial() fires, exposing the difference in thread-reuse behaviour.
 *
 * Run conditions (matching the paper's methodology):
 *   • Warm-up : 5 s  (no metrics recorded)
 *   • Measure : 15 s (configurable)
 *   • Simulated downstream latency : 10 ms per request (I/O-bound pattern)
 */
public class ThreadLocalBenchmark {

    // ── configuration ────────────────────────────────────────────────────────
    // PLATFORM_THREAD_POOL is intentionally smaller than OFFERED_CONCURRENCY to
    // reproduce the paper's key finding: platform threads queue up while virtual
    // threads scale freely.  Paper used Tomcat with ~200 worker threads vs
    // unlimited virtual threads under the same offered load.
    private static final int    PLATFORM_THREAD_POOL = 50;    // Tomcat-like fixed cap
    private static final int    CONCURRENT_REQUESTS  = 500;   // offered load > pool size
    private static final int    WARMUP_SECONDS       = 5;
    private static final int    MEASURE_SECONDS      = 15;
    private static final long   SIMULATED_IO_MS      = 10;   // simulates DB / HTTP call

    // ── ThreadLocal that tracks its own initialization count ─────────────────
    private final BenchmarkResult result;

    private final ThreadLocal<SimpleDateFormat> dateFormatter;

    public ThreadLocalBenchmark(BenchmarkResult result) {
        this.result = result;
        this.dateFormatter = ThreadLocal.withInitial(() -> {
            result.incrementThreadLocalInit();     // counted every time a new VT needs it
            return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS");
        });
    }

    // ── simulated request ────────────────────────────────────────────────────

    private void handleRequest() throws InterruptedException {
        long t0 = System.nanoTime();
        try {
            // Use the ThreadLocal formatter — triggers initialValue() on new threads
            String formatted = dateFormatter.get().format(new Date());
            if (formatted == null) throw new IllegalStateException("formatter returned null");

            // Simulate blocking I/O (DB query / HTTP call)
            Thread.sleep(SIMULATED_IO_MS);

            result.recordSuccess(System.nanoTime() - t0);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            result.recordFailure();
            throw ie;
        } catch (Exception e) {
            result.recordFailure();
        }
    }

    // ── runner (platform or virtual depending on executorFactory) ────────────

    public BenchmarkResult run(ExecutorService executor, String phase) throws InterruptedException {
        System.out.printf("  [%s] warming up for %d s…%n", phase, WARMUP_SECONDS);
        AtomicBoolean warmupDone    = new AtomicBoolean(false);
        AtomicBoolean measurementOn = new AtomicBoolean(false);

        // Saturate the executor during warm-up (results discarded)
        BenchmarkResult warmupResult = new BenchmarkResult("warmup-" + phase);
        ThreadLocalBenchmark warmupInstance = new ThreadLocalBenchmark(warmupResult);
        runPhase(executor, WARMUP_SECONDS, warmupInstance);

        // ── measurement phase ─────────────────────────────────────────────────
        System.out.printf("  [%s] measuring for %d s…%n", phase, MEASURE_SECONDS);
        runPhase(executor, MEASURE_SECONDS, this);

        result.finish();
        return result;
    }

    private void runPhase(ExecutorService executor, int durationSeconds, ThreadLocalBenchmark bench)
            throws InterruptedException {

        long deadline = System.currentTimeMillis() + durationSeconds * 1_000L;
        // Keep CONCURRENT_REQUESTS in-flight at all times
        Semaphore inFlight = new Semaphore(CONCURRENT_REQUESTS);
        while (System.currentTimeMillis() < deadline) {
            inFlight.acquire();
            executor.submit(() -> {
                try {
                    bench.handleRequest();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    inFlight.release();
                }
            });
        }
        // drain remaining permits so queued tasks finish
        inFlight.acquire(CONCURRENT_REQUESTS);
        inFlight.release(CONCURRENT_REQUESTS);
    }

    // ── static factory helpers ───────────────────────────────────────────────

    public static BenchmarkResult runPlatformThreads() throws InterruptedException {
        BenchmarkResult result   = new BenchmarkResult("Platform Threads (ThreadLocal)");
        ThreadLocalBenchmark bench = new ThreadLocalBenchmark(result);
        // Fixed pool mirrors Tomcat's default worker-thread model (capped well below offered load)
        ExecutorService executor = Executors.newFixedThreadPool(PLATFORM_THREAD_POOL);
        try {
            return bench.run(executor, "platform");
        } finally {
            executor.shutdown();
            executor.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    public static BenchmarkResult runVirtualThreads() throws InterruptedException {
        BenchmarkResult result     = new BenchmarkResult("Virtual Threads  (ThreadLocal)");
        ThreadLocalBenchmark bench = new ThreadLocalBenchmark(result);
        // One virtual thread per task — Project Loom model
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            return bench.run(executor, "virtual");
        } finally {
            executor.shutdown();
            executor.awaitTermination(30, TimeUnit.SECONDS);
        }
    }
}
