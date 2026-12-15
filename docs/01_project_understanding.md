# ISRO GNSS Project — Phase 1: Project Understanding

> **Superseded/updated (2026-12-15):** legacy `02_baseline_model.py` and empty `baseline_artifacts/` were removed by user approval. `03_orientation_inference.py` is KEPT (it has uncommitted local changes; I did not force-delete). The live paths are `02_future_model.py` / `02_orientation_model.py` + exported Kotlin artifacts; current product KPI is yaw-orientation gain (see `docs/04`).

## What the Project Does & Why It Exists

**Problem:** Smartphone GNSS signal quality (C/N₀) varies significantly with phone orientation relative to visible satellites. When signal degrades, users lose positioning accuracy.

**Goal:** An **offline Android application** that continuously monitors GNSS signal strength and, when degradation is forecast, recommends a phone **orientation** that maximizes received satellite signal power.

**Intended Users:** Android developers and researchers building GNSS optimization tools; eventual end-users with supported phones.

**Scope:** Two ML models trained on 95 Android GNSS-Logger recordings (9.47 GB) from 4 phone platforms, condensed into a 5.52M-row merged corpus. Models exported to Kotlin for on-device inference.

---

## Model Types, Inputs, Outputs & End-to-End Data Flow

### Two Models, Two Distinct Contracts

| Aspect | Temporal Model (`02_future_model.py`) | Orientation Model (`02_orientation_model.py`) |
|--------|----------------------------------------|-----------------------------------------------|
| **Task** | Forecast ΔC/N₀ = C/N₀(t+15s) − C/N₀(t) | Predict C/N₀ from satellite geometry for hypothetical yaw |
| **Features** | 36 (geometry + C/N₀ history + constellation + attitude) | 20 (3D body-frame vectors + incidence + airmass + frequency + constellation) |
| **Current C/N₀** | **INPUT** (legitimate for forecasting) | **EXCLUDED** (unknown for candidate yaw) |
| **C/N₀ Lags/Deltas** | **INPUT** (momentum/reversion signals) | **EXCLUDED** (current-state leakage) |
| **Pitch/Roll** | **INPUT** (known at time t) | **EXCLUDED** (inference assumes flat tilt) |
| **Target** | Residual ΔC/N₀ at +15s horizon | Epoch-relative C/N₀ (centered by epoch mean) |
| **CV RMSE** | 4.69 dB-Hz | 6.05–6.15 dB-Hz |
| **CV R²** | 0.37 | 0.22–0.24 |

### End-to-End Pipeline

```
Raw Android Logs (.txt) 
    │
    ▼ DuckDB ASOF Merge (01_merge_sessions.py)
Combined Corpus (5.52M rows, 40 sessions, 4 devices)
    │
    ├─► Temporal Features (36) ──► Ridge / HistGB ──► temporal_artifacts/
    │
    └─► Orientation Features (20) ──► Ridge / HistGB ──► orientation_artifacts/
                                              │
                                              ▼ scripts/export_ridge_to_kotlin.py
                                       ModelArtifacts.kt (Android)
```

### Key Features

**Temporal (36):** Elevation/relative-azimuth sin/cos, Kasten-Young airmass, pitch/roll sin/cos, frequency loss, constellation one-hots, interactions; C/N₀ lags (1/2/5/10s), deltas, slopes; elevation/azimuth lags & deltas; current C/N₀ & baseband C/N₀.

**Orientation (20):** 3D body-frame vectors (s_body_x/y/z), cos_inc, cos_inc×airmass, elevation_sin, is_above_horizon, rel_az sin/cos, airmass_ky, freq_loss_db, constellation one-hots, rel_az×el, freq_loss×elev.

---

## Training & Evaluation (What's Visible)

- **Data:** `results/merged_data/combined_corpus.parquet` (5.52M rows, 4 devices: OnePlus CPH2401, Samsung SM-M146B, OnePlus CPH2487, OPPO CPH2325)
- **Filtering:** C/N₀ > 0, CalibrationAccuracy == 3, valid orientation
- **Cross-Validation:** GroupKFold — by `device_id` (LODO) if multiple devices, else by `recording_day` (≥4 days), else by `session_id`
- **Models:** Ridge (α=10.0, with StandardScaler in Pipeline) + HistGradientBoostingRegressor (max_iter=80, max_depth=8, min_samples_leaf=30)
- **Memory Optimization:** Feature matrices downcast to float32; tree models trained on max 100k subsampled rows
- **Metrics:** RMSE, MAE, R², Top-1/Top-3 selection accuracy, mean/median regret (dB-Hz) vs persistence baseline
- **Export:** `scripts/export_ridge_to_kotlin.py` emits exact 64-bit doubles into `ModelArtifacts.kt`; parity verified by `scripts/verify_python_kotlin_parity.py`

