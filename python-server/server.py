"""
AirDraw clip server.

STORAGE_MODE=local  (default)  -> original behaviour: save the raw upload to ./uploads
STORAGE_MODE=cloud             -> upload -> spool -> compress (ffmpeg) -> encrypt (AES-256-GCM)
                                  -> Backblaze B2 (S3 API). Laptop pulls clips back through
                                  this server, which decrypts them on the way out.

Object format in the bucket:  b"CLP1" | 12-byte nonce | AES-GCM(ciphertext + tag)
The object key (e.g. cam1_20261207_101010_123.mp4.enc) is bound in as associated
data, so renaming an object in the B2 console makes it undecryptable on purpose.
"""
import asyncio
import base64
import hmac
import itertools
import logging
import os
import re
import shutil
import subprocess
import time
import zipfile
from collections import deque
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from types import SimpleNamespace

from dotenv import load_dotenv
from fastapi import Depends, FastAPI, Header, HTTPException, Query, Request
from fastapi.responses import Response, StreamingResponse
from pydantic import BaseModel, Field

load_dotenv()
logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("clips")


def env(name, default=None):
    v = os.getenv(name)
    return v if v not in (None, "") else default


MODE = env("STORAGE_MODE", "local").lower()
UPLOADS_DIR = env("UPLOADS_DIR", "uploads")
SPOOL_DIR = env("SPOOL_DIR", "spool")
MAX_UPLOAD_BYTES = int(env("MAX_UPLOAD_MB", "100")) * 1024 * 1024
MAX_SPOOL_BYTES = int(env("MAX_SPOOL_MB", "300")) * 1024 * 1024

MAGIC = b"CLP1"
CAM_RE = re.compile(r"[^A-Za-z0-9_-]")
NAME_RE = re.compile(r"^[A-Za-z0-9_-]{1,32}_\d{8}_\d{6}_\d{3}\.mp4\.enc$")

cloud = SimpleNamespace()  # filled in by init_cloud()


# --------------------------------------------------------------------------- helpers
def sanitize_cam(cam):
    return CAM_RE.sub("", cam or "")[:32] or "unknown"


def check_key(given, expected):
    if not given or not expected or not hmac.compare_digest(given.encode(), expected.encode()):
        raise HTTPException(401, "bad or missing X-API-Key header")


def valid_name(name):
    if not NAME_RE.match(name):
        raise HTTPException(400, f"invalid clip name: {name!r}")


def encrypt_clip(data: bytes, name: str) -> bytes:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    nonce = os.urandom(12)
    return MAGIC + nonce + AESGCM(cloud.enc_key).encrypt(nonce, data, name.encode())


def decrypt_clip(blob: bytes, name: str) -> bytes:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    if blob[:4] != MAGIC:
        raise ValueError("not a CLP1 object")
    return AESGCM(cloud.enc_key).decrypt(blob[4:16], blob[16:], name.encode())


def find_ffmpeg():
    p = env("FFMPEG_BIN") or shutil.which("ffmpeg")
    if p:
        return p
    try:
        import imageio_ffmpeg
        return imageio_ffmpeg.get_ffmpeg_exe()
    except Exception:
        return None


def has_encoder(ffmpeg, enc):
    try:
        out = subprocess.run([ffmpeg, "-hide_banner", "-encoders"], capture_output=True,
                             text=True, timeout=30).stdout
        return re.search(rf"\b{re.escape(enc)}\b", out) is not None
    except Exception:
        return False


def make_s3():
    import boto3
    from botocore.config import Config

    endpoint = env("B2_ENDPOINT")
    if not endpoint.startswith("http"):
        endpoint = "https://" + endpoint
    m = re.search(r"s3\.([a-z0-9-]+)\.backblazeb2\.com", endpoint)
    region = env("B2_REGION") or (m.group(1) if m else "us-east-1")
    kw = dict(signature_version="s3v4", retries={"max_attempts": 5, "mode": "standard"},
              s3={"addressing_style": "path"}, max_pool_connections=16)
    try:  # boto3 >= 1.36 adds checksum headers by default that some S3-compatibles reject
        cfg = Config(request_checksum_calculation="when_required",
                     response_checksum_validation="when_required", **kw)
    except TypeError:
        cfg = Config(**kw)
    return boto3.client("s3", endpoint_url=endpoint, region_name=region, config=cfg,
                        aws_access_key_id=env("keyID"), aws_secret_access_key=env("applicationKey"))


