# ISRO GNSS — Phase 3: Test Results

**Skills used:** `gnss-ml-pipeline` (regret metric, feature contracts, LODO), `omh-data-pipelines` (bounded DuckDB sample + quality gates), `verification-before-completion` (evidence before claims). CPU-only, seeds fixed (`42`), sample ≤1,000 rows, scripts only in `scratch/`. No existing code/model files modified.

## Results Table

RAM = peak RSS where the script self-reported (`resource.ru_maxrss`); `n/m` = not separately instrumented. All commands stayed far under the 4 GB cap; none hit the 2-minute timeout.

| Test | Result | Time | Peak RAM |
|------|--------|------|----------|
| T1 env/imports | **PASS** — Python 3.14.4, sklearn 1.9.0, duckdb 2.0.0, pandas 3.0.5, numpy 2.5.2, pyarrow 26.0.0, joblib 1.6.0 | <10 s | n/m |
| T2 existing unit tests | **PASS** — `pytest tests/test_merge.py`: 4 passed | 1.08 s | n/m |
| T3 artifact inventory | **PASS with note** — temporal Ridge 2.8 KB / HGB 340 KB; orientation Ridge 2.1 KB / HGB 309 KB; feature JSON 36/20; `baseline_artifacts/` empty (legacy) | <1 s | n/m |
| T4 Ridge load + metadata | **PASS (warnings)** — both pipelines load; `n_features_in_` 36/20; scaler/coef/intercept lengths match; params 109 / 61. `InconsistentVersionWarning`: pickled with sklearn 1.6.1, runtime 1.9.0 | ~1.4 s | 188 MB |
| T5 feature-list parity (JSON↔Kotlin) | **PASS** — `TEMPORAL_FEATURES` 36==36 and `ORIENTATION_FEATURES` 20==20, exact ordered equality with `feature_cols.json` | <10 s | n/m |
| T6 forward pass + latency | **PASS** — batch 16 finite; temporal ~25–37 µs/sample, orientation ~25 µs/sample (this 2-core x86 CPU; not the phone's ARM figure) | included T4 | 188 MB |
| T7 shape/dtype edge cases | **PASS (behavior noted)** — wrong width (35/37, 19/21) and NaN raise `ValueError`; all-zero vector predicts finite but out-of-distribution values (20.15 temporal, 67.06 orientation) | included T4 | 188 MB |
| T8 corpus schema/counts | **PASS** — 26 cols, all required present; **5,520,875 rows, 4 devices, 40 sessions**; 0 non-positive C/N₀; 0 `CalibrationAccuracy≠3`; DuckDB `memory_limit=2GB`, threads=2 | 0.1 s | 175 MB |
| T9 1000-row quality sample | **PASS (subset)** — no nulls in key cols; C/N₀ 5.8–51.9 all >0; elev 0–87°, az 0–359°; `orientation_dt_ms` 0–7 ms (≤500 gate); calib all 3; `s_body_*` within [-1,1] | 0.3 s | 228 MB |
| T10 subset selection regret | **PASS directionally, metric caveat (F2)** — see table below; Ridge beats persistence on the random 1000-epoch subset and full OOF records | 0.1 s | 242 MB |
| T11 orientation inference smoke | **FAIL/BLOCKED (observed)** — `python -m isro_project.03_orientation_inference` crashes at import loading `rf_orientation.joblib`: `ModuleNotFoundError: No module named '_loss'`. RF loads eagerly even with `--model ridge`. Second, static blocker: `engineer_for_orientation` builds 27 keys vs 20 expected; the strict guard raises on 7 extra intermediate keys (see F3). Ridge joblib itself loads/predicts (T4/T6) | <5 s | n/m |
| T12 Kotlin parity vectors | **PASS** — `verify_python_kotlin_parity.py`: temporal max abs diff 2.7e-12, orientation 3.1e-12 (Kotlin assert delta 1e-4). Tests arithmetic on hardcoded vectors, **not** the Kotlin feature builder (see F1) | <10 s | n/m |
| T13 param count / footprint | **PASS** — temporal Ridge 109 params, orientation 61; Ridge joblibs <3 KB each; whole `model/` ~1.5 MB; `ModelArtifacts.kt` 266 lines / 7.2 KB | derived | ~0 |
| T14 lint gates | **ruff PASS** (`All checks passed!`, exit 0). **ty FAIL** exit 1: 3 pre-existing errors, all `kaggle/kaggle_train.py:61` — `chosen.parent` on `Path | None`. New `scratch/` helpers are clean after fixes | ~seconds each | n/m |

## T9 Subset Data Quality (1000 rows, random hash sample — subset estimate only)

- Device mix: OnePlus CPH2401 490, samsung SM-M146B 395, OnePlus CPH2487 82, OPPO CPH2325 33 (mirrors full-corpus shares).
- Constellation mix: Beidou 373, GPS 239, Galileo 229, GLONASS 97, NavIC 35, QZSS 23, SBAS 4.
- No missing values in signal-id, time, C/N₀, geometry, orientation, or body-vector columns. Orientation join is much tighter than the allowed 500 ms (observed max 7 ms).

## T10 Selection Regret — Subset vs Full Out-of-Fold Records

Source: `model/temporal_artifacts/selection_results.parquet` (per-epoch **out-of-fold** CV predictions already produced by `02_future_model.py`; read as records, no retraining). "Regret" = dB-Hz gap to the best candidate; lower is better. **These are subset/OOF estimates, not a fresh full-dataset run.**

| Slice | Epochs | Ridge regret | Persistence regret | Ridge Top-1 | Persist Top-1 | Ridge Top-3 | Persist Top-3 |
|-------|-------:|-------------:|-------------------:|------------:|--------------:|------------:|--------------:|
| Random subset (seed 42, all 4 devices/folds) | 1,000 | 6.888 | 19.570 | 25.10% | 2.90% | 47.70% | 7.70% |
| Full OOF records | 41,723 | 6.901 | 20.094 | 25.29% | 3.16% | 47.23% | 7.83% |

**KPI reality check (user verdict):** the T10 numbers above are **offline delta-space selection metrics, not the on-device product KPI**. The app does not select satellites — `OptimizerPipeline.processEpoch` uses the temporal model only as a degradation trigger and the orientation model only to score candidate yaws. Primary KPI is **realized yaw/turn gain vs maintain-heading** (see `docs/04`); these regret figures are context, not the deployment win.

Tree model on the same subset: regret 6.237, Top-1 28.0%. Mean candidates per epoch ~126–128 (multi-frequency rows per satellite). Subset closely matches full OOF, so the sample is representative of this artifact. **Caveat:** these are *delta-space* regrets — see F2; they are not the same metric as the absolute-future-C/N₀ LODO table in the experiment report.

## Issues Found, Ranked

1. **F1 — High (Android correctness, statically confirmed):** Kotlin orientation feature builder is on the old 17-feature contract. `OptimizerPipeline.buildOrientationFeatures` writes `out[0..16]` and never computes `s_body_x/y/z`; the exported model is 20 features with `s_body_*` at indices 0–2. All 17 values are shifted by 3 and indices 17–19 stay 0.0, so on-device orientation predictions are not the trained function. Temporal builder (36) is correctly aligned. Not executed on Android (no Gradle build). Evidence: `scratch/check_android_orientation_contract.py`, `OptimizerPipeline.kt:419-485`, `ModelArtifacts.kt:173-265`.
2. **F2 — Medium (metric/reporting consistency):** Three different "persistence/regret" baselines coexist — delta-space OOF (20.09→6.90 dB, includes dropout), absolute future C/N₀ LODO (e.g. OPPO 5.82→3.47 dB), and continuously-tracked same-satellite persistence (0.16 dB, 92.3% Top-1). Headline "9× / 13 dB" is sensitive to which definition and epoch set is used.
3. **F3 — Medium (Python inference blocked):** `03_orientation_inference.py` eager-loads the RF joblib that fails under sklearn 1.9.0 (`_loss`); and its `engineer_for_orientation` guard raises on 7 extra intermediate keys even after that is resolved. Ridge path and exported Kotlin weights are unaffected.
4. **F4 — Low (hygiene):** empty `baseline_artifacts/` + legacy `02_baseline_model.py`; dead `src/isro_project/test.py` (hardcoded `/kaggle` path); stale "46/24/17 features" comments; 3 pre-existing `ty` errors in `kaggle/kaggle_train.py:61`; sklearn 1.6.1 vs 1.9.0 version warning; hardcoded `/home/tempest` paths in `experiments/README.md`.
