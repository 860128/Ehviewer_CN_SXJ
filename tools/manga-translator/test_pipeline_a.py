import os
import sys
import unittest
from pathlib import Path

import cv2
import numpy as np
from fastapi.testclient import TestClient
from PIL import Image, ImageDraw, ImageFont

sys.path.insert(0, str(Path(__file__).resolve().parent))
import pipeline
import server


class OptionAPipelineTest(unittest.TestCase):
    def test_font_resolution_and_vertical_glyphs(self):
        font_path = pipeline._resolve_font_path()
        self.assertIsNotNone(font_path)
        self.assertTrue(os.path.isfile(font_path))
        self.assertEqual(os.path.basename(font_path), "Noto Sans SC Bold (TrueType).otf")
        font = ImageFont.truetype(font_path, 28)
        for ch in set(pipeline._VERTICAL_PUNCT_MAP.values()) | {"，", "。", "、", "！", "？"}:
            self.assertIsNotNone(font.getmask(ch).getbbox(), f"Missing glyph for {ch!r}")

    def test_parse_numbered_lines_and_jsonl(self):
        raw = (
            "1|前辈…等一下！\n"
            '{"id": 2, "zh": "别闹了！"}\n'
            '{"id":3,"translation":"真的吗？"}\n'
            "4: 真差劲\n"
        )
        parsed = pipeline._parse_numbered_lines(raw)
        self.assertEqual(
            parsed,
            {
                1: "前辈…等一下！",
                2: "别闹了！",
                3: "真的吗？",
                4: "真差劲",
            },
        )

    def test_context_memory_isolation_cap_ttl_and_untranslated(self):
        mem = pipeline._ContextMemory(ttl_sec=0.08, max_galleries=2, max_pairs=4, max_chars=90)
        g_ok = pipeline.BubbleGroup(
            source_text="先輩っ",
            translated_text="前辈",
            untranslated=False,
        )
        g_fail = pipeline.BubbleGroup(
            source_text="ダメッ",
            translated_text="ダメッ",
            untranslated=True,
        )
        g_short = pipeline.BubbleGroup(
            source_text="あ",
            translated_text="啊",
            untranslated=False,
        )
        mem.record("eh_100", [g_ok, g_fail, g_short])
        hint_100 = mem.get_hint("eh_100")
        self.assertIn("先輩っ=前辈", hint_100)
        self.assertNotIn("ダメッ", hint_100)
        self.assertNotIn("=啊", hint_100)
        self.assertEqual(mem.get_hint("eh_200"), "")

        # Max chars cap respected
        many = [
            pipeline.BubbleGroup(
                source_text=f"台词样本编号{i}",
                translated_text=f"对应中文内容很长很长_{i}",
                untranslated=False,
            )
            for i in range(6)
        ]
        mem.record("eh_200", many)
        hint_200 = mem.get_hint("eh_200")
        self.assertLessEqual(len(hint_200), 90)
        self.assertTrue(hint_200.startswith("前页语境："))

        # LRU eviction with max_galleries=2
        mem.record("eh_300", [g_ok])
        self.assertEqual(mem.get_hint("eh_100"), "")
        self.assertNotEqual(mem.get_hint("eh_200"), "")
        self.assertNotEqual(mem.get_hint("eh_300"), "")

        # TTL expiry
        import time

        time.sleep(0.11)
        self.assertEqual(mem.get_hint("eh_300"), "")

    def test_separated_by_panel_border(self):
        gray = np.full((300, 400), 255, dtype=np.uint8)
        # Black vertical panel divider at x=196..202
        gray[:, 196:202] = 10
        left = pipeline.TextBox(60, 80, 170, 180, "左", 0.9)
        right = pipeline.TextBox(220, 80, 330, 180, "右", 0.9)
        self.assertTrue(pipeline._separated_by_panel_border(gray, left, right))

        clean_gray = np.full((300, 400), 255, dtype=np.uint8)
        self.assertFalse(pipeline._separated_by_panel_border(clean_gray, left, right))

    def test_compute_bubble_layout_box_inside_oval_and_reject_fullpage(self):
        # Black outer canvas + white oval bubble with black outline
        img = np.zeros((500, 400, 3), dtype=np.uint8)
        cv2.ellipse(img, (200, 250), (95, 175), 0, 0, 360, (255, 255, 255), thickness=-1)
        cv2.ellipse(img, (200, 250), (95, 175), 0, 0, 360, (0, 0, 0), thickness=4)

        region_labels = pipeline._light_region_labels(img)
        ocr_box = pipeline.TextBox(182, 160, 218, 340, "縦書き", 0.95)
        lbl = pipeline._box_region_label(region_labels, ocr_box)
        self.assertGreater(lbl, 0)
        grp = pipeline.BubbleGroup(boxes=[ocr_box], region_label=lbl)
        grp.recompute_bounds()

        lx1, ly1, lx2, ly2, inset_mask = pipeline._compute_bubble_layout_box(
            grp, region_labels, set(), (500, 400)
        )
        self.assertIsNotNone(inset_mask)
        # Expanded wider than narrow OCR box while staying strictly inside white oval interior
        self.assertGreater(lx2 - lx1, ocr_box.w + 30)
        self.assertTrue(np.all(img[ly1:ly2, lx1:lx2, 0] > 200))

        # Full-page white background must NOT expand
        white_page = np.full((600, 500, 3), 255, dtype=np.uint8)
        page_labels = pipeline._light_region_labels(white_page)
        p_box = pipeline.TextBox(100, 100, 160, 220, "外文字", 0.9)
        p_lbl = pipeline._box_region_label(page_labels, p_box)
        p_grp = pipeline.BubbleGroup(boxes=[p_box], region_label=p_lbl)
        p_grp.recompute_bounds()
        px1, py1, px2, py2, pm = pipeline._compute_bubble_layout_box(
            p_grp, page_labels, set(), (600, 500)
        )
        self.assertEqual((px1, py1, px2, py2), (100, 100, 160, 220))
        self.assertIsNone(pm)

    def test_sample_border_and_cielab_stroke_mask(self):
        # (a) Solid white bubble
        white_img = np.full((240, 240, 3), 250, dtype=np.uint8)
        cv2.putText(white_img, "TEXT", (70, 130), cv2.FONT_HERSHEY_SIMPLEX, 1.0, (20, 20, 20), 3)
        b_solid = pipeline.TextBox(65, 95, 175, 145, "TEXT", 0.9)
        all_mask = np.zeros((240, 240), dtype=np.uint8)
        all_mask[95:145, 65:175] = 255
        is_solid, med_bgr, _ = pipeline._sample_border_background(white_img, [b_solid], all_mask)
        self.assertTrue(is_solid)
        self.assertGreater(int(med_bgr[0]), 240)
        mask_w, color_w = pipeline._build_cielab_stroke_mask(white_img, [b_solid], med_bgr, all_mask)
        self.assertGreater(int(np.count_nonzero(mask_w)), 150)
        self.assertEqual(color_w, (18, 18, 18))

        # (b) Halftone screentone + black/white outlined text -> complex bg, stroke mask skips most screentone
        tone_img = np.full((240, 240, 3), 255, dtype=np.uint8)
        ys, xs = np.indices((240, 240))
        tone_img[((ys // 3 + xs // 3) % 2) == 0] = (40, 40, 40)
        cv2.putText(tone_img, "SFX", (60, 135), cv2.FONT_HERSHEY_SIMPLEX, 1.3, (255, 255, 255), 7)
        cv2.putText(tone_img, "SFX", (60, 135), cv2.FONT_HERSHEY_SIMPLEX, 1.3, (10, 10, 10), 3)
        b_tone = pipeline.TextBox(52, 92, 180, 148, "SFX", 0.9)
        all_tone = np.zeros((240, 240), dtype=np.uint8)
        all_tone[92:148, 52:180] = 255
        is_solid_t, med_t, _ = pipeline._sample_border_background(tone_img, [b_tone], all_tone)
        self.assertFalse(is_solid_t)
        stroke_t, _ = pipeline._build_cielab_stroke_mask(tone_img, [b_tone], med_t, all_tone)
        box_area = b_tone.w * b_tone.h
        hits = int(np.count_nonzero(stroke_t[92:148, 52:180]))
        self.assertGreater(hits, 200)
        self.assertLess(hits, int(box_area * 0.92))

        # (c) Vivid red text color preservation
        red_img = np.full((180, 220, 3), 255, dtype=np.uint8)
        cv2.putText(red_img, "RED", (55, 105), cv2.FONT_HERSHEY_SIMPLEX, 1.2, (20, 25, 220), 4)
        b_red = pipeline.TextBox(50, 68, 165, 118, "RED", 0.9)
        all_red = np.zeros((180, 220), dtype=np.uint8)
        all_red[68:118, 50:165] = 255
        _, color_red = pipeline._build_cielab_stroke_mask(
            red_img, [b_red], np.array([255, 255, 255], dtype=np.uint8), all_red
        )
        self.assertIsNotNone(color_red)
        self.assertGreater(color_red[0], 170)
        self.assertLess(color_red[1], 70)
        self.assertLess(color_red[2], 70)

    def test_end_to_end_render_translations_and_preview(self):
        pipe = pipeline.MangaTranslatorPipeline()
        img = np.full((640, 480, 3), 235, dtype=np.uint8)

        # Halftone panel on left
        for y in range(40, 600, 4):
            for x in range(25, 220, 4):
                img[y : y + 2, x : x + 2] = (140, 140, 140)
        # Black panel border down the middle
        cv2.line(img, (235, 30), (235, 610), (15, 15, 15), 4)

        # Bubble 1 (right panel): tall vertical Japanese oval speech bubble
        cv2.ellipse(img, (355, 280), (88, 175), 0, 0, 360, (255, 255, 255), thickness=-1)
        cv2.ellipse(img, (355, 280), (88, 175), 0, 0, 360, (15, 15, 15), thickness=4)
        # Draw narrow vertical Japanese dummy strokes inside the bubble
        cv2.putText(img, "A", (345, 190), cv2.FONT_HERSHEY_SIMPLEX, 1.0, (20, 20, 20), 3)
        cv2.putText(img, "B", (345, 250), cv2.FONT_HERSHEY_SIMPLEX, 1.0, (20, 20, 20), 3)
        cv2.putText(img, "C", (345, 310), cv2.FONT_HERSHEY_SIMPLEX, 1.0, (20, 20, 20), 3)

        # Bubble 2 (left halftone panel): dark unframed white-text caption
        cv2.rectangle(img, (40, 460), (205, 550), (35, 35, 40), thickness=-1)
        cv2.putText(img, "NO", (60, 515), cv2.FONT_HERSHEY_SIMPLEX, 1.1, (245, 245, 245), 3)

        labels = pipeline._light_region_labels(img)
        b1 = pipeline.TextBox(335, 155, 378, 330, "先輩待って", 0.95)
        b2 = pipeline.TextBox(48, 470, 195, 540, "ビクッ", 0.92)
        g1 = pipeline.BubbleGroup(
            boxes=[b1],
            region_label=pipeline._box_region_label(labels, b1),
            source_text="先輩…ちょっと待って！？",
            translated_text="前辈…等一下！？",
        )
        g1.recompute_bounds()
        g2 = pipeline.BubbleGroup(
            boxes=[b2],
            region_label=0,
            source_text="ドキッ",
            translated_text="一颤…！",
        )
        g2.recompute_bounds()

        rendered = pipe.render_translations(img, [g1, g2])
        self.assertEqual(rendered.shape, img.shape)
        # Bubble outline at top & left edge of oval must remain black (not erased!)
        self.assertLess(int(rendered[280, 267].mean()), 60)
        # Center of oval bubble should contain dark vertical Chinese text ink
        self.assertLess(int(rendered[150:410, 300:410].min()), 80)

        preview_dir = Path(
            os.environ.get(
                "PREVIEW_DIR",
                r"C:\Users\wyh\.gemini\antigravity\brain\bce7677a-8727-4625-8e11-af0c0a13a09c\scratch",
            )
        )
        preview_dir.mkdir(parents=True, exist_ok=True)
        preview_path = preview_dir / "option_a_preview.png"
        cv2.imwrite(str(preview_path), rendered)
        self.assertTrue(preview_path.is_file())

    def test_fastapi_health_endpoint(self):
        client = TestClient(server.app)
        resp = client.get("/health")
        self.assertEqual(resp.status_code, 200)
        data = resp.json()
        self.assertEqual(data["status"], "ok")
        self.assertIn("ocr_engine", data)


if __name__ == "__main__":
    unittest.main(verbosity=2)
