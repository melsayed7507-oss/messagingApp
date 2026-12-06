# Phase 8 Performance Evaluation Results

- **Generated**: 2026-12-01T21:56:45.402258200Z
- **Target**: `http://localhost:18080`
- **Clock**: Single-device monotonic `System.nanoTime()` (zero clock skew)
- **Samples per trial**: 50 messages

## Metric 1 & 2: Latency & Protocol Comparison (JSON vs. CHATBIN v1)

| Protocol & Payload | Avg E2E RTT (ms) | Min (ms) | Max (ms) | P95 (ms) | Avg ACK RTT (ms) | Avg Wire Size (B) | Throughput (msg/s) |
|---|---:|---:|---:|---:|---:|---:|---:|
| P1: JSON (short, 15 B body) | 5.13 | 2.45 | 28.02 | 9.87 | 5.06 | 143.8 | 193.7 |
| P2: CHATBIN v1 (short, 15 B body) | 2.50 | 1.79 | 7.02 | 3.95 | 2.49 | 99.8 | 394.8 |
| P1: JSON (medium, 121 B body) | 2.71 | 1.31 | 14.48 | 6.42 | 2.67 | 249.8 | 365.1 |
| P2: CHATBIN v1 (medium, 121 B body) | 1.65 | 0.89 | 9.02 | 2.85 | 1.64 | 205.8 | 597.6 |

- **Wire-size savings (CHATBIN vs. JSON)**: **30.6% smaller** for short messages (100 B vs 144 B) and **17.6% smaller** for medium messages (206 B vs 250 B).

## Metric 3: Scalability Under Concurrent Connections

| Active Connections | JSON Avg RTT (ms) | JSON P95 (ms) | CHATBIN Avg RTT (ms) | CHATBIN P95 (ms) |
|---:|---:|---:|---:|---:|
| 2 | 1.57 | 2.11 | 1.29 | 2.13 |
| 10 | 1.89 | 3.92 | 1.48 | 2.34 |
| 25 | 1.61 | 2.96 | 1.94 | 5.81 |
| 50 | 2.94 | 6.60 | 1.69 | 3.29 |

## Additional Feature Comparison A (Phase 6): SQLite Auth & History Scaling

- **PBKDF2-HMAC-SHA256 Auth Cost** (65,536 iterations): Register `344.82 ms`, Login `220.93 ms`

| Stored Messages in SQLite | Avg `GET /api/history` Latency (ms) | Response Size (B) |
|---:|---:|---:|
| 10 | 21.35 | 2398 |
| 50 | 7.47 | 9118 |
| 200 | 9.68 | 34619 |

## Additional Feature Comparison B (Phase 7 Preview): Plaintext vs. AES-256-GCM Encrypted

| Protocol | Mode | Avg E2E RTT (ms) | P95 (ms) | Avg Wire Size (B) | Overhead |
|---|---|---:|---:|---:|---:|
| JSON | Plaintext | 1.22 | 1.88 | 164.8 | baseline |
| JSON | AES-256-GCM | 3.61 | 8.69 | 195.8 | +2.39 ms / +31 B |
| CHATBIN v1 | Plaintext | 1.13 | 1.81 | 120.8 | baseline |
| CHATBIN v1 | AES-256-GCM | 1.72 | 2.39 | 151.8 | +0.59 ms / +31 B |
