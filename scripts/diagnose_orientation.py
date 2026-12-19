"""
Infer from the data itself whether a yaw recommendation can be validated.
DuckDB-powered version optimized for low-RAM systems (Ryzen 3, 3GB RAM).

Answers:
  Q1. Does yaw change over time within a phone's session? (self-made sweep)
  Q2. Are phones recorded simultaneously, and do they face different ways?
  Q3. How many same-sky pairs with different yaw exist? (usable for pairwise validation)
  Q4. How much do pitch/roll vary?
"""

import duckdb
import numpy as np
import pandas as pd

from isro_project.config import MERGED_CORPUS

LAG_S = 5  # "same sky" window: sky barely moves in 5 s
YAW_CONTRAST_DEG = 45  # minimum yaw difference to count as "different orientation"

con = duckdb.connect()
con.execute("SET memory_limit = '1GB';")
con.execute("SET threads = 2;")

BASE_FILTER = (
    "TRY_CAST(Cn0DbHz AS DOUBLE) > 0 "
    "AND TRY_CAST(UnixTimeMillis AS DOUBLE) IS NOT NULL "
    "AND TRY_CAST(yawDeg AS DOUBLE) IS NOT NULL"
)

# Per-second circular mean yaw (tiny table: ~43k rows)
con.execute(f"""
CREATE TEMP TABLE sec AS
SELECT
    device_id,
    session_id,
    CAST(FLOOR(TRY_CAST(UnixTimeMillis AS DOUBLE) / 1000.0) AS BIGINT) AS t_sec,
    DEGREES(ATAN2(
        AVG(SIN(RADIANS(TRY_CAST(yawDeg AS DOUBLE)))),
        AVG(COS(RADIANS(TRY_CAST(yawDeg AS DOUBLE))))
    )) AS yaw
FROM read_parquet('{MERGED_CORPUS}')
WHERE {BASE_FILTER}
GROUP BY 1, 2, 3;
""")

row = con.execute(f"""
SELECT
    COUNT(*),
    COUNT(DISTINCT device_id),
    COUNT(DISTINCT session_id)
FROM read_parquet('{MERGED_CORPUS}')
WHERE {BASE_FILTER}
""").fetchone()
assert row is not None
total_rows, devices, sessions = row
print(f"Rows: {total_rows:,}  devices: {devices}  sessions: {sessions}")

# ---------------- Q1: yaw change within a session ----------------
print("\n=== Q1: yaw change within each device-session ===")
q1_stats = con.execute(f"""
WITH diffs AS (
    SELECT
        a.device_id,
        a.session_id,
        ABS(MOD(MOD(b.yaw - a.yaw + 180.0, 360.0) + 360.0, 360.0) - 180.0) AS dyaw
    FROM sec a
    JOIN sec b
      ON a.device_id = b.device_id
     AND a.session_id = b.session_id
     AND b.t_sec = a.t_sec + {LAG_S}
),
per_sess AS (
    SELECT
        device_id,
        session_id,
        COUNT(*) AS n,
        100.0 * AVG(CASE WHEN dyaw >= {YAW_CONTRAST_DEG} THEN 1.0 ELSE 0.0 END) AS pct_changing,
        MAX(dyaw) AS max_change
    FROM diffs
    GROUP BY device_id, session_id
),
bin_counts AS (
    SELECT
        device_id,
        session_id,
        COUNT(DISTINCT FLOOR(MOD(MOD(yaw, 360.0) + 360.0, 360.0) / 30.0)) AS yaw_bins_30deg
    FROM sec
    GROUP BY device_id, session_id
)
SELECT
    p.n,
    p.pct_changing,
    p.max_change,
    b.yaw_bins_30deg
FROM per_sess p
JOIN bin_counts b USING (device_id, session_id)
""").fetchdf()

if not q1_stats.empty:
    print(q1_stats.describe().round(1).to_string())
    sessions_rotating = int((q1_stats["pct_changing"] > 1).sum())
    print(f"Sessions with >=1% of {LAG_S}s windows changing yaw by >={YAW_CONTRAST_DEG} deg: "
          f"{sessions_rotating}/{len(q1_stats)}")

# ---------------- Q2: simultaneous phones ----------------
print("\n=== Q2: simultaneous phones ===")
q2_row = con.execute("""
WITH time_devices AS (
    SELECT t_sec, COUNT(DISTINCT device_id) AS n_devs
    FROM sec
    GROUP BY t_sec
)
SELECT
    COUNT(*) FILTER (WHERE n_devs >= 2),
    COUNT(*)
FROM time_devices
""").fetchone()
assert q2_row is not None
multi_count, total_secs = q2_row
print(f"Seconds with >=2 devices recording: {multi_count:,} of {total_secs:,}")

spread_vals = np.array([], dtype=float)
if multi_count > 0:
    spread_vals = np.asarray(
        con.execute("""
    WITH multi_t AS (
        SELECT t_sec
        FROM sec
        GROUP BY t_sec
        HAVING COUNT(DISTINCT device_id) >= 2
    ),
    mean_yaw AS (
        SELECT
            s.t_sec,
            DEGREES(ATAN2(AVG(SIN(RADIANS(s.yaw))), AVG(COS(RADIANS(s.yaw))))) AS myaw
        FROM sec s
        JOIN multi_t m USING (t_sec)
        GROUP BY s.t_sec
    )
    SELECT
        MAX(ABS(MOD(MOD(s.yaw - m.myaw + 180.0, 360.0) + 360.0, 360.0) - 180.0)) * 2.0 AS spread
    FROM sec s
    JOIN mean_yaw m USING (t_sec)
    GROUP BY s.t_sec
    """).fetchnumpy()["spread"],
        dtype=float,
    )
    print(f"Yaw spread across phones (deg): median={np.median(spread_vals):.1f}, "
          f"p90={np.percentile(spread_vals, 90):.1f}, max={spread_vals.max():.1f}")
    print(f"Seconds where phones differ by >={YAW_CONTRAST_DEG} deg: "
          f"{100 * (spread_vals >= YAW_CONTRAST_DEG).mean():.1f}%")

