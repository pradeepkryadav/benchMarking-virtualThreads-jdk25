import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Main benchmark orchestrator.
 *
 * Runs all scenarios from the paper "Virtual Threads in JDK 24 and JDK 25:
 * Performance, Scalability, and Production Migration for Enterprise Spring Boot
 * Applications" and prints a comparative results table.
 *
 * Scenarios:
 *   1. ThreadLocal benchmark      — Platform vs Virtual Threads (Table 8.1 / 8.2)
 *   2. JDBC / connection-pool     — Platform vs Virtual Threads (Table 8.4)
 *   3. ScopedValues vs ThreadLocal — JEP 506 / JDK 25 (Section 9.6)
 *   4. Semaphore resource control  — bounded vs unbounded VTs (Section 10.4)
 *   5. HTTP load simulation        — Tomcat pool vs VT per-request (Fig. 8-1)
 *   6. Pinning detection           — synchronized vs ReentrantLock (Section 7.3)
 *   7. Structured concurrency      — fan-out/fan-in patterns (Section 9.5)
 *
 * Usage:
 *   javac --release 21 --enable-preview src/*.java -d out
 *   java  --enable-preview -cp out Main [flag]
 *
 * Flags (first argument):
 *   --all          run all seven scenarios  (default)
 *   --threadlocal  scenario 1 only
 *   --jdbc         scenario 2 only
 *   --scoped       scenario 3 only
 *   --semaphore    scenario 4 only
 *   --http         scenario 5 only
 *   --pinning      scenario 6 only
 *   --structured   scenario 7 only
 */
public class BenchmarkRunner {

    private static final String DEFAULT_CSV = "benchmark-results.csv";

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "--all";

        printHeader();
        checkJdkVersion();
        BenchmarkReport.printEnvironment();

        List<BenchmarkResult> allResults = new ArrayList<>();

        switch (mode) {
            case "--threadlocal" -> allResults.addAll(runThreadLocalScenario());
            case "--jdbc"        -> allResults.addAll(runJdbcScenario());
            case "--scoped"      -> allResults.addAll(runScopedValuesScenario());
            case "--semaphore"   -> allResults.addAll(runSemaphoreScenario());
            case "--http"        -> allResults.addAll(runHttpScenario());
            case "--pinning"     -> allResults.addAll(runPinningScenario());
            case "--structured"  -> allResults.addAll(runStructuredScenario());
            default              -> {
                allResults.addAll(runThreadLocalScenario());  separator();
                allResults.addAll(runJdbcScenario());         separator();
                allResults.addAll(runScopedValuesScenario()); separator();
                allResults.addAll(runSemaphoreScenario());    separator();
                allResults.addAll(runHttpScenario());         separator();
                allResults.addAll(runPinningScenario());      separator();
                allResults.addAll(runStructuredScenario());
            }
        }

        // ── summary table ─────────────────────────────────────────────────────
        System.out.println("SUMMARY TABLE");
        BenchmarkReport.printSummary(allResults);

        // ── CSV export ────────────────────────────────────────────────────────
        BenchmarkReport.writeCsv(allResults, DEFAULT_CSV);

        printFooter();
    }

    // ── Scenario 1 ────────────────────────────────────────────────────────────

    private static List<BenchmarkResult> runThreadLocalScenario() throws InterruptedException {
        System.out.println("SCENARIO 1 — ThreadLocal Benchmark  (Paper: Table 8.1 / 8.2)");
        System.out.println("  Demonstrates how Virtual Threads cause >2000x more ThreadLocal");
        System.out.println("  initializations due to their ephemeral lifecycle.");
        System.out.println();

        System.out.println("  Running Platform Threads…");
        BenchmarkResult platform = ThreadLocalBenchmark.runPlatformThreads();

        System.out.println("  Running Virtual Threads…");
        BenchmarkResult virtual  = ThreadLocalBenchmark.runVirtualThreads();

        printResults(List.of(platform, virtual));
        printThreadLocalAnalysis(platform, virtual);
        BenchmarkReport.printPaperComparison(platform, virtual, +107, -64, "ThreadLocal");

        return List.of(platform, virtual);
    }

    // ── Scenario 2 ────────────────────────────────────────────────────────────

    private static List<BenchmarkResult> runJdbcScenario() throws InterruptedException {
        System.out.println("SCENARIO 2 — JDBC / Connection-Pool Benchmark  (Paper: Table 8.4)");
        System.out.println("  Virtual Threads improve throughput/latency but both configs");
        System.out.println("  saturate the connection pool — error rates stay similar.");
        System.out.println();

        System.out.println("  Running Platform Threads (pool=20)…");
        BenchmarkResult platform = JdbcBenchmark.runPlatformThreads();

        System.out.println("  Running Virtual Threads  (pool=50)…");
        BenchmarkResult virtual  = JdbcBenchmark.runVirtualThreads();

        printResults(List.of(platform, virtual));
        printJdbcAnalysis(platform, virtual);
        BenchmarkReport.printPaperComparison(platform, virtual, +147, -55, "JDBC");

        return List.of(platform, virtual);
    }

    // ── Scenario 3 ────────────────────────────────────────────────────────────

    private static List<BenchmarkResult> runScopedValuesScenario() throws InterruptedException {
        System.out.println("SCENARIO 3 — Scoped Values vs ThreadLocal  (Paper: Section 9.6, JEP 506)");
        System.out.println("  Both approaches are run per request on Virtual Threads.");
        System.out.println("  ScopedValue provides immutable, structured context propagation.");
        System.out.println();

        BenchmarkResult[] results = ScopedValuesBenchmark.runComparison();
        printResults(List.of(results));
        return List.of(results);
    }

    // ── Scenario 4 ────────────────────────────────────────────────────────────

    private static List<BenchmarkResult> runSemaphoreScenario() throws InterruptedException {
        System.out.println("SCENARIO 4 — Semaphore Resource Control  (Paper: Section 10.4)");
        System.out.println("  Bounded: fast rejections protect the downstream resource.");
        System.out.println("  Unbounded: all VTs compete freely — high resource contention.");
        System.out.println();

        BenchmarkResult[] results = SemaphoreResourceControl.runComparison();
        printResults(List.of(results));
        printSemaphoreAnalysis(results[0], results[1]);
        return List.of(results);
    }

    // ── Scenario 5 ────────────────────────────────────────────────────────────

    private static List<BenchmarkResult> runHttpScenario() throws InterruptedException {
        System.out.println("SCENARIO 5 — HTTP Load Simulation  (Paper: Fig. 8-1, Table 8.1)");
        System.out.println("  Simulates Tomcat fixed-pool vs VT-per-request under 2000 concurrent clients.");
        System.out.println("  Auth (5 ms) + Cache (3 ms) + DB (30 ms) = 38 ms I/O per request.");
        System.out.println();

        System.out.println("  Running Platform Threads (HTTP pool=200)…");
        BenchmarkResult platform = HttpLoadSimulator.runPlatformThreads();

        System.out.println("  Running Virtual Threads  (HTTP unlimited)…");
        BenchmarkResult virtual  = HttpLoadSimulator.runVirtualThreads();

        printResults(List.of(platform, virtual));

        double tpsPct = platform.throughputRps() > 0
            ? 100.0 * (virtual.throughputRps() - platform.throughputRps()) / platform.throughputRps()
            : 0;
        double p99Pct = platform.p99LatencyMs() > 0
            ? 100.0 * (virtual.p99LatencyMs() - platform.p99LatencyMs()) / platform.p99LatencyMs()
            : 0;
        System.out.printf("  Analysis:%n");
        System.out.printf("    Throughput change : %+.1f%%   (paper: +107%%)%n", tpsPct);
        System.out.printf("    p99 latency change: %+.1f%%   (paper: -64%%)%n%n",  p99Pct);
        BenchmarkReport.printPaperComparison(platform, virtual, +107, -64, "HTTP Load");

        return List.of(platform, virtual);
    }

    // ── Scenario 6 ────────────────────────────────────────────────────────────

    private static List<BenchmarkResult> runPinningScenario() throws InterruptedException {
        System.out.println("SCENARIO 6 — VT Pinning: synchronized vs ReentrantLock  (Paper: Section 7.3)");
        System.out.println("  On JDK < 24, synchronized blocks pin the carrier thread during I/O.");
        System.out.println("  ReentrantLock is the VT-safe alternative. JEP 491 (JDK 24+) fixes this.");
        System.out.println();

        BenchmarkResult[] results = PinningDetector.runComparison();
        printResults(List.of(results));

        System.out.printf("  Analysis (key metric = avg latency — lower = less pinning overhead):%n");
        System.out.printf("    synchronized avg latency : %.1f ms  (carrier pinned during I/O on JDK < 24)%n",
                          results[0].avgLatencyMs());
        System.out.printf("    ReentrantLock avg latency: %.1f ms  (carrier free to run other VTs)%n",
                          results[1].avgLatencyMs());
        System.out.printf("    No-lock baseline avg     : %.1f ms  (reference — no contention)%n",
                          results[2].avgLatencyMs());
        if (results[2].avgLatencyMs() > 0 && results[0].avgLatencyMs() > 0) {
            double pinOverhead = 100.0 * (results[0].avgLatencyMs() - results[2].avgLatencyMs())
                                       / results[2].avgLatencyMs();
            System.out.printf("    Pinning overhead vs no-lock: %+.1f%%%n%n", pinOverhead);
        }

        return List.of(results);
    }

    // ── Scenario 7 ────────────────────────────────────────────────────────────

    private static List<BenchmarkResult> runStructuredScenario() throws InterruptedException {
        System.out.println("SCENARIO 7 — Structured Concurrency Fan-out  (Paper: Section 9.5, JEP 505)");
        System.out.println("  Compares sequential vs CompletableFuture vs VT invokeAll fan-out.");
        System.out.println("  On JDK 25 the VT strategy would use StructuredTaskScope.");
        System.out.println();

        BenchmarkResult[] results = StructuredConcurrencyBenchmark.runComparison();
        printResults(List.of(results));

        System.out.printf("  Analysis:%n");
        System.out.printf("    Sequential avg latency : %.1f ms%n", results[0].avgLatencyMs());
        System.out.printf("    CompletableFuture avg  : %.1f ms%n", results[1].avgLatencyMs());
        System.out.printf("    VT invokeAll avg       : %.1f ms%n%n", results[2].avgLatencyMs());

        return List.of(results);
    }

    // ── output helpers ────────────────────────────────────────────────────────

    private static void printHeader() {
        System.out.println("═".repeat(110));
        System.out.println("  Virtual Threads Benchmark Suite — JDK 25");
        System.out.println("  Based on: \"Virtual Threads in JDK 24 and JDK 25\" (Pradeep Kumar / Bharadwaj, 2026)");
        System.out.println("═".repeat(110));
        System.out.println();
    }

    private static void printFooter() {
        System.out.println();
        System.out.println("═".repeat(110));
        System.out.println("  Benchmark complete.");
        System.out.println("  Paper reference figures: Throughput +107%, p99 latency -64%, ThreadLocal inits +2216x");
        System.out.println("═".repeat(110));
    }

    private static void separator() {
        System.out.println();
        System.out.println("─".repeat(110));
        System.out.println();
    }

    private static void printResults(List<BenchmarkResult> results) {
        System.out.println();
        System.out.println("  Results:");
        System.out.println("  " + "─".repeat(107));
        for (BenchmarkResult r : results) {
            System.out.println("  " + r);
        }
        System.out.println("  " + "─".repeat(107));
        System.out.println();
    }

    private static void printThreadLocalAnalysis(BenchmarkResult platform, BenchmarkResult virtual) {
        double throughputGain = 100.0 * (virtual.throughputRps() - platform.throughputRps())
                                       / platform.throughputRps();
        double latencyChange  = 100.0 * (virtual.p99LatencyMs()  - platform.p99LatencyMs())
                                       / platform.p99LatencyMs();
        long initRatio = platform.getThreadLocalInits() > 0
                         ? virtual.getThreadLocalInits() / platform.getThreadLocalInits()
                         : virtual.getThreadLocalInits();

        System.out.printf("  Analysis:%n");
        System.out.printf("    Throughput change : %+.1f%%   (paper: +107%%)%n", throughputGain);
        System.out.printf("    p99 latency change: %+.1f%%   (paper: -64%%)%n",  latencyChange);
        System.out.printf("    ThreadLocal inits : platform=%,d  virtual=%,d  ratio=%,dx  (paper: 2216x)%n%n",
                          platform.getThreadLocalInits(), virtual.getThreadLocalInits(), initRatio);
    }

    private static void printJdbcAnalysis(BenchmarkResult platform, BenchmarkResult virtual) {
        double throughputGain = 100.0 * (virtual.throughputRps() - platform.throughputRps())
                                       / platform.throughputRps();
        System.out.printf("  Analysis:%n");
        System.out.printf("    Throughput change : %+.1f%%   (paper: +147%%)%n", throughputGain);
        System.out.printf("    Platform error rate: %.2f%%   Virtual error rate: %.2f%%%n",
                          platform.errorRatePct(), virtual.errorRatePct());
        System.out.printf("    Key insight: error rates converge because the connection pool%n");
        System.out.printf("    saturates in both cases — the bottleneck moves, not disappears.%n%n");
    }

    private static void printSemaphoreAnalysis(BenchmarkResult bounded, BenchmarkResult unbounded) {
        System.out.printf("  Analysis:%n");
        System.out.printf("    Bounded  — completed: %,d  failed (fast-rejected): %,d  error rate: %.2f%%%n",
                          bounded.getCompletedRequests(), bounded.getFailedRequests(), bounded.errorRatePct());
        System.out.printf("    Unbounded— completed: %,d  failed: %,d  avg latency: %.1f ms%n",
                          unbounded.getCompletedRequests(), unbounded.getFailedRequests(), unbounded.avgLatencyMs());
        System.out.printf("    Semaphore allows explicit, predictable degradation under overload.%n%n");
    }

    private static void checkJdkVersion() {
        int version = Runtime.version().feature();
        if (version < 25) {
            System.out.printf("  WARNING: Detected JDK %d. JDK 25+ is required for ScopedValue (JEP 506)%n", version);
            System.out.printf("           and optimal Virtual Thread performance (JEP 491 pinning fix).%n%n");
        } else {
            System.out.printf("  JDK version: %d  ✓%n%n", version);
        }
    }
}
