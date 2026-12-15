import java.util.concurrent.*;

/**
 * JDK 25 Scoped Values benchmark (JEP 506).
 *
 * Demonstrates the paper's recommendation to replace ThreadLocal context
 * propagation with Scoped Values for Virtual Thread–based applications.
 *
 * Key differences measured:
 *   ThreadLocal  — re-initialized on every new Virtual Thread (high allocation)
 *   ScopedValue  — bound once per request scope, inherited by child threads, immutable
 *
 * The paper notes one API refinement in JDK 25:
 *   ScopedValue.orElse(null) is no longer supported — use orElseThrow() or orElse(default).
 *
 * This benchmark simulates a request-context propagation pattern:
 *   • A "RequestContext" object (user ID, trace ID, tenant) is propagated to
 *     all subtasks spawned from the original request.
 *   • With ThreadLocal the value leaks into child VTs only via InheritableThreadLocal.
 *   • With ScopedValue it is automatically available without any extra wiring.
 */
public class ScopedValuesBenchmark {

    private static final int  CONCURRENT_REQUESTS = 100;
    private static final int  WARMUP_SECONDS      = 3;
    private static final int  MEASURE_SECONDS     = 10;
    private static final long SIMULATED_IO_MS     = 5;

    // ── simulated request context ─────────────────────────────────────────────

    record RequestContext(String userId, String traceId, String tenantId) {}

    // ── ScopedValue key (JEP 506, finalized in JDK 25) ───────────────────────
    static final ScopedValue<RequestContext> REQUEST_CONTEXT = ScopedValue.newInstance();

    // ── ThreadLocal baseline (pre-JDK 25 pattern) ────────────────────────────
    static final ThreadLocal<RequestContext> TL_CONTEXT = new ThreadLocal<>();

    // ─────────────────────────────────────────────────────────────────────────

    private final BenchmarkResult result;

    public ScopedValuesBenchmark(BenchmarkResult result) {
        this.result = result;
    }

    // ── Scoped Values request handler ─────────────────────────────────────────

    private void handleWithScopedValue(RequestContext ctx) throws Exception {
        long t0 = System.nanoTime();
        ScopedValue.where(REQUEST_CONTEXT, ctx).call(() -> {
            // Any subtask can read the context without explicit parameter passing
            String userId = REQUEST_CONTEXT.get().userId();   // always available, immutable
            Thread.sleep(SIMULATED_IO_MS);
            // Verify context is correct (simulate a downstream check)
            if (!userId.startsWith("user-")) throw new IllegalStateException("Bad context");
            return null;
        });
        result.recordSuccess(System.nanoTime() - t0);
    }

    // ── ThreadLocal request handler (baseline comparison) ────────────────────

    private void handleWithThreadLocal(RequestContext ctx, BenchmarkResult tlResult) throws Exception {
        long t0 = System.nanoTime();
        TL_CONTEXT.set(ctx);
        try {
            String userId = TL_CONTEXT.get().userId();
            Thread.sleep(SIMULATED_IO_MS);
            if (!userId.startsWith("user-")) throw new IllegalStateException("Bad context");
            tlResult.recordSuccess(System.nanoTime() - t0);
        } finally {
            TL_CONTEXT.remove();   // critical — prevents memory leaks on VTs
        }
    }

    // ── runner ────────────────────────────────────────────────────────────────

    public static BenchmarkResult[] runComparison() throws InterruptedException {
        BenchmarkResult svResult  = new BenchmarkResult("VT + ScopedValue  (JEP 506)");
        BenchmarkResult tlResult  = new BenchmarkResult("VT + ThreadLocal  (baseline)");
        ScopedValuesBenchmark sv  = new ScopedValuesBenchmark(svResult);

        ExecutorService executor  = Executors.newVirtualThreadPerTaskExecutor();
        try {
            // warm-up
            runPhase(executor, WARMUP_SECONDS, sv, new BenchmarkResult("sv-warmup"), new BenchmarkResult("tl-warmup"));

            // measurement
            System.out.printf("  Measuring ScopedValues vs ThreadLocal for %d s…%n", MEASURE_SECONDS);
            runPhase(executor, MEASURE_SECONDS, sv, svResult, tlResult);

            svResult.finish();
            tlResult.finish();
        } finally {
            executor.shutdown();
            executor.awaitTermination(30, TimeUnit.SECONDS);
        }
        return new BenchmarkResult[]{svResult, tlResult};
    }

    private static void runPhase(ExecutorService executor, int durationSeconds,
                                 ScopedValuesBenchmark sv,
                                 BenchmarkResult svResult, BenchmarkResult tlResult)
            throws InterruptedException {

        long deadline = System.currentTimeMillis() + durationSeconds * 1_000L;
        Semaphore inFlight = new Semaphore(CONCURRENT_REQUESTS);
        int[] reqId = {0};

        while (System.currentTimeMillis() < deadline) {
            inFlight.acquire();
            final int id = reqId[0]++;
            RequestContext ctx = new RequestContext("user-" + id, "trace-" + id, "tenant-A");

            executor.submit(() -> {
                try {
                    sv.handleWithScopedValue(ctx);
                    sv.handleWithThreadLocal(ctx, tlResult);
                } catch (Exception ignored) {
                    svResult.recordFailure();
                    tlResult.recordFailure();
                } finally {
                    inFlight.release();
                }
            });
        }
        inFlight.acquire(CONCURRENT_REQUESTS);
        inFlight.release(CONCURRENT_REQUESTS);
    }
}
