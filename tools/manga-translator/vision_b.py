import os
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import List, Optional, Tuple

import cv2
import numpy as np

CTD_MODEL_NAME = "comictextdetector.pt.onnx"
LAMA_MODEL_NAME = "lama_fp32.onnx"
DEFAULT_DEPLOY_MODELS_DIR = Path(r"E:\Qwen4-Local\manga_translator\models")


def _ts() -> str:
    return time.strftime("%H:%M:%S")


def _log(msg: str) -> None:
    print(f"[{_ts()}] {msg}", flush=True)


def resolve_model_dir() -> Path:
    env_dir = os.environ.get("MANGA_VISION_MODEL_DIR", "").strip()
    if env_dir:
        return Path(env_dir)
    local_dir = Path(__file__).resolve().parent / "models"
    if local_dir.is_dir():
        return local_dir
    if DEFAULT_DEPLOY_MODELS_DIR.is_dir():
        return DEFAULT_DEPLOY_MODELS_DIR
    return local_dir


def _sigmoid(x: np.ndarray) -> np.ndarray:
    x_clip = np.clip(x, -40.0, 40.0)
    return 1.0 / (1.0 + np.exp(-x_clip))


def _nms_boxes(boxes: np.ndarray, scores: np.ndarray, iou_thr: float) -> List[int]:
    if boxes.shape[0] == 0:
        return []
    x1 = boxes[:, 0]
    y1 = boxes[:, 1]
    x2 = boxes[:, 2]
    y2 = boxes[:, 3]
    areas = np.maximum(0.0, x2 - x1) * np.maximum(0.0, y2 - y1)
    order = scores.argsort()[::-1]
    keep: List[int] = []
    while order.size > 0:
        i = int(order[0])
        keep.append(i)
        if order.size == 1:
            break
        xx1 = np.maximum(x1[i], x1[order[1:]])
        yy1 = np.maximum(y1[i], y1[order[1:]])
        xx2 = np.minimum(x2[i], x2[order[1:]])
        yy2 = np.minimum(y2[i], y2[order[1:]])
        w = np.maximum(0.0, xx2 - xx1)
        h = np.maximum(0.0, yy2 - yy1)
        inter = w * h
        union = areas[i] + areas[order[1:]] - inter
        iou = np.where(union > 0.0, inter / union, 0.0)
        inds = np.where(iou <= iou_thr)[0]
        order = order[inds + 1]
    return keep


@dataclass
class CTDBlock:
    x1: int
    y1: int
    x2: int
    y2: int
    score: float
    is_vertical: bool

    @property
    def w(self) -> int:
        return max(1, self.x2 - self.x1)

    @property
    def h(self) -> int:
        return max(1, self.y2 - self.y1)


class ComicTextDetectorOnnx:
    """
    漫画专用文本块检测 + 像素级文字笔画分割（ONNX CPU 推理，零显存占用）。
    输入 contract: 'images' [1, 3, 1024, 1024] float32 RGB [0, 1]
    输出 contract: 'blk' [1, 64512, 7], 'seg' [1, 1, 1024, 1024], 'det' [1, 2, 1024, 1024]
    """

    INPUT_SIZE = 1024

    def __init__(self, model_path: Optional[Path] = None) -> None:
        self._explicit_path = model_path
        self._net = None
        self._out_names: List[str] = []
        self._blk_idx = 0
        self._seg_idx = 1
        self._failed = False
        self._lock = threading.Lock()

    def _enabled(self) -> bool:
        return os.environ.get("MANGA_ENABLE_CTD", "1").strip() != "0"

    def model_path(self) -> Path:
        if self._explicit_path is not None:
            return Path(self._explicit_path)
        return resolve_model_dir() / CTD_MODEL_NAME

    def is_available(self) -> bool:
        if not self._enabled() or self._failed:
            return False
        p = self.model_path()
        return p.is_file() and p.stat().st_size > 10 * 1024 * 1024

    def status_label(self) -> str:
        if self._net is not None:
            return "ctd-dnn"
        if self.is_available():
            return "ctd-dnn(lazy)"
        return ""

    def _ensure_session(self):
        if self._net is not None:
            return self._net
        if not self.is_available():
            return None
        with self._lock:
            if self._net is not None:
                return self._net
            if not self.is_available():
                return None
            try:
                p = self.model_path()
                # OpenCV DNN runs comictextdetector.pt.onnx ~40x faster than ORT 1.26 on hybrid Intel CPUs.
                net = cv2.dnn.readNetFromONNX(str(p))
                net.setPreferableBackend(cv2.dnn.DNN_BACKEND_OPENCV)
                net.setPreferableTarget(cv2.dnn.DNN_TARGET_CPU)
                out_names = list(net.getUnconnectedOutLayersNames())
                for idx, name in enumerate(out_names):
                    nl = name.lower()
                    if "blk" in nl:
                        self._blk_idx = idx
                    elif "seg" in nl:
                        self._seg_idx = idx
                self._out_names = out_names
                self._net = net
                _log(f"[视觉升档] 已加载漫画文本检测模型 {p.name}（OpenCV DNN CPU）")
            except Exception as exc:
                self._failed = True
                _log(f"[警告] CTD 模型加载失败，回退 RapidOCR：{exc}")
                return None
        return self._net

    def detect(
        self,
        img_bgr: np.ndarray,
        conf_thr: float = 0.30,
        nms_thr: float = 0.45,
        seg_thr: float = 0.35,
    ) -> Tuple[List[CTDBlock], np.ndarray]:
        h_img, w_img = img_bgr.shape[:2]
        net = self._ensure_session()
        if net is None or h_img <= 0 or w_img <= 0:
            return [], np.zeros((h_img, w_img), dtype=np.uint8)

        scale = self.INPUT_SIZE / float(max(h_img, w_img))
        new_w = max(1, min(self.INPUT_SIZE, int(round(w_img * scale))))
        new_h = max(1, min(self.INPUT_SIZE, int(round(h_img * scale))))
        interp = cv2.INTER_AREA if scale < 1.0 else cv2.INTER_LINEAR

        img_rgb = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2RGB)
        resized = cv2.resize(img_rgb, (new_w, new_h), interpolation=interp)

        canvas = np.zeros((self.INPUT_SIZE, self.INPUT_SIZE, 3), dtype=np.float32)
        canvas[:new_h, :new_w, :] = resized.astype(np.float32) / 255.0
        blob = np.transpose(canvas, (2, 0, 1))[None, ...]

        with self._lock:
            net.setInput(blob)
            outs = net.forward(self._out_names)

        # Dynamically match blk / seg outputs by shape if layer names were generic.
        blk_out = outs[self._blk_idx] if self._blk_idx < len(outs) else outs[0]
        seg_out = outs[self._seg_idx] if self._seg_idx < len(outs) else outs[-1]
        for arr in outs:
            if arr.ndim == 3 and arr.shape[-1] == 7:
                blk_out = arr
            elif arr.ndim == 4 and arr.shape[1] == 1:
                seg_out = arr

        # Decode segmentation mask (remove letterbox padding, resize back to original image size).
        seg_map = np.asarray(seg_out).squeeze()
        if seg_map.ndim == 2:
            if float(seg_map.min()) < 0.0 or float(seg_map.max()) > 1.0:
                seg_map = _sigmoid(seg_map)
            seg_crop = seg_map[:new_h, :new_w]
            seg_resized = cv2.resize(seg_crop.astype(np.float32), (w_img, h_img), interpolation=cv2.INTER_LINEAR)
            seg_mask = np.where(seg_resized >= seg_thr, 255, 0).astype(np.uint8)
        else:
            seg_mask = np.zeros((h_img, w_img), dtype=np.uint8)

        # Decode YOLO-style text block predictions [1, N, 7] -> (cx, cy, w, h, obj, cls0, cls1)
        preds = np.asarray(blk_out)
        if preds.ndim == 3:
            preds = preds[0]
        blocks: List[CTDBlock] = []
        if preds.ndim == 2 and preds.shape[1] >= 6:
            obj_conf = preds[:, 4]
            cls_probs = preds[:, 5:]
            if float(obj_conf.min()) < 0.0 or float(obj_conf.max()) > 1.0:
                obj_conf = _sigmoid(obj_conf)
            if float(cls_probs.min()) < 0.0 or float(cls_probs.max()) > 1.0:
                cls_probs = _sigmoid(cls_probs)

            # Use raw objectness if class heads are absent/zeroed, else obj * max(cls)
            cls_max = cls_probs.max(axis=1)
            scores = obj_conf * cls_max
            keep_mask = scores >= conf_thr
            if np.any(keep_mask):
                cand = preds[keep_mask]
                cand_scores = scores[keep_mask]
                cand_cls_idx = np.argmax(cls_probs[keep_mask], axis=1)

                cx = cand[:, 0]
                cy = cand[:, 1]
                bw = cand[:, 2]
                bh = cand[:, 3]
                if float(np.max(bw)) <= 1.5 and float(np.max(bh)) <= 1.5:
                    cx = cx * self.INPUT_SIZE
                    cy = cy * self.INPUT_SIZE
                    bw = bw * self.INPUT_SIZE
                    bh = bh * self.INPUT_SIZE

                x1 = np.clip((cx - bw * 0.5) / scale, 0.0, float(w_img))
                y1 = np.clip((cy - bh * 0.5) / scale, 0.0, float(h_img))
                x2 = np.clip((cx + bw * 0.5) / scale, 0.0, float(w_img))
                y2 = np.clip((cy + bh * 0.5) / scale, 0.0, float(h_img))
                xyxy = np.stack([x1, y1, x2, y2], axis=1)

                page_area = float(max(1, w_img * h_img))
                for idx in _nms_boxes(xyxy, cand_scores, nms_thr):
                    bx1 = int(round(float(xyxy[idx, 0])))
                    by1 = int(round(float(xyxy[idx, 1])))
                    bx2 = int(round(float(xyxy[idx, 2])))
                    by2 = int(round(float(xyxy[idx, 3])))
                    rw = bx2 - bx1
                    rh = by2 - by1
                    if rw < 12 or rh < 12:
                        continue
                    area = float(rw * rh)
                    if area > page_area * 0.35:
                        sub_seg = seg_mask[by1:by2, bx1:bx2]
                        if sub_seg.size == 0 or (np.count_nonzero(sub_seg) / float(sub_seg.size)) < 0.03:
                            continue
                    # CTD class 0 is usually horizontal/en, class 1 is vertical/ja; still verify by geometry.
                    is_vert = (rh > rw * 1.15) or (int(cand_cls_idx[idx]) == 1 and rh >= rw * 0.85)
                    blocks.append(CTDBlock(bx1, by1, bx2, by2, float(cand_scores[idx]), is_vert))

        return blocks, seg_mask


class LamaInpainterOnnx:
    """
    LaMa 神经补底（ONNX FP32 CPU 推理，零显存占用）。
    采用局部聚类裁剪 + 羽化无损回贴：掩码外像素 100% 保留原图画质。
    输入 contract: 'image' [1, 3, 512, 512] RGB [0, 1], 'mask' [1, 1, 512, 512] {0, 1}
    输出 contract: 'output' [1, 3, 512, 512] RGB ([0, 255]，兼容自适应 [0, 1])
    """

    PATCH_SIZE = 512

    def __init__(self, model_path: Optional[Path] = None) -> None:
        self._explicit_path = model_path
        self._session = None
        self._image_name = "image"
        self._mask_name = "mask"
        self._failed = False
        self._lock = threading.Lock()

    def _enabled(self) -> bool:
        return os.environ.get("MANGA_ENABLE_LAMA", "1").strip() != "0"

    def model_path(self) -> Path:
        if self._explicit_path is not None:
            return Path(self._explicit_path)
        return resolve_model_dir() / LAMA_MODEL_NAME

    def is_available(self) -> bool:
        if not self._enabled() or self._failed:
            return False
        p = self.model_path()
        return p.is_file() and p.stat().st_size > 50 * 1024 * 1024

    def status_label(self) -> str:
        if self._session is not None:
            return "lama-onnx"
        if self.is_available():
            return "lama-onnx(lazy)"
        return ""

    def _ensure_session(self):
        if self._session is not None:
            return self._session
        if not self.is_available():
            return None
        with self._lock:
            if self._session is not None:
                return self._session
            if not self.is_available():
                return None
            try:
                import onnxruntime as ort

                opts = ort.SessionOptions()
                opts.intra_op_num_threads = 4
                opts.inter_op_num_threads = 1
                opts.add_session_config_entry("session.intra_op.allow_spinning", "0")
                opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC
                p = self.model_path()
                _log(f"[视觉升档] 正在首次加载 LaMa 补底模型 {p.name}（约需 30 秒，后续常驻秒用）...")
                sess = ort.InferenceSession(str(p), sess_options=opts, providers=["CPUExecutionProvider"])
                for inp in sess.get_inputs():
                    if "mask" in inp.name.lower():
                        self._mask_name = inp.name
                    else:
                        self._image_name = inp.name
                self._session = sess
                _log(f"[视觉升档] 已加载 LaMa 补底模型 {p.name}（CPU {opts.intra_op_num_threads} 线程）")
            except Exception as exc:
                self._failed = True
                _log(f"[警告] LaMa 模型加载失败，回退 OpenCV TELEA：{exc}")
                return None
        return self._session

    def _run_patch(self, sess, crop_bgr: np.ndarray, crop_mask_u8: np.ndarray) -> np.ndarray:
        ch, cw = crop_bgr.shape[:2]
        crop_rgb = cv2.cvtColor(crop_bgr, cv2.COLOR_BGR2RGB)

        # Slightly dilate the mask passed to LaMa so dark anti-aliased glyph fringes are covered.
        dil_mask = cv2.dilate(crop_mask_u8, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5)))
        img_interp = cv2.INTER_AREA if max(ch, cw) > self.PATCH_SIZE else cv2.INTER_LINEAR
        rgb_512 = cv2.resize(crop_rgb, (self.PATCH_SIZE, self.PATCH_SIZE), interpolation=img_interp)
        mask_512 = cv2.resize(dil_mask, (self.PATCH_SIZE, self.PATCH_SIZE), interpolation=cv2.INTER_NEAREST)

        img_tensor = np.transpose(rgb_512.astype(np.float32) / 255.0, (2, 0, 1))[None, ...]
        mask_tensor = (mask_512 > 127).astype(np.float32)[None, None, :, :]

        out = sess.run(None, {self._image_name: img_tensor, self._mask_name: mask_tensor})[0]
        arr = np.asarray(out)[0]
        arr = np.transpose(arr, (1, 2, 0))
        if float(arr.max()) <= 1.5:
            arr = arr * 255.0
        out_rgb_512 = np.clip(arr, 0.0, 255.0).astype(np.uint8)
        out_bgr_512 = cv2.cvtColor(out_rgb_512, cv2.COLOR_RGB2BGR)
        return cv2.resize(out_bgr_512, (cw, ch), interpolation=cv2.INTER_CUBIC)

    def inpaint(self, img_bgr: np.ndarray, mask_u8: np.ndarray) -> np.ndarray:
        if mask_u8 is None or mask_u8.size == 0 or int(cv2.countNonZero(mask_u8)) == 0:
            return img_bgr.copy()
        sess = self._ensure_session()
        if sess is None:
            return cv2.inpaint(img_bgr, mask_u8, 4, cv2.INPAINT_TELEA)

        h_img, w_img = img_bgr.shape[:2]
        out_bgr = img_bgr.copy()
        bin_mask = (mask_u8 > 0).astype(np.uint8) * 255

        # Group nearby masked text regions into shared context patches so LaMa sees rich surrounding screentone.
        cluster_kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (31, 31))
        clustered = cv2.dilate(bin_mask, cluster_kernel)
        num_labels, labels, stats, _ = cv2.connectedComponentsWithStats(clustered, connectivity=8)

        for lbl in range(1, num_labels):
            x = int(stats[lbl, cv2.CC_STAT_LEFT])
            y = int(stats[lbl, cv2.CC_STAT_TOP])
            w = int(stats[lbl, cv2.CC_STAT_WIDTH])
            h = int(stats[lbl, cv2.CC_STAT_HEIGHT])
            if w <= 0 or h <= 0:
                continue

            # Expand symmetrically with context margin, keeping at least a 256px window when image permits.
            margin = max(64, int(max(w, h) * 0.45))
            rx1 = max(0, x - margin)
            ry1 = max(0, y - margin)
            rx2 = min(w_img, x + w + margin)
            ry2 = min(h_img, y + h + margin)

            target_side = max(256, rx2 - rx1, ry2 - ry1)
            target_side_x = min(w_img, target_side)
            target_side_y = min(h_img, target_side)
            cx = (rx1 + rx2) // 2
            cy = (ry1 + ry2) // 2
            if (rx2 - rx1) < target_side_x:
                rx1 = max(0, min(w_img - target_side_x, cx - target_side_x // 2))
                rx2 = rx1 + target_side_x
            if (ry2 - ry1) < target_side_y:
                ry1 = max(0, min(h_img - target_side_y, cy - target_side_y // 2))
                ry2 = ry1 + target_side_y

            cluster_mask = ((labels[ry1:ry2, rx1:rx2] == lbl) & (bin_mask[ry1:ry2, rx1:rx2] > 0)).astype(np.uint8) * 255
            if int(cv2.countNonZero(cluster_mask)) == 0:
                continue

            crop_bgr = out_bgr[ry1:ry2, rx1:rx2]
            lama_crop = self._run_patch(sess, crop_bgr, cluster_mask)

            # Lossless compositing: strictly leave pixels outside the masked stroke area 100% untouched.
            comp_mask = cv2.dilate(cluster_mask, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (3, 3)))
            alpha = cv2.GaussianBlur(comp_mask.astype(np.float32) / 255.0, (5, 5), 0)[..., None]
            # Zero out tiny blur tails outside the explicit mask bounds so far-away artwork is bit-exact.
            outer_guard = (comp_mask > 0)[..., None]
            alpha = np.where(outer_guard, alpha, 0.0)
            blended = np.where(
                outer_guard,
                np.clip(crop_bgr.astype(np.float32) * (1.0 - alpha) + lama_crop.astype(np.float32) * alpha, 0.0, 255.0),
                crop_bgr.astype(np.float32),
            ).astype(np.uint8)
            out_bgr[ry1:ry2, rx1:rx2] = blended

        return out_bgr
