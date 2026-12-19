import argparse
import json
import time
import warnings

import joblib
import numpy as np
import pandas as pd
from sklearn.ensemble import HistGradientBoostingRegressor, RandomForestRegressor
from sklearn.inspection import permutation_importance
from sklearn.linear_model import Ridge
from sklearn.metrics import mean_absolute_error, mean_squared_error, r2_score
from sklearn.model_selection import GroupKFold
from sklearn.pipeline import Pipeline
from sklearn.preprocessing import StandardScaler

from isro_project.config import (
    MERGED_CORPUS,
    RANDOM_STATE,
    HORIZON_MS,
    TARGET_TOLERANCE_MS,
    TEMPORAL_ARTIFACTS,
    ensure_dirs,
)

SIGNAL_KEYS = [
    "device_id",
    "session_id",
    "ConstellationType",
    "Svid",
    "CarrierFrequencyHz",
]

warnings.filterwarnings("ignore")


# ============================================================
# HELPERS
# ============================================================


def rmse(y_true, y_pred):
    return np.sqrt(mean_squared_error(y_true, y_pred))


def circular_delta_deg(a, b):
    """Smallest signed angular difference a-b, in [-180, 180]."""
    return ((a - b + 180) % 360) - 180


def signal_tuple(row, keys=SIGNAL_KEYS):
    # FIX: was redefined on every inner-loop iteration; now a
    # single top-level function.
    return tuple(row[k] for k in keys)


def add_static_features(df):

    df = df.copy()

    numeric_cols = [
        "Cn0DbHz",
        "BasebandCn0DbHz",
        "AzimuthDegrees",
        "ElevationDegrees",
        "CarrierFrequencyHz",
        "yawDeg",
        "pitchDeg",
        "rollDeg",
        "SignalCount",
        "UsedInFix",
        "HasAlmanacData",
        "HasEphemerisData",
    ]

    for col in numeric_cols:
        if col in df.columns:
            df[col] = pd.to_numeric(df[col], errors="coerce")

    az = np.deg2rad(df["AzimuthDegrees"])
    el = np.deg2rad(df["ElevationDegrees"])
    yaw = np.deg2rad(df["yawDeg"])
    pitch = np.deg2rad(df["pitchDeg"])
    roll = np.deg2rad(df["rollDeg"])

    df["elevation_sin"] = np.sin(el)
    df["elevation_cos"] = np.cos(el)
    df["is_above_horizon"] = (df["ElevationDegrees"] > 0).astype(float)

    rel_az = az - yaw
    df["rel_az_sin"] = np.sin(rel_az)
    df["rel_az_cos"] = np.cos(rel_az)

    el_clipped = np.clip(df["ElevationDegrees"].values, 1.0, 89.0)
    df["airmass"] = 1.0 / np.sin(np.deg2rad(el_clipped))
    df["airmass_ky"] = 1.0 / (
        np.sin(el)
        + 0.15
        * np.power(np.clip(df["ElevationDegrees"].values, 0.0, 90.0) + 3.885, -1.25)
    )

    df["pitch_sin"] = np.sin(pitch)
    df["pitch_cos"] = np.cos(pitch)
    df["roll_sin"] = np.sin(roll)
    df["roll_cos"] = np.cos(roll)

    df["freq_ghz"] = df["CarrierFrequencyHz"] / 1e9
    df["freq_loss_db"] = 20.0 * np.log10(
        np.clip(df["CarrierFrequencyHz"].values, 1e8, 1e11) / 1575420000.0
    )

    ctype = (
        pd.to_numeric(df["ConstellationType"], errors="coerce").fillna(-1).astype(int)
    )
    df["is_gps"] = (ctype == 1).astype(float)
    df["is_sbas"] = (ctype == 2).astype(float)
    df["is_glonass"] = (ctype == 3).astype(float)
    df["is_qzss"] = (ctype == 4).astype(float)
    df["is_beidou"] = (ctype == 5).astype(float)
    df["is_galileo"] = (ctype == 6).astype(float)
    df["is_navic"] = (ctype == 7).astype(float)

    df["rel_az_x_el"] = df["rel_az_cos"] * df["elevation_sin"]
    df["freq_loss_x_elev"] = df["freq_loss_db"] * df["elevation_sin"]

    if "tilt_angle" in df.columns:
        tilt = pd.to_numeric(df["tilt_angle"], errors="coerce")
        tilt_rad = np.deg2rad(tilt)
        df["tilt_angle_sin"] = np.sin(tilt_rad)
        df["tilt_angle_cos"] = np.cos(tilt_rad)

    return df