# ---------------- Q3: same-sky pairs with different yaw ----------------
print("\n=== Q3: same-satellite pairs within a phone, different yaw ===")
q3_row = con.execute(f"""
WITH dedup AS (
    SELECT
        device_id,
        session_id,
        CAST(FLOOR(TRY_CAST(UnixTimeMillis AS DOUBLE) / 1000.0) AS BIGINT) AS t_sec,
        ConstellationType,
        Svid,
        CarrierFrequencyHz,
        FIRST(TRY_CAST(yawDeg AS DOUBLE)) AS yawDeg
    FROM read_parquet('{MERGED_CORPUS}')
    WHERE {BASE_FILTER}
    GROUP BY 1, 2, 3, 4, 5, 6
),
paired AS (
    SELECT
        a.device_id,
        a.session_id,
        a.t_sec,
        ABS(MOD(MOD(b.yawDeg - a.yawDeg + 180.0, 360.0) + 360.0, 360.0) - 180.0) AS dyaw
    FROM dedup a
    JOIN dedup b
      ON a.device_id = b.device_id
     AND a.session_id = b.session_id
     AND a.ConstellationType = b.ConstellationType
     AND a.Svid = b.Svid
     AND a.CarrierFrequencyHz = b.CarrierFrequencyHz
     AND b.t_sec = a.t_sec + {LAG_S}
)
SELECT
    COUNT(*) AS total_pairs,
    COUNT(*) FILTER (WHERE dyaw >= {YAW_CONTRAST_DEG}) AS contrast_pairs,
    COUNT(DISTINCT (device_id, session_id, t_sec)) FILTER (WHERE dyaw >= {YAW_CONTRAST_DEG}) AS contrast_epochs
FROM paired
""").fetchone()
assert q3_row is not None
total_pairs, contrast_pairs, contrast_epochs = q3_row

print(f"Same-satellite pairs {LAG_S}s apart: {total_pairs:,}")
print(f"  with yaw difference >={YAW_CONTRAST_DEG} deg: {contrast_pairs:,}")
print(f"  distinct (device, session, second) epochs among them: {contrast_epochs:,}")

# ---------------- Q4: pitch / roll variation ----------------
print("\n=== Q4: pitch / roll variation (deg) ===")
q4 = con.execute(f"""
SELECT
    COUNT(TRY_CAST(pitchDeg AS DOUBLE)) AS p_count,
    AVG(TRY_CAST(pitchDeg AS DOUBLE)) AS p_mean,
    STDDEV_SAMP(TRY_CAST(pitchDeg AS DOUBLE)) AS p_std,
    MIN(TRY_CAST(pitchDeg AS DOUBLE)) AS p_min,
    QUANTILE_CONT(TRY_CAST(pitchDeg AS DOUBLE), 0.25) AS p_25,
    QUANTILE_CONT(TRY_CAST(pitchDeg AS DOUBLE), 0.50) AS p_50,
    QUANTILE_CONT(TRY_CAST(pitchDeg AS DOUBLE), 0.75) AS p_75,
    MAX(TRY_CAST(pitchDeg AS DOUBLE)) AS p_max,
    COUNT(TRY_CAST(rollDeg AS DOUBLE)) AS r_count,
    AVG(TRY_CAST(rollDeg AS DOUBLE)) AS r_mean,
    STDDEV_SAMP(TRY_CAST(rollDeg AS DOUBLE)) AS r_std,
    MIN(TRY_CAST(rollDeg AS DOUBLE)) AS r_min,
    QUANTILE_CONT(TRY_CAST(rollDeg AS DOUBLE), 0.25) AS r_25,
    QUANTILE_CONT(TRY_CAST(rollDeg AS DOUBLE), 0.50) AS r_50,
    QUANTILE_CONT(TRY_CAST(rollDeg AS DOUBLE), 0.75) AS r_75,
    MAX(TRY_CAST(rollDeg AS DOUBLE)) AS r_max
FROM read_parquet('{MERGED_CORPUS}')
WHERE {BASE_FILTER}
""").fetchone()
assert q4 is not None

pr_summary = pd.DataFrame(
    {
        "pitchDeg": list(q4[:8]),
        "rollDeg": list(q4[8:]),
    },
    index=["count", "mean", "std", "min", "25%", "50%", "75%", "max"],
)
print(pr_summary.round(1).to_string())

# ---------------- Verdict ----------------
print("\n=== VERDICT ===")
sim_diff = len(spread_vals) > 0 and (spread_vals >= YAW_CONTRAST_DEG).mean() > 0.05
if sim_diff:
    print("Simultaneous phones face DIFFERENT directions -> a cross-device sweep exists "
          "(correct for device offsets first).")
if contrast_epochs >= 500:
    print("Within-phone yaw changes exist -> pairwise validation is possible.")
elif not sim_diff:
    print("Yaw almost never changes and phones share orientation -> recommendation "
          "CANNOT be validated with this data. Collect a rotation sweep.")
else:
    print("Few within-phone yaw changes -> validation is weak; treat results as indicative.")
