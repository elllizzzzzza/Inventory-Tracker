package com.flashsale.api;

import com.flashsale.core.InventoryService;
import com.flashsale.core.PurchaseResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.Builder;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;


@Slf4j
@RestController
public class InventoryController {

    private final InventoryService service;

    public InventoryController(InventoryService service) {
        this.service = service;
    }

    @Data
    public static class PurchaseRequest {
        private String requestId;

        @NotBlank(message = "strategy must be one of: atomic_decr, distributed_lock, optimistic_watch")
        private String strategy = "atomic_decr";
    }

    @Builder
    @Data
    public static class PurchaseResponse {
        private String  status;
        private String  orderId;
        private Long    remainingStock;
        private String  strategyUsed;
        private double  latencyMs;
        private String  message;
    }

    @Data
    public static class InitialiseRequest {
        @Min(1) @Max(1000000)
        private int stock = 500;
    }

    @PostMapping("/purchase")
    public ResponseEntity<PurchaseResponse> purchase(@RequestBody @Valid PurchaseRequest req) {
        String requestId = (req.getRequestId() == null || req.getRequestId().isBlank())
                ? UUID.randomUUID().toString()
                : req.getRequestId();

        PurchaseResult result = service.purchase(requestId, req.getStrategy());

        PurchaseResponse body = PurchaseResponse.builder()
                .status(result.getStatus().name().toLowerCase())
                .orderId(result.getOrderId())
                .remainingStock(result.getRemainingStock())
                .strategyUsed(result.getStrategyUsed())
                .latencyMs(result.getLatencyMs())
                .message(result.getMessage())
                .build();

        HttpStatus httpStatus = switch (result.getStatus()) {
            case SUCCESS, OUT_OF_STOCK, DUPLICATE -> HttpStatus.OK;
            case LOCK_TIMEOUT                      -> HttpStatus.CONFLICT;
            case INTERNAL_ERROR                    -> HttpStatus.INTERNAL_SERVER_ERROR;
        };

        return ResponseEntity.status(httpStatus).body(body);
    }

    @GetMapping("/inventory")
    public Map<String, Long> inventory() {
        return Map.of("stock", service.currentStock());
    }

    @GetMapping("/stats")
    public Map<String, Long> stats() {
        return service.stats();
    }

    @PostMapping("/admin/initialise")
    public Map<String, String> initialise(@RequestBody @Valid InitialiseRequest req) {
        service.initialise(req.getStock());
        return Map.of("message", "Inventory initialised with " + req.getStock() + " units");
    }

    @PostMapping("/admin/reset")
    public Map<String, String> reset() {
        service.reset();
        return Map.of("message","Inventory reset");
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, String>> health() {
        try {
            long stock = service.currentStock();
            return ResponseEntity.ok(Map.of(
                    "status", "ok",
                    "redis", "connected",
                    "stock", String.valueOf(stock)));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("status", "error", "message", e.getMessage()));
        }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleBadArg(IllegalArgumentException e) {
        return ResponseEntity.badRequest()
                .body(Map.of("error", e.getMessage()));
    }
}
