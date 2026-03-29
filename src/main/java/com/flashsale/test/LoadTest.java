package com.flashsale.test;

import com.flashsale.core.InventoryService;
import com.flashsale.core.PurchaseResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;
import java.util.stream.IntStream;


@Slf4j
@Component
@Profile("loadtest")
public class LoadTest implements CommandLineRunner {

    private final InventoryService service;

    public LoadTest(InventoryService service) {
        this.service = service;
    }

    @Override
    public void run(String... args) throws Exception {
        System.out.println("\n=== Flash Sale Load Test ===\n");
        int buyers = 1000;
        int stock  = 500;

        List<String> strategies = List.of("atomic_decr", "distributed_lock", "optimistic_watch");
        List<TestResult> results = new ArrayList<>();

        for (String strategy : strategies) {
            TestResult result = runTest(buyers, stock, strategy);
            results.add(result);
            assertCorrectness(result, buyers, stock);
            Thread.sleep(500);
        }

        printComparison(results);
        System.exit(0);
    }

    private TestResult runTest(int numBuyers, int initialStock, String strategy)
            throws InterruptedException {

        System.out.printf("%n--- Strategy: %-20s | Buyers: %,d | Stock: %,d ---%n",
                strategy, numBuyers, initialStock);

        service.initialise(initialStock);
        Thread.sleep(100);

        LongAdder sold = new LongAdder();
        LongAdder outOfStock = new LongAdder();
        LongAdder lockTimeout = new LongAdder();
        LongAdder errors = new LongAdder();
        LongAdder duplicates = new LongAdder();
        List<Double> latencies = Collections.synchronizedList(new ArrayList<>());
        Set<String> orderIds = Collections.synchronizedSet(new HashSet<>());

        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(numBuyers);

        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

        IntStream.range(0, numBuyers).forEach(i -> {
            String requestId = UUID.randomUUID().toString();
            executor.submit(() -> {
                try {
                    startGate.await();
                    PurchaseResult r = service.purchase(requestId, strategy);
                    latencies.add(r.getLatencyMs());
                    switch (r.getStatus()) {
                        case SUCCESS -> { sold.increment();
                            if (r.getOrderId() != null)
                                orderIds.add(r.getOrderId()); }
                        case OUT_OF_STOCK -> outOfStock.increment();
                        case LOCK_TIMEOUT -> lockTimeout.increment();
                        case INTERNAL_ERROR -> errors.increment();
                        case DUPLICATE -> duplicates.increment();
                    }
                } catch (Exception e) {
                    errors.increment();
                    log.error("Buyer thread error: {}", e.getMessage());
                } finally {
                    done.countDown();
                }
            });
        });

        long wallStart = System.nanoTime();
        startGate.countDown();
        done.await(30, TimeUnit.SECONDS);
        double wallMs = (System.nanoTime() - wallStart) / 1_000_000.0;

        executor.shutdown();

        long finalStock = service.currentStock();
        long soldCount = sold.sum();
        long duplicateOrders = orderIds.size() < soldCount
                ? soldCount - orderIds.size() : 0;

        List<Double> sorted = latencies.stream().sorted().collect(Collectors.toList());

        TestResult result = new TestResult(
                strategy, numBuyers, initialStock,
                soldCount, outOfStock.sum(), lockTimeout.sum(),
                errors.sum(), duplicates.sum(), finalStock,
                duplicateOrders, wallMs,
                percentile(sorted, 50),
                percentile(sorted, 95),
                percentile(sorted, 99),
                sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1)
        );

        System.out.printf("  Sold:         %,d%n", result.sold);
        System.out.printf("  Out of stock: %,d%n", result.outOfStock);
        System.out.printf("  Lock timeout: %,d%n", result.lockTimeouts);
        System.out.printf("  Errors:       %,d%n", result.errors);
        System.out.printf("  Final stock:  %,d%n", result.finalStock);
        System.out.printf("  Wall time:    %.1f ms%n", result.wallMs);
        System.out.printf("  Throughput:   %,.0f req/s%n", numBuyers / (wallMs / 1000));
        System.out.printf("  p50:          %.2f ms%n", result.p50);
        System.out.printf("  p95:          %.2f ms%n", result.p95);
        System.out.printf("  p99:          %.2f ms%n", result.p99);

        return result;
    }


    private void assertCorrectness(TestResult r, int buyers, int stock) {
        System.out.println("  Correctness checks:");
        check("No overselling (sold ≤ initial_stock)",
                r.sold <= r.initialStock);
        check("Exact sell-through (sold == min(buyers, stock))",
                r.sold == Math.min(buyers, stock));
        check("Stock consistent (final == initial - sold)",
                r.finalStock == r.initialStock - r.sold);
        check("No duplicate order IDs",
                r.duplicateOrders == 0);
        System.out.println();
    }

    private void check(String label, boolean condition) {
        System.out.printf("    %s %s%n", condition ? "Success" : "Failure", label);
        if (!condition) {
            throw new AssertionError("FAILED: " + label);
        }
    }

    private void printComparison(List<TestResult> results) {
        System.out.println("=".repeat(72));
        System.out.println("  Strategy Comparison");
        System.out.printf("  %-22s %6s %7s %8s %8s %10s%n",
                "Strategy", "Sold", "Errors", "p50 ms", "p99 ms", "RPS");
        System.out.println("  " + "-".repeat(68));
        for (TestResult r : results) {
            System.out.printf("  %-22s %6d %7d %7.2f %7.2f %10.0f%n",
                    r.strategy, r.sold, r.errors, r.p50, r.p99,
                    r.numBuyers / (r.wallMs / 1000));
        }
        System.out.println("=".repeat(72));
    }

    private double percentile(List<Double> sorted, int p) {
        if (sorted.isEmpty()) return 0;
        int idx = Math.max(0, (int) Math.ceil(sorted.size() * p / 100.0) - 1);
        return sorted.get(idx);
    }

    record TestResult(
            String strategy, int numBuyers, long initialStock,
            long sold, long outOfStock, long lockTimeouts,
            long errors, long duplicates, long finalStock,
            long duplicateOrders, double wallMs,
            double p50, double p95, double p99, double max
    ) {}
}