def init_cloud():
    required = ["keyID", "applicationKey", "B2_ENDPOINT", "B2_BUCKET", "ENCRYPTION_KEY", "API_KEY"]
    missing = [k for k in required if not env(k)]
    if missing:
        raise RuntimeError(f"STORAGE_MODE=cloud but these env vars are missing: {', '.join(missing)}")

    raw = env("ENCRYPTION_KEY")
    cloud.enc_key = base64.urlsafe_b64decode(raw + "=" * (-len(raw) % 4))
    if len(cloud.enc_key) != 32:
        raise RuntimeError("ENCRYPTION_KEY must be 32 random bytes, base64url encoded")

    cloud.api_key = env("API_KEY")
    cloud.upload_key = env("UPLOAD_KEY", cloud.api_key)
    cloud.bucket = env("B2_BUCKET")
    cloud.s3 = make_s3()

    cloud.compress = env("COMPRESS", "1").lower() in ("1", "true", "yes")
    cloud.codec = env("VIDEO_CODEC", "h265").lower()
    if cloud.codec not in ("h265", "h264"):
        raise RuntimeError("VIDEO_CODEC must be h265 or h264")
    default_crf, default_preset = {"h265": ("28", "fast"), "h264": ("24", "medium")}[cloud.codec]
    cloud.crf = env("CRF", default_crf)
    cloud.preset = env("PRESET", default_preset)
    cloud.max_height = int(env("MAX_HEIGHT", "0"))
    cloud.audio_kbps = int(env("AUDIO_KBPS", "64"))
    cloud.ffmpeg_timeout = int(env("FFMPEG_TIMEOUT", "180"))
    cloud.workers = int(env("WORKERS", "1"))
    cloud.upload_retries = int(env("UPLOAD_RETRIES", "5"))
    cloud.zip_prefetch = int(env("ZIP_PREFETCH", "4"))

    cloud.ffmpeg = find_ffmpeg() if cloud.compress else None
    if cloud.compress:
        enc = "libx265" if cloud.codec == "h265" else "libx264"
        if not cloud.ffmpeg:
            log.warning("ffmpeg not found -> compression disabled, clips are uploaded as-is")
            cloud.compress = False
        elif not has_encoder(cloud.ffmpeg, enc):
            log.warning("ffmpeg has no %s encoder -> compression disabled", enc)
            cloud.compress = False
    log.info("cloud mode: bucket=%s compress=%s codec=%s crf=%s preset=%s workers=%s",
             cloud.bucket, cloud.compress, cloud.codec, cloud.crf, cloud.preset, cloud.workers)

    cloud.queue = None  # created inside the running loop
    cloud.inflight = set()
    cloud.stats = {"uploaded": 0, "failed_attempts": 0, "bytes_in": 0, "bytes_out": 0, "last_error": None}


def spool_bytes():
    return sum(e.stat().st_size for e in os.scandir(SPOOL_DIR) if e.is_file())


# --------------------------------------------------------------------------- pipeline
def build_ffmpeg_cmd(src, dst):
    c = cloud
    cmd = [c.ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-i", src,
           "-map", "0:v:0", "-map", "0:a:0?"]
    if c.max_height:
        cmd += ["-vf", f"scale=-2:'min({c.max_height},ih)'"]
    if c.codec == "h265":
        cmd += ["-c:v", "libx265", "-preset", c.preset, "-crf", c.crf, "-tag:v", "hvc1",
                "-x265-params", "log-level=error"]
    else:
        cmd += ["-c:v", "libx264", "-preset", c.preset, "-crf", c.crf]
    cmd += ["-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", f"{c.audio_kbps}k",
            "-movflags", "+faststart", "-f", "mp4", dst]
    return cmd


