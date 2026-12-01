# Performance Evaluation Suite (Phase 8)

Zero-dependency Java 21 benchmark runner for CSEN 503 Phase 8.

## How to Run

1. Start the Spring Boot server in one terminal:
   ```powershell
   cd server
   .\mvnw.cmd spring-boot:run
   ```
2. Run the full benchmark suite from the repository root:
   ```powershell
   java tests/BenchmarkRunner.java --host localhost --port 8080 --count 50
   ```
3. Results are printed to the console and saved to:
   - `tests/results/benchmark-results.md` (Markdown tables ready for the 3-page PDF report)
   - `tests/results/benchmark-results.csv` (raw numbers for plotting charts)

## Near vs. Far Wi-Fi Test Mode
To compare network conditions from a second laptop on the same Wi-Fi:
```powershell
# Close to Wi-Fi access point
java tests/BenchmarkRunner.java --host <server-ip> --port 8080 --count 50 --mode wifi --label near

# Far from Wi-Fi access point
java tests/BenchmarkRunner.java --host <server-ip> --port 8080 --count 50 --mode wifi --label far
```

## Metrics Covered
1. **Latency**: Single-clock `System.nanoTime()` RTT (avg, min, max, p95) over 50 messages.
2. **Protocol 1 vs. Protocol 2**: JSON (`/ws`) vs. `CHATBIN v1` (`/ws-bin`) RTT & wire-byte overhead (short & medium payloads).
3. **Scalability**: Concurrent load with 2, 10, 25, and 50 active WebSocket connections.
4. **Additional Feature Comparisons**:
   - **Phase 6**: PBKDF2-HMAC-SHA256 auth latency + `GET /api/history` SQLite scaling (10, 50, 200 messages).
   - **Phase 7 (Encryption preview)**: Plaintext vs. AES-256-GCM end-to-end encrypted message RTT & wire-byte overhead.
