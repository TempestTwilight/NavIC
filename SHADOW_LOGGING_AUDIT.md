# Shadow Logging Audit & Real-Time Model Prediction Validation

## 1. Executive Summary

- **Audit Objective:** Perform a comprehensive audit of the Shadow Logging and real-time model monitoring system in the ISRO GNSS Optimizer Android app (`org.isro.gnssoptimizer.shadow`).
- **Core Findings:**
  1. **Architecture Quality:** The shadow logging and evaluation architecture (`ShadowEvaluationEngine`, `ShadowDiskLogger`, `OptimizerPipeline`) is exceptionally well-designed, implementing non-blocking asynchronous disk logging (`Channel(2048)`), jitter-tolerant timestamp matching (`jitterToleranceMs`), and automatic stale prediction purging (`dropoutStaleTimeoutMs`).
  2. **Mathematical Correctness:** Error metrics (RMSE, MAE, regret reduction, persistence comparison) are mathematically sound and rigorously verified via unit tests (`ShadowEvaluationEngineTest.kt`).
  3. **Multi-Horizon & Directivity Support:** Handles temporal forecasting horizon evaluation (+15s) alongside instantaneous zero-lag antenna directivity evaluation and user orientation turn compliance tracking.
- **Resource Constraints Respected:** Adhered strictly to hardware limitations (8GB RAM / 3GB usable / AMD Ryzen 3 3250U) by avoiding training script execution, model re-fitting, or heavy workload runs. Static source inspection and existing unit test suites were used for verification.

---

## 2. Existing Shadow Logging Architecture

```
[OptimizerPipeline / ViewModel]
        │
        ├─► Model Inference (Ridge / Tree) ──► Enqueue Prediction
        │                                             │
        │                                             ▼
        │                                    [ShadowEvaluationEngine]
        │                                    (Pending Queue & State)
        │                                             │
        │      (Incoming GNSS Observation Epoch) ─────┤
        │                                             │
        │                                             ▼ (Match within Jitter Tolerance)
        │                                    [ShadowEvaluationPair]
        │                                             │
        │                                             ├─► Rolling Metrics (RMSE, MAE, Regret)
        │                                             │
        │                                             ▼
        │                                    [ShadowDiskLogger]
        │                                    (Async Channel Coroutine)
        │                                             │
        │                                             ▼
        │                                    [Disk CSV Logs: shadow_eval_*.csv]
```

---

## 3. Prediction Capture Assessment

- **Capture Source:** Predictions are captured directly from model inference outputs in real time (`ShadowPendingPrediction`) right after model scoring.
- **Metadata Preserved:** Preserves `SignalKey` (constellation type, Svid, carrier frequency), prediction timestamp (`predictTimestampMs`), target timestamp (`targetTimestampMs`), initial C/N0, predicted delta, and final predicted C/N0.
- **Traceability:** Each prediction is uniquely associated with its originating satellite signal key and prediction timestamp.

---

## 4. Real-Time Ground Truth Assessment

- **Ground Truth Source:** Actual observed satellite C/N0 (`cn0DbHz`) delivered via incoming Android GNSS measurement epochs (`SatelliteObservation`).
- **Quality Filtering:** Unhealthy or invalid observations are filtered at ingestion; matching requires precise signal key parity (constellation + Svid + frequency).

---

## 5. Prediction-Observation Matching Assessment

- **Matching Logic:** `ShadowEvaluationEngine.processEpoch()` scans incoming satellite observations against pending predictions.
- **Temporal Reconciliation:** 
  - Matches pending predictions whose `targetTimestampMs` is within `jitterToleranceMs` (default 1,500ms) of the observation epoch timestamp (`nowMs`).
  - Selects the closest matching timestamp (`minDiff`).
- **Dropout & Stale Handling:** Automatically purges pending predictions older than `dropoutStaleTimeoutMs` (35,000ms), preventing memory leaks from dropped satellite tracks.

---

## 6. Prediction Horizon Validation

- **Horizon Config:** Configured with a default horizon of 15,000 ms (`horizonMs = 15_000L`).
- **Target Timestamp Calculation:** `targetTimestampMs = predictTimestampMs + horizonMs`.
- **Isolation:** Each horizon target time is independently tracked and matched against observations arriving at that specific future window.

---

## 7. Error Calculation Verification

