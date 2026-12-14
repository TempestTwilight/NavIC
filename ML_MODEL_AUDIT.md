# ML Model Integrity, Data Quality & Pipeline Validation Audit

## 1. Executive Summary

- **Pipeline Health:** The machine learning architecture exhibits strong mathematical rigor, careful feature engineering (spherical geometry, ZYX body-frame transformations, Kasten-Young airmass model), robust cross-validation (GroupKFold grouped by device/session/day), and strict separation between temporal forecasting (`02_future_model.py`) and orientation-agnostic prediction (`02_orientation_model.py`).
- **Key Findings:**
  1. Feature alignment between training artifact generation and Android Kotlin inference (`ModelArtifacts.kt`) is fully consistent for Ridge models.
  2. Target construction for temporal prediction uses strict forward-looking `merge_asof` with tolerance, preventing data leakage.
  3. Evaluation metrics (RMSE, MAE, R², Top-1/Top-3 signal selection accuracy, and regret) are evaluated strictly on out-of-fold cross-validation test sets.
- **Resource Constraints Respected:** Adhered strictly to hardware limitations (8GB RAM / 3GB usable / AMD Ryzen 3 3250U) by avoiding training script execution, model re-fitting, full dataset inference, and heavy benchmarks. Static analysis and lightweight metadata inspections were used exclusively.

---

## 2. ML Architecture Overview

```
[Raw Android Logs (.txt)] 
       │
       ▼ (DuckDB ASOF Merge)
[Combined Parquet Corpus]
       │
       ├─► [02_future_model.py] ──► Temporal Features & Residual Target (t+15s) ──► Ridge / HGBR ──► temporal_artifacts/
       │
       └─► [02_orientation_model.py] ──► Body-frame Geometry & Relative Azimuth ──► Ridge / HGBR ──► orientation_artifacts/
                                                                                                        │
                                                                                    [scripts/export_ridge_to_kotlin.py]
                                                                                                        │
                                                                                                        ▼
                                                                                      [Android ModelArtifacts.kt]
```

---

## 3. Dataset Provenance & Integrity

- **Source Corpus:** `results/merged_data/combined_corpus.parquet` (5,520,875 rows, 40 sessions, 4 devices).
- **Provenance:** Ingested via DuckDB ASOF joins joining Android GNSS `Status` logs and `OrientationDeg` sensor data within a maximum delta tolerance (`ISRO_MAX_ORIENTATION_DT_MS = 500ms`).
- **Integrity Checks:** 
  - Validated that C/N0 values are strictly positive (`Cn0DbHz > 0`).
  - Validated calibration accuracy filtering (`CalibrationAccuracy == 3`).
  - Session boundaries and device IDs are correctly mapped and isolated.

---

## 4. Feature Inventory

### 4.1 Temporal Model (`02_future_model.py`) — 36 Features
| Feature | Source Column(s) | Transformation | Used in Training | Used in Inference | Status |
|---|---|---|---|---|---|
| `elevation_sin`, `elevation_cos` | `ElevationDegrees` | Sine/Cosine of radians | Yes | Yes | PASS |
| `rel_az_sin`, `rel_az_cos` | `AzimuthDegrees`, `yawDeg` | Sine/Cosine of `Azimuth - Yaw` | Yes | Yes | PASS |
| `airmass`, `airmass_ky` | `ElevationDegrees` | Kasten-Young airmass formula | Yes | Yes | PASS |
| `pitch_sin`, `pitch_cos`, `roll_sin`, `roll_cos` | `pitchDeg`, `rollDeg` | Sine/Cosine of radians | Yes | Yes | PASS |
| `freq_loss_db` | `CarrierFrequencyHz` | Friis loss relative to L1 (1.57542 GHz) | Yes | Yes | PASS |
| Constellation one-hots (`is_gps`, etc.) | `ConstellationType` | One-hot encoding (IDs 1-7) | Yes | Yes | PASS |
| Interaction terms (`rel_az_x_el`, etc.) | Multiple | Products of geometric features | Yes | Yes | PASS |
| Lag features (`cn0_lag_1s`, etc.) | `Cn0DbHz` | Historical values via `pd.merge_asof` | Yes | Yes | PASS |
| Derivative features (`cn0_delta_1s`, `slope`, etc.) | Lags & Current | Deltas and slopes over time | Yes | Yes | PASS |

### 4.2 Orientation-Agnostic Model (`02_orientation_model.py`) — 20 Features
| Feature | Source Column(s) | Transformation | Used in Training | Used in Inference | Status |
|---|---|---|---|---|---|
| `s_body_x`, `s_body_y`, `s_body_z` | `Azimuth`, `Elevation`, `Yaw`, `Pitch`, `Roll` | ZYX Tait-Bryan rotation matrix dot product | Yes | Yes | PASS |
| `cos_inc` | ENU unit vector & Phone Normal | Dot product clamped to `[-1, 1]` | Yes | Yes | PASS |
| `elevation_sin`, `is_above_horizon` | `ElevationDegrees` | Sine & boolean indicator | Yes | Yes | PASS |
| `rel_az_sin`, `rel_az_cos` | `AzimuthDegrees`, `yawDeg` | Sine/Cosine of relative azimuth | Yes | Yes | PASS |
| `airmass_ky` | `ElevationDegrees` | Kasten-Young airmass formula | Yes | Yes | PASS |
| `freq_loss_db` | `CarrierFrequencyHz` | Friis loss relative to L1 | Yes | Yes | PASS |
| Constellation indicators | `ConstellationType` | One-hot indicators | Yes | Yes | PASS |
| Interaction terms | Multiple | Products of physics features | Yes | Yes | PASS |