async def compress(src):
    """Returns path of the compressed copy, or None if ffmpeg failed / timed out."""
    dst = src + ".tmp"
    proc = await asyncio.create_subprocess_exec(
        *build_ffmpeg_cmd(src, dst), stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.PIPE)
    try:
        _, err = await asyncio.wait_for(proc.communicate(), cloud.ffmpeg_timeout)
    except asyncio.TimeoutError:
        proc.kill()
        await proc.wait()
        log.warning("ffmpeg timed out after %ss on %s -> sending original", cloud.ffmpeg_timeout, src)
        _rm(dst)
        return None
    if proc.returncode != 0:
        log.warning("ffmpeg failed on %s: %s -> sending original", src, err.decode(errors="replace")[-300:])
        _rm(dst)
        return None
    return dst


def _rm(path):
    try:
        os.remove(path)
    except FileNotFoundError:
        pass


def _read(path):
    with open(path, "rb") as f:
        return f.read()


async def process_clip(path):
    key = os.path.basename(path) + ".enc"
    raw_size = os.path.getsize(path)
    send_path, tmp = path, None
    if cloud.compress:
        t0 = time.monotonic()
        tmp = await compress(path)
        if tmp:
            new_size = os.path.getsize(tmp)
            if 0 < new_size < raw_size:
                send_path = tmp
                log.info("compressed %s: %.2f MB -> %.2f MB (%.1fx) in %.1fs", key, raw_size / 1e6,
                         new_size / 1e6, raw_size / new_size, time.monotonic() - t0)
            else:
                log.info("compression did not help for %s, keeping original", key)
    try:
        data = await asyncio.to_thread(_read, send_path)
        blob = await asyncio.to_thread(encrypt_clip, data, key)
        for attempt in range(cloud.upload_retries):
            try:
                await asyncio.to_thread(cloud.s3.put_object, Bucket=cloud.bucket, Key=key, Body=blob,
                                        ContentType="application/octet-stream")
                cloud.stats["uploaded"] += 1
                cloud.stats["bytes_in"] += raw_size
                cloud.stats["bytes_out"] += len(blob)
                _rm(path)
                log.info("stored %s (%.2f MB encrypted)", key, len(blob) / 1e6)
                return
            except Exception as e:  # noqa: BLE001
                cloud.stats["failed_attempts"] += 1
                cloud.stats["last_error"] = f"{type(e).__name__}: {e}"[:300]
                log.warning("upload of %s failed (attempt %d): %s", key, attempt + 1, e)
                await asyncio.sleep(min(60, 2 ** attempt))
        log.error("giving up on %s for now; it stays in the spool and is retried by the sweeper", key)
    finally:
        if tmp:
            _rm(tmp)


async def worker():
    while True:
        path = await cloud.queue.get()
        try:
            if os.path.exists(path):
                await process_clip(path)
        except Exception:  # noqa: BLE001
            log.exception("unexpected error processing %s", path)
        finally:
            cloud.inflight.discard(path)
            cloud.queue.task_done()


def enqueue(path):
    if path not in cloud.inflight:
        cloud.inflight.add(path)
        cloud.queue.put_nowait(path)


async def sweeper():
    """Re-queues anything left in the spool (restart, or an upload that kept failing)."""
    while True:
        try:
            for f in sorted(os.listdir(SPOOL_DIR)):
                if f.endswith(".mp4"):
                    enqueue(os.path.join(SPOOL_DIR, f))
        except Exception:  # noqa: BLE001
            log.exception("sweeper error")
        await asyncio.sleep(60)


@asynccontextmanager
async def lifespan(app):
    tasks = []
    if MODE == "cloud":
        init_cloud()
        os.makedirs(SPOOL_DIR, exist_ok=True)
        for f in os.listdir(SPOOL_DIR):  # half-written leftovers
            if f.endswith((".part", ".tmp")):
                _rm(os.path.join(SPOOL_DIR, f))
        cloud.queue = asyncio.Queue()
        tasks = [asyncio.create_task(worker()) for _ in range(cloud.workers)]
        tasks.append(asyncio.create_task(sweeper()))
    elif MODE == "local":
        os.makedirs(UPLOADS_DIR, exist_ok=True)
    else:
        raise RuntimeError("STORAGE_MODE must be 'local' or 'cloud'")
    yield
    for t in tasks:
        t.cancel()


app = FastAPI(lifespan=lifespan)