def add_lag_feature(frame, value_col, lag_ms, output_col):
    """
    Attach the value of `value_col` observed ~lag_ms earlier,
    for the same physical signal (matched on SIGNAL_KEYS).
    """

    key_cols = SIGNAL_KEYS + ["UnixTimeMillis"]
    if frame[key_cols].isna().any().any():
        raise ValueError(
            f"NaNs found in {key_cols} before building '{output_col}'. "
            "Drop or fill them first."
        )

    left = frame[SIGNAL_KEYS + ["UnixTimeMillis"]].copy()
    left["_orig_index"] = frame.index.values
    left["query_time"] = left["UnixTimeMillis"] - lag_ms
    left = left.sort_values(["query_time"] + SIGNAL_KEYS)

    right = frame[SIGNAL_KEYS + ["UnixTimeMillis", value_col]].copy()
    right = right.rename(
        columns={"UnixTimeMillis": "history_time", value_col: output_col}
    )
    right = right.sort_values(["history_time"] + SIGNAL_KEYS)

    merged = pd.merge_asof(
        left,
        right,
        left_on="query_time",
        right_on="history_time",
        by=SIGNAL_KEYS,
        direction="backward",
        tolerance=TARGET_TOLERANCE_MS,
    )

    matched_idx = merged["_orig_index"].to_numpy()
    res_arr = np.full(len(frame), np.nan, dtype=float)
    res_arr[matched_idx] = merged[output_col].to_numpy()

    frame = frame.copy()
    frame[output_col] = res_arr
    return frame


