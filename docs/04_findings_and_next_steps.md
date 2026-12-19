# ISRO GNSS — Phase 4: Findings & Next Steps

**Skills used:** `gnss-ml-pipeline` (regret/feature-contract doctrine) + `omh-data-pipelines` (bounded gates) + `verification-before-completion`. No model retrained, no product logic changed; fixes are proposals only.

## Summary — what works, what fails, what looks suspicious

**Works (verified):**
- Environment healthy; `pytest tests/test_merge.py` → 4 passed (in `tests/test_merge.py`).
- Corpus intact: 5,520,875 rows / 4 devices / 40 sessions / 26 cols; no invalid C/N₀ or calibration rows; 1000-row sample no nulls, orientation sync 0–7 ms (≤500 gate).
- Ridge artifacts load; 36/20 feature widths match; finite predictions; Python↔Kotlin weight parity exact to ~1e-12 on embedded vectors; `ModelArtifacts.kt` arrays match `feature_cols.json` in order. Temporal builder wiring (36 features) is correctly aligned index-by-index.
- Offline selection signal is real: Ridge beats current-strongest persistence on held-out records — mean regret 6.90 vs 20.09 dB-Hz, Top-1 25.3% vs 3.2% (41,723 OOF epochs; random 1000-epoch subset agrees). **This is an offline forecast/selection metric, not the on-device product KPI.**

**Blocked (observed):** `03_orientation_inference.py` crashes at import (RF joblib `_loss` under sklearn 1.9.0). **Kept as reference** (uncommitted local changes; removal pending user confirmation).

**Suspicious / not-as-advertised:**
- **F1 — Android orientation builder on the old 17-feature contract (was HIGH). FIXED this session.** The builder now computes `s_body_x/y/z` (flat-tilt ZYX rotation), writes them to `out[0..2]`, shifts `cos_inc … freq_loss_x_elev` to `out[3..19]`, and delegates to `FeatureEngineering.buildOrientationFeatures` (a pure, statically testable function). A new parity test `OrientationBuilderParityTest.kt` pins the 20-feature layout (indices 0–19, including the trailing importance-weighted indices 17–19) against Python reference values. Tests: 7+9+2 passing, gradle green. On-device yaw-gain remains unverified (no emulator/device run this session), but on-device features are now the trained function.
- **F2 — Evaluation metric was mis-specified (corrected).** 6.9 dB is delta-space selection regret (oracle picks max ΔC/N₀; includes dropout epochs, ~128 candidates/epoch). 0.16 dB is a single held-out session, max-current-re-ranking policy, on 922 epochs (898 continuously tracked) — not same-satellite persistence, and unlike the multi-session LODO absolute baseline (~2.7–5.8 dB). **Neither is the product's action.**
- **F3 — Python inference CLI** (KEPT, uncommitted local changes; not force-deleted) was the only place `engineer_for_orientation` and the RF-tree path were exercised; its 7 extra intermediates + strict guard would have raised even after the RF issue. Kept as reference; nothing else imports it.
- **F4 — Hygiene:** empty `baseline_artifacts/` + legacy `02_baseline_model.py` (deleted); `03_orientation_inference.py` (KEPT — user approved removal but it has uncommitted local changes; not force-deleted); dead `src/isro_project/test.py` (gitignored, unresolved); 3 pre-existing `ty` errors in `kaggle/kaggle_train.py:61` (FIXED — `fail_with_listing` is now `-> NoReturn`); stale "46/24/17 features" comments (FIXED → 36/20); sklearn 1.6.1 (artifacts) vs 1.9.0 (venv) version warning; hardcoded `/home/tempest` paths in `experiments/README.md` (FIXED → repo-relative).

## Adopted KPI framework (user verdict — replaces the 6.9/0.16 framing)

