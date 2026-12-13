#!/usr/bin/env python3
"""Download the vanilla 26.3 asset index + objects into <game-dir>/assets.

Usage:
  python3 fetch_assets.py --game-dir ~/mc263 --version 26.3 [--jobs 8]

Tries Mojang's piston-meta/resources directly, then BMCLAPI mirrors under a few
path conventions. Every object is verified against the SHA-1 in the index, so a
wrong mirror candidate is skipped, never corrupts the output. Rerunnable:
already-downloaded objects are skipped by size.

The final line prints ASSET_INDEX_ID=<id> — feed it to run-client.sh ASSET_INDEX.
"""
import argparse
import hashlib
import json
import os
import sys
import threading
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from urllib.parse import urlparse

MANIFEST_CANDIDATES = [
    "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json",
    "https://launchermeta.mojang.com/mc/game/version_manifest_v2.json",
    "https://bmclapi2.bangbang93.com/mojang/mc/game/version_manifest_v2.json",
    "https://bmclapi2.bangbang93.com/minecraft/mc/game/version_manifest_v2.json",
]


def fetch(url, timeout=60):
    req = urllib.request.Request(url, headers={"User-Agent": "mc-assets-fetcher/1.0"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def first_ok(urls):
    last = None
    for u in urls:
        try:
            return u, fetch(u)
        except Exception as e:  # noqa: BLE001
            last = e
    raise RuntimeError("all candidates failed, last: %s" % last)


def mirrors(url):
    path = urlparse(url).path
    return [
        url,
        "https://bmclapi2.bangbang93.com" + path,
        "https://bmclapi2.bangbang93.com/mojang" + path,
    ]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--game-dir", default=os.path.expanduser("~/mc263"))
    ap.add_argument("--version", default="26.3")
    ap.add_argument("--jobs", type=int, default=8)
    a = ap.parse_args()

    assets = os.path.join(a.game_dir, "assets")
    os.makedirs(os.path.join(assets, "objects"), exist_ok=True)
    os.makedirs(os.path.join(assets, "indexes"), exist_ok=True)

    print("[1/4] version manifest")
    _, manifest = first_ok(MANIFEST_CANDIDATES)
    manifest = json.loads(manifest)
    entry = next((v for v in manifest["versions"] if v["id"] == a.version), None)
    if entry is None:
        sys.exit("version %s not in manifest; newest listed: %s"
                 % (a.version, manifest["versions"][0]["id"]))
    print("  found %s @ %s" % (a.version, entry["url"]))

    print("[2/4] version json")
    _, vjson_bytes = first_ok(mirrors(entry["url"]))
    vjson = json.loads(vjson_bytes)
    ai = vjson["assetIndex"]
    print("  assetIndex id=%s url=%s" % (ai["id"], ai["url"]))

    print("[3/4] asset index")
    index_path = os.path.join(assets, "indexes", ai["id"] + ".json")
    if os.path.exists(index_path):
        with open(index_path, encoding="utf-8") as f:
            index = json.load(f)
        print("  reusing existing index file")
    else:
        _, ib = first_ok(mirrors(ai["url"]))
        with open(index_path, "wb") as f:
            f.write(ib)
        index = json.loads(ib)
    print("  objects: %d" % len(index["objects"]))

    print("[4/4] downloading objects")
    todo = []
    for _name, obj in index["objects"].items():
        h = obj["hash"]
        dest = os.path.join(assets, "objects", h[:2], h)
        if os.path.exists(dest) and os.path.getsize(dest) == obj["size"]:
            continue
        todo.append((h, obj, dest))
    print("  to fetch: %d (skip %d already present)"
          % (len(todo), len(index["objects"]) - len(todo)))

    lock = threading.Lock()
    counter = [0]

    def obj_urls(h):
        p = "%s/%s" % (h[:2], h)
        return [
            "https://resources.download.minecraft.net/" + p,
            "https://bmclapi2.bangbang93.com/assets/" + p,
        ]

    def worker(item):
        h, obj, dest = item
        for u in obj_urls(h):
            try:
                data = fetch(u, timeout=120)
                if len(data) != obj["size"]:
                    continue
                if hashlib.sha1(data).hexdigest().lower() != h.lower():
                    continue
                os.makedirs(os.path.dirname(dest), exist_ok=True)
                with open(dest, "wb") as f:
                    f.write(data)
                with lock:
                    counter[0] += 1
                    if counter[0] % 200 == 0:
                        print("  ... %d/%d" % (counter[0], len(todo)), flush=True)
                return
            except Exception:
                continue
        print("  FAILED object %s" % h)

    with ThreadPoolExecutor(max_workers=a.jobs) as ex:
        list(ex.map(worker, todo))

    print("done: %d/%d fetched" % (counter[0], len(todo)))
    if counter[0] != len(todo):
        sys.exit("some objects failed; rerun to resume")
    print("ASSET_INDEX_ID=%s" % ai["id"])


if __name__ == "__main__":
    main()
