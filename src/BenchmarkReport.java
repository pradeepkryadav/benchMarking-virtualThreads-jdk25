import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Formats and exports benchmark results to console and CSV.
 *
 * Usage:
 *   BenchmarkReport.printSummary(allResults);
 *   BenchmarkReport.writeCsv(allResults, "benchmark-results.csv");
 */
public class BenchmarkReport {

    private static final DateTimeFormatter TIMESTAMP_FMT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    // ── console report ────────────────────────────────────────────────────────

    /**
     * Prints a wide formatted table with deltas vs the first result in each group.
     * Groups are separated by blank lines. Groups are formed by consecutive pairs
     * (platform baseline, then virtual-thread variant).
     */
    public static void printSummary(List<BenchmarkResult> results) {
        if (results == null || results.isEmpty()) return;

        System.out.println();
        System.out.println("  " + "═".repeat(130));
        System.out.printf("  %-36s | %10s | %9s | %9s | %9s | %8s | %16s%n",
            "Label", "req/s", "avg (ms)", "p95 (ms)", "p99 (ms)", "err %", "TL inits");
        System.out.println("  " + "─".repeat(130));

        BenchmarkResult baseline = null;
        for (BenchmarkResult r : results) {
            if (baseline == null) {
                baseline = r;
                printRow(r, null);
            } else {
                printRow(r, baseline);
                baseline = null;  // next pair starts a new group
            }
        }
        System.out.println("  " + "═".repeat(130));
        System.out.println();
    }

    private static void printRow(BenchmarkResult r, BenchmarkResult baseline) {
        String tpsDelta  = "";
        String p99Delta  = "";
        if (baseline != null && baseline.throughputRps() > 0) {
            double tpsPct = 100.0 * (r.throughputRps() - baseline.throughputRps()) / baseline.throughputRps();
            double p99Pct = baseline.p99LatencyMs() > 0
                            ? 100.0 * (r.p99LatencyMs() - baseline.p99LatencyMs()) / baseline.p99LatencyMs()
                            : 0;
            tpsDelta = String.format(" (%+.0f%%)", tpsPct);
            p99Delta = String.format(" (%+.0f%%)", p99Pct);
        }
        System.out.printf("  %-36s | %7.1f%-3s | %9.1f | %9.1f | %6.1f%-3s | %7.2f | %,16d%n",
            truncate(r.toString().split("\\|")[0].trim(), 36),
            r.throughputRps(), tpsDelta,
            r.avgLatencyMs(),
            r.p95LatencyMs(),
            r.p99LatencyMs(), p99Delta,
            r.errorRatePct(),
            r.getThreadLocalInits());
    }

    // ── CSV export ────────────────────────────────────────────────────────────

    /**
     * Writes all results to a CSV file. Appends a new run block each time it
     * is called, so multiple runs in the same session accumulate.
     */
    public static void writeCsv(List<BenchmarkResult> results, String filePath) {
        boolean isNew = !Files.exists(Paths.get(filePath));
        try (PrintWriter pw = new PrintWriter(new FileWriter(filePath, true))) {
            if (isNew) {
                pw.println("timestamp,label,throughput_rps,avg_latency_ms,p95_latency_ms," +
                           "p99_latency_ms,error_rate_pct,completed,failed,threadlocal_inits");
            }
            String ts = LocalDateTime.now().format(TIMESTAMP_FMT);
            for (BenchmarkResult r : results) {
                String label = r.toString().split("\\|")[0].trim();
                pw.printf("%s,%s,%.2f,%.2f,%.2f,%.2f,%.4f,%d,%d,%d%n",
                    ts,
                    escapeCsv(label),
                    r.throughputRps(),
                    r.avgLatencyMs(),
                    r.p95LatencyMs(),
                    r.p99LatencyMs(),
                    r.errorRatePct(),
                    r.getCompletedRequests(),
                    r.getFailedRequests(),
                    r.getThreadLocalInits());
            }
            System.out.printf("  Results written to %s%n", filePath);
        } catch (IOException e) {
            System.err.printf("  WARNING: could not write CSV: %s%n", e.getMessage());
        }
    }

    // ── paper comparison ──────────────────────────────────────────────────────

    /**
     * Prints a side-by-side comparison with the paper's reference numbers.
     */
    public static void printPaperComparison(BenchmarkResult platform, BenchmarkResult virtual,
                                            double paperThroughputPct, double paperP99Pct,
                                            String scenarioName) {
        double actualTpsPct = platform.throughputRps() > 0
            ? 100.0 * (virtual.throughputRps() - platform.throughputRps()) / platform.throughputRps()
            : 0;
        double actualP99Pct = platform.p99LatencyMs() > 0
            ? 100.0 * (virtual.p99LatencyMs() - platform.p99LatencyMs()) / platform.p99LatencyMs()
            : 0;

        System.out.printf("  ┌─── %s — Paper vs Actual ───%n", scenarioName);
        System.out.printf("  │  Metric          Paper      Actual%n");
        System.out.printf("  │  Throughput    %+6.0f%%     %+6.1f%%%n",
                          paperThroughputPct, actualTpsPct);
        System.out.printf("  │  p99 latency   %+6.0f%%     %+6.1f%%%n",
                          paperP99Pct, actualP99Pct);
        System.out.printf("  └────────────────────────────────────%n%n");
    }

    // ── JVM info ──────────────────────────────────────────────────────────────

    public static void printEnvironment() {
        Runtime rt = Runtime.getRuntime();
        System.out.println("  Environment:");
        System.out.printf("    JDK         : %s%n", Runtime.version());
        System.out.printf("    Available CPUs : %d%n", rt.availableProcessors());
        System.out.printf("    Max heap    : %d MB%n", rt.maxMemory() / 1_048_576);
        System.out.printf("    OS          : %s %s%n",
                          System.getProperty("os.name"), System.getProperty("os.arch"));
        System.out.printf("    Timestamp   : %s%n",
                          LocalDateTime.now().format(TIMESTAMP_FMT));
        System.out.println();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static String escapeCsv(String s) {
        if (s.contains(",") || s.contains("\"") || s.contains("\n")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }
}