- **Primary — realized yaw/turn gain vs maintain-heading.** Realized Δ mean C/N₀, success rate (gain > 0), predicted-vs-realized gain error, compliance rate, 95% CIs — measured on held-out days/sessions with a matched no-turn counterfactual. A before/after measurement is confounded by common-mode fading → label observational until randomized/matched no-turn controls exist.
- **Secondary — orientation directivity error.** RMSE/MAE/bias vs epoch-relative C/N₀ at observed headings. Baseline is **zero relative gain** (epoch mean), not 0.16 dB or 6.9 dB.
- **Temporal — trigger utility.** Per-satellite absolute future C/N₀ RMSE/MAE vs persistence C/N₀(t), plus degradation-trigger precision/recall/lead time and false-recommendation rate. Six-nine dB regret is not the deployment metric.
- **If satellite selection is ever added later**, report absolute future C/N₀ regret using predicted C/N₀(t)+Δ̂ vs max-current/same-satellite policy on day-grouped held-out sessions with explicit dropout expectation — still not the 6.9/0.16 numbers.
- Same-satellite/tracking persistence (C/N₀(t+15)=C/N₀(t)) is a useful forecast floor for the temporal model only; the app does not choose or persist satellites, so it is not the product KPI.

## Prioritized Fixes (propose only — apply in a separate approved task)

1. **F1 (highest, blocks deployment) — DONE this session:** fixed `buildOrientationFeatures` to the 20-feature contract (`FeatureEngineering.buildOrientationFeatures`; compute `s_body_x/y/z`, `out[0..2]`, shift the rest to `out[3..19]`) and added `OrientationBuilderParityTest` (2 cases, Python-reference values; gradle green). Remaining: on-device yaw-gain eval (item 2).
2. **On-device KPI eval:** wire `ShadowEvaluationEngine` (already tracks temporal forecast error, directivity error, turn compliance) into a held-out-day evaluation producing realized yaw/turn gain vs matched no-turn controls; report means + 95% CIs; label observational until matched controls exist.
3. **Temporal trigger validation:** measure degradation-trigger precision/recall/lead time and false-recommendation rate vs ground-truth degradation; tune the -1.5 dB / 28 dB thresholds against that evidence (currently unvalidated magic constants).
4. **Orientation directivity error** vs epoch-relative mean (baseline zero relative gain) on held-out headings.
5. **sklearn hygiene — DONE 2026-12-15:** `kaggle/requirements.txt` now pins `scikit-learn==1.9.0` (exact) to match the local env, and all joblibs were re-exported by the 2026-12-15 Kaggle run. Note: that run still trained on Kaggle's preinstalled 1.10.0 (the `>=1.9.0` pin was satisfied by it), so the pulled trees load with `InconsistentVersionWarning`; the exact pin applies from the next run onward. (Not blocking the on-device path — production uses exported Kotlin Ridge weights.)
6. **F4:** remove dead `src/isro_project/test.py`; fix 3 `ty` errors in `kaggle/kaggle_train.py:61` (`chosen.parent` on `Path | None`); replace hardcoded `/home/tempest` paths with `ISRO_*` env vars; correct stale feature-count comments.

## Tests Skipped (hardware / scope)

| Skipped | Needs |
|---------|-------|
| Retraining, CV grids, LODO rerun, experiments A–E | Kaggle or ≥16 GB RAM (`kaggle/kaggle_train.py` packages this) |
| Full 5.52M-row evaluation | ≥16 GB RAM; local cap ~4 GB / 2 min |
| Android Gradle build + instrumented/device tests | Android SDK + emulator/physical phone |
| Raw 9.47 GB log ingestion | >2 min DuckDB cap; needs explicit approval |
| Overfit-a-tiny-batch | Not applicable (Ridge/HGBR, not neural nets) |

## Open Questions

1. **Q1 — on-device KPI:** answered by user: **yaw-orientation gain** (observational until matched controls). 6.9/0.16 are offline forecast/selection metrics, not the product action.
2. **Q2 — F1 Kotlin fix + parity test:** DONE (approved + implemented this session; gradle tests green).
3. **Q3 — sklearn:** pin 1.6.x or re-export under 1.9.0. Unanswered, deprioritized (production uses Kotlin Ridge weights; matters for Kaggle/future Python inference).
4. **Q4 — deletions:** `baseline_artifacts/` + `02_baseline_model.py` (deleted). `03_orientation_inference.py` NOT force-deleted — it has uncommitted local changes (freq_loss_db reformat); kept as reference. Dead `src/isro_project/test.py` left unresolved (not explicitly approved).
