import asyncio
import ctypes
import json
import os
import socket
import time
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Dict, List, Optional

import httpx
from fastapi import FastAPI, File, Form, Header, HTTPException, Request, Response, UploadFile
from pydantic import BaseModel

from job_queue import JobQueueManager
from pipeline import LLM_HEALTH_URL, MangaTranslatorPipeline, PageUntranslatedError

pipeline = MangaTranslatorPipeline()
_translate_lock = asyncio.Lock()
_interactive_waiters = 0
_interactive_idle_event = asyncio.Event()
_interactive_idle_event.set()

MAX_UPLOAD_BYTES = int(os.environ.get("MANGA_MAX_UPLOAD_BYTES", str(20 * 1024 * 1024)))
API_TOKEN = os.environ.get("MANGA_TOKEN", "").strip()
SERVER_PORT = int(os.environ.get("MANGA_SERVER_PORT", "8085"))
DISCOVERY_PORT = int(os.environ.get("MANGA_DISCOVERY_PORT", "18089"))
DISCOVERY_PROBE_MAGIC = "EHVIEWER_TRANSLATE_DISCOVER_V1"
DISCOVERY_REPLY_MAGIC = "EHVIEWER_TRANSLATE_HERE_V1"
QUEUE_DIR = Path(os.environ.get("MANGA_QUEUE_DIR", str(Path(__file__).resolve().parent / "queue_jobs")))

_ES_CONTINUOUS = 0x80000000
_ES_SYSTEM_REQUIRED = 0x00000001
_awake_refcount = 0


def _apply_windows_stay_awake(awake: bool) -> None:
    if os.name != "nt":
        return
    try:
        flags = (_ES_CONTINUOUS | _ES_SYSTEM_REQUIRED) if awake else _ES_CONTINUOUS
        ctypes.windll.kernel32.SetThreadExecutionState(flags)
    except Exception:
        pass


def _stay_awake_callback(awake: bool) -> None:
    global _awake_refcount
    if awake:
        _awake_refcount += 1
        if _awake_refcount == 1:
            _apply_windows_stay_awake(True)
    else:
        _awake_refcount = max(0, _awake_refcount - 1)
        if _awake_refcount == 0:
            _apply_windows_stay_awake(False)


job_queue = JobQueueManager(
    queue_root=QUEUE_DIR,
    pipeline=pipeline,
    translate_lock=_translate_lock,
    interactive_idle_event=_interactive_idle_event,
    stay_awake_cb=_stay_awake_callback,
)


@asynccontextmanager
async def lifespan(_app: FastAPI):
    job_queue.load_existing_jobs()
    job_queue.start_worker()
    discovery_transport = await _start_discovery_server(asyncio.get_running_loop())
    try:
        yield
    finally:
        if discovery_transport is not None:
            discovery_transport.close()
        await job_queue.stop_worker()


app = FastAPI(title="EhViewer WiFi Manga Translator", version="1.3.0", lifespan=lifespan)


class CreateJobRequest(BaseModel):
    gallery_key: str
    gid: int = -1
    title: str = ""
    total_pages: int = 0
    source_lang: str = "auto"
    target_lang: str = "zh-CN"


class CommitJobRequest(BaseModel):
    total_pages: Optional[int] = None


def _is_filtered_ip(ip: str) -> bool:
    if ip.startswith("127.") or ip.startswith("169.254."):
        return True
    # Filter Clash / Mihomo TUN virtual adapter range (198.18.0.0/15)
    if ip.startswith("198.18.") or ip.startswith("198.19."):
        return True
    return False


def _ip_sort_key(ip: str) -> tuple:
    if ip.startswith("192.168."):
        return (0, ip)
    if ip.startswith("10."):
        return (1, ip)
    if ip.startswith("172."):
        return (2, ip)
    return (3, ip)


