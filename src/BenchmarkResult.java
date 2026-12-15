import java.util.concurrent.atomic.AtomicLong;

/**
 * Accumulates benchmark metrics during a run and computes summary statistics.
 */
public class BenchmarkResult {

    private final String label;
    private final long startNanos;
    private long endNanos;

    private final AtomicLong completedRequests = new AtomicLong();
    private final AtomicLong failedRequests    = new AtomicLong();
    private final AtomicLong totalLatencyNanos = new AtomicLong();

    // Simple fixed-size histogram: 0-9ms, 10-19ms, … 490-499ms, 500ms+
    private static final int BUCKET_WIDTH_MS = 10;
    private static final int BUCKET_COUNT    = 51;   // last bucket = overflow
    private final long[] latencyHistogram = new long[BUCKET_COUNT];

    // Track ThreadLocal re-initializations via an injected counter
    private final AtomicLong threadLocalInits = new AtomicLong();

    public BenchmarkResult(String label) {
        this.label      = label;
        this.startNanos = System.nanoTime();
    }

    public void recordSuccess(long latencyNanos) {
        completedRequests.incrementAndGet();
        totalLatencyNanos.addAndGet(latencyNanos);
        int bucket = (int) (latencyNanos / 1_000_000L / BUCKET_WIDTH_MS);
        if (bucket >= BUCKET_COUNT) bucket = BUCKET_COUNT - 1;
        synchronized (latencyHistogram) {
            latencyHistogram[bucket]++;
        }
    }

    public void recordFailure() {
        failedRequests.incrementAndGet();
    }

    public void incrementThreadLocalInit() {
        threadLocalInits.incrementAndGet();
    }

    public void finish() {
        endNanos = System.nanoTime();
    }

    // ── derived metrics ──────────────────────────────────────────────────────

    public double throughputRps() {
        double seconds = (endNanos - startNanos) / 1e9;
        return seconds > 0 ? completedRequests.get() / seconds : 0;
    }

    public double avgLatencyMs() {
        long n = completedRequests.get();
        return n > 0 ? totalLatencyNanos.get() / 1e6 / n : 0;
    }

    public double errorRatePct() {
        long total = completedRequests.get() + failedRequests.get();
        return total > 0 ? 100.0 * failedRequests.get() / total : 0;
    }

    /** Approximate p99 from histogram buckets. */
    public double p99LatencyMs() {
        return percentileMs(0.99);
    }

    /** Approximate p95 from histogram buckets. */
    public double p95LatencyMs() {
        return percentileMs(0.95);
    }

    private double percentileMs(double pct) {
        long total = completedRequests.get();
        if (total == 0) return 0;
        long target = (long) Math.ceil(pct * total);
        long cumulative = 0;
        synchronized (latencyHistogram) {
            for (int i = 0; i < BUCKET_COUNT; i++) {
                cumulative += latencyHistogram[i];
                if (cumulative >= target) {
                    // return midpoint of bucket in ms
                    return (i + 0.5) * BUCKET_WIDTH_MS;
                }
            }
        }
        return (BUCKET_COUNT - 1.0) * BUCKET_WIDTH_MS;
    }

    public long getThreadLocalInits() { return threadLocalInits.get(); }
    public long getCompletedRequests() { return completedRequests.get(); }
    public long getFailedRequests()    { return failedRequests.get(); }

    @Override
    public String toString() {
        return String.format(
            "%-30s | Throughput: %7.1f req/s | Avg: %6.1f ms | p95: %6.1f ms | p99: %6.1f ms | Errors: %5.2f%% | ThreadLocal inits: %,d",
            label,
            throughputRps(),
            avgLatencyMs(),
            p95LatencyMs(),
            p99LatencyMs(),
            errorRatePct(),
            threadLocalInits.get()
        );
    }
}