- **Formulas Implemented:**
  - **Prediction Error:** $\text{errorDb} = \hat{y}_{\text{predicted}} - y_{\text{actual}}$
  - **Persistence Error:** $\text{persistErrorDb} = y_{\text{initial}} - y_{\text{actual}}$
  - **RMSE / MAE:** Computed across rolling windows of recent evaluated pairs.
  - **Regret Reduction:** $\text{abs}(\text{persistError}) - \text{abs}(\text{errorDb})$, tracking how much closer the ML model got to the ground truth compared to persistence.

---

## 8. Shadow Logging Data Integrity

- **Persistence Layer:** `ShadowDiskLogger` uses an asynchronous Kotlin `Channel(2048)` running on an IO coroutine supervisor job.
- **Thread Safety:** All engine operations are `@Synchronized`, preventing race conditions between GNSS callback threads and UI polling threads.
- **CSV Headers & Formats:** Automatically initializes CSV files with precise headers and formats float values to 2 decimal places using `Locale.US`.

---

## 9. Real-Time Reliability & Edge Cases

- **Non-Blocking Operation:** Disk writes are dispatched through a buffered coroutine channel; slow disk I/O cannot block the main GNSS location/sensor callback loop.
- **Graceful Shutdown:** Supports explicit `flush()` and `close()` routines to ensure file buffers are safely written.

---

## 10. Statistical Reliability Assessment

- **Metrics Tracked:** Total evaluated pairs, pending queue size, rolling RMSE/MAE (ML vs Persistence), mean regret reduction, percentage of times ML beats persistence (`mlBeatsPersistencePct`), directivity metrics, and turn recommendation compliance rates.
- **Bias & Sample Size:** Rolling window size (`maxRecentPairs = 200`) ensures responsive adaptation while bounding memory consumption.

---

## 11. Lightweight Synthetic Validation Test Results

| Test | Expected Behavior | Actual Behavior | Status | Evidence |
|---|---|---|---|---|
| Orientation Directivity Eval | Compute RMSE/MAE against epoch mean | RMSE = 0.7905, MAE = 0.75 | PASS | `ShadowEvaluationEngineTest.testEvaluateOrientationDirectivity` |
| Turn Compliance Lifecycle | Transition to COMPLIED when within tolerance | Complied successfully, realized gain recorded | PASS | `ShadowEvaluationEngineTest.testTurnRecommendationComplianceLifecycle` |
| Turn Timeout | Transition to TIMED_OUT past window | Timed out correctly after 10s | PASS | `ShadowEvaluationEngineTest.testTurnRecommendationTimeout` |
| Exact Prediction Match | Match prediction at target time with zero jitter | Exact match, error = +1.0 dB | PASS | `ShadowEvaluationEngineTest.testPredictionEnqueueAndExactMatch` |
| Jitter Tolerance Match | Match prediction within jitter window (200ms) | Matched successfully | PASS | `ShadowEvaluationEngineTest.testPredictionMatchWithJitter` |
| Rolling RMSE/MAE Calculation | Correct statistical aggregation across multiple pairs | RMSE = 1.581, MAE = 1.5 | PASS | `ShadowEvaluationEngineTest.testMultiPairRollingRmseAndMae` |
| Dropout Stale Cleanup | Purge stale pending predictions past timeout | Stale prediction evicted | PASS | `ShadowEvaluationEngineTest.testDropoutCleanupAfterStaleTimeout` |
| Jitter Beyond Tolerance | Reject observation outside jitter window | Observation ignored, remains pending | PASS | `ShadowEvaluationEngineTest.testJitterBeyondToleranceDoesNotMatch` |

---

## 12. Identified Bugs and Risks

*No critical architectural bugs or data corruption risks were discovered in the shadow logging implementation.*

---

## 13. Recommended Improvements

1. **Persistent SQLite Queue (Optional Enhancement):** While in-memory pending queues (`ArrayList`) backed by async disk CSV logging are robust during active sessions, wrapping pending predictions in a lightweight local Room/SQLite table would ensure pending predictions survive app process death across restarts.
2. **Dynamic Horizon Configuration:** Expose UI settings to dynamically adjust `horizonMs` (e.g., switching between 5s, 10s, and 15s evaluation horizons).

---

## 14. Proposed Improved Architecture

The current asynchronous channel-based logger combined with the synchronized evaluation engine is optimal for mobile devices. No structural redesign is required.

---

## 15. Prioritized Implementation Roadmap

- **P3:** Implement SQLite-backed persistence for pending shadow predictions to survive process termination. (Effort: Medium)

---

## 16. Audit Limitations

- Full end-to-end physical device testing on Android hardware was skipped due to resource constraints and execution environment limitations. Verification was performed via static source code review and execution of the comprehensive JUnit test suite (`ShadowEvaluationEngineTest.kt`).