# --------------------------------------------------------------------------- upload
@app.post("/upload")
async def upload_video(request: Request, x_api_key: str | None = Header(default=None)):
    cam = sanitize_cam(request.query_params.get("cam", "unknown"))

    cl = request.headers.get("content-length")
    if cl and cl.isdigit() and int(cl) > MAX_UPLOAD_BYTES:
        raise HTTPException(413, "clip too large")
    if MODE == "cloud":
        check_key(x_api_key, cloud.upload_key)

    body = await request.body()
    if not body:
        raise HTTPException(status_code=400, detail="empty body")
    if len(body) > MAX_UPLOAD_BYTES:
        raise HTTPException(413, "clip too large")

    if MODE == "local":  # original behaviour
        timestamp = datetime.now().strftime("%Y%m%d_%H%M%S_%f")[:-3]
        filename = f"{cam}_{timestamp}.mp4"
        with open(os.path.join(UPLOADS_DIR, filename), "wb") as f:
            f.write(body)
        print(f"Saved {filename} ({len(body)} bytes)")
        return {"status": "saved", "filename": filename}

    if spool_bytes() + len(body) > MAX_SPOOL_BYTES:
        raise HTTPException(503, "server backlog is full, retry later")
    timestamp = datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S_%f")[:-3]
    filename = f"{cam}_{timestamp}.mp4"
    path = os.path.join(SPOOL_DIR, filename)
    with open(path + ".part", "wb") as f:
        f.write(body)
    os.replace(path + ".part", path)  # atomic: the sweeper never sees half-written files
    enqueue(path)
    return {"status": "queued", "filename": filename, "backlog": len(cloud.inflight)}


@app.get("/health")
def health():
    info = {"ok": True, "mode": MODE}
    if MODE == "cloud":
        info["backlog"] = len(cloud.inflight)
    return info


# --------------------------------------------------------------------------- retrieval (cloud only)
def require_read(x_api_key: str | None = Header(default=None)):
    if MODE != "cloud":
        raise HTTPException(404, "clip retrieval needs STORAGE_MODE=cloud")
    check_key(x_api_key, cloud.api_key)


def fetch_plain(name):
    from botocore.exceptions import ClientError
    try:
        blob = cloud.s3.get_object(Bucket=cloud.bucket, Key=name)["Body"].read()
    except ClientError as e:
        if e.response.get("Error", {}).get("Code") in ("NoSuchKey", "404", "NotFound"):
            raise HTTPException(404, f"{name} not found")
        raise HTTPException(502, f"storage error: {e}")
    try:
        return decrypt_clip(blob, name)
    except Exception:  # noqa: BLE001
        raise HTTPException(500, f"cannot decrypt {name} (wrong ENCRYPTION_KEY or corrupted object)")


@app.get("/clips", dependencies=[Depends(require_read)])
def list_clips(limit: int = Query(100, ge=1, le=1000), cam: str | None = None, after: str | None = None):
    """Oldest first within each cam. `after` = last name you already handled (pagination)."""
    kw = {}
    if cam:
        kw["Prefix"] = sanitize_cam(cam) + "_"
    if after:
        kw["StartAfter"] = after
    r = cloud.s3.list_objects_v2(Bucket=cloud.bucket, MaxKeys=limit, **kw)
    clips = [{"name": o["Key"], "size": o["Size"], "modified": o["LastModified"].isoformat()}
             for o in r.get("Contents", []) if NAME_RE.match(o["Key"])]
    return {"count": len(clips), "pending_upload": len(cloud.inflight), "clips": clips}


@app.get("/clips/{name}", dependencies=[Depends(require_read)])
def get_clip(name: str, request: Request, stream: bool = False):
    """Decrypted clip. Saves with `curl -OJ`; ?stream=1 makes it play inline. Supports Range."""
    valid_name(name)
    plain = fetch_plain(name)
    total = len(plain)
    headers = {"Content-Disposition": f'{"inline" if stream else "attachment"}; filename="{name[:-4]}"',
               "Accept-Ranges": "bytes", "Cache-Control": "no-store"}
    rng = request.headers.get("range")
    m = re.fullmatch(r"bytes=(\d*)-(\d*)", rng.strip()) if rng else None
    if m and (m.group(1) or m.group(2)):
        if m.group(1):
            start = int(m.group(1))
            end = min(int(m.group(2)), total - 1) if m.group(2) else total - 1
        else:  # suffix range: last N bytes
            start, end = max(0, total - int(m.group(2))), total - 1
        if start >= total or start > end:
            return Response(status_code=416, headers={"Content-Range": f"bytes */{total}"})
        headers["Content-Range"] = f"bytes {start}-{end}/{total}"
        return Response(plain[start:end + 1], status_code=206, media_type="video/mp4", headers=headers)
    return Response(plain, media_type="video/mp4", headers=headers)


