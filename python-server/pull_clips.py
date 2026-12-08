#!/usr/bin/env python3
"""
Pull clips from your server to this machine (decrypted), then delete them from B2.

  python pull_clips.py --url https://your-app.onrender.com --key YOUR_API_KEY
  python pull_clips.py --cam cam1 --out ~/clips --batch 50
  python pull_clips.py --keep            # download only, delete nothing

--url / --key can also come from env vars CLIPS_URL / API_KEY (a .env file is read if
python-dotenv is installed). Only the standard library is needed otherwise.

Safety: a clip is deleted from the cloud ONLY after it was extracted, its size matches
the zip entry and the zip passed its CRC check. Anything missing stays in the cloud.
"""
import argparse
import json
import os
import shutil
import sys
import tempfile
import time
import urllib.error
import urllib.request
import zipfile

try:
    from dotenv import load_dotenv
    load_dotenv()
except ImportError:
    pass


def call(method, url, key, body=None, sink=None, tries=4, timeout=180):
    """JSON in/out, or stream the response body into `sink`. Retries (Render cold starts ~1 min)."""
    data = json.dumps(body).encode() if body is not None else None
    headers = {"X-API-Key": key}
    if data is not None:
        headers["Content-Type"] = "application/json"
    for attempt in range(1, tries + 1):
        try:
            req = urllib.request.Request(url, data=data, method=method, headers=headers)
            with urllib.request.urlopen(req, timeout=timeout) as r:
                if sink is not None:
                    sink.seek(0)
                    sink.truncate()
                    shutil.copyfileobj(r, sink, 1 << 20)
                    return None
                return json.loads(r.read() or b"null")
        except urllib.error.HTTPError as e:
            if e.code in (502, 503, 504) and attempt < tries:
                time.sleep(5 * attempt)
                continue
            raise SystemExit(f"{method} {url} -> HTTP {e.code}: {e.read()[:200].decode(errors='replace')}")
        except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
            if attempt == tries:
                raise SystemExit(f"{method} {url} failed: {e}")
            time.sleep(5 * attempt)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--url", default=os.getenv("CLIPS_URL"))
    ap.add_argument("--key", default=os.getenv("API_KEY"))
    ap.add_argument("--out", default="clips", help="folder to save into (default ./clips)")
    ap.add_argument("--cam", help="only this camera")
    ap.add_argument("--batch", type=int, default=50, help="clips per zip, max 200 (default 50)")
    ap.add_argument("--keep", action="store_true", help="do not delete from the cloud")
    a = ap.parse_args()
    if not a.url or not a.key:
        sys.exit("need --url and --key (or CLIPS_URL / API_KEY env vars)")
    base = a.url.rstrip("/")
    batch = max(1, min(a.batch, 200))
    os.makedirs(a.out, exist_ok=True)

    total_ok = total_missing = 0
    after = ""
    while True:
        q = f"limit={batch}" + (f"&cam={a.cam}" if a.cam else "") + (f"&after={after}" if after else "")
        listing = call("GET", f"{base}/clips?{q}", a.key)
        names = [c["name"] for c in listing["clips"]]
        if not names:
            if listing.get("pending_upload"):
                print(f"{listing['pending_upload']} clip(s) still being processed on the server; run again shortly.")
            break

        with tempfile.NamedTemporaryFile(dir=a.out, suffix=".zip.tmp", delete=False) as tmp:
            tmp_path = tmp.name
            call("POST", f"{base}/clips/zip", a.key, {"names": names}, sink=tmp, timeout=600)

        ok = []
        try:
            with zipfile.ZipFile(tmp_path) as z:
                bad = z.testzip()
                if bad:
                    sys.exit(f"corrupt zip entry {bad}; nothing deleted for this batch")
                for name in names:
                    member = name[:-4]  # strip ".enc"
                    try:
                        info = z.getinfo(member)
                    except KeyError:
                        continue
                    dest = os.path.join(a.out, member)
                    with z.open(info) as src, open(dest + ".part", "wb") as dst:
                        shutil.copyfileobj(src, dst, 1 << 20)
                    if os.path.getsize(dest + ".part") != info.file_size:
                        os.remove(dest + ".part")
                        continue
                    os.replace(dest + ".part", dest)
                    ok.append(name)
        finally:
            os.remove(tmp_path)

        missing = [n for n in names if n not in ok]
        if ok and not a.keep:
            call("POST", f"{base}/clips/delete", a.key, {"names": ok})
        total_ok += len(ok)
        total_missing += len(missing)
        print(f"batch: saved {len(ok)}/{len(names)}" + ("" if a.keep else ", deleted from cloud")
              + (f"  (skipped {len(missing)}: {', '.join(missing[:3])}...)" if missing else ""))
        after = names[-1]
        if len(names) < batch:
            break

    print(f"done: {total_ok} clip(s) saved to {os.path.abspath(a.out)}"
          + (f", {total_missing} left in the cloud" if total_missing else ""))


if __name__ == "__main__":
    main()
