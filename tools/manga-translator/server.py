import asyncio
import socket
from typing import List

import httpx
from fastapi import FastAPI, File, Form, HTTPException, Response, UploadFile

from pipeline import LLM_HEALTH_URL, MangaTranslatorPipeline

app = FastAPI(title="EhViewer WiFi Manga Translator", version="1.0.0")
pipeline = MangaTranslatorPipeline()
_translate_lock = asyncio.Lock()


def _get_lan_ips() -> List[str]:
    ips: List[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and not ip.startswith("169.254.") and ip not in ips:
                ips.append(ip)
    except Exception:
        pass
    return ips


@app.get("/health")
async def health():
    llm_ready = False
    try:
        async with httpx.AsyncClient(timeout=2.0) as client:
            r = await client.get(LLM_HEALTH_URL)
            llm_ready = r.status_code == 200
    except Exception:
        llm_ready = False

    return {
        "status": "ok",
        "llm_ready": llm_ready,
        "model": "Qwen4-35B-A3B-Uncensored",
        "ocr_engine": pipeline.ocr_engine_label(),
        "lan_urls": [f"http://{ip}:8085" for ip in _get_lan_ips()],
    }


@app.post("/translate")
async def translate_page(
    file: UploadFile = File(...),
    source_lang: str = Form("auto"),
    target_lang: str = Form("zh-CN"),
):
    image_bytes = await file.read()
    if not image_bytes:
        raise HTTPException(status_code=400, detail="Empty image file")

    async with _translate_lock:
        try:
            out_bytes, block_count, elapsed_ms = await asyncio.to_thread(
                pipeline.process_image_bytes,
                image_bytes,
                source_lang,
                target_lang,
            )
        except httpx.ConnectError:
            raise HTTPException(
                status_code=503,
                detail="Cannot connect to local Qwen4 model on 127.0.0.1:8080. Please start Qwen4-Local first.",
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        except Exception as exc:
            raise HTTPException(status_code=500, detail=f"Translation error: {exc}")

    return Response(
        content=out_bytes,
        media_type="image/jpeg",
        headers={
            "X-Translated-Blocks": str(block_count),
            "X-Elapsed-Ms": str(elapsed_ms),
            "X-Ocr-Engine": pipeline.ocr_engine_label(),
        },
    )