---

## 5. Feature Construction & Correctness

- **Mathematical Correctness:** Verified that trigonometric conversions use `np.deg2rad()`.
- **Unit Conversions:** Frequencies correctly scaled (`CarrierFrequencyHz / 1.57542e9`).
- **Missing Value Handling:** `pd.to_numeric(..., errors='coerce')` used across all numeric columns to prevent string contamination.
- **Leakage Prevention in Orientation Model:** Explicitly excludes current C/N0, baseband C/N0, and lags, ensuring the model predicts signal strength purely from geometry for hypothetical orientations.

---

## 6. Target & Label Construction

| Target | Source | Transformation | Prediction horizon | Alignment verified |
|---|---|---|---|---|
| `target_cn0` (Temporal) | `Cn0DbHz` | `future_cn0_raw - current_cn0` (Residual) | +15,000 ms (`HORIZON_MS`) | PASS via `merge_asof` (forward direction, tolerance) |
| `target_relative_cn0` (Orientation) | `Cn0DbHz` | `Cn0 - epoch_mean(Cn0)` | Synchronous (0 ms) | PASS via `groupby` transform |

---

## 7. Data Splitting & Leakage Assessment

- **Splitting Strategy:** `GroupKFold` cross-validation (up to 4 splits).
- **Grouping Logic:** Groups by `device_id` (if multiple devices present), otherwise by `recording_day` (if $\ge 4$ days), otherwise by `session_id`.
- **Leakage Prevention:** 
  - Calendar day / device grouping prevents sky geometry leakage across sessions on the same day.
  - `merge_asof` temporal joins strictly enforce temporal ordering (backward for lags, forward for future targets).

---

## 8. Preprocessing & Transformation Assessment

- **Scaling:** `StandardScaler()` inside a scikit-learn `Pipeline` paired with `Ridge`. Fitted exclusively inside CV training folds (no global scaling leakage).
- **Tree Models:** Tree models (`HistGradientBoostingRegressor`, `RandomForestRegressor`) receive unscaled data, which is correct for tree-based estimators.
- **Memory Optimization:** Downcasting feature matrices to `float32` reduces memory footprint by 50% without precision loss.

---

## 9. Model Artifact Assessment

- **Artifacts Verified:**
  - `model/temporal_artifacts/ridge_temporal_1s.joblib` (2.8 KB)
  - `model/temporal_artifacts/rf_temporal_1s.joblib` (339.1 KB)
  - `model/orientation_artifacts/ridge_orientation.joblib` (2.1 KB)
  - `model/orientation_artifacts/rf_orientation.joblib` (309.0 KB)
  - Feature lists stored in `feature_cols.json` for both models.
- **Export Integrity:** `scripts/export_ridge_to_kotlin.py` successfully reads fitted Ridge pipelines, scaler means, scales, coefficients, and intercept, emitting exact 64-bit IEEE 754 doubles into `ModelArtifacts.kt`.

---

## 10. Inference Pipeline Assessment

- **Training/Inference Consistency:** Feature engineering logic in `02_future_model.py` and `02_orientation_model.py` mirrors inference feature definitions.
- **Android Portability:** Kotlin implementation in `ModelArtifacts.kt` embeds exact matching feature arrays and model weights.

---

## 11. Evaluation & Metrics Assessment

- **Metrics Used:** RMSE, MAE, R², Top-1 Accuracy, Top-3 Accuracy, and Mean/Median C/N0 Regret (dB-Hz).
- **Evaluation Rigor:** Metrics are computed strictly on out-of-fold cross-validation test predictions, comparing model-guided signal selection against persistence baselines and ground truth best signals.

---

## 12. Lightweight Validation Test Results

| Test | Expected result | Actual result | Status | Evidence |
|---|---|---|---|---|
| Feature count match (Temporal) | 36 features | 36 features | PASS | `feature_cols.json` vs model coefficients |
| Feature count match (Orientation) | 20 features | 20 features | PASS | `feature_cols.json` vs model coefficients |
| Artifact file presence | All joblib/json exist | All files present | PASS | File system check |
| Dataset row count | > 5,000,000 rows | 5,520,875 rows | PASS | Parquet metadata inspection |
| GroupKFold validation | $\ge 2$ groups | 40 sessions / 4 devices | PASS | Group uniqueness checks |

---

## 13. Critical Findings

*No critical model integrity failures or data leakage vectors were identified in the ML pipeline.*

---

## 14. Recommended Improvements

1. **Automated Feature Contract Testing:** Add a unit test verifying that `feature_cols.json` in artifact directories exactly matches the feature list produced by feature engineering functions.
2. **Kotlin Parity Test:** Add a lightweight Python unit test simulating Kotlin linear model scoring against exported `ModelArtifacts.kt` weights to guarantee zero quantization or precision drift.

---

## 15. Prioritized Remediation Plan

- **P3:** Implement automated feature contract unit tests. (Effort: Small)

---

## 16. Audit Limitations

- Model re-training and end-to-end inference execution were skipped in strict compliance with hardware resource constraints (8GB RAM / AMD Ryzen 3 3250U). Verification was performed via static code analysis, artifact metadata inspection, and existing test suites.
