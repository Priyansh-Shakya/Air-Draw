#!/usr/bin/env python3
"""
Fetch clips straight from Backblaze B2, decrypt them locally, then delete them from B2.
Run it from the project folder (same venv as server.py); it reads the same .env.

  python fetch_clips.py                 # download everything to ./clips, delete from B2
  python fetch_clips.py --keep          # download only, leave B2 untouched
  python fetch_clips.py --cam cam1 --out ~/videos --workers 8

A clip is deleted from B2 only after its decrypted file is fully written to disk.
Anything that fails to download or decrypt stays in B2.
"""
import argparse
import base64
import os
import re
import sys
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor, as_completed

import boto3
from botocore.config import Config
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from dotenv import load_dotenv

load_dotenv()

MAGIC = b"CLP1"
NAME_RE = re.compile(r"^[A-Za-z0-9_-]{1,32}_\d{8}_\d{6}_\d{3}\.mp4\.enc$")


def need(name):
    v = os.getenv(name)
    if not v:
        sys.exit(f"missing {name} in .env")
    return v


def make_s3():
    endpoint = need("B2_ENDPOINT")
    if not endpoint.startswith("http"):
        endpoint = "https://" + endpoint
    m = re.search(r"s3\.([a-z0-9-]+)\.backblazeb2\.com", endpoint)
    kw = dict(signature_version="s3v4", retries={"max_attempts": 5, "mode": "standard"},
              s3={"addressing_style": "path"}, max_pool_connections=32)
    try:
        cfg = Config(request_checksum_calculation="when_required",
                     response_checksum_validation="when_required", **kw)
    except TypeError:
        cfg = Config(**kw)
    return boto3.client("s3", endpoint_url=endpoint, region_name=os.getenv("B2_REGION") or (m.group(1) if m else "us-east-1"),
                        aws_access_key_id=need("keyID"), aws_secret_access_key=need("applicationKey"), config=cfg)


def load_key():
    raw = need("ENCRYPTION_KEY")
    key = base64.urlsafe_b64decode(raw + "=" * (-len(raw) % 4))
    if len(key) != 32:
        sys.exit("ENCRYPTION_KEY must be 32 bytes, base64url encoded")
    return key


def list_clips(s3, bucket, prefix):
    """Returns {key: [(VersionId or None), ...]} for every clip whose newest entry is a real file."""
    versions, latest_is_file = defaultdict(list), {}
    try:
        kw = {}
        while True:
            r = s3.list_object_versions(Bucket=bucket, Prefix=prefix, MaxKeys=1000, **kw)
            for v in r.get("Versions", []):
                versions[v["Key"]].append(v.get("VersionId"))
                if v.get("IsLatest"):
                    latest_is_file[v["Key"]] = True
            for v in r.get("DeleteMarkers", []):
                versions[v["Key"]].append(v.get("VersionId"))
            if not r.get("IsTruncated"):
                break
            kw = {"KeyMarker": r["NextKeyMarker"]}
            if r.get("NextVersionIdMarker"):
                kw["VersionIdMarker"] = r["NextVersionIdMarker"]
    except Exception as e:  # noqa: BLE001
        print(f"(version listing unavailable: {e}; falling back to plain listing)")
        versions, latest_is_file = defaultdict(list), {}
        for page in s3.get_paginator("list_objects_v2").paginate(Bucket=bucket, Prefix=prefix):
            for o in page.get("Contents", []):
                versions[o["Key"]].append(None)
                latest_is_file[o["Key"]] = True
    return {k: v for k, v in sorted(versions.items()) if latest_is_file.get(k) and NAME_RE.match(k)}


def purge(s3, bucket, key, version_ids):
    for vid in version_ids:
        extra = {"VersionId": vid} if vid and vid != "null" else {}
        s3.delete_object(Bucket=bucket, Key=key, **extra)


def pull_one(s3, bucket, aes, key, version_ids, out_dir, keep):
    blob = s3.get_object(Bucket=bucket, Key=key)["Body"].read()
    if blob[:4] != MAGIC:
        raise ValueError("not a CLP1 object")
    plain = aes.decrypt(blob[4:16], blob[16:], key.encode())  # raises InvalidTag on wrong key / corruption
    dest = os.path.join(out_dir, key[:-4])  # strip ".enc"
    with open(dest + ".part", "wb") as f:
        f.write(plain)
    os.replace(dest + ".part", dest)
    if os.path.getsize(dest) != len(plain):
        raise IOError("size mismatch after write")
    if not keep:
        purge(s3, bucket, key, version_ids)
    return len(plain)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", default="clips", help="destination folder (default ./clips)")
    ap.add_argument("--cam", help="only clips from this camera name")
    ap.add_argument("--keep", action="store_true", help="do not delete from B2")
    ap.add_argument("--workers", type=int, default=4, help="parallel downloads (default 4)")
    a = ap.parse_args()

    bucket, aes, s3 = need("B2_BUCKET"), AESGCM(load_key()), make_s3()
    os.makedirs(a.out, exist_ok=True)

    clips = list_clips(s3, bucket, (re.sub(r"[^A-Za-z0-9_-]", "", a.cam) + "_") if a.cam else "")
    if not clips:
        print("nothing to fetch.")
        return
    print(f"{len(clips)} clip(s) in B2, downloading with {a.workers} worker(s)...")

    ok = failed = total = 0
    with ThreadPoolExecutor(max(1, a.workers)) as pool:
        futs = {pool.submit(pull_one, s3, bucket, aes, k, v, a.out, a.keep): k for k, v in clips.items()}
        for fut in as_completed(futs):
            k = futs[fut]
            try:
                total += fut.result()
                ok += 1
                print(f"  ok   {k[:-4]}")
            except Exception as e:  # noqa: BLE001
                failed += 1
                why = "wrong ENCRYPTION_KEY or corrupted object" if type(e).__name__ == "InvalidTag" else f"{type(e).__name__}: {e}"
                print(f"  FAIL {k}: {why}  (left in B2)")

    print(f"done: {ok} saved ({total / 1e6:.1f} MB) to {os.path.abspath(a.out)}"
          + ("" if a.keep or not ok else ", removed from B2")
          + (f"; {failed} failed and stayed in B2" if failed else ""))
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
