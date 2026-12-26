#!/usr/bin/env python3
"""Generate the compact star/constellation assets bundled with the app.

Sources (open data only; no Stellarium data is used)
----------------------------------------------------
1. Stars: HYG Database v4.2 by David Nash (astronexus), a compilation of the
   Hipparcos, Yale Bright Star and Gliese catalogs.
   - Project page: https://www.astronexus.com/projects/hyg
   - Download:     https://www.astronexus.com/downloads/catalogs/hygdata_v42.csv.gz
   - Repository:   https://codeberg.org/astronexus/hyg
   - License:      Creative Commons Attribution-ShareAlike 4.0 International
                   (CC BY-SA 4.0), https://creativecommons.org/licenses/by-sa/4.0/
                   NOTE: HYG >= 4.0 is CC BY-SA 4.0; only the old 2.x/3.x
                   releases (up to v3.7) were CC BY-SA 2.5.
   The derived `stars.tsv` is therefore itself distributed under CC BY-SA 4.0.

2. Constellation names, label centers and stick-figure lines: d3-celestial
   by Olaf Frohn, pinned at commit 7e720a3de062059d4c5400a379146a601d9010e0.
   - Repository: https://github.com/ofrohn/d3-celestial
   - Files:      data/constellations.json, data/constellations.lines.json
   - License:    BSD 3-Clause, Copyright (c) 2015 Olaf Frohn
                 https://github.com/ofrohn/d3-celestial/blob/master/LICENSE
   Upstream, the figures follow the IAU constellation charts with name
   positions and some line modifications by the author (d3-celestial
   readme.md, source [3]). Only the Latin/IAU name, designation, label
   center and lines are taken here -- none of the translated names (which
   upstream credits to Wikipedia / Stellarium skycultures) are copied.

Output (plain UTF-8 TSV, '#' comment header, tab-separated, LF endings)
-----------------------------------------------------------------------
app/src/main/assets/stars/stars.tsv
    One row per star with apparent magnitude <= 6.0 (the Sun excluded),
    sorted by magnitude ascending (brightest first). Columns:
      ra_h      right ascension, J2000, decimal hours, 0 <= ra_h < 24
      dec_deg   declination, J2000, decimal degrees, -90..90
      mag       apparent visual magnitude
      ci_bv     B-V color index (may be empty if unknown; ~-0.3 blue .. ~3 red)
      spect     spectral type as in HYG, e.g. G2V, K2IIIp (may be empty)
      con       IAU 3-letter constellation abbreviation, e.g. CMa
      bayer     Bayer designation code as in HYG, e.g. Alp, Bet, Alp-1 (may be empty)
      flam      Flamsteed number (may be empty)
      proper    proper name, e.g. Sirius (may be empty; only ~380 stars have one)

app/src/main/assets/stars/constellations.tsv
    One row per constellation figure: 89 rows for the 88 IAU constellations
    (Serpens appears twice, as Serpens Caput and Serpens Cauda, both with
    id "Ser" to match the `con` column of stars.tsv). Columns:
      id              IAU 3-letter abbreviation, e.g. And
      name            Latin/IAU name, e.g. Andromeda
      center_ra_h     label-anchor right ascension, J2000, decimal hours
      center_dec_deg  label-anchor declination, J2000, decimal degrees
      lines           stick figure: polylines separated by '|', points in a
                      polyline separated by ';', each point "ra_h,dec_deg"
                      (J2000, decimal hours / decimal degrees)

app/src/main/assets/stars/ATTRIBUTION.txt
    Attribution + license notices that must ship with the data.

Usage:
    python3 tools/generate_stars_catalog.py [--src-dir DIR] [--out-dir DIR]

Downloads are cached in --src-dir (default: tools/.stars-cache) and verified
against the pinned SHA-256 hashes below; delete the cache to re-download.
"""

import argparse
import csv
import gzip
import hashlib
import io
import json
import sys
import urllib.request
from pathlib import Path

MAG_LIMIT = 6.0

D3_COMMIT = "7e720a3de062059d4c5400a379146a601d9010e0"
SOURCES = {
    "hygdata_v42.csv.gz": (
        "https://www.astronexus.com/downloads/catalogs/hygdata_v42.csv.gz",
        "5ca9431ff364c8002a4a3efa91b2b9296746aea1543374db4cb6b4fab049d601",
    ),
    "constellations.json": (
        f"https://raw.githubusercontent.com/ofrohn/d3-celestial/{D3_COMMIT}"
        "/data/constellations.json",
        "ab4ae692027cbc042c0d6791a84456a65eb7c55656107fd00c58ff6e55d4d8b2",
    ),
    "constellations.lines.json": (
        f"https://raw.githubusercontent.com/ofrohn/d3-celestial/{D3_COMMIT}"
        "/data/constellations.lines.json",
        "294f66bef5d5cf50b1e17f16d2efa1d97a15131612c68dd935adef6e7373e13c",
    ),
    "d3-celestial-LICENSE": (
        f"https://raw.githubusercontent.com/ofrohn/d3-celestial/{D3_COMMIT}/LICENSE",
        "a8c79239001ad4bea243d1796b85084e1fc39309c5c5a663930a1b46320254c6",
    ),
}

STARS_HEADER = """\
# Star catalog: HYG Database v4.2 (astronexus / David Nash), stars with
# apparent magnitude <= 6.0, Sun excluded, sorted brightest first.
# Epoch J2000. This derived file is licensed CC BY-SA 4.0; see ATTRIBUTION.txt.
# Columns (tab-separated): ra_h, dec_deg, mag, ci_bv, spect, con, bayer, flam, proper
#   ra_h/dec_deg: right ascension (decimal hours 0-24) / declination (degrees)
#   ci_bv: B-V color index, may be empty. spect/bayer/flam/proper may be empty.
"""

CONSTELLATIONS_HEADER = """\
# Constellation names, label centers and stick-figure lines from d3-celestial
# (Olaf Frohn), BSD 3-Clause; see ATTRIBUTION.txt. Epoch J2000.
# 89 figures for 88 IAU constellations: Serpens is split into Caput/Cauda.
# Columns (tab-separated): id, name, center_ra_h, center_dec_deg, lines
#   lines: polylines separated by '|', points by ';', point = "ra_h,dec_deg"
"""


def fetch(src_dir: Path, name: str) -> bytes:
    url, expected_sha = SOURCES[name]
    cached = src_dir / name
    if cached.exists():
        data = cached.read_bytes()
    else:
        print(f"downloading {url}")
        with urllib.request.urlopen(url, timeout=120) as resp:
            data = resp.read()
        src_dir.mkdir(parents=True, exist_ok=True)
        cached.write_bytes(data)
    actual_sha = hashlib.sha256(data).hexdigest()
    if actual_sha != expected_sha:
        sys.exit(
            f"SHA-256 mismatch for {name}:\n  expected {expected_sha}\n"
            f"  got      {actual_sha}\n"
            "Upstream changed; verify the new file/license before updating the pin."
        )
    return data


def wrap_ra_hours(lon_deg: float) -> float:
    """d3-celestial GeoJSON longitude (-180..180 deg) -> RA decimal hours (0..24)."""
    return (lon_deg % 360.0) / 15.0


def fmt(value: float, digits: int) -> str:
    text = f"{value:.{digits}f}"
    return "0." + "0" * digits if text.startswith("-") and float(text) == 0 else text


def build_stars(hyg_gz: bytes) -> tuple[str, int, int]:
    rows = []
    with gzip.open(io.BytesIO(hyg_gz), "rt", encoding="utf-8", newline="") as fh:
        for row in csv.DictReader(fh):
            if row["proper"] == "Sol" or float(row["mag"]) > MAG_LIMIT:
                continue
            rows.append(row)
    rows.sort(key=lambda r: float(r["mag"]))
    lines = [STARS_HEADER]
    named = 0
    for r in rows:
        named += bool(r["proper"])
        ci = fmt(float(r["ci"]), 3) if r["ci"] else ""
        lines.append(
            "\t".join(
                [
                    fmt(float(r["ra"]) % 24.0, 6),
                    fmt(float(r["dec"]), 5),
                    fmt(float(r["mag"]), 2),
                    ci,
                    r["spect"].strip(),
                    r["con"].strip(),
                    r["bayer"].strip(),
                    r["flam"].strip(),
                    r["proper"].strip(),
                ]
            )
            + "\n"
        )
    return "".join(lines), len(rows), named


def build_constellations(names_json: bytes, lines_json: bytes) -> tuple[str, int, int]:
    names = json.loads(names_json)["features"]
    figures = json.loads(lines_json)["features"]
    if len(names) != len(figures) or any(
        n["id"] != f["id"] for n, f in zip(names, figures)
    ):
        sys.exit("constellations.json / constellations.lines.json feature mismatch")
    out = [CONSTELLATIONS_HEADER]
    points = 0
    for name_feat, line_feat in zip(names, figures):
        center_lon, center_dec = name_feat["geometry"]["coordinates"]
        polylines = []
        for polyline in line_feat["geometry"]["coordinates"]:
            points += len(polyline)
            polylines.append(
                ";".join(
                    f"{fmt(wrap_ra_hours(lon), 5)},{fmt(lat, 4)}"
                    for lon, lat in polyline
                )
            )
        out.append(
            "\t".join(
                [
                    name_feat["id"],
                    name_feat["properties"]["name"],
                    fmt(wrap_ra_hours(center_lon), 5),
                    fmt(center_dec, 4),
                    "|".join(polylines),
                ]
            )
            + "\n"
        )
    return "".join(out), len(names), points


def build_attribution(bsd_license: bytes) -> str:
    return (
        "Star and constellation data attribution\n"
        "======================================\n\n"
        "stars.tsv\n"
        "---------\n"
        "Star data: HYG Database v4.2 by David Nash (astronexus),\n"
        "https://www.astronexus.com/projects/hyg and\n"
        "https://codeberg.org/astronexus/hyg, compiled from the Hipparcos,\n"
        "Yale Bright Star and Gliese catalogs. Licensed under the Creative\n"
        "Commons Attribution-ShareAlike 4.0 International License\n"
        "(CC BY-SA 4.0), https://creativecommons.org/licenses/by-sa/4.0/\n"
        "stars.tsv is an adaptation of that database (magnitude <= 6.0 subset,\n"
        "reduced columns/precision) and is distributed under the same\n"
        "CC BY-SA 4.0 license. No endorsement by the licensor is implied.\n\n"
        "constellations.tsv\n"
        "------------------\n"
        "Constellation names, label centers and stick-figure lines:\n"
        "d3-celestial by Olaf Frohn, https://github.com/ofrohn/d3-celestial\n"
        f"(commit {D3_COMMIT}), following the IAU constellation charts with\n"
        "name positions and some line modifications by the author.\n"
        "Licensed under the BSD 3-Clause license, reproduced below.\n\n"
        + bsd_license.decode("utf-8").rstrip()
        + "\n"
    )


def main() -> None:
    repo_root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--src-dir", type=Path, default=repo_root / "tools" / ".stars-cache"
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=repo_root / "app" / "src" / "main" / "assets" / "stars",
    )
    args = parser.parse_args()

    hyg = fetch(args.src_dir, "hygdata_v42.csv.gz")
    names = fetch(args.src_dir, "constellations.json")
    lines = fetch(args.src_dir, "constellations.lines.json")
    bsd = fetch(args.src_dir, "d3-celestial-LICENSE")

    stars_tsv, star_count, named = build_stars(hyg)
    const_tsv, figure_count, point_count = build_constellations(names, lines)
    attribution = build_attribution(bsd)

    args.out_dir.mkdir(parents=True, exist_ok=True)
    total = 0
    for filename, text in [
        ("stars.tsv", stars_tsv),
        ("constellations.tsv", const_tsv),
        ("ATTRIBUTION.txt", attribution),
    ]:
        path = args.out_dir / filename
        path.write_text(text, encoding="utf-8", newline="\n")
        size = path.stat().st_size
        total += size
        print(f"{path}: {size} bytes")
    print(
        f"stars: {star_count} (mag <= {MAG_LIMIT}, {named} with proper name); "
        f"constellation figures: {figure_count} (88 IAU, Serpens split), "
        f"line points: {point_count}; total assets: {total} bytes"
    )


if __name__ == "__main__":
    main()