def _get_lan_ips() -> List[str]:
    ips: List[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if not _is_filtered_ip(ip) and ip not in ips:
                ips.append(ip)
    except Exception:
        pass
    ips.sort(key=_ip_sort_key)
    return ips


def _select_best_ip_for_peer(peer_ip: str, lan_ips: List[str]) -> Optional[str]:
    if peer_ip == "127.0.0.1":
        return "127.0.0.1"
    if not lan_ips:
        return None
    peer_parts = peer_ip.split(".")
    if len(peer_parts) == 4:
        prefix24 = ".".join(peer_parts[:3]) + "."
        for ip in lan_ips:
            if ip.startswith(prefix24):
                return ip
        prefix16 = ".".join(peer_parts[:2]) + "."
        for ip in lan_ips:
            if ip.startswith(prefix16):
                return ip
    return lan_ips[0]


def _build_discovery_payload(peer_ip: str) -> bytes:
    lan_ips = _get_lan_ips()
    best_ip = _select_best_ip_for_peer(peer_ip, lan_ips)
    payload = {
        "magic": DISCOVERY_REPLY_MAGIC,
        "service": "ehviewer-manga-translator",
        "port": SERVER_PORT,
        "url": f"http://{best_ip}:{SERVER_PORT}" if best_ip else "",
        "lan_urls": [f"http://{ip}:{SERVER_PORT}" for ip in lan_ips],
        "queue_supported": True,
        "model": "Qwen4-35B-A3B-Uncensored",
        "hostname": socket.gethostname(),
    }
    return json.dumps(payload, ensure_ascii=False).encode("utf-8")


class _DiscoveryProtocol(asyncio.DatagramProtocol):
    def __init__(self) -> None:
        self.transport: Optional[asyncio.DatagramTransport] = None
        self._last_log_by_peer: Dict[str, float] = {}

    def connection_made(self, transport: asyncio.BaseTransport) -> None:
        self.transport = transport  # type: ignore[assignment]

    def datagram_received(self, data: bytes, addr) -> None:
        if self.transport is None:
            return
        try:
            text = data[:512].decode("utf-8", errors="ignore")
        except Exception:
            return
        if DISCOVERY_PROBE_MAGIC not in text:
            return
        peer_ip = addr[0] if addr else ""
        try:
            reply_bytes = _build_discovery_payload(peer_ip)
            self.transport.sendto(reply_bytes, addr)
            now = time.monotonic()
            last_ts = self._last_log_by_peer.get(peer_ip, 0.0)
            if now - last_ts >= 10.0:
                self._last_log_by_peer[peer_ip] = now
                best_ip = _select_best_ip_for_peer(peer_ip, _get_lan_ips())
                best_url = f"http://{best_ip}:{SERVER_PORT}" if best_ip else f":{SERVER_PORT}"
                print(f"[{_ts()}] [自动发现] 已回应手机 ({peer_ip}) -> {best_url}", flush=True)
        except Exception:
            pass


async def _start_discovery_server(
    loop: asyncio.AbstractEventLoop,
    port: Optional[int] = None,
) -> Optional[asyncio.DatagramTransport]:
    bind_port = DISCOVERY_PORT if port is None else port
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.bind(("0.0.0.0", bind_port))
        sock.setblocking(False)
        transport, _proto = await loop.create_datagram_endpoint(_DiscoveryProtocol, sock=sock)
        actual_port = transport.get_extra_info("sockname")[1]
        print(f"[{_ts()}] [自动发现] UDP 局域网发现服务已就绪 (端口 {actual_port})", flush=True)
        return transport  # type: ignore[return-value]
    except Exception as exc:
        try:
            sock.close()
        except Exception:
            pass
        print(f"[{_ts()}] [自动发现] 警告：UDP 发现端口 {bind_port} 启动失败（不影响 HTTP 服务）：{exc}", flush=True)
        return None


def _ts() -> str:
    return time.strftime("%H:%M:%S")


def _client_ip(request: Request) -> str:
    return request.client.host if request.client else "unknown"


def _check_auth(x_token: Optional[str]) -> None:
    if API_TOKEN and (x_token or "").strip() != API_TOKEN:
        raise HTTPException(status_code=401, detail="Invalid or missing X-Token")


async def _read_upload_bytes(request: Request, file: UploadFile) -> bytes:
    content_len = request.headers.get("content-length", "")
    if content_len.isdigit() and int(content_len) > MAX_UPLOAD_BYTES + 65536:
        raise HTTPException(status_code=413, detail="Uploaded image exceeds maximum allowed size (20 MB)")
    image_bytes = await file.read(MAX_UPLOAD_BYTES + 1)
    if len(image_bytes) > MAX_UPLOAD_BYTES:
        raise HTTPException(status_code=413, detail="Uploaded image exceeds maximum allowed size (20 MB)")
    if not image_bytes:
        raise HTTPException(status_code=400, detail="Empty image file")
    return image_bytes


@app.get("/health")
async def health(request: Request):
    llm_ready = False
    try:
        async with httpx.AsyncClient(timeout=2.0) as client:
            r = await client.get(LLM_HEALTH_URL)
            llm_ready = r.status_code == 200
    except Exception:
        llm_ready = False

    client_ip = _client_ip(request)
    if client_ip not in ("127.0.0.1", "::1"):
        status_text = "Qwen4 已就绪" if llm_ready else "Qwen4 未就绪"
        print(f"[{_ts()}] [连接检测] 手机 ({client_ip}) 已连上本机 · {status_text}", flush=True)

    return {
        "status": "ok",
        "llm_ready": llm_ready,
        "auth_required": bool(API_TOKEN),
        "model": "Qwen4-35B-A3B-Uncensored",
        "ocr_engine": pipeline.ocr_engine_label(),
        "lan_urls": [f"http://{ip}:{SERVER_PORT}" for ip in _get_lan_ips()],
        "queue_supported": True,
        "queue_version": 1,
        "queue_summary": job_queue.get_queue_summary(),
    }


@app.post("/jobs")
async def create_job(
    body: CreateJobRequest,
    x_token: Optional[str] = Header(default=None),
):
    _check_auth(x_token)
    try:
        return job_queue.create_or_resume_job(
            gallery_key=body.gallery_key,
            gid=body.gid,
            title=body.title,
            total_pages=body.total_pages,
            source_lang=body.source_lang,
            target_lang=body.target_lang,
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))


