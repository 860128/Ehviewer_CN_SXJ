import asyncio
import json
import os
import re
import shutil
import time
from pathlib import Path
from typing import Callable, Dict, List, Optional, Set, Tuple

import httpx

_JOB_ID_SAFE_RE = re.compile(r"^[a-zA-Z0-9._-]{1,128}$")
_JOB_ID_SANITIZE_RE = re.compile(r"[^a-zA-Z0-9._-]")
_ORIG_NAME_RE = re.compile(r"^p_(\d{5})\.bin$")
_OUT_NAME_RE = re.compile(r"^p_(\d{5})\.jpg$")
_PARTIAL_NAME_RE = re.compile(r"^p_(\d{5})\.partial$")

DEFAULT_QUEUE_TTL_DAYS = int(os.environ.get("MANGA_QUEUE_TTL_DAYS", "14"))


def _ts() -> str:
    return time.strftime("%H:%M:%S")


def sanitize_job_id(raw: str) -> str:
    text = (raw or "").strip()
    if not text:
        raise ValueError("job_id / gallery_key cannot be empty")
    if ".." in text or "/" in text or "\\" in text:
        cleaned = _JOB_ID_SANITIZE_RE.sub("_", text)
        cleaned = cleaned.replace("..", "_").strip("._-")
    else:
        cleaned = _JOB_ID_SANITIZE_RE.sub("_", text)
    if not cleaned:
        raise ValueError(f"Invalid job_id: {raw!r}")
    cleaned = cleaned[:128]
    if not _JOB_ID_SAFE_RE.match(cleaned) or cleaned in (".", ".."):
        raise ValueError(f"Invalid job_id: {raw!r}")
    return cleaned


def page_orig_path(job_dir: Path, page_index: int) -> Path:
    return job_dir / "orig" / f"p_{page_index + 1:05d}.bin"


def page_out_path(job_dir: Path, page_index: int) -> Path:
    return job_dir / "out" / f"p_{page_index + 1:05d}.jpg"


def page_partial_path(job_dir: Path, page_index: int) -> Path:
    return job_dir / "out" / f"p_{page_index + 1:05d}.partial"


def _atomic_write_bytes(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f".{path.name}.{os.getpid()}.{time.time_ns()}.tmp")
    try:
        with open(tmp, "wb") as f:
            f.write(data)
            f.flush()
            try:
                os.fsync(f.fileno())
            except OSError:
                pass
        os.replace(tmp, path)
    finally:
        if tmp.exists():
            try:
                tmp.unlink()
            except OSError:
                pass


def _atomic_write_json(path: Path, obj: dict) -> None:
    payload = json.dumps(obj, ensure_ascii=False, indent=2).encode("utf-8")
    _atomic_write_bytes(path, payload)