### Experiment Results (Summary from EXPERIMENT_RESULTS_REPORT.md)

| Experiment | Result | Decision |
|------------|--------|----------|
| A — Ridge baseline | RMSE 4.78, R² 0.345; regret 20.09→6.90 dB-Hz, Top-1 3.16→25.29% | **Keep** |
| A — HistGB | RMSE 4.66, R² 0.378; regret 6.52 dB-Hz, Top-1 27.52% | **Keep (best)** |
| B — Hurdle (fading) | AUC 0.67–0.75, fading RMSE −2.1–3.1 dB-Hz | Rejected — overhead not justified |
| C — LTR | Top-1 collapsed to 4.4% (OPPO) | Rejected — epoch-delta kills geometry signal |
| D — LODO generalization | <0.0002 dB-Hz regret delta across devices | Confirmed — delta target generalizes zero-shot |
| E — Survival utility | ±0.01 dB-Hz delta; worse on 3/4 devices | Rejected — fading is non-absorbing |

**Final Recommendation:** Deploy Ridge Regression — matches tree performance with minimal CPU latency, zero tree memory footprint, straightforward Kotlin transposition.

---

## Assumptions, Dependencies & Unclear Items

### Hardware / Resource Constraints (Strict)
- 8 GB RAM total (~5 GB usable), AMD Ryzen 3 3250U (2C/4T), Vega 3 iGPU
- **No CUDA** — CPU only
- Stay under ~4 GB RAM at any time
- Cap commands at ~2 minutes

### Dependencies (from pyproject.toml)
- duckdb≥2.0.0, pandas≥3.0.5, numpy≥2.5.2, scikit-learn≥1.9.0, pyarrow≥26.0.0, joblib, matplotlib, seaborn
- Dev: pytest≥9.2.0, ty≥0.0.101, ruff, ipykernel, jupyter
- Python ≥3.14 (note: 3.14 is pre-release; likely means 3.12+)

### Key Assumptions
1. **Epoch spacing ~1 second** — used for lag/target time calculations
2. **Orientation sync tolerance ≤500ms** — ASOF join between Status and OrientationDeg
3. **Device hardware gain absorbed by epoch-relative target** — C/N₀ centered per (session, epoch)
3. **Inference assumes flat phone (pitch=roll=0)** for candidate yaw evaluation — training excludes pitch/roll to match
4. **No survival weighting** — fading events in handheld GNSS are non-absorbing (satellites recover as user moves)
5. **Android sensor convention:** ZYX Tait-Bryan Euler angles (yaw-pitch-roll)

### Unclear / Undocumented
- Exact Python version requirement (3.14 vs 3.12)
- Whether `02_baseline_model.py` is deprecated (it predicts absolute C/N₀, not residual)
- How `tilt_angle` column is produced (referenced in temporal model but not in orientation model)
- Whether test data in `data/test/` is used for any automated validation
- CI/CD pipeline — no GitHub Actions or Gradle test tasks found for Python tests

---

## File/Artifact Map (Key Items)

| Path | Purpose |
|------|---------|
| `src/isro_project/config.py` | Kaggle-compatible paths via env vars |
| `src/isro_project/01_merge_sessions.py` | DuckDB ASOF merge → combined_corpus.parquet |
| `src/isro_project/02_future_model.py` | Temporal model training (main) |
| `src/isro_project/02_baseline_model.py` | Legacy absolute-target model |
| `src/isro_project/02_orientation_model.py` | Orientation model training |
| `src/isro_project/03_orientation_inference.py` | Python inference for candidate yaw |
| `scripts/export_ridge_to_kotlin.py` | Ridge → ModelArtifacts.kt export |
| `scripts/verify_python_kotlin_parity.py` | Numerical parity check |
| `kaggle/kaggle_train.py` | Cloud training entry point |
| `model/temporal_artifacts/` | Ridge/HGBR joblib + feature_cols + CV + selection |
| `model/orientation_artifacts/` | Ridge/HGBR joblib + feature_cols + CV |
| `android/app/src/main/java/org/isro/gnssoptimizer/model/` | Kotlin FeatureEngineering, RidgeModel, ModelArtifacts |
| `android/app/src/main/java/org/isro/gnssoptimizer/pipeline/OptimizerPipeline.kt` | Android inference orchestration |
| `tests/test_merge.py` | Unit tests for merge logic |
| `experiments/*/train.py` | Experiments A-E (run on high-spec/Kaggle) |