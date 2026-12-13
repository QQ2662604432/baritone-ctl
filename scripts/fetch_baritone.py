#!/usr/bin/env python3
"""Locate and download a prebuilt Baritone fabric jar for MC 26.3.

Order of attempts:
  1. Modrinth API — project search for "baritone", version filter 26.3,
     loader fabric (this is where the world's Baritone builds are published).
  2. GitHub API — MeteorDevelopment/baritone releases tagged for 26.3 with a
     fabric jar asset (github.com may be blocked from CN; then it fails fast).

Usage: python3 fetch_baritone.py [output-path]
Prints the saved path on success. If nothing is found, build from source —
see 部署方案.md §4.4.
"""
import json
import sys
import urllib.request

UA = {"User-Agent": "baritone-fetcher/1.0"}


def get_json(url, timeout=30):
    req = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read())


def try_modrinth():
    try:
        hits = get_json("https://api.modrinth.com/v2/search?query=baritone&limit=25")["hits"]
    except Exception as e:  # noqa: BLE001
        print("modrinth search failed:", e)
        return None
    for h in hits:
        if "26.3" not in h.get("game_versions", []):
            continue
        if h.get("loaders") and "fabric" not in h["loaders"]:
            continue
        pid = h["project_id"]
        try:
            vers = get_json("https://api.modrinth.com/v2/project/%s/version?game_versions=26.3&loaders=fabric" % pid)
        except Exception:
            continue
        for v in vers:
            for f in v["files"]:
                fn = f["filename"].lower()
                if fn.endswith(".jar") and "fabric" in fn:
                    return f["url"], f["filename"]
    return None


def try_github():
    try:
        rels = get_json("https://api.github.com/repos/MeteorDevelopment/baritone/releases?per_page=30")
    except Exception as e:  # noqa: BLE001
        print("github failed:", e)
        return None
    for r in rels:
        if "26.3" not in r["tag_name"]:
            continue
        for asset in r["assets"]:
            fn = asset["name"].lower()
            if fn.endswith(".jar") and "fabric" in fn:
                return asset["browser_download_url"], asset["name"]
    return None


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else "baritone-26.3.jar"
    found = try_modrinth() or try_github()
    if not found:
        sys.exit("no prebuilt Baritone fabric jar found for 26.3 "
                 "(try the CurseForge 'Baritone for Newer Versions' page manually, "
                 "or build from source — see 部署方案.md §4.4)")
    url, name = found
    print("downloading: %s  (%s)" % (url, name))
    req = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(req, timeout=300) as r, open(out, "wb") as f:
        while True:
            chunk = r.read(1 << 20)
            if not chunk:
                break
            f.write(chunk)
    print("saved:", out)


if __name__ == "__main__":
    main()
