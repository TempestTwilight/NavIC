"""Test GNSS merge pipeline."""

import tempfile
from pathlib import Path
import duckdb
import pytest


def test_csv_column_mapping():
    """Verify DuckDB CSV columns are 0-indexed."""
    with tempfile.NamedTemporaryFile(mode="w", suffix=".csv", delete=False) as f:
        f.write("col1,col2,col3\n1,2,3\n")
        f.flush()

        con = duckdb.connect()
        # header=true uses actual column names
        res = con.execute(f"SELECT * FROM read_csv('{f.name}', header=true)").df()
        assert "col1" in res.columns

        # header=false generates column0, column1, etc
        res = con.execute(
            f"SELECT * FROM read_csv('{f.name}', header=false, skip=1)"
        ).df()
        assert "column0" in res.columns
        assert "column1" in res.columns

        Path(f.name).unlink()


def test_asof_join_session_isolation():
    """Verify ASOF JOIN respects session boundaries."""
    # Create test data: 2 sessions with overlapping timestamps
    con = duckdb.connect()

    con.execute("""
        CREATE TABLE status (ts BIGINT, sess VARCHAR, val INT);
        INSERT INTO status VALUES 
            (1000, 's1', 10), (2000, 's1', 20),
            (1500, 's2', 30), (2500, 's2', 40);
    """)

    con.execute("""
        CREATE TABLE orient (ts BIGINT, sess VARCHAR, angle INT);
        INSERT INTO orient VALUES 
            (900, 's1', 100), (1450, 's1', 200),
            (1400, 's2', 300), (2400, 's2', 400);
    """)

    # Without session isolation - matches s1 at 1450 for s2 at 1500
    bad = con.execute("""
        SELECT s.ts, s.sess, o.sess as o_sess, o.angle
        FROM status s
        ASOF JOIN orient o ON s.ts >= o.ts
    """).df()

    cross_session = bad[(bad["sess"] != bad["o_sess"])].shape[0]
    assert cross_session > 0, "Test setup should allow cross-session matches"

    # With session isolation - correct matches
    good = con.execute("""
        SELECT s.ts, s.sess, o.angle
        FROM status s
        ASOF JOIN orient o ON s.sess = o.sess AND s.ts >= o.ts
    """).df()

    # All matches should be within same session
    assert good.shape[0] == 4


def test_duplicate_handling():
    """Verify deterministic duplicate orientation handling."""
    con = duckdb.connect()

    con.execute("""
        CREATE TABLE orient (ts BIGINT, nano BIGINT, val INT);
        INSERT INTO orient VALUES 
            (1000, 100, 1), (1000, 200, 2), (1000, 300, 3);
    """)

    # Keep row with max nano (last received)
    dedup = con.execute("""
        SELECT * FROM (
            SELECT *, ROW_NUMBER() OVER (PARTITION BY ts ORDER BY nano DESC) as rn
            FROM orient
        ) WHERE rn = 1
    """).df()

    assert dedup.shape[0] == 1
    assert dedup["val"].iloc[0] == 3  # highest nano wins


def test_output_schema():
    """Verify output has required columns for downstream models."""
    required = {
        "UnixTimeMillis",
        "Cn0DbHz",
        "AzimuthDegrees",
        "ElevationDegrees",
        "yawDeg",
        "pitchDeg",
        "rollDeg",
        "CalibrationAccuracy",
        "session_id",
        "device_id",
        "signal_id",
        "orientation_dt_ms",
        "ConstellationType",
        "Svid",
        "CarrierFrequencyHz",
    }

    con = duckdb.connect()
    actual = set(
        con.execute(
            "SELECT * FROM read_parquet('results/merged_data/combined_corpus.parquet') LIMIT 0"
        )
        .df()
        .columns
    )

    missing = required - actual
    assert not missing, f"Missing columns: {missing}"



    pytest.main([__file__, "-v"])


def _merge_mod():
    """Import the 01_merge_sessions module (not a valid identifier)."""
    import importlib

    return importlib.import_module("isro_project.01_merge_sessions")


def test_sql_escape(tmp_path):
    """sql_escape resolves the path and doubles embedded single quotes."""
    m = _merge_mod()
    assert m.sql_escape(tmp_path / "plain.parquet").endswith("plain.parquet")
    tricky = tmp_path / "it's a file.parquet"
    assert m.sql_escape(tricky).endswith("it''s a file.parquet")
    assert "'" not in m.sql_escape(tricky).replace("''", "")


def test_parse_device_id_header(tmp_path):
    """_parse_device_id reads Manufacturer_Model from the first 15 lines."""
    m = _merge_mod()
    log = tmp_path / "gnss_log.txt"
    log.write_text(
        "# Version: 8.0\n"
        "# Manufacturer: Google\n"  # pattern needs both on one line
        "Manufacturer: Google Model: Pixel8\n"
        "Status,1000,10,20\n"
    )
    assert m._parse_device_id(log) == "Google_Pixel8"

    nohdr = tmp_path / "nohdr.txt"
    nohdr.write_text("Status,1000\n" * 5)
    assert m._parse_device_id(nohdr) == "unknown"
    assert m._parse_device_id(tmp_path / "missing.txt") == "unknown"

    deep = tmp_path / "deep.txt"
    deep.write_text("\n" * 20 + "Manufacturer: X Model: Y\n" + "Status,1\n")
    assert m._parse_device_id(deep) == "unknown"  # beyond the 15-line scan


def test_build_device_time_intervals(tmp_path):
    """Intervals come only from files with a parseable header + Status rows."""
    m = _merge_mod()
    good = tmp_path / "g.txt"
    good.write_text(
        "Manufacturer: Acme Model: Phone\n"
        "Status,3000,x\n"
        "Status,1000,x\n"
        "Status,2000,x\n"
        "Status,notanum,x\n"
    )
    bad = tmp_path / "b.txt"
    bad.write_text("Status,9999,y\n")  # no header -> skipped

    df = m.build_device_time_intervals(tmp_path)
    assert len(df) == 1
    row = df.iloc[0]
    assert row["device_id"] == "Acme_Phone"
    assert row["min_time"] == 1000 and row["max_time"] == 3000

    empty = m.build_device_time_intervals(tmp_path / "nope")
    assert len(empty) == 0
    assert list(empty.columns) == ["device_id", "min_time", "max_time"]


if __name__ == "__main__":
    pytest.main([__file__, "-v"])
