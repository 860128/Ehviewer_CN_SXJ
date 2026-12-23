import asyncio
import json
import os
import socket
import tempfile
import threading
import time
import unittest
from pathlib import Path

import httpx

os.environ.setdefault("MANGA_QUEUE_DIR", str(Path(tempfile.gettempdir()) / "ehviewer_queue_test_init"))

import job_queue as jq
import server


def _fake_jpeg(tag: bytes) -> bytes:
    return b"\xff\xd8\xff\xe0" + tag + b"\xff\xd9"


class FakePipeline:
    def __init__(self, delay_sec: float = 0.0, partial_pages=None):
        self.delay_sec = delay_sec
        self.partial_pages = set(partial_pages or [])
        self.calls = []
        self._lock = threading.Lock()

    def ocr_engine_label(self) -> str:
        return "fake-ocr"

    def process_image_bytes(self, image_bytes: bytes, source_lang: str, target_lang: str, gallery_key: str):
        label = image_bytes.decode("ascii", errors="ignore")
        if self.delay_sec > 0 and not label.startswith("INTERACTIVE"):
            time.sleep(self.delay_sec)
        with self._lock:
            self.calls.append((gallery_key, label))
        untranslated = 1 if label in self.partial_pages else 0
        return _fake_jpeg(f"OUT:{label}".encode("ascii")), 2, int(self.delay_sec * 1000) + 5, untranslated


class JobQueueTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.queue_dir = Path(self.tmp.name) / "queue_jobs"
        self.orig_pipeline = server.pipeline
        self.orig_jq = server.job_queue
        self.orig_lock = server._translate_lock
        self.orig_idle = server._interactive_idle_event
        self.orig_waiters = server._interactive_waiters

        self.fake = FakePipeline(delay_sec=0.02, partial_pages={"PAGE_1"})
        self.lock = asyncio.Lock()
        self.idle = asyncio.Event()
        self.idle.set()
        server.pipeline = self.fake
        server._translate_lock = self.lock
        server._interactive_idle_event = self.idle
        server._interactive_waiters = 0
        server.job_queue = jq.JobQueueManager(
            queue_root=self.queue_dir,
            pipeline=self.fake,
            translate_lock=self.lock,
            interactive_idle_event=self.idle,
            stay_awake_cb=lambda _a: None,
        )
        server.job_queue.load_existing_jobs()
        server.job_queue.start_worker()

    async def asyncTearDown(self):
        await server.job_queue.stop_worker()
        server.pipeline = self.orig_pipeline
        server.job_queue = self.orig_jq
        server._translate_lock = self.orig_lock
        server._interactive_idle_event = self.orig_idle
        server._interactive_waiters = self.orig_waiters
        self.tmp.cleanup()

    async def _wait_status(self, client: httpx.AsyncClient, job_id: str, wanted: set, timeout: float = 5.0):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            r = await client.get(f"/jobs/{job_id}")
            self.assertEqual(r.status_code, 200)
            data = r.json()
            if data["status"] in wanted:
                return data
            await asyncio.sleep(0.05)
        self.fail(f"Timed out waiting for job {job_id} to reach {wanted}")

    async def test_full_lifecycle_e2e(self):
        transport = httpx.ASGITransport(app=server.app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
            h = await client.get("/health")
            self.assertEqual(h.status_code, 200)
            hj = h.json()
            self.assertTrue(hj["queue_supported"])
            self.assertEqual(hj["queue_version"], 1)

            r = await client.post(
                "/jobs",
                json={
                    "gallery_key": "eh_12345",
                    "gid": 12345,
                    "title": "Test Manga",
                    "total_pages": 3,
                    "source_lang": "ja",
                },
            )
            self.assertEqual(r.status_code, 200)
            job_id = r.json()["job_id"]
            self.assertEqual(job_id, "eh_12345")

            for i in range(3):
                up = await client.post(
                    f"/jobs/{job_id}/pages/{i}",
                    files={"file": (f"p{i}.jpg", f"PAGE_{i}".encode("ascii"), "image/jpeg")},
                )
                self.assertEqual(up.status_code, 200)
                self.assertIn(i, up.json()["uploaded_pages"])

            cm = await client.post(f"/jobs/{job_id}/commit", json={"total_pages": 3})
            self.assertEqual(cm.status_code, 200)
            self.assertEqual(cm.json()["status"], "queued")

            done = await self._wait_status(client, job_id, {"completed"})
            self.assertEqual(done["done_pages"], [0, 1, 2])
            self.assertEqual(done["partial_pages"], [1])

            for i in range(3):
                pg = await client.get(f"/jobs/{job_id}/pages/{i}")
                self.assertEqual(pg.status_code, 200)
                self.assertEqual(pg.headers.get("X-Is-Partial"), "1" if i == 1 else "0")
                self.assertIn(f"OUT:PAGE_{i}".encode("ascii"), pg.content)

            dl = await client.delete(f"/jobs/{job_id}")
            self.assertEqual(dl.status_code, 200)
            self.assertFalse((self.queue_dir / job_id).exists())
            miss = await client.get(f"/jobs/{job_id}")
            self.assertEqual(miss.status_code, 404)

    async def test_resume_after_restart_skips_done_pages(self):
        # Stop default worker and simulate crash mid-job
        await server.job_queue.stop_worker()
        mgr_dir = self.queue_dir / "eh_777"
        (mgr_dir / "orig").mkdir(parents=True, exist_ok=True)
        (mgr_dir / "out").mkdir(parents=True, exist_ok=True)
        jq.page_orig_path(mgr_dir, 0).write_bytes(b"OLD_0")
        jq.page_orig_path(mgr_dir, 1).write_bytes(b"NEW_1")
        jq.page_out_path(mgr_dir, 0).write_bytes(_fake_jpeg(b"OUT:OLD_0"))
        (mgr_dir / "meta.json").write_text(
            json.dumps(
                {
                    "job_id": "eh_777",
                    "gallery_key": "eh_777",
                    "gid": 777,
                    "title": "Crash Recovery",
                    "total_pages": 2,
                    "status": "running",
                    "uploaded_pages": [0, 1],
                    "done_pages": [],
                    "partial_pages": [],
                    "failed_pages": {},
                    "created_at": time.time() - 10,
                    "updated_at": time.time() - 5,
                }
            ),
            encoding="utf-8",
        )

        fresh_fake = FakePipeline(delay_sec=0.01)
        fresh_lock = asyncio.Lock()
        fresh_idle = asyncio.Event()
        fresh_idle.set()
        mgr = jq.JobQueueManager(self.queue_dir, fresh_fake, fresh_lock, fresh_idle)
        mgr.load_existing_jobs()
        loaded = mgr.get_job("eh_777")
        self.assertEqual(loaded["status"], "queued")
        self.assertEqual(loaded["done_pages"], [0])

        mgr.start_worker()
        try:
            deadline = time.monotonic() + 3.0
            while time.monotonic() < deadline:
                cur = mgr.get_job("eh_777")
                if cur["status"] == "completed":
                    break
                await asyncio.sleep(0.05)
            final = mgr.get_job("eh_777")
            self.assertEqual(final["status"], "completed")
            self.assertEqual(final["done_pages"], [0, 1])
            self.assertEqual(fresh_fake.calls, [("eh_777", "NEW_1")])
        finally:
            await mgr.stop_worker()

    async def test_interactive_preempts_background_queue(self):
        self.fake.delay_sec = 0.2
        transport = httpx.ASGITransport(app=server.app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
            r = await client.post("/jobs", json={"gallery_key": "eh_999", "gid": 999, "title": "Slow", "total_pages": 3})
            job_id = r.json()["job_id"]
            for i in range(3):
                await client.post(
                    f"/jobs/{job_id}/pages/{i}",
                    files={"file": (f"p{i}.jpg", f"BG_{i}".encode("ascii"), "image/jpeg")},
                )
            await client.post(f"/jobs/{job_id}/commit", json={"total_pages": 3})

            # Wait until BG_0 starts running
            await asyncio.sleep(0.06)
            tr = await client.post(
                "/translate",
                files={"file": ("live.jpg", b"INTERACTIVE_NOW", "image/jpeg")},
                data={"gallery_key": "live"},
            )
            self.assertEqual(tr.status_code, 200)
            await self._wait_status(client, job_id, {"completed"}, timeout=5.0)

            labels = [lbl for (_k, lbl) in self.fake.calls]
            self.assertIn("INTERACTIVE_NOW", labels)
            self.assertIn("BG_2", labels)
            self.assertLess(labels.index("INTERACTIVE_NOW"), labels.index("BG_2"))

    async def test_cancel_stops_remaining_pages(self):
        self.fake.delay_sec = 0.2
        transport = httpx.ASGITransport(app=server.app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
            r = await client.post("/jobs", json={"gallery_key": "eh_cancel", "gid": 888, "title": "Cancel Me", "total_pages": 4})
            job_id = r.json()["job_id"]
            for i in range(4):
                await client.post(
                    f"/jobs/{job_id}/pages/{i}",
                    files={"file": (f"p{i}.jpg", f"C_{i}".encode("ascii"), "image/jpeg")},
                )
            await client.post(f"/jobs/{job_id}/commit", json={"total_pages": 4})
            await asyncio.sleep(0.05)
            cr = await client.post(f"/jobs/{job_id}/cancel")
            self.assertEqual(cr.status_code, 200)
            final = await self._wait_status(client, job_id, {"cancelled"}, timeout=5.0)
            self.assertLess(len(final["done_pages"]), 4)

    async def test_udp_discovery_responder(self):
        self.assertEqual(
            server._select_best_ip_for_peer("192.168.43.1", ["192.168.31.194", "192.168.43.88"]),
            "192.168.43.88",
        )
        self.assertEqual(
            server._select_best_ip_for_peer("127.0.0.1", ["192.168.31.194"]),
            "127.0.0.1",
        )
        loop = asyncio.get_running_loop()
        transport = await server._start_discovery_server(loop, port=0)
        self.assertIsNotNone(transport)
        try:
            bound_port = transport.get_extra_info("sockname")[1]

            def _send_and_recv() -> bytes:
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as cli:
                    cli.settimeout(2.0)
                    cli.sendto(server.DISCOVERY_PROBE_MAGIC.encode("utf-8"), ("127.0.0.1", bound_port))
                    raw_data, _addr = cli.recvfrom(4096)
                    return raw_data

            raw = await asyncio.to_thread(_send_and_recv)
            data = json.loads(raw.decode("utf-8"))
            self.assertEqual(data["magic"], server.DISCOVERY_REPLY_MAGIC)
            self.assertEqual(data["port"], server.SERVER_PORT)
            self.assertEqual(data["url"], f"http://127.0.0.1:{server.SERVER_PORT}")
            self.assertTrue(data["queue_supported"])
        finally:
            transport.close()


if __name__ == "__main__":
    unittest.main()
