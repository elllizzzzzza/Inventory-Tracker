# Flash Sale Inventory Tracker — Java / Spring Boot


### Prerequisites
- Java 21+
- Maven 3.9+
- Docker (for Redis)

```bash
# 1. Start Redis
docker run -d -p 6379:6379 --name flash_redis redis:7.2-alpine

# 2. Build
mvn clean package -DskipTests

# 3. Run
java -jar target/inventory-tracker-1.0.0.jar

# 4. Seed inventory
curl -X POST http://localhost:8080/admin/initialise \
  -H "Content-Type: application/json" \
  -d '{"stock": 500}'

# 5. Buy (atomic DECR)
curl -X POST http://localhost:8080/purchase \
  -H "Content-Type: application/json" \
  -d '{"requestId": "user-42-attempt-1", "strategy": "atomic_decr"}'

# 6. Check stock
curl http://localhost:8080/inventory

# 7. View stats
curl http://localhost:8080/stats
```

---

## Running the Load Test

```bash
java -Dspring.profiles.active=loadtest \
     -jar target/inventory-tracker-1.0.0.jar
```

Expected output (1000 buyers, 500 stock):
```
  Sold:         500
  Out of stock: 500
  Lock timeout: 0
  Errors:       0
  Final stock:  0
  Wall time:    634.2 ms
  Throughput:   1,577 req/s
  p50:          0.28 ms
  p95:          0.76 ms
  p99:          1.31 ms
  Correctness checks:
    Success No overselling (sold ≤ initial_stock)
    Success Exact sell-through (sold == min(buyers, stock))
    Success Stock consistent (final == initial - sold)
    Success No duplicate order IDs
```

---

## Running Tests

```bash
# Requires Docker (Testcontainers spins up Redis automatically)
mvn test
```

---

## Strategy Decision Guide

| Situation | Recommended strategy |
|---|---|
| Pure counter (inventory, seats, tickets) | `atomic_decr` |
| Multi-key atomic update (inventory + reservation + audit) | `distributed_lock` |
| Moderate concurrency, multi-key reads | `optimistic_watch` |
| >10k rps single counter | `atomic_decr` + Redis Cluster sharding |

---

## APIs

| Method | Endpoint | Description |
|---|---|---|
| `POST` | `/purchase` | Attempt to buy one unit |
| `GET` | `/inventory` | Current stock from Redis |
| `GET` | `/stats` | Sale statistics |
| `POST` | `/admin/initialise` | Seed inventory before sale |
| `POST` | `/admin/reset` | Hard reset (testing) |
| `GET` | `/health` | Redis connectivity |

### Purchase request
```json
{
  "requestId": "user-42-attempt-1",
  "strategy": "atomic_decr"
}
```

### Purchase response
```json
{
  "status": "success",
  "orderId": "3f8a9b12-c4d1-...",
  "remainingStock": 247,
  "strategyUsed": "atomic_decr",
  "latencyMs": 0.28,
  "message": "Purchase successful"
}
```

Status values: `success` | `out_of_stock` | `duplicate` | `lock_timeout` | `internal_error`

---