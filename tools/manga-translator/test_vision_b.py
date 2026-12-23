import math
import os
import time
import unittest
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

import pipeline as pl
from vision_b import ComicTextDetectorOnnx, LamaInpainterOnnx

PREVIEW_OUT = Path(r"E:\Qwen4-Local\manga_translator\option_b_visual_check.png")


def _load_jp_font(size: int) -> ImageFont.FreeTypeFont:
    for path in (
        r"C:\Windows\Fonts\msgothic.ttc",
        r"C:\Windows\Fonts\meiryo.ttc",
        r"C:\Windows\Fonts\YuGothM.ttc",
        r"C:\Windows\Fonts\msyhbd.ttc",
    ):
        if os.path.isfile(path):
            return ImageFont.truetype(path, size=size)
    return ImageFont.load_default()


def _load_zh_font(size: int) -> ImageFont.FreeTypeFont:
    for path in (
        r"C:\Windows\Fonts\msyhbd.ttc",
        r"C:\Windows\Fonts\simhei.ttf",
        r"C:\Windows\Fonts\msyh.ttc",
    ):
        if os.path.isfile(path):
            return ImageFont.truetype(path, size=size)
    return ImageFont.load_default()


def _make_halftone_bg(w: int, h: int) -> np.ndarray:
    """生成带暖色渐变与漫画网点（便于同时检验色道无反转与网点修复质感）。"""
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    b = np.clip(185.0 - 70.0 * (yy / h), 0, 255)
    g = np.clip(205.0 - 55.0 * (xx / w), 0, 255)
    r = np.clip(235.0 - 40.0 * (yy / h), 0, 255)
    img = np.stack([b, g, r], axis=-1).astype(np.uint8)
    # 规则网点阵列
    dot_y = (yy % 12.0) - 6.0
    dot_x = ((xx + ((yy // 12.0) % 2) * 6.0) % 12.0) - 6.0
    dist = np.hypot(dot_x, dot_y)
    dots = dist <= 2.4
    img[dots] = (img[dots].astype(np.float32) * 0.62).astype(np.uint8)
    return img


def _psnr(a: np.ndarray, b: np.ndarray, mask: np.ndarray) -> float:
    diff = (a.astype(np.float32) - b.astype(np.float32))[mask > 0]
    if diff.size == 0:
        return 100.0
    mse = float(np.mean(diff * diff))
    if mse <= 1e-6:
        return 100.0
    return 10.0 * math.log10((255.0 * 255.0) / mse)


def _mae(a: np.ndarray, b: np.ndarray, mask: np.ndarray) -> float:
    diff = np.abs(a.astype(np.float32) - b.astype(np.float32))[mask > 0]
    return float(np.mean(diff)) if diff.size else 0.0


class OptionBVisionTest(unittest.TestCase):
    def test_ctd_detects_bubble_and_screentone_text(self):
        ctd = ComicTextDetectorOnnx()
        self.assertTrue(ctd.is_available(), "CTD 模型文件未就绪")

        w, h = 768, 1024
        canvas = _make_halftone_bg(w, h)
        # 黑色分镜框与白底竖排气泡
        cv2.line(canvas, (0, 520), (w, 520), (20, 20, 20), 6)
        cv2.ellipse(canvas, (560, 240), (120, 175), 0, 0, 360, (255, 255, 255), -1)
        cv2.ellipse(canvas, (560, 240), (120, 175), 0, 0, 360, (20, 20, 20), 4)

        pil = Image.fromarray(cv2.cvtColor(canvas, cv2.COLOR_BGR2RGB))
        draw = ImageDraw.Draw(pil)
        jp_font = _load_jp_font(38)
        # 竖排日文气泡
        for i, ch in enumerate("ちょっと待って"):
            draw.text((545, 110 + i * 38), ch, font=jp_font, fill=(18, 18, 18))
        # 网点无框日文（带白描边）
        draw.text(
            (110, 660),
            "やめて！そこダメ",
            font=_load_jp_font(44),
            fill=(15, 15, 15),
            stroke_width=4,
            stroke_fill=(255, 255, 255),
        )
        page_bgr = cv2.cvtColor(np.array(pil), cv2.COLOR_RGB2BGR)

        t0 = time.perf_counter()
        blocks, seg_mask = ctd.detect(page_bgr)
        dt = time.perf_counter() - t0
        print(f"\n[测试-CTD] 耗时 {dt:.2f}s，检出块数={len(blocks)}，掩码像素={int(cv2.countNonZero(seg_mask))}")
        for idx, b in enumerate(blocks):
            print(f"  块#{idx+1}: ({b.x1},{b.y1})-({b.x2},{b.y2}) score={b.score:.2f} vert={b.is_vertical}")

        self.assertGreaterEqual(len(blocks), 2, "CTD 应至少检出气泡和网点无框文字")
        self.assertGreater(int(cv2.countNonZero(seg_mask)), 500)

    def test_lama_inpaint_lossless_outside_mask_and_visual_sheet(self):
        lama = LamaInpainterOnnx()
        self.assertTrue(lama.is_available(), "LaMa 模型文件未就绪")

        w, h = 640, 400
        gt_bgr = _make_halftone_bg(w, h)
        # 添加斜线纹理增强视觉判别
        cv2.line(gt_bgr, (40, 360), (600, 40), (160, 125, 110), 4)

        pil = Image.fromarray(cv2.cvtColor(gt_bgr, cv2.COLOR_BGR2RGB))
        draw = ImageDraw.Draw(pil)
        jp_font = _load_jp_font(46)
        text = "先輩…やめて！"
        draw.text((130, 165), text, font=jp_font, fill=(18, 18, 18), stroke_width=4, stroke_fill=(250, 250, 250))
        with_text_bgr = cv2.cvtColor(np.array(pil), cv2.COLOR_RGB2BGR)

        mask_pil = Image.new("L", (w, h), 0)
        ImageDraw.Draw(mask_pil).text((130, 165), text, font=jp_font, fill=255, stroke_width=6, stroke_fill=255)
        mask_u8 = np.array(mask_pil, dtype=np.uint8)

        t_telea = time.perf_counter()
        telea_bgr = cv2.inpaint(with_text_bgr, mask_u8, 4, cv2.INPAINT_TELEA)
        dt_telea = time.perf_counter() - t_telea

        t_lama = time.perf_counter()
        lama_bgr = lama.inpaint(with_text_bgr, mask_u8)
        dt_lama = time.perf_counter() - t_lama

        # 严格校验掩码外远端像素 100% 比特级无损（不受膨胀/羽化影响）
        outer = cv2.dilate(mask_u8, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (7, 7))) == 0
        max_outer_diff = int(np.max(np.abs(lama_bgr.astype(np.int16) - with_text_bgr.astype(np.int16))[outer]))
        self.assertEqual(max_outer_diff, 0, f"掩码外像素被改动: max_diff={max_outer_diff}")

        psnr_telea = _psnr(telea_bgr, gt_bgr, mask_u8)
        psnr_lama = _psnr(lama_bgr, gt_bgr, mask_u8)
        mae_telea = _mae(telea_bgr, gt_bgr, mask_u8)
        mae_lama = _mae(lama_bgr, gt_bgr, mask_u8)
        print(
            f"\n[测试-LaMa对比] TELEA: {dt_telea:.2f}s PSNR={psnr_telea:.2f}dB MAE={mae_telea:.2f} | "
            f"LaMa: {dt_lama:.2f}s PSNR={psnr_lama:.2f}dB MAE={mae_lama:.2f} | 掩码外最大差值={max_outer_diff}"
        )

        # 再生成一张模拟中文回贴效果图
        final_pil = Image.fromarray(cv2.cvtColor(lama_bgr, cv2.COLOR_BGR2RGB))
        ImageDraw.Draw(final_pil).text(
            (155, 168),
            "前辈…别这样！",
            font=_load_zh_font(42),
            fill=(18, 18, 18),
            stroke_width=4,
            stroke_fill=(252, 252, 252),
        )
        final_bgr = cv2.cvtColor(np.array(final_pil), cv2.COLOR_RGB2BGR)

        # 拼接 2x2 对比图保存到 E 盘（不占 C 盘）
        pad = 24
        hdr = 42
        sheet = np.full((h * 2 + hdr * 2 + pad * 3, w * 2 + pad * 3, 3), 255, dtype=np.uint8)
        panels = [
            (0, 0, with_text_bgr, "1. 原图（暖色网点 + 斜线 + 描边日文）"),
            (0, 1, telea_bgr, f"2. 旧版 OpenCV TELEA（PSNR {psnr_telea:.1f}dB / {dt_telea:.2f}s）"),
            (1, 0, lama_bgr, f"3. 新版 LaMa 补底（PSNR {psnr_lama:.1f}dB / {dt_lama:.2f}s）"),
            (1, 1, final_bgr, "4. LaMa 补底 + 中文回贴成图"),
        ]
        sheet_pil = Image.fromarray(cv2.cvtColor(sheet, cv2.COLOR_BGR2RGB))
        sdraw = ImageDraw.Draw(sheet_pil)
        title_font = _load_zh_font(22)
        for row, col, img_bgr, title in panels:
            x0 = pad + col * (w + pad)
            y0 = pad + row * (h + hdr + pad)
            sdraw.text((x0 + 6, y0 + 6), title, font=title_font, fill=(30, 41, 59))
            tile = Image.fromarray(cv2.cvtColor(img_bgr, cv2.COLOR_BGR2RGB))
            sheet_pil.paste(tile, (x0, y0 + hdr))
        PREVIEW_OUT.parent.mkdir(parents=True, exist_ok=True)
        sheet_pil.save(PREVIEW_OUT)
        print(f"[视觉验收图已保存] {PREVIEW_OUT}")

    def test_disable_flags_fallback_cleanly(self):
        old_ctd = os.environ.get("MANGA_ENABLE_CTD")
        old_lama = os.environ.get("MANGA_ENABLE_LAMA")
        try:
            os.environ["MANGA_ENABLE_CTD"] = "0"
            os.environ["MANGA_ENABLE_LAMA"] = "0"
            pipe = pl.MangaTranslatorPipeline()
            lbl = pipe.ocr_engine_label()
            self.assertNotIn("ctd-onnx", lbl)
            self.assertNotIn("lama-onnx", lbl)
            self.assertIn("rapidocr", lbl)
        finally:
            if old_ctd is None:
                os.environ.pop("MANGA_ENABLE_CTD", None)
            else:
                os.environ["MANGA_ENABLE_CTD"] = old_ctd
            if old_lama is None:
                os.environ.pop("MANGA_ENABLE_LAMA", None)
            else:
                os.environ["MANGA_ENABLE_LAMA"] = old_lama


if __name__ == "__main__":
    unittest.main()