@app.post("/jobs/{job_id}/pages/{page_index}")
async def upload_job_page(
    job_id: str,
    page_index: int,
    request: Request,
    file: UploadFile = File(...),
    x_token: Optional[str] = Header(default=None),
):
    _check_auth(x_token)
    image_bytes = await _read_upload_bytes(request, file)
    try:
        return job_queue.save_uploaded_page(job_id, page_index, image_bytes)
    except KeyError:
        raise HTTPException(status_code=404, detail=f"Job not found: {job_id}")
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))


@app.post("/jobs/{job_id}/commit")
async def commit_job(
    job_id: str,
    body: Optional[CommitJobRequest] = None,
    x_token: Optional[str] = Header(default=None),
):
    _check_auth(x_token)
    try:
        return job_queue.commit_job(job_id, total_pages=body.total_pages if body else None)
    except KeyError:
        raise HTTPException(status_code=404, detail=f"Job not found: {job_id}")
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))


@app.get("/jobs")
async def list_jobs(x_token: Optional[str] = Header(default=None)):
    _check_auth(x_token)
    return {"jobs": job_queue.list_jobs()}


@app.get("/jobs/{job_id}")
async def get_job(job_id: str, x_token: Optional[str] = Header(default=None)):
    _check_auth(x_token)
    try:
        job = job_queue.get_job(job_id)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    if job is None:
        raise HTTPException(status_code=404, detail=f"Job not found: {job_id}")
    return job


@app.get("/jobs/{job_id}/pages/{page_index}")
async def download_job_page(
    job_id: str,
    page_index: int,
    x_token: Optional[str] = Header(default=None),
):
    _check_auth(x_token)
    try:
        result = job_queue.read_done_page(job_id, page_index)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    if result is None:
        raise HTTPException(status_code=404, detail=f"Translated page not ready: {job_id}/{page_index}")
    out_bytes, is_partial = result
    return Response(
        content=out_bytes,
        media_type="image/jpeg",
        headers={"X-Is-Partial": "1" if is_partial else "0"},
    )