class JobQueueManager:
    """
    Persistent disk-backed translation job queue for Route B:
    - Phone uploads all original pages quickly into queue_root/<job_id>/orig/
    - PC worker processes queued jobs on GPU, persisting outputs into out/
    - Interactive single-page /translate requests preempt between pages via interactive_idle_event
    - Automatically resumes unfinished jobs across PC restarts
    """

    def __init__(
        self,
        queue_root: Path,
        pipeline,
        translate_lock: asyncio.Lock,
        interactive_idle_event: asyncio.Event,
        stay_awake_cb: Optional[Callable[[bool], None]] = None,
        ttl_days: int = DEFAULT_QUEUE_TTL_DAYS,
    ) -> None:
        self.queue_root = Path(queue_root)
        self.pipeline = pipeline
        self.translate_lock = translate_lock
        self.interactive_idle_event = interactive_idle_event
        self.stay_awake_cb = stay_awake_cb
        self.ttl_days = ttl_days

        self._jobs: Dict[str, dict] = {}
        self._cancel_flags: Set[str] = set()
        self._deleted_flags: Set[str] = set()
        self._running_job_id: Optional[str] = None
        self._wakeup_event: Optional[asyncio.Event] = None
        self._worker_task: Optional[asyncio.Task] = None
        self._stopping = False

    def _ensure_wakeup_event(self) -> asyncio.Event:
        if self._wakeup_event is None:
            self._wakeup_event = asyncio.Event()
        return self._wakeup_event

    def _job_dir(self, job_id: str) -> Path:
        return self.queue_root / sanitize_job_id(job_id)

    def _meta_path(self, job_id: str) -> Path:
        return self._job_dir(job_id) / "meta.json"

    def _persist_meta(self, job: dict) -> None:
        job_id = job["job_id"]
        if job_id in self._deleted_flags:
            return
        _atomic_write_json(self._meta_path(job_id), job)

    def _reconcile_job_files(self, job: dict) -> None:
        job_dir = self._job_dir(job["job_id"])
        orig_dir = job_dir / "orig"
        out_dir = job_dir / "out"

        uploaded: Set[int] = set()
        if orig_dir.is_dir():
            for entry in orig_dir.iterdir():
                if entry.is_file() and entry.stat().st_size > 0:
                    m = _ORIG_NAME_RE.match(entry.name)
                    if m:
                        uploaded.add(int(m.group(1)) - 1)

        done: Set[int] = set()
        partial: Set[int] = set()
        if out_dir.is_dir():
            for entry in out_dir.iterdir():
                if not entry.is_file():
                    continue
                mo = _OUT_NAME_RE.match(entry.name)
                if mo and entry.stat().st_size > 0:
                    done.add(int(mo.group(1)) - 1)
                    continue
                mp = _PARTIAL_NAME_RE.match(entry.name)
                if mp:
                    partial.add(int(mp.group(1)) - 1)

        # Keep any page that is already done inside uploaded_pages too so totals remain consistent
        # even after original files are pruned post-translation.
        merged_uploaded = set(job.get("uploaded_pages", [])) | uploaded | done
        job["uploaded_pages"] = sorted(merged_uploaded)
        job["done_pages"] = sorted(done)
        job["partial_pages"] = sorted(partial & done)

        failed = dict(job.get("failed_pages", {}))
        for p in done:
            failed.pop(str(p), None)
        job["failed_pages"] = failed

    def _serialize(self, job: dict) -> dict:
        uploaded = sorted(job.get("uploaded_pages", []))
        done = sorted(job.get("done_pages", []))
        partial = sorted(job.get("partial_pages", []))
        failed = dict(job.get("failed_pages", {}))
        return {
            "job_id": job["job_id"],
            "gallery_key": job["gallery_key"],
            "gid": int(job.get("gid", -1)),
            "title": job.get("title", ""),
            "source_lang": job.get("source_lang", "auto"),
            "target_lang": job.get("target_lang", "zh-CN"),
            "total_pages": int(job.get("total_pages", 0)),
            "status": job.get("status", "uploading"),
            "uploaded_pages": uploaded,
            "done_pages": done,
            "partial_pages": partial,
            "failed_pages": failed,
            "uploaded_count": len(uploaded),
            "done_count": len(done),
            "failed_count": len(failed),
            "created_at": float(job.get("created_at", 0.0)),
            "updated_at": float(job.get("updated_at", 0.0)),
            "last_error": job.get("last_error"),
        }

    def load_existing_jobs(self) -> None:
        self.queue_root.mkdir(parents=True, exist_ok=True)
        self._jobs.clear()
        self._cancel_flags.clear()
        self._deleted_flags.clear()

        now = time.time()
        ttl_sec = max(1, self.ttl_days) * 86400
        resumed = 0

        for child in list(self.queue_root.iterdir()):
            if not child.is_dir():
                continue
            meta_file = child / "meta.json"
            if not meta_file.is_file():
                continue
            try:
                job = json.loads(meta_file.read_text(encoding="utf-8"))
                job_id = sanitize_job_id(job.get("job_id") or child.name)
                job["job_id"] = job_id
            except Exception as exc:
                print(f"[{_ts()}] [电脑队列] 跳过损坏任务元数据 {child.name}: {exc}", flush=True)
                continue

            status = job.get("status", "uploading")
            updated_at = float(job.get("updated_at", 0.0) or 0.0)
            if status in ("completed", "cancelled") and updated_at > 0 and (now - updated_at) > ttl_sec:
                try:
                    shutil.rmtree(child, ignore_errors=True)
                    print(f"[{_ts()}] [电脑队列] 已清理过期任务 {job_id}", flush=True)
                except Exception:
                    pass
                continue

            self._reconcile_job_files(job)
            if status == "running":
                job["status"] = "queued"
                job["updated_at"] = now
                resumed += 1
            elif status == "queued":
                resumed += 1

            self._jobs[job_id] = job
            self._persist_meta(job)

        if self._jobs:
            print(
                f"[{_ts()}] [电脑队列] 已加载 {len(self._jobs)} 个历史任务（待续译 {resumed} 个）",
                flush=True,
            )

    def create_or_resume_job(
        self,
        gallery_key: str,
        gid: int = -1,
        title: str = "",
        total_pages: int = 0,
        source_lang: str = "auto",
        target_lang: str = "zh-CN",
    ) -> dict:
        job_id = sanitize_job_id(gallery_key)
        self._deleted_flags.discard(job_id)
        self._cancel_flags.discard(job_id)

        now = time.time()
        job_dir = self._job_dir(job_id)
        (job_dir / "orig").mkdir(parents=True, exist_ok=True)
        (job_dir / "out").mkdir(parents=True, exist_ok=True)

        existing = self._jobs.get(job_id)
        if existing is not None:
            self._reconcile_job_files(existing)
            if gid > 0:
                existing["gid"] = int(gid)
            if title:
                existing["title"] = title
            if total_pages > 0:
                existing["total_pages"] = int(total_pages)
            if source_lang:
                existing["source_lang"] = source_lang
            if target_lang:
                existing["target_lang"] = target_lang
            if existing.get("status") in ("cancelled", "failed"):
                existing["status"] = "uploading"
                existing["last_error"] = None
            existing["updated_at"] = now
            self._persist_meta(existing)
            return self._serialize(existing)

        job = {
            "job_id": job_id,
            "gallery_key": gallery_key,
            "gid": int(gid),
            "title": title or job_id,
            "source_lang": source_lang or "auto",
            "target_lang": target_lang or "zh-CN",
            "total_pages": max(0, int(total_pages)),
            "status": "uploading",
            "uploaded_pages": [],
            "done_pages": [],
            "partial_pages": [],
            "failed_pages": {},
            "created_at": now,
            "updated_at": now,
            "last_error": None,
        }
        self._reconcile_job_files(job)
        self._jobs[job_id] = job
        self._persist_meta(job)
        print(
            f"[{_ts()}] [电脑队列] 新建/恢复任务《{job['title']}》(job_id={job_id}, total={job['total_pages']})",
            flush=True,
        )
        return self._serialize(job)

    def save_uploaded_page(self, job_id: str, page_index: int, image_bytes: bytes) -> dict:
        if page_index < 0:
            raise ValueError("page_index must be >= 0")
        if not image_bytes:
            raise ValueError("Empty image file")
        safe_id = sanitize_job_id(job_id)
        job = self._jobs.get(safe_id)
        if job is None:
            raise KeyError(safe_id)

        job_dir = self._job_dir(safe_id)
        _atomic_write_bytes(page_orig_path(job_dir, page_index), image_bytes)

        uploaded = set(job.get("uploaded_pages", []))
        uploaded.add(page_index)
        job["uploaded_pages"] = sorted(uploaded)
        failed = dict(job.get("failed_pages", {}))
        failed.pop(str(page_index), None)
        job["failed_pages"] = failed
        job["updated_at"] = time.time()
        self._persist_meta(job)
        return self._serialize(job)

    def commit_job(self, job_id: str, total_pages: Optional[int] = None) -> dict:
        safe_id = sanitize_job_id(job_id)
        job = self._jobs.get(safe_id)
        if job is None:
            raise KeyError(safe_id)

        self._cancel_flags.discard(safe_id)
        self._deleted_flags.discard(safe_id)
        self._reconcile_job_files(job)
        if total_pages is not None and total_pages > 0:
            job["total_pages"] = int(total_pages)

        uploaded = set(job.get("uploaded_pages", []))
        done = set(job.get("done_pages", []))
        pending = uploaded - done

        if not pending and (uploaded or job.get("total_pages", 0) == 0):
            job["status"] = "completed"
        else:
            job["status"] = "queued"
            job["last_error"] = None

        job["updated_at"] = time.time()
        self._persist_meta(job)

        if job["status"] == "queued":
            self._ensure_wakeup_event().set()
            print(
                f"[{_ts()}] [电脑队列] 任务已提交排队《{job['title']}》"
                f"（已上传 {len(uploaded)} 页，待翻译 {len(pending)} 页）",
                flush=True,
            )
        return self._serialize(job)

    def list_jobs(self) -> List[dict]:
        jobs = sorted(self._jobs.values(), key=lambda j: float(j.get("created_at", 0.0)))
        return [self._serialize(j) for j in jobs]

    def get_job(self, job_id: str) -> Optional[dict]:
        safe_id = sanitize_job_id(job_id)
        job = self._jobs.get(safe_id)
        if job is None:
            return None
        return self._serialize(job)

    def get_queue_summary(self) -> dict:
        active_jobs = 0
        uploading_jobs = 0
        ready_jobs = 0
        running_job_id = None
        running_title = ""
        for job in self._jobs.values():
            st = job.get("status")
            if st in ("queued", "running"):
                active_jobs += 1
            if st == "uploading":
                uploading_jobs += 1
            if st == "completed" or job.get("done_pages"):
                ready_jobs += 1
            if st == "running":
                running_job_id = job["job_id"]
                running_title = job.get("title", "")
        return {
            "active_jobs": active_jobs,
            "uploading_jobs": uploading_jobs,
            "ready_jobs": ready_jobs,
            "total_jobs": len(self._jobs),
            "running_job_id": running_job_id,
            "running_title": running_title,
        }

    def read_done_page(self, job_id: str, page_index: int) -> Optional[Tuple[bytes, bool]]:
        if page_index < 0:
            return None
        safe_id = sanitize_job_id(job_id)
        if safe_id not in self._jobs:
            return None
        job_dir = self._job_dir(safe_id)
        out_path = page_out_path(job_dir, page_index)
        if not out_path.is_file():
            return None
        is_partial = page_partial_path(job_dir, page_index).is_file()
        return out_path.read_bytes(), is_partial

    def cancel_job(self, job_id: str) -> Optional[dict]:
        safe_id = sanitize_job_id(job_id)
        job = self._jobs.get(safe_id)
        if job is None:
            return None
        self._cancel_flags.add(safe_id)
        if self._running_job_id != safe_id and job.get("status") in ("uploading", "queued", "running"):
            job["status"] = "cancelled"
            job["updated_at"] = time.time()
            self._persist_meta(job)
        print(f"[{_ts()}] [电脑队列] 收到取消指令《{job.get('title', safe_id)}》", flush=True)
        return self._serialize(job)

    def delete_job(self, job_id: str) -> bool:
        safe_id = sanitize_job_id(job_id)
        job = self._jobs.pop(safe_id, None)
        if job is None and not self._job_dir(safe_id).exists():
            return False
        self._cancel_flags.add(safe_id)
        self._deleted_flags.add(safe_id)
        if self._running_job_id != safe_id:
            shutil.rmtree(self._job_dir(safe_id), ignore_errors=True)
            self._deleted_flags.discard(safe_id)
        print(f"[{_ts()}] [电脑队列] 已删除任务 {safe_id}", flush=True)
        return True

    def start_worker(self) -> None:
        self._stopping = False
        ev = self._ensure_wakeup_event()
        if any(j.get("status") == "queued" for j in self._jobs.values()):
            ev.set()
        if self._worker_task is None or self._worker_task.done():
            self._worker_task = asyncio.create_task(self._worker_loop(), name="manga-job-queue-worker")

    async def stop_worker(self) -> None:
        self._stopping = True
        self._ensure_wakeup_event().set()
        if self._worker_task is not None and not self._worker_task.done():
            self._worker_task.cancel()
            try:
                await self._worker_task
            except asyncio.CancelledError:
                pass
        self._worker_task = None

    def _pick_next_queued_job(self) -> Optional[dict]:
        queued = [j for j in self._jobs.values() if j.get("status") == "queued" and j["job_id"] not in self._cancel_flags]
        if not queued:
            return None
        queued.sort(key=lambda j: float(j.get("created_at", 0.0)))
        return queued[0]

    def _set_awake(self, awake: bool) -> None:
        if self.stay_awake_cb is not None:
            try:
                self.stay_awake_cb(awake)
            except Exception:
                pass

    async def _worker_loop(self) -> None:
        ev = self._ensure_wakeup_event()
        while not self._stopping:
            job = self._pick_next_queued_job()
            if job is None:
                ev.clear()
                try:
                    await asyncio.wait_for(ev.wait(), timeout=5.0)
                except asyncio.TimeoutError:
                    pass
                continue

            job_id = job["job_id"]
            self._running_job_id = job_id
            llm_offline = False
            try:
                job["status"] = "running"
                job["updated_at"] = time.time()
                self._persist_meta(job)

                job_dir = self._job_dir(job_id)
                uploaded_sorted = sorted(job.get("uploaded_pages", []))
                done_set = set(job.get("done_pages", []))
                partial_set = set(job.get("partial_pages", []))
                failed_map = dict(job.get("failed_pages", {}))
                pending_pages = [p for p in uploaded_sorted if p not in done_set]

                for page_index in pending_pages:
                    if self._stopping or job_id in self._cancel_flags or job_id in self._deleted_flags:
                        break

                    orig_path = page_orig_path(job_dir, page_index)
                    if not orig_path.is_file():
                        continue

                    # Yield cleanly between pages whenever interactive single-page requests wait.
                    await self.interactive_idle_event.wait()
                    if self._stopping or job_id in self._cancel_flags or job_id in self._deleted_flags:
                        break

                    async with self.translate_lock:
                        if self._stopping or job_id in self._cancel_flags or job_id in self._deleted_flags:
                            break
                        if not self.interactive_idle_event.is_set():
                            # An interactive request slipped in right before we grabbed the lock; yield.
                            continue
                        orig_bytes = orig_path.read_bytes()
                        self._set_awake(True)
                        try:
                            out_bytes, block_count, elapsed_ms, untranslated_count = await asyncio.to_thread(
                                self.pipeline.process_image_bytes,
                                orig_bytes,
                                job.get("source_lang", "auto"),
                                job.get("target_lang", "zh-CN"),
                                job.get("gallery_key", job_id),
                            )
                        except httpx.ConnectError as exc:
                            job["status"] = "queued"
                            job["last_error"] = f"LLM offline: {exc}"
                            job["updated_at"] = time.time()
                            self._persist_meta(job)
                            llm_offline = True
                            print(f"[{_ts()}] [电脑队列] Qwen4 暂不可用，5 秒后重试《{job['title']}》", flush=True)
                            break
                        except Exception as exc:
                            failed_map[str(page_index)] = str(exc)
                            job["failed_pages"] = failed_map
                            job["last_error"] = str(exc)
                            job["updated_at"] = time.time()
                            self._persist_meta(job)
                            print(
                                f"[{_ts()}] [电脑队列] 《{job['title']}》第 {page_index + 1} 页失败: {exc}",
                                flush=True,
                            )
                            continue
                        finally:
                            self._set_awake(False)

                    if job_id in self._deleted_flags:
                        break

                    out_path = page_out_path(job_dir, page_index)
                    partial_path = page_partial_path(job_dir, page_index)
                    _atomic_write_bytes(out_path, out_bytes)
                    if untranslated_count > 0:
                        _atomic_write_bytes(partial_path, b"1")
                        partial_set.add(page_index)
                    else:
                        if partial_path.exists():
                            try:
                                partial_path.unlink()
                            except OSError:
                                pass
                        partial_set.discard(page_index)
                        try:
                            orig_path.unlink()
                        except OSError:
                            pass

                    done_set.add(page_index)
                    failed_map.pop(str(page_index), None)
                    job["done_pages"] = sorted(done_set)
                    job["partial_pages"] = sorted(partial_set)
                    job["failed_pages"] = failed_map
                    job["last_error"] = None
                    job["updated_at"] = time.time()
                    self._persist_meta(job)

                    display_total = max(int(job.get("total_pages", 0)), len(uploaded_sorted))
                    print(
                        f"[{_ts()}] [电脑队列] 《{job['title']}》进度 {len(done_set)}/{display_total}"
                        f"（第 {page_index + 1} 页 · {block_count} 处 · 未译 {untranslated_count} · {elapsed_ms / 1000.0:.1f}s）",
                        flush=True,
                    )

                # If we exited the loop because an interactive request slipped in, keep queued so next iteration resumes.
                if job_id in self._deleted_flags:
                    shutil.rmtree(job_dir, ignore_errors=True)
                    self._deleted_flags.discard(job_id)
                elif job_id in self._cancel_flags:
                    job["status"] = "cancelled"
                    job["updated_at"] = time.time()
                    self._persist_meta(job)
                elif self._stopping:
                    job["status"] = "queued"
                    job["updated_at"] = time.time()
                    self._persist_meta(job)
                elif llm_offline:
                    await asyncio.sleep(5.0)
                else:
                    remaining = [
                        p for p in uploaded_sorted
                        if p not in done_set and str(p) not in failed_map and page_orig_path(job_dir, p).is_file()
                    ]
                    if remaining:
                        job["status"] = "queued"
                        job["updated_at"] = time.time()
                        self._persist_meta(job)
                    else:
                        display_total = max(int(job.get("total_pages", 0)), len(uploaded_sorted))
                        if len(done_set) == 0 and len(failed_map) > 0:
                            job["status"] = "failed"
                        else:
                            job["status"] = "completed"
                        job["updated_at"] = time.time()
                        self._persist_meta(job)
                        print(
                            f"[{_ts()}] [电脑队列] 整本完成《{job['title']}》"
                            f"（{len(done_set)}/{display_total} 页，失败 {len(failed_map)} 页），等待手机拉回",
                            flush=True,
                        )
            except asyncio.CancelledError:
                if job_id not in self._deleted_flags and job_id in self._jobs and job.get("status") == "running":
                    job["status"] = "queued"
                    job["updated_at"] = time.time()
                    self._persist_meta(job)
                raise
            finally:
                self._running_job_id = None
