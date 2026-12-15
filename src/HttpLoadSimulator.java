import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Scenario 5 — HTTP Load Simulation  (Paper: Table 8.1, Fig. 8-1)
 *
 * Simulates a Tomcat-like HTTP server under heavy concurrent load.
 * The key paper finding: simply switching from a fixed platform-thread pool to
 * virtual-thread-per-task executor yields ~107% throughput gain and ~64% p99
 * reduction without changing any application logic.
 *
 * Platform model (Tomcat default):
 *   - Fixed thread pool of 200 worker threads
 *   - Each worker handles one request at a time
 *   - Under load > pool size: requests queue → latency spike → timeouts
 *
 * Virtual Thread model (Spring Boot 3.2+ with VT):
 *   - New virtual thread per request, no pool cap
 *   - Thread.sleep() during I/O unmounts the carrier — zero blocking overhead
 *   - 2000+ concurrent requests handled with ~8-10 OS threads
 *
 * Simulated request pipeline:
 *   1. Parse request     (0 ms — CPU)
 *   2. Auth check        (5 ms — remote call)
 *   3. DB query          (30 ms — blocking JDBC)
 *   4. Render response   (0 ms — CPU)
 *   Total: ~35 ms I/O-bound latency per request
 */
public class HttpLoadSimulator {

    // ── config ───────────────────────────────────────────────────────────────
    private static final int  PLATFORM_THREAD_POOL  = 200;   // Tomcat maxThreads default
    private static final int  CONCURRENT_CLIENTS    = 2000;  // offered load exceeds pool
    private static final int  WARMUP_SECONDS        = 5;
    private static final int  MEASURE_SECONDS       = 15;

    // Simulated I/O breakdown (milliseconds)
    private static final long AUTH_CHECK_MS    = 5;
    private static final long DB_QUERY_MS      = 30;
    private static final long CACHE_LOOKUP_MS  = 3;

    // ─────────────────────────────────────────────────────────────────────────

    private final BenchmarkResult result;
    private final AtomicInteger   requestCounter = new AtomicInteger();

    public HttpLoadSimulator(BenchmarkResult result) {
        this.result = result;
    }

    /**
     * Simulates the full HTTP request pipeline: auth → cache → DB → response.
     * Thread.sleep() calls represent blocking I/O — on virtual threads these
     * unmount the carrier; on platform threads they park the OS thread.
     */
    private void handleRequest() {
        long t0 = System.nanoTime();
        int reqId = requestCounter.incrementAndGet();
        try {
            // Step 1: Authenticate (remote IdP call)
            Thread.sleep(AUTH_CHECK_MS);

            // Step 2: Cache lookup (Redis-like)
            Thread.sleep(CACHE_LOOKUP_MS);

            // Step 3: DB query (the dominant latency contributor)
            Thread.sleep(DB_QUERY_MS);

            // Step 4: "Render" JSON response (CPU-only, instant)
            String response = buildResponse(reqId);
            if (response == null) throw new IllegalStateException("null response");

            result.recordSuccess(System.nanoTime() - t0);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            result.recordFailure();
        } catch (Exception e) {
            result.recordFailure();
        }
    }

    private String buildResponse(int reqId) {
        return "{\"id\":" + reqId + ",\"status\":\"ok\"}";
    }

    // ── load driver ───────────────────────────────────────────────────────────

    private void runPhase(ExecutorService executor, int durationSeconds) throws InterruptedException {
        long deadline = System.currentTimeMillis() + durationSeconds * 1_000L;
        // Semaphore keeps exactly CONCURRENT_CLIENTS requests in-flight
        Semaphore inFlight = new Semaphore(CONCURRENT_CLIENTS);
        while (System.currentTimeMillis() < deadline) {
            inFlight.acquire();
            executor.submit(() -> {
                try {
                    handleRequest();
                } finally {
                    inFlight.release();
                }
            });
        }
        // Drain — wait for all in-flight requests to complete
        inFlight.acquire(CONCURRENT_CLIENTS);
        inFlight.release(CONCURRENT_CLIENTS);
    }

    // ── static factory methods ────────────────────────────────────────────────

    /**
     * Platform thread pool benchmark — mirrors Tomcat's fixed-thread model.
     */
    public static BenchmarkResult runPlatformThreads() throws InterruptedException {
        BenchmarkResult result = new BenchmarkResult("Platform Threads (HTTP pool=" + PLATFORM_THREAD_POOL + ")");
        HttpLoadSimulator sim  = new HttpLoadSimulator(result);
        ExecutorService exec   = Executors.newFixedThreadPool(PLATFORM_THREAD_POOL);
        try {
            System.out.printf("  [platform] warm-up %d s (pool=%d, clients=%d)…%n",
                              WARMUP_SECONDS, PLATFORM_THREAD_POOL, CONCURRENT_CLIENTS);
            HttpLoadSimulator warmupSim = new HttpLoadSimulator(new BenchmarkResult("http-warmup-p"));
            warmupSim.runPhase(exec, WARMUP_SECONDS);

            System.out.printf("  [platform] measuring %d s…%n", MEASURE_SECONDS);
            sim.runPhase(exec, MEASURE_SECONDS);
            result.finish();
            return result;
        } finally {
            exec.shutdown();
            exec.awaitTermination(60, TimeUnit.SECONDS);
        }
    }

    /**
     * Virtual thread per-task benchmark — mirrors Spring Boot 3.2+ VT configuration.
     */
    public static BenchmarkResult runVirtualThreads() throws InterruptedException {
        BenchmarkResult result = new BenchmarkResult("Virtual  Threads (HTTP unlimited)");
        HttpLoadSimulator sim  = new HttpLoadSimulator(result);
        ExecutorService exec   = Executors.newVirtualThreadPerTaskExecutor();
        try {
            System.out.printf("  [virtual]  warm-up %d s (clients=%d)…%n",
                              WARMUP_SECONDS, CONCURRENT_CLIENTS);
            HttpLoadSimulator warmupSim = new HttpLoadSimulator(new BenchmarkResult("http-warmup-v"));
            warmupSim.runPhase(exec, WARMUP_SECONDS);

            System.out.printf("  [virtual]  measuring %d s…%n", MEASURE_SECONDS);
            sim.runPhase(exec, MEASURE_SECONDS);
            result.finish();
            return result;
        } finally {
            exec.shutdown();
            exec.awaitTermination(60, TimeUnit.SECONDS);
        }
    }
}