class Names(BaseModel):
    names: list[str] = Field(min_length=1, max_length=200)


class _Sink:
    """Unseekable write target so the zip can be streamed instead of built in memory."""
    def __init__(self):
        self.buf = bytearray()

    def write(self, b):
        self.buf += b
        return len(b)

    def flush(self):
        pass

    def drain(self):
        d = bytes(self.buf)
        self.buf.clear()
        return d


def zip_stream(names):
    sink = _Sink()
    zf = zipfile.ZipFile(sink, "w", zipfile.ZIP_STORED)  # clips are already compressed

    def fetch(n):
        try:
            return n, fetch_plain(n)
        except HTTPException as e:
            log.warning("zip: skipping %s (%s)", n, e.detail)
            return n, None

    with ThreadPoolExecutor(cloud.zip_prefetch) as pool:
        it = iter(names)
        pending = deque(pool.submit(fetch, n) for n in itertools.islice(it, cloud.zip_prefetch))
        while pending:
            n, data = pending.popleft().result()
            nxt = next(it, None)
            if nxt:
                pending.append(pool.submit(fetch, nxt))
            if data is None:
                continue
            zi = zipfile.ZipInfo(n[:-4], time.localtime()[:6])
            zi.compress_type = zipfile.ZIP_STORED
            zi.external_attr = 0o600 << 16
            zf.writestr(zi, data)
            yield sink.drain()
    zf.close()
    yield sink.drain()


@app.post("/clips/zip", dependencies=[Depends(require_read)])
def zip_clips(req: Names):
    """Decrypted clips as one streamed zip. Clips that no longer exist are simply left out."""
    names = list(dict.fromkeys(req.names))
    for n in names:
        valid_name(n)
    return StreamingResponse(zip_stream(names), media_type="application/zip",
                             headers={"Content-Disposition": 'attachment; filename="clips.zip"'})


def delete_names(names):
    """Removes every version of each key so the space is freed immediately (B2 keeps hidden versions)."""
    wanted = set(names)
    targets = []
    try:
        kw = {}
        while True:
            r = cloud.s3.list_object_versions(Bucket=cloud.bucket, MaxKeys=1000, **kw)
            entries = r.get("Versions", []) + r.get("DeleteMarkers", [])
            targets += [(v["Key"], v.get("VersionId")) for v in entries if v["Key"] in wanted]
            if not r.get("IsTruncated") or (entries and max(v["Key"] for v in entries) > max(wanted)):
                break
            kw = {"KeyMarker": r["NextKeyMarker"]}
            if r.get("NextVersionIdMarker"):
                kw["VersionIdMarker"] = r["NextVersionIdMarker"]
    except Exception as e:  # noqa: BLE001
        log.warning("list_object_versions failed (%s) -> plain delete", e)
        targets = [(k, None) for k in wanted]

    def rm(t):
        key, ver = t
        extra = {"VersionId": ver} if ver and ver != "null" else {}
        cloud.s3.delete_object(Bucket=cloud.bucket, Key=key, **extra)
        return key

    with ThreadPoolExecutor(8) as pool:
        done = set(pool.map(rm, targets))
    return sorted(done | (wanted - {k for k, _ in targets}))  # already-gone counts as deleted


@app.post("/clips/delete", dependencies=[Depends(require_read)])
def delete_clips(req: Names):
    for n in req.names:
        valid_name(n)
    gone = delete_names(list(dict.fromkeys(req.names)))
    return {"deleted": gone}


@app.delete("/clips/{name}", dependencies=[Depends(require_read)])
def delete_clip(name: str):
    valid_name(name)
    return {"deleted": delete_names([name])}


if __name__ == "__main__":
    import uvicorn
    uvicorn.run(app, host="0.0.0.0", port=int(env("PORT", "5000")))