@app.post("/jobs/{job_id}/cancel")
async def cancel_job(job_id: str, x_token: Optional[str] = Header(default=None)):
    _check_auth(x_token)
    try:
        job = job_queue.cancel_job(job_id)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    if job is None:
        raise HTTPException(status_code=404, detail=f"Job not found: {job_id}")
    return job


@app.delete("/jobs/{job_id}")
async def delete_job(job_id: str, x_token: Optional[str] = Header(default=None)):
    _check_auth(x_token)
    try:
        deleted = job_queue.delete_job(job_id)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    if not deleted:
        raise HTTPException(status_code=404, detail=f"Job not found: {job_id}")
    return {"deleted": True, "job_id": job_id}


@app.post("/translate")
async def translate_page(
    request: Request,
    file: UploadFile = File(...),
    source_lang: str = Form("auto"),
    target_lang: str = Form("zh-CN"),
    gallery_key: str = Form("_recent"),
    x_token: Optional[str] = Header(default=None),
):
    global _interactive_waiters
    _check_auth(x_token)
    image_bytes = await _read_upload_bytes(request, file)

    client_ip = _client_ip(request)
    kb = max(1, len(image_bytes) // 1024)
    print(
        f"[{_ts()}] [收到手机请求] 来自 {client_ip} · 图片 {kb} KB · 语言={source_lang} · 画廊={gallery_key}",
        flush=True,
    )
    if _translate_lock.locked():
        print(f"[{_ts()}] [排队等待中] 上一页仍在处理，等待 GPU 释放（交互请求优先）...", flush=True)

    _interactive_waiters += 1
    _interactive_idle_event.clear()
    try:
        async with _translate_lock:
            if await request.is_disconnected():
                print(f"[{_ts()}] [请求已取消] 手机 ({client_ip}) 在开始翻译前断开连接", flush=True)
                raise HTTPException(status_code=499, detail="Client disconnected before translation started")
            print(f"[{_ts()}] [开始翻译] 正在 OCR 识图并调用 Qwen4 翻译（手机 {client_ip}）...", flush=True)
            _stay_awake_callback(True)
            try:
                out_bytes, block_count, elapsed_ms, untranslated_count = await asyncio.to_thread(
                    pipeline.process_image_bytes,
                    image_bytes,
                    source_lang,
                    target_lang,
                    gallery_key,
                )
                print(
                    f"[{_ts()}] [翻译完成] 已发回手机 ({client_ip}) · {block_count} 处气泡"
                    f"（未译 {untranslated_count}）· 耗时 {elapsed_ms / 1000.0:.1f}s",
                    flush=True,
                )
            except httpx.ConnectError as exc:
                print(f"[{_ts()}] [翻译失败] 无法连接本地 Qwen4 模型: {exc}", flush=True)
                raise HTTPException(
                    status_code=503,
                    detail="Cannot connect to local Qwen4 model on 127.0.0.1:8080. Please start Qwen4-Local first.",
                )
            except PageUntranslatedError as exc:
                print(f"[{_ts()}] [翻译失败] {exc}", flush=True)
                raise HTTPException(status_code=502, detail=str(exc))
            except ValueError as exc:
                print(f"[{_ts()}] [翻译失败] {exc}", flush=True)
                raise HTTPException(status_code=400, detail=str(exc))
            except Exception as exc:
                print(f"[{_ts()}] [翻译失败] {exc}", flush=True)
                raise HTTPException(status_code=500, detail=f"Translation error: {exc}")
            finally:
                _stay_awake_callback(False)
    finally:
        _interactive_waiters = max(0, _interactive_waiters - 1)
        if _interactive_waiters == 0:
            _interactive_idle_event.set()

    return Response(
        content=out_bytes,
        media_type="image/jpeg",
        headers={
            "X-Translated-Blocks": str(block_count),
            "X-Untranslated-Count": str(untranslated_count),
            "X-Elapsed-Ms": str(elapsed_ms),
            "X-Ocr-Engine": pipeline.ocr_engine_label(),
        },
    )
