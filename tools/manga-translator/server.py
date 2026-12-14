import asyncio
import ctypes
import os
import socket
import time
from typing import List, Optional

import httpx
from fastapi import FastAPI, File, Form, Header, HTTPException, Request, Response, UploadFile

from pipeline import LLM_HEALTH_URL, MangaTranslatorPipeline, PageUntranslatedError

app = FastAPI(title="EhViewer WiFi Manga Translator", version="1.1.0")
pipeline = MangaTranslatorPipeline()
_translate_lock = asyncio.Lock()

MAX_UPLOAD_BYTES = int(os.environ.get("MANGA_MAX_UPLOAD_BYTES", str(20 * 1024 * 1024)))
API_TOKEN = os.environ.get("MANGA_TOKEN", "").strip()
SERVER_PORT = int(os.environ.get("MANGA_SERVER_PORT", "8085"))

_ES_CONTINUOUS = 0x80000000
_ES_SYSTEM_REQUIRED = 0x00000001


def _set_windows_stay_awake(awake: bool) -> None:
    if os.name != "nt":
        return
    try:
        flags = (_ES_CONTINUOUS | _ES_SYSTEM_REQUIRED) if awake else _ES_CONTINUOUS
        ctypes.windll.kernel32.SetThreadExecutionState(flags)
    except Exception:
        pass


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


def _ts() -> str:
    return time.strftime("%H:%M:%S")


def _client_ip(request: Request) -> str:
    return request.client.host if request.client else "unknown"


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
    }


@app.post("/translate")
async def translate_page(
    request: Request,
    file: UploadFile = File(...),
    source_lang: str = Form("auto"),
    target_lang: str = Form("zh-CN"),
    gallery_key: str = Form("_recent"),
    x_token: Optional[str] = Header(default=None),
):
    if API_TOKEN and (x_token or "").strip() != API_TOKEN:
        raise HTTPException(status_code=401, detail="Invalid or missing X-Token")

    content_len = request.headers.get("content-length", "")
    if content_len.isdigit() and int(content_len) > MAX_UPLOAD_BYTES + 65536:
        raise HTTPException(status_code=413, detail="Uploaded image exceeds maximum allowed size (20 MB)")

    image_bytes = await file.read(MAX_UPLOAD_BYTES + 1)
    if len(image_bytes) > MAX_UPLOAD_BYTES:
        raise HTTPException(status_code=413, detail="Uploaded image exceeds maximum allowed size (20 MB)")
    if not image_bytes:
        raise HTTPException(status_code=400, detail="Empty image file")

    client_ip = _client_ip(request)
    kb = max(1, len(image_bytes) // 1024)
    print(
        f"[{_ts()}] [收到手机请求] 来自 {client_ip} · 图片 {kb} KB · 语言={source_lang} · 画廊={gallery_key}",
        flush=True,
    )
    if _translate_lock.locked():
        print(f"[{_ts()}] [排队等待中] 上一页仍在处理，等待 GPU 释放...", flush=True)

    async with _translate_lock:
        if await request.is_disconnected():
            print(f"[{_ts()}] [请求已取消] 手机 ({client_ip}) 在开始翻译前断开连接", flush=True)
            raise HTTPException(status_code=499, detail="Client disconnected before translation started")
        print(f"[{_ts()}] [开始翻译] 正在 OCR 识图并调用 Qwen4 翻译（手机 {client_ip}）...", flush=True)
        _set_windows_stay_awake(True)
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
            _set_windows_stay_awake(False)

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