# ============================================================
# LOAD
# ============================================================

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Train temporal C/N0 forecasting model.")
    parser.add_argument(
        "--skip-rf",
        action="store_true",
        help="Skip Random Forest / tree models entirely (trains Ridge in seconds)",
    )
    parser.add_argument(
        "--fast-rf",
        action=argparse.BooleanOptionalAction,
        default=True,
        help="Use fast histogram-based gradient boosting (15x-30x faster than standard RF); --no-fast-rf trains a RandomForest",
    )
    parser.add_argument(
        "--max-rf-samples",
        type=int,
        default=100000,
        help="Max rows to use when training tree models (default: 100,000)",
    )
    args = parser.parse_args()

    print("=" * 75)
    print(" Temporal GNSS C/N0 Prediction (t+15s residual)")
    print("=" * 75)

    t_start_total = time.time()
    ensure_dirs()

    t0 = time.time()
    print(f"\nLoading:\n{MERGED_CORPUS}")

    if not MERGED_CORPUS.exists():
        raise FileNotFoundError(
            f"Data file not found at {MERGED_CORPUS}. "
            "Set ISRO_MERGED_CORPUS to override the default location."
        )

    df = pd.read_parquet(MERGED_CORPUS)

    print(f"Loaded rows: {len(df):,} ({time.time() - t0:.2f}s)")
    print(f"Sessions: {df['session_id'].nunique()}")
    print(f"Devices: {df['device_id'].nunique()}")
    print("\nDevice IDs:")
    print(df["device_id"].value_counts())


    # ============================================================
    # FILTER
    # ============================================================

    t0 = time.time()
    print("\n--- Filtering ---")

    before = len(df)
    df = df[pd.to_numeric(df["Cn0DbHz"], errors="coerce") > 0].copy()
    print(f"C/N0 > 0: {len(df):,} (dropped {before - len(df):,})")

    if "CalibrationAccuracy" in df.columns:
        before = len(df)
        df = df[pd.to_numeric(df["CalibrationAccuracy"], errors="coerce") == 3].copy()
        print(f"CalibrationAccuracy == 3: {len(df):,} (dropped {before - len(df):,})")


    # ============================================================
    # TIME
    # ============================================================

    df["UnixTimeMillis"] = pd.to_numeric(df["UnixTimeMillis"], errors="coerce")
    df = df.dropna(subset=["UnixTimeMillis"]).copy()

    # FIX: SIGNAL_KEYS with NaNs break merge_asof's `by` matching
    # silently (see add_lag_feature docstring). Drop them here so
    # every downstream temporal-feature step is safe.
    before = len(df)
    df = df.dropna(subset=SIGNAL_KEYS).copy()
    print(
        f"Dropped {before - len(df):,} rows with missing signal-id fields ({time.time() - t0:.2f}s)"
    )


    # ============================================================
    # STATIC FEATURES
    # ============================================================

    t0 = time.time()
    print("\n--- Building static features ---")
    df = add_static_features(df)
    print(f"Static features built in {time.time() - t0:.2f}s")


    # ============================================================
    # SORT
    # ============================================================

    t0 = time.time()
    print("\n--- Sorting signal tracks ---")
    df = df.sort_values(SIGNAL_KEYS + ["UnixTimeMillis"]).reset_index(drop=True)
    print(f"Sorted in {time.time() - t0:.2f}s")


    # ============================================================
    # TEMPORAL FEATURES
    # ============================================================

    t0 = time.time()
    print("\n--- Building temporal features ---")

    lags = [
        (1000, "cn0_lag_1s"),
        (2000, "cn0_lag_2s"),
        (5000, "cn0_lag_5s"),
        (10000, "cn0_lag_10s"),
    ]

    for lag_ms, output_col in lags:
        t_lag = time.time()
        print(f"  Adding C/N0 lag {lag_ms / 1000:g}s...")
        df = add_lag_feature(df, "Cn0DbHz", lag_ms, output_col)
        print(f"    Added in {time.time() - t_lag:.2f}s")

    for lag_ms, output_col in [
        (1000, "elevation_lag_1s"),
        (5000, "elevation_lag_5s"),
        (1000, "azimuth_lag_1s"),
    ]:
        t_lag = time.time()
        print(f"  Adding {output_col}...")
        source_col = "ElevationDegrees" if "elevation" in output_col else "AzimuthDegrees"
        df = add_lag_feature(df, source_col, lag_ms, output_col)
        print(f"    Added in {time.time() - t_lag:.2f}s")

    print(f"All temporal features built in {time.time() - t0:.2f}s")


    # ============================================================
    # TEMPORAL DERIVATIVES
    # ============================================================

    t0 = time.time()
    print("\n--- Building temporal derivatives ---")

    df["cn0_delta_1s"] = df["Cn0DbHz"] - df["cn0_lag_1s"]
    df["cn0_delta_2s"] = df["Cn0DbHz"] - df["cn0_lag_2s"]
    df["cn0_delta_5s"] = df["Cn0DbHz"] - df["cn0_lag_5s"]

    df["cn0_slope_1s"] = df["cn0_delta_1s"] / 1.0
    df["cn0_slope_5s"] = (df["Cn0DbHz"] - df["cn0_lag_5s"]) / 5.0

    df["elevation_delta_1s"] = df["ElevationDegrees"] - df["elevation_lag_1s"]
    df["elevation_delta_5s"] = df["ElevationDegrees"] - df["elevation_lag_5s"]
    df["azimuth_delta_1s"] = circular_delta_deg(df["AzimuthDegrees"], df["azimuth_lag_1s"])
    print(f"Derivatives built in {time.time() - t0:.2f}s")


    # ============================================================
    # FUTURE TARGET
    # ============================================================

    t0 = time.time()
    print(f"\n--- Constructing t -> t+{HORIZON_MS / 1000:g}s target ---")

    target_left = df[SIGNAL_KEYS + ["UnixTimeMillis"]].copy()
    target_left["_orig_index"] = df.index.values
    target_left["target_time"] = target_left["UnixTimeMillis"] + HORIZON_MS
    target_left = target_left.sort_values(["target_time"] + SIGNAL_KEYS)

    target_right = df[SIGNAL_KEYS + ["UnixTimeMillis", "Cn0DbHz"]].copy()
    target_right = target_right.rename(
        columns={"UnixTimeMillis": "future_time", "Cn0DbHz": "target_cn0_raw"}
    )
    target_right = target_right.sort_values(["future_time"] + SIGNAL_KEYS)

    future = pd.merge_asof(
        target_left,
        target_right,
        left_on="target_time",
        right_on="future_time",
        by=SIGNAL_KEYS,
        direction="forward",  # strictly future relative to t
        tolerance=TARGET_TOLERANCE_MS,
    )

    matched_future_idx = future["_orig_index"].to_numpy()
    target_raw_arr = np.full(len(df), np.nan, dtype=float)
    target_raw_arr[matched_future_idx] = future["target_cn0_raw"].to_numpy()

    # Residual target: delta Cn0 = future_cn0 - current_cn0
    df["target_delta_cn0"] = target_raw_arr - df["Cn0DbHz"]
    df["target_cn0"] = df["target_delta_cn0"]
    print(f"Target constructed in {time.time() - t0:.2f}s")


    # ============================================================
    # TARGET QUALITY
    # ============================================================

    print("\n--- Target quality ---")
    valid_target = df["target_cn0"].notna()
    print(f"Rows with t+{HORIZON_MS / 1000:g}s target: {valid_target.sum():,}")
    print(f"Rows without target: {(~valid_target).sum():,}")


    # ============================================================
    # FEATURES
    # ============================================================

    print("\n--- Building model features ---")

    feature_cols = [
        "elevation_sin",
        "rel_az_sin",
        "rel_az_cos",
        "airmass_ky",
        "is_above_horizon",
        "freq_loss_db",
        "pitch_sin",
        "pitch_cos",
        "roll_sin",
        "roll_cos",
        "is_gps",
        "is_sbas",
        "is_glonass",
        "is_galileo",
        "is_beidou",
        "is_qzss",
        "is_navic",
        "rel_az_x_el",
        "freq_loss_x_elev",
        "Cn0DbHz",
        "BasebandCn0DbHz",
        "cn0_lag_1s",
        "cn0_lag_2s",
        "cn0_lag_5s",
        "cn0_lag_10s",
        "cn0_delta_1s",
        "cn0_delta_2s",
        "cn0_delta_5s",
        "cn0_slope_1s",
        "cn0_slope_5s",
        "elevation_lag_1s",
        "elevation_lag_5s",
        "azimuth_lag_1s",
        "elevation_delta_1s",
        "elevation_delta_5s",
        "azimuth_delta_1s",
    ]

    if "tilt_angle_sin" in df.columns:
        feature_cols += ["tilt_angle_sin", "tilt_angle_cos"]


    # ============================================================
    # COMPLETE DATASET
    # ============================================================

    required_cols = feature_cols + ["target_cn0"]
    complete = df.dropna(subset=required_cols).copy()

    print(f"\nComplete temporal examples: {len(complete):,}")
    print(f"Dropped: {len(df) - len(complete):,}")

    # Downcast to float32 to halve memory footprint and maximize CPU cache hits
    X = complete[feature_cols].astype(np.float32)
    y = complete["target_cn0"].astype(np.float32)

    print(
        f"\nFinal feature matrix shape: {X.shape}, RAM: {X.memory_usage().sum() / 1e6:.1f} MB"
    )


    # ============================================================
    # GROUPS
    # ============================================================

    # Calendar day grouping (prevents sky geometry leakage from same-day sessions)
    complete["recording_day"] = pd.to_datetime(
        complete["UnixTimeMillis"], unit="ms"
    ).dt.date.astype(str)

    if (
        complete["device_id"].nunique() > 1
        and not complete["device_id"].astype(str).eq("unknown").all()
    ):
        print("\nMultiple known devices detected. Grouping by device_id.")
        groups = complete["device_id"]
    elif complete["recording_day"].nunique() >= 4:
        print("\nGrouping cross-validation by recording day.")
        groups = complete["recording_day"]
    else:
        print("\nOnly one device detected.")
        print("Using held-out SESSION validation.")
        groups = complete["session_id"]

    n_groups = groups.nunique()

    # FIX: GroupKFold requires at least 2 groups; with 1 it fails
    # with a confusing sklearn error. Fail with a clear message.
    if n_groups < 2:
        raise ValueError(
            f"Only {n_groups} group(s) available for cross-validation "
            f"(from '{groups.name}'). Need at least 2 distinct "
            "devices/sessions to run GroupKFold."
        )

    n_splits = min(4, n_groups)
    cv = GroupKFold(n_splits=n_splits)


    # ============================================================
    # RIDGE CV
    # ============================================================

    print("\n" + "=" * 75)
    print(" Ridge Regression")
    print("=" * 75)

    t0_ridge = time.time()
    ridge_scores = []

    for fold, (train_idx, test_idx) in enumerate(cv.split(X, y, groups), start=1):
        t_fold = time.time()
        model = Pipeline(
            [
                ("scaler", StandardScaler()),
                ("ridge", Ridge(alpha=10.0)),
            ]
        )

        model.fit(X.iloc[train_idx], y.iloc[train_idx])
        pred = model.predict(X.iloc[test_idx])

        score = {
            "fold": fold,
            "rmse": rmse(y.iloc[test_idx], pred),
            "mae": mean_absolute_error(y.iloc[test_idx], pred),
            "r2": r2_score(y.iloc[test_idx], pred),
        }
        ridge_scores.append(score)

        held = groups.iloc[test_idx].unique()
        print(
            f"Fold {fold}: held={held}, RMSE={score['rmse']:.3f}, "
            f"MAE={score['mae']:.3f}, R²={score['r2']:.3f} ({time.time() - t_fold:.2f}s)"
        )

    ridge_scores_df = pd.DataFrame(ridge_scores)

    print(f"\nRidge cross-validation complete in {time.time() - t0_ridge:.2f}s")
    print(f"RMSE: {ridge_scores_df.rmse.mean():.3f} ± {ridge_scores_df.rmse.std():.3f}")
    print(f"MAE:  {ridge_scores_df.mae.mean():.3f}")
    print(f"R²:   {ridge_scores_df.r2.mean():.3f}")
    print(
        f"Zero-delta baseline (predict 0): RMSE={rmse(y, np.zeros(len(y))):.3f}, "
        f"MAE={mean_absolute_error(y, np.zeros(len(y))):.3f}"
    )


    # ============================================================
    # RANDOM FOREST / TREE MODEL CV
    # ============================================================

    rf_scores = []
    rf_scores_df = pd.DataFrame()
    rf_model = None
    imp_model, imp_test_idx = None, None

    if args.skip_rf:
        print("\n[INFO] Skipping tree models (--skip-rf enabled). Ridge-only execution.")
    else:
        print("\n" + "=" * 75)
        model_name = (
            "HistGradientBoosting (Fast Trees)" if args.fast_rf else "Random Forest"
        )
        print(f" {model_name}")
        print("=" * 75)

        t0_rf = time.time()
        max_rf_rows = args.max_rf_samples

        for fold, (train_idx, test_idx) in enumerate(cv.split(X, y, groups), start=1):
            t_fold = time.time()
            if len(train_idx) > max_rf_rows:
                rng = np.random.default_rng(RANDOM_STATE + fold)
                train_idx_rf = rng.choice(train_idx, size=max_rf_rows, replace=False)
            else:
                train_idx_rf = train_idx

            if args.fast_rf:
                model = HistGradientBoostingRegressor(
                    max_iter=80,
                    max_depth=8,
                    min_samples_leaf=30,
                    random_state=RANDOM_STATE,
                    early_stopping=False,
                )
            else:
                model = RandomForestRegressor(
                    n_estimators=100,
                    max_depth=8,
                    min_samples_leaf=30,
                    max_samples=0.1,
                    random_state=RANDOM_STATE,
                    n_jobs=-1,
                )

            model.fit(X.iloc[train_idx_rf], y.iloc[train_idx_rf])
            pred = model.predict(X.iloc[test_idx])

            score = {
                "fold": fold,
                "rmse": rmse(y.iloc[test_idx], pred),
                "mae": mean_absolute_error(y.iloc[test_idx], pred),
                "r2": r2_score(y.iloc[test_idx], pred),
            }
            rf_scores.append(score)
            # Keep the last fold's model + held-out indices for
            # permutation importance below (HGB has no feature_importances_).
            imp_model, imp_test_idx = model, test_idx

            held = groups.iloc[test_idx].unique()
            print(
                f"Fold {fold}: held={held}, RMSE={score['rmse']:.3f}, "
                f"MAE={score['mae']:.3f}, R²={score['r2']:.3f} ({time.time() - t_fold:.2f}s)"
            )

        rf_scores_df = pd.DataFrame(rf_scores)

        print(f"\n{model_name} average ({time.time() - t0_rf:.2f}s):")
        print(f"RMSE: {rf_scores_df.rmse.mean():.3f} ± {rf_scores_df.rmse.std():.3f}")
        print(f"MAE:  {rf_scores_df.mae.mean():.3f}")
        print(f"R²:   {rf_scores_df.r2.mean():.3f}")


    # ============================================================
    # FINAL MODELS
    # ============================================================

    print("\n" + "=" * 75)
    print(" Training final models")
    print("=" * 75)

    t0_final = time.time()
    ridge_model = Pipeline(
        [
            ("scaler", StandardScaler()),
            ("ridge", Ridge(alpha=10.0)),
        ]
    )
    ridge_model.fit(X, y)
    print(f"Final Ridge model fit in {time.time() - t0_final:.2f}s")

    if not args.skip_rf:
        t0_rf_final = time.time()
        train_idx_rf = np.arange(len(X))
        if len(train_idx_rf) > args.max_rf_samples:
            rng = np.random.default_rng(RANDOM_STATE)
            train_idx_rf = rng.choice(train_idx_rf, size=args.max_rf_samples, replace=False)

        if args.fast_rf:
            rf_model = HistGradientBoostingRegressor(
                max_iter=80,
                max_depth=8,
                min_samples_leaf=30,
                random_state=RANDOM_STATE,
                early_stopping=False,
            )
        else:
            rf_model = RandomForestRegressor(
                n_estimators=100,
                max_depth=8,
                min_samples_leaf=30,
                max_samples=0.1,
                random_state=RANDOM_STATE,
                n_jobs=-1,
            )
        rf_model.fit(X.iloc[train_idx_rf], y.iloc[train_idx_rf])
        print(f"Final Tree model fit in {time.time() - t0_rf_final:.2f}s")


    # ============================================================
    # FEATURE IMPORTANCE
    # ============================================================

    print("\n--- Feature importance ---")

    ridge_coef = np.asarray(ridge_model.named_steps["ridge"].coef_).ravel()

    print("Feature count:", len(feature_cols))
    print("Ridge coefficient count:", len(ridge_coef))
    assert len(feature_cols) == len(ridge_coef), "Feature/coefficient mismatch"

    ridge_coefficients = pd.DataFrame(
        {
            "feature": feature_cols,
            "coefficient": ridge_coef,
        }
    )
    ridge_coefficients["abs_coefficient"] = ridge_coefficients["coefficient"].abs()
    ridge_coefficients = ridge_coefficients.sort_values("abs_coefficient", ascending=False)
    ridge_coefficients.to_csv(TEMPORAL_ARTIFACTS / "ridge_coefficients.csv", index=False)

    print("\nTop Ridge features:")
    print(ridge_coefficients.head(20).to_string(index=False))

    if imp_model is not None and imp_test_idx is not None:
        # HistGradientBoostingRegressor has no feature_importances_
        # (sklearn 1.9.0): measure held-out permutation importance on
        # the last CV fold instead (capped for runtime).
        n_imp = min(len(imp_test_idx), 50000)
        imp_pos = (
            np.arange(len(imp_test_idx))
            if n_imp == len(imp_test_idx)
            else np.random.default_rng(RANDOM_STATE).choice(
                len(imp_test_idx), n_imp, replace=False
            )
        )
        imp = permutation_importance(
            imp_model,
            X.iloc[imp_test_idx[imp_pos]],
            y.iloc[imp_test_idx[imp_pos]],
            n_repeats=5,
            random_state=RANDOM_STATE,
            n_jobs=1,
        )
        rf_importance_df = pd.DataFrame(
            {
                "feature": feature_cols,
                "importance": imp.importances_mean,
            }
        )
        rf_importance_df = rf_importance_df.sort_values("importance", ascending=False)
        rf_importance_df.to_csv(TEMPORAL_ARTIFACTS / "rf_importance.csv", index=False)

        print("\nTop Tree model features (held-out permutation importance):")
        print(rf_importance_df.head(20).to_string(index=False))


    # ============================================================
    # SAVE MODELS
    # ============================================================

    t0_save = time.time()
    # NOTE: the *_1s suffix is historical (HORIZON_MS was 1000); the name is
    # kept because scripts/export_ridge_to_kotlin.py and
    # scripts/verify_python_kotlin_parity.py load these exact filenames.
    joblib.dump(ridge_model, TEMPORAL_ARTIFACTS / "ridge_temporal_1s.joblib")
    if rf_model is not None:
        joblib.dump(rf_model, TEMPORAL_ARTIFACTS / "rf_temporal_1s.joblib")

    with open(TEMPORAL_ARTIFACTS / "feature_cols.json", "w") as f:
        json.dump(feature_cols, f, indent=2)

    ridge_scores_df.to_csv(TEMPORAL_ARTIFACTS / "ridge_cv.csv", index=False)
    if len(rf_scores_df):
        rf_scores_df.to_csv(TEMPORAL_ARTIFACTS / "rf_cv.csv", index=False)
    print(f"Artifacts saved in {time.time() - t0_save:.2f}s")


    # ============================================================
    # SIGNAL SELECTION EVALUATION
    # ============================================================

    print("\n" + "=" * 75)
    print(" Signal Selection Evaluation")
    print("=" * 75)

    t0_sel = time.time()
    # We evaluate selection on CV test folds rather than on the
    # final model's training predictions.

    selection_records = []

    for fold, (train_idx, test_idx) in enumerate(cv.split(X, y, groups), start=1):
        t_sel_fold = time.time()
        print(f"\nSelection fold {fold}")

        ridge_cv = Pipeline(
            [
                ("scaler", StandardScaler()),
                ("ridge", Ridge(alpha=10.0)),
            ]
        )
        ridge_cv.fit(X.iloc[train_idx], y.iloc[train_idx])
        ridge_pred = ridge_cv.predict(X.iloc[test_idx])

        if not args.skip_rf:
            if len(train_idx) > max_rf_rows:
                rng = np.random.default_rng(RANDOM_STATE + fold)
                rf_train_idx = rng.choice(train_idx, size=max_rf_rows, replace=False)
            else:
                rf_train_idx = train_idx

            if args.fast_rf:
                rf_cv = HistGradientBoostingRegressor(
                    max_iter=80,
                    max_depth=8,
                    min_samples_leaf=30,
                    random_state=RANDOM_STATE,
                    early_stopping=False,
                )
            else:
                rf_cv = RandomForestRegressor(
                    n_estimators=100,
                    max_depth=8,
                    min_samples_leaf=30,
                    max_samples=0.1,
                    random_state=RANDOM_STATE,
                    n_jobs=-1,
                )
            rf_cv.fit(X.iloc[rf_train_idx], y.iloc[rf_train_idx])
            rf_pred = rf_cv.predict(X.iloc[test_idx])
        else:
            rf_pred = None

        test = complete.iloc[test_idx].copy()
        test["ridge_pred"] = ridge_pred
        if rf_pred is not None:
            test["rf_pred"] = rf_pred

        # Goal: pick the signal with the highest ABSOLUTE C/N0 at t+H.
        # Models predict the delta; add it back to the current level to
        # score in absolute space. Oracle/selection all use future_cn0.
        test["future_cn0"] = test["Cn0DbHz"] + test["target_cn0"]
        test["ridge_score"] = test["Cn0DbHz"] + test["ridge_pred"]
        if rf_pred is not None:
            test["rf_score"] = test["Cn0DbHz"] + test["rf_pred"]

        # Persistence baseline: current C/N0 predicts future C/N0
        # (ranking on current Cn0DbHz IS the persistence score).
        test["persistence_pred"] = test["Cn0DbHz"]

        group_cols = ["device_id", "session_id", "UnixTimeMillis"]

        for group_key, g in test.groupby(group_cols, sort=False):
            if len(g) < 2:
                continue

            actual_idx = g["future_cn0"].idxmax()
            actual_best = g.loc[actual_idx, "future_cn0"]
            actual_best_signal = g.loc[actual_idx, SIGNAL_KEYS + ["target_cn0"]].to_dict()
            actual_signal_tuple = tuple(actual_best_signal[k] for k in SIGNAL_KEYS)

            persistence_idx = g["persistence_pred"].idxmax()
            persistence_actual = g.loc[persistence_idx, "future_cn0"]
            persistence_regret = actual_best - persistence_actual

            ridge_idx = g["ridge_score"].idxmax()
            ridge_actual = g.loc[ridge_idx, "future_cn0"]
            ridge_regret = actual_best - ridge_actual

            top3_ridge = g.sort_values("ridge_score", ascending=False).head(3)
            top3_persistence = g.sort_values("persistence_pred", ascending=False).head(3)

            ridge_top3 = {signal_tuple(row) for _, row in top3_ridge.iterrows()}
            persistence_top3 = {signal_tuple(row) for _, row in top3_persistence.iterrows()}

            rec = {
                "fold": fold,
                "device_id": group_key[0],
                "session_id": group_key[1],
                "UnixTimeMillis": group_key[2],
                "num_candidates": len(g),
                "actual_best_cn0": actual_best,
                "persistence_selected_cn0": persistence_actual,
                "ridge_selected_cn0": ridge_actual,
                "persistence_regret": persistence_regret,
                "ridge_regret": ridge_regret,
                "persistence_top1": int(
                    signal_tuple(g.loc[persistence_idx]) == actual_signal_tuple
                ),
                "ridge_top1": int(signal_tuple(g.loc[ridge_idx]) == actual_signal_tuple),
                "persistence_top3": int(actual_signal_tuple in persistence_top3),
                "ridge_top3": int(actual_signal_tuple in ridge_top3),
                "ridge_selected_delta": g.loc[ridge_idx, "target_cn0"],
                "ridge_selected_abs_future": g.loc[ridge_idx, "future_cn0"],
                "persistence_selected_delta": g.loc[persistence_idx, "target_cn0"],
                "persistence_selected_abs_future": g.loc[persistence_idx, "future_cn0"],
            }

            if rf_pred is not None:
                rf_idx = g["rf_score"].idxmax()
                rf_actual = g.loc[rf_idx, "future_cn0"]
                rf_regret = actual_best - rf_actual
                top3_rf = g.sort_values("rf_score", ascending=False).head(3)
                rf_top3 = {signal_tuple(row) for _, row in top3_rf.iterrows()}
                rec["rf_selected_cn0"] = rf_actual
                rec["rf_regret"] = rf_regret
                rec["rf_top1"] = int(signal_tuple(g.loc[rf_idx]) == actual_signal_tuple)
                rec["rf_top3"] = int(actual_signal_tuple in rf_top3)
                rec["rf_selected_delta"] = g.loc[rf_idx, "target_cn0"]
                rec["rf_selected_abs_future"] = g.loc[rf_idx, "future_cn0"]

            selection_records.append(rec)
        print(f"  Selection fold {fold} complete in {time.time() - t_sel_fold:.2f}s")

    selection_df = pd.DataFrame(selection_records)


    # ============================================================
    # SELECTION RESULTS
    # ============================================================

    if len(selection_df) > 0:
        print(f"\n--- Selection results ({time.time() - t0_sel:.2f}s) ---")

        eval_models = ["persistence", "ridge"]
        if not args.skip_rf and "rf_top1" in selection_df.columns:
            eval_models.append("rf")

        for name in eval_models:
            print(f"\n{name.upper()}")
            print(f"Top-1 accuracy: {100 * selection_df[name + '_top1'].mean():.2f}%")
            print(f"Top-3 accuracy: {100 * selection_df[name + '_top3'].mean():.2f}%")
            print(f"Mean C/N0 regret: {selection_df[name + '_regret'].mean():.3f} dB-Hz")
            print(
                f"Median C/N0 regret: {selection_df[name + '_regret'].median():.3f} dB-Hz"
            )

        selection_df.to_parquet(
            TEMPORAL_ARTIFACTS / "selection_results.parquet", index=False
        )

        selection_summary = pd.DataFrame(
            [
                {
                    "model": name,
                    "top1_accuracy": selection_df[name + "_top1"].mean(),
                    "top3_accuracy": selection_df[name + "_top3"].mean(),
                    "mean_regret_dbhz": selection_df[name + "_regret"].mean(),
                    "median_regret_dbhz": selection_df[name + "_regret"].median(),
                }
                for name in eval_models
            ]
        )
        selection_summary.to_csv(TEMPORAL_ARTIFACTS / "selection_summary.csv", index=False)

        print("\nSelection summary:")
        print(selection_summary.to_string(index=False))

    else:
        print("\nWARNING: No valid selection groups.")


    # ============================================================
    # FINAL
    # ============================================================

    print("\n" + "=" * 75)
    print(" COMPLETE")
    print("=" * 75)
    print(f"Total script runtime: {time.time() - t_start_total:.2f}s")
    print(f"\nArtifacts saved to:\n{TEMPORAL_ARTIFACTS}")