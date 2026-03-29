package com.flashsale.test;

import com.flashsale.core.InventoryService;
import com.flashsale.core.PurchaseResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;


@SpringBootTest
@Testcontainers
class InventoryTrackerTests {

    @Container
    @SuppressWarnings("resource")
    static GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine"))
                    .withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired
    InventoryService service;

    @BeforeEach
    void setUp() {
        service.reset();
    }


    @ParameterizedTest
    @ValueSource(strings = {"atomic_decr", "distributed_lock", "optimistic_watch"})
    @DisplayName("Single purchase succeeds when stock > 0")
    void singlePurchase_success(String strategy) {
        service.initialise(10);
        PurchaseResult result = service.purchase(UUID.randomUUID().toString(), strategy);

        assertThat(result.getStatus()).isEqualTo(PurchaseResult.Status.SUCCESS);
        assertThat(result.getRemainingStock()).isEqualTo(9L);
        assertThat(result.getOrderId()).isNotNull();
        assertThat(service.currentStock()).isEqualTo(9L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"atomic_decr", "distributed_lock", "optimistic_watch"})
    @DisplayName("Purchase returns OUT_OF_STOCK when stock == 0")
    void purchase_outOfStock(String strategy) {
        service.initialise(0);
        PurchaseResult result = service.purchase(UUID.randomUUID().toString(), strategy);

        assertThat(result.getStatus()).isEqualTo(PurchaseResult.Status.OUT_OF_STOCK);
        assertThat(result.getRemainingStock()).isEqualTo(0L);
        assertThat(result.getOrderId()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"atomic_decr", "distributed_lock", "optimistic_watch"})
    @DisplayName("Duplicate requestId returns DUPLICATE without re-decrementing")
    void idempotency_duplicateRequestId(String strategy) {
        service.initialise(5);
        String requestId = UUID.randomUUID().toString();

        PurchaseResult first  = service.purchase(requestId, strategy);
        PurchaseResult second = service.purchase(requestId, strategy);

        assertThat(first.getStatus()).isEqualTo(PurchaseResult.Status.SUCCESS);
        assertThat(second.getStatus()).isEqualTo(PurchaseResult.Status.DUPLICATE);
        assertThat(service.currentStock()).isEqualTo(4L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"atomic_decr", "distributed_lock", "optimistic_watch"})
    @DisplayName("No overselling under concurrent load")
    void concurrentPurchase_noOverselling(String strategy) throws InterruptedException {
        int numThreads    = 500;
        int initialStock  = 100;

        service.initialise(initialStock);

        AtomicInteger sold       = new AtomicInteger(0);
        AtomicInteger outOfStock = new AtomicInteger(0);
        Set<String>   orderIds   = Collections.synchronizedSet(new HashSet<>());

        CyclicBarrier startGate = new CyclicBarrier(numThreads);
        CountDownLatch done      = new CountDownLatch(numThreads);

        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

        IntStream.range(0, numThreads).forEach(i -> executor.submit(() -> {
            try {
                startGate.await(); // synchronise at starting gate
                String requestId = UUID.randomUUID().toString();
                PurchaseResult r = service.purchase(requestId, strategy);
                if (r.getStatus() == PurchaseResult.Status.SUCCESS) {
                    sold.incrementAndGet();
                    if (r.getOrderId() != null) orderIds.add(r.getOrderId());
                } else if (r.getStatus() == PurchaseResult.Status.OUT_OF_STOCK) {
                    outOfStock.incrementAndGet();
                }
            } catch (Exception e) {
            } finally {
                done.countDown();
            }
        }));

        done.await(30, TimeUnit.SECONDS);
        executor.shutdown();

        long finalStock    = service.currentStock();
        int  expectedSold  = Math.min(numThreads, initialStock);

        assertThat(sold.get())
                .as("sold count must equal min(threads, stock)")
                .isEqualTo(expectedSold);

        assertThat(finalStock)
                .as("final stock must equal initial - sold (no lost updates)")
                .isEqualTo(initialStock - sold.get());

        assertThat(finalStock)
                .as("stock must never go below 0 (no overselling)")
                .isGreaterThanOrEqualTo(0);

        assertThat(orderIds)
                .as("all order IDs must be unique (no duplicate orders)")
                .hasSize(sold.get());
    }


    @Test
    @DisplayName("Stats reflect actual sale outcomes")
    void stats_areAccurate() {
        service.initialise(2);

        service.purchase(UUID.randomUUID().toString(), "atomic_decr");
        service.purchase(UUID.randomUUID().toString(), "atomic_decr");
        service.purchase(UUID.randomUUID().toString(), "atomic_decr");

        Map<String, Long> stats = service.stats();

        assertThat(stats.get("sold")).isEqualTo(2L);
        assertThat(stats.get("rejected_out_of_stock")).isEqualTo(1L);
    }
}
