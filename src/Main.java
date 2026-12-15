/**
 * Entry point — delegates to BenchmarkRunner.
 * Run with: javac src/*.java -d out && java -cp out Main [--all|--threadlocal|--jdbc|--scoped|--semaphore]
 */
public class Main {
    public static void main(String[] args) throws Exception {
        BenchmarkRunner.main(args);
    }
}
