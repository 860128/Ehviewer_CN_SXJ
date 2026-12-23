import io
import json
import math
import os
import re
import threading
import time
from dataclasses import dataclass, field
from typing import List, Optional, Tuple

import cv2
import httpx
import numpy as np
from PIL import Image, ImageDraw, ImageFont
from rapidocr_onnxruntime import RapidOCR

try:
    from vision_b import ComicTextDetectorOnnx, LamaInpainterOnnx
except Exception:
    ComicTextDetectorOnnx = None
    LamaInpainterOnnx = None

LLM_CHAT_URL = os.environ.get("QWEN4_CHAT_URL", "http://127.0.0.1:8080/v1/chat/completions")
LLM_HEALTH_URL = os.environ.get("QWEN4_HEALTH_URL", "http://127.0.0.1:8080/health")

_BASE_DIR = os.path.dirname(os.path.abspath(__file__))
SKILL_FILE_PATH = os.environ.get("MANGA_SKILL_PATH", os.path.join(_BASE_DIR, "translation_skill.md"))
GLOSSARY_FILE_PATH = os.environ.get("MANGA_GLOSSARY_PATH", os.path.join(_BASE_DIR, "glossary.json"))

# Total LLM time budget per page (seconds). Keep well below the phone's read timeout (300s) because a
# second request may be queued behind this one on the single llama-server slot.
PAGE_LLM_BUDGET_SEC = float(os.environ.get("MANGA_PAGE_BUDGET_SEC", "140"))
# Refuse absurd image dimensions (decompression-bomb protection); ~50 MP is far above any manga page.
MAX_IMAGE_PIXELS = int(os.environ.get("MANGA_MAX_PIXELS", str(50_000_000)))


class PageUntranslatedError(RuntimeError):
    """Raised when OCR found dialogue but none of it could be translated (avoid caching a dirty page)."""

_DEFAULT_SKILL_PROMPT = (
    "你是资深中文二次元漫画汉化组（熟悉日漫、同人志及成人向本子）的核心翻译。"
    "直接将输入带编号的漫画气泡台词本地化为自然、地道的简体中文。\n"
    "【铁律】严禁输出任何分析、思考过程或解释！严格按「编号|中文译文」（或 JSONL）逐条输出，"
    "行数与编号必须与输入完全一致；译文中禁止保留任何日文平假名或片假名！\n"
    "【规则】\n"
    "1. 结合同页气泡与输入附带的前页语境/参考词，保持人物称谓（前辈/学长/老师/哥哥/主人等）与语气前后连贯；\n"
    "2. 亲密、露骨或粗俗台词按常见中文汉化组用语直白自然表达，不回避不淡化不说教；\n"
    "3. 原文不是完整句子时译文也保持半句或断句，不自行脑补补全；原文句末无句号/逗号时译文末尾也不强加；\n"
    "4. 保留喘息断句与省略号，拟声词精简为1~3字中文音效（如ビクッ→一颤、パンパン→啪啪），单字母（如F）保持原样。"
)

_FEW_SHOT_USER = (
    "1|先輩っ…ちょっと待って！\n"
    "2|おっぱい、前より大きくなったんじゃない？\n"
    "3|やっ…だめっ、そこ敏感なんだから…イクっ…！\n"
    "4|ビクッ"
)
_FEW_SHOT_ASSISTANT = (
    "1|前辈…等、等一下！\n"
    "2|胸部是不是比以前更大了？\n"
    "3|呀…不行，那里很敏感的…要去了…！\n"
    "4|一颤"
)

FONT_CANDIDATES = [
    r"C:\Windows\Fonts\Noto Sans SC Bold (TrueType).otf",
    r"C:\Windows\Fonts\msyhbd.ttc",
    r"C:\Windows\Fonts\simhei.ttf",
    r"C:\Windows\Fonts\Noto Sans SC Medium (TrueType).otf",
    r"C:\Windows\Fonts\msyh.ttc",
    r"C:\Windows\Fonts\NotoSansSC-VF.ttf",
]

_CJK_OR_KANA_RE = re.compile(r"[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff]")
_KANA_RE = re.compile(r"[\u3040-\u309f\u30a1-\u30fa]")
_EN_WORD_RE = re.compile(r"[A-Za-z]{3,}")
_LATIN_RE = re.compile(r"[A-Za-z]")
_PUNCT_ONLY_RE = re.compile(r"^[\W_0-9\s…ー・〜~!?！？。、「」『』（）()\[\]\-+=*/\\.,:;\"']+$")
_PURE_NUMBER_RE = re.compile(r"^[\-\s]*\d{1,4}[\-\s]*$")
# Characters that must not start a line (Chinese/Japanese kinsoku shori)
_NO_LINE_START = set("！？!?。，、,.…：:；;）)」』】》〉~～ー—︙︱")
_VERTICAL_PUNCT_MAP = {
    "…": "︙",
    "—": "︱",
    "─": "︱",
    "－": "︱",
    "-": "︱",
    "~": "︴",
    "～": "︴",
    "（": "︵",
    "）": "︶",
    "(": "︵",
    ")": "︶",
    "「": "﹁",
    "」": "﹂",
    "『": "﹃",
    "』": "﹄",
    "《": "︽",
    "》": "︾",
    "【": "︻",
    "】": "︼",
    "[": "︻",
    "]": "︼",
    "：": "︰",
    ":": "︰",
}
_VERTICAL_RIGHT_SHIFT_PUNCT = set("，。、")
_VERTICAL_TWO_CHAR_DISPLAY = {
    "！？": "!?",
    "?!": "?!",
    "？！": "?!",
    "!!": "!!",
    "！！": "!!",
    "??": "??",
    "？？": "??",
}
_VERTICAL_TWO_CHAR_TOKENS = set(_VERTICAL_TWO_CHAR_DISPLAY.keys())


@dataclass
class TextBox:
    x1: int
    y1: int
    x2: int
    y2: int
    rapid_text: str
    score: float

    @property
    def w(self) -> int:
        return max(1, self.x2 - self.x1)

    @property
    def h(self) -> int:
        return max(1, self.y2 - self.y1)

    @property
    def is_vertical(self) -> bool:
        return self.h > self.w * 1.25


@dataclass
class BubbleGroup:
    boxes: List[TextBox] = field(default_factory=list)
    x1: int = 0
    y1: int = 0
    x2: int = 0
    y2: int = 0
    is_vertical: bool = False
    region_label: int = 0
    source_text: str = ""
    translated_text: str = ""
    untranslated: bool = False

    def recompute_bounds(self) -> None:
        self.x1 = min(b.x1 for b in self.boxes)
        self.y1 = min(b.y1 for b in self.boxes)
        self.x2 = max(b.x2 for b in self.boxes)
        self.y2 = max(b.y2 for b in self.boxes)
        vert_area = sum(b.w * b.h for b in self.boxes if b.is_vertical)
        total_area = sum(b.w * b.h for b in self.boxes)
        self.is_vertical = vert_area >= total_area * 0.5


def _resolve_font_path() -> Optional[str]:
    env_font = os.environ.get("MANGA_FONT_PATH", "").strip()
    if env_font and os.path.isfile(env_font):
        return env_font
    for path in FONT_CANDIDATES:
        if os.path.isfile(path):
            return path
    return None


def _log(msg: str) -> None:
    stamp = time.strftime("%H:%M:%S")
    print(f"[{stamp}] {msg}", flush=True)


def _strip_thinking(text: str) -> str:
    text = re.sub(r"<think>.*?</think>", "", text, flags=re.DOTALL)
    return text.strip()


def _extract_mapping_from_list(arr: object) -> dict[int, str]:
    if not isinstance(arr, list):
        return {}
    mapping: dict[int, str] = {}
    for item in arr:
        if not isinstance(item, dict):
            continue
        raw_id = item.get("id")
        try:
            idx = int(raw_id)
        except (TypeError, ValueError):
            continue
        zh = item.get("zh") or item.get("text") or item.get("translation") or ""
        if isinstance(zh, str) and zh.strip():
            mapping[idx] = zh.strip()
    return mapping


def _parse_translation_json(raw: str) -> dict[int, str]:
    cleaned = _strip_thinking(raw)
    cleaned = re.sub(r"```(?:json)?", "", cleaned, flags=re.IGNORECASE).replace("```", "").strip()
    decoder = json.JSONDecoder()
    best_mapping: dict[int, str] = {}

    for pos, ch in enumerate(cleaned):
        if ch != "[":
            continue
        try:
            obj, _ = decoder.raw_decode(cleaned[pos:])
        except Exception:
            continue
        cand = _extract_mapping_from_list(obj)
        if cand and len(cand) >= len(best_mapping):
            best_mapping = cand

    if best_mapping:
        return best_mapping

    # Regex fallback in case an array was truncated before closing bracket
    fallback: dict[int, str] = {}
    for m in re.finditer(r'"id"\s*:\s*(\d+)\s*,\s*"zh"\s*:\s*"((?:\\.|[^"\\])*)"', cleaned):
        try:
            idx = int(m.group(1))
            zh = json.loads(f'"{m.group(2)}"')
            if isinstance(zh, str) and zh.strip():
                fallback[idx] = zh.strip()
        except Exception:
            continue
    return fallback


_NUMBERED_PIPE_RE = re.compile(r"^\s*\[?(\d+)\]?\s*[|｜]\s*(.+?)\s*$")
_NUMBERED_ALT_RE = re.compile(r"^\s*\[?(\d+)\]?\s*[:：、.]\s*(.+?)\s*$")


def _clean_line_value(val: str) -> str:
    s = val.strip()
    if len(s) >= 2 and ((s[0] == '"' and s[-1] == '"') or (s[0] == "“" and s[-1] == "”")):
        s = s[1:-1].strip()
    for arrow in (" => ", " -> ", " =>", " ->"):
        if arrow in s:
            s = s.split(arrow)[-1].strip()
    return s


def _parse_numbered_lines(raw: str) -> dict[int, str]:
    cleaned = _strip_thinking(raw)
    cleaned = re.sub(r"```(?:\w+)?", "", cleaned).replace("```", "").strip()
    mapping: dict[int, str] = {}

    for line in cleaned.splitlines():
        stripped = line.strip()
        if stripped.startswith("{") and stripped.endswith("}"):
            try:
                obj = json.loads(stripped)
            except Exception:
                obj = None
            if isinstance(obj, dict):
                try:
                    idx = int(obj.get("id"))
                except (TypeError, ValueError):
                    idx = None
                zh = obj.get("zh") or obj.get("text") or obj.get("translation") or ""
                if idx is not None and isinstance(zh, str) and zh.strip():
                    mapping[idx] = _clean_line_value(zh)
                    continue
        m = _NUMBERED_PIPE_RE.match(line) or _NUMBERED_ALT_RE.match(line)
        if not m:
            continue
        idx = int(m.group(1))
        val = _clean_line_value(m.group(2))
        if val:
            mapping[idx] = val

    if mapping:
        return mapping
    return _parse_translation_json(cleaned)


def _kana_count(text: str) -> int:
    return len(_KANA_RE.findall(text))


def _english_leak(src: str, zh: str) -> bool:
    """Detect half-translated English: source has English words and the output still keeps a large English share."""
    if not _EN_WORD_RE.search(src):
        return False
    if not _CJK_OR_KANA_RE.search(zh):
        # Output has no CJK at all -> nothing was translated
        return bool(_EN_WORD_RE.search(zh))
    words = _EN_WORD_RE.findall(zh)
    if len(words) < 2:
        return False
    compact = re.sub(r"\s", "", zh)
    return sum(len(w) for w in words) > 0.35 * max(1, len(compact))


def _needs_repair(src: str, zh: str) -> bool:
    if not zh or not zh.strip():
        return True
    if _KANA_RE.search(zh):
        return True
    if zh.strip() == src.strip() and (_KANA_RE.search(src) or _EN_WORD_RE.search(src)):
        return True
    if _english_leak(src, zh):
        return True
    return False


def _filter_chunk_ids(parsed: dict[int, str], offset: int, count: int) -> dict[int, str]:
    """Keep only ids that belong to this chunk (offset+1 .. offset+count).

    If the model restarted numbering at 1 for a later chunk (a common failure mode because the
    few-shot example starts at 1), remap the relative ids back to absolute ids instead of letting
    them overwrite the translations of the first chunk.
    """
    lo, hi = offset + 1, offset + count
    in_range = {k: v for k, v in parsed.items() if lo <= k <= hi}
    if offset > 0 and parsed and set(parsed) <= set(range(1, count + 1)) and len(in_range) < len(parsed):
        relative = {offset + k: v for k, v in parsed.items()}
        if len(relative) > len(in_range):
            return relative
    return in_range


def _light_region_labels(img_bgr: np.ndarray) -> np.ndarray:
    """Label connected light (bubble-interior) regions; dark outlines separate different speech bubbles."""
    gray = img_bgr if img_bgr.ndim == 2 else cv2.cvtColor(img_bgr, cv2.COLOR_BGR2GRAY)
    light = (gray >= 200).astype(np.uint8)
    _, labels = cv2.connectedComponents(light, connectivity=4)
    return labels


def _separated_by_panel_border(gray: np.ndarray, a: "TextBox", b: "TextBox") -> bool:
    """Detect whether a solid dark panel divider sits between two adjacent text boxes."""
    h_img, w_img = gray.shape[:2]
    x_gap_start = min(a.x2, b.x2)
    x_gap_end = max(a.x1, b.x1)
    if x_gap_end - x_gap_start >= 4:
        ov_y1 = max(0, max(a.y1, b.y1))
        ov_y2 = min(h_img, min(a.y2, b.y2))
        if ov_y2 - ov_y1 >= 16:
            strip = gray[ov_y1:ov_y2, max(0, x_gap_start) : min(w_img, x_gap_end)]
            if strip.size > 0 and bool(np.any((strip < 80).mean(axis=0) >= 0.75)):
                return True

    y_gap_start = min(a.y2, b.y2)
    y_gap_end = max(a.y1, b.y1)
    if y_gap_end - y_gap_start >= 4:
        ov_x1 = max(0, max(a.x1, b.x1))
        ov_x2 = min(w_img, min(a.x2, b.x2))
        if ov_x2 - ov_x1 >= 16:
            strip = gray[max(0, y_gap_start) : min(h_img, y_gap_end), ov_x1:ov_x2]
            if strip.size > 0 and bool(np.any((strip < 80).mean(axis=1) >= 0.75)):
                return True

    return False


class _ContextMemory:
    """Lightweight rolling per-gallery context memory (user-turn only to keep KV cache static)."""

    def __init__(
        self,
        ttl_sec: float = 600.0,
        max_galleries: int = 8,
        max_pairs: int = 8,
        max_chars: int = 260,
    ) -> None:
        self.ttl_sec = ttl_sec
        self.max_galleries = max_galleries
        self.max_pairs = max_pairs
        self.max_chars = max_chars
        self._lock = threading.Lock()
        self._store: dict[str, dict] = {}

    def _prune_expired_locked(self, now: float) -> None:
        expired = [k for k, entry in self._store.items() if (now - entry["ts"]) > self.ttl_sec]
        for k in expired:
            self._store.pop(k, None)

    def get_hint(self, gallery_key: str) -> str:
        key = (gallery_key or "").strip() or "_recent"
        now = time.monotonic()
        with self._lock:
            self._prune_expired_locked(now)
            entry = self._store.pop(key, None)
            if entry is None:
                return ""
            entry["ts"] = now
            self._store[key] = entry
            pairs = list(entry["pairs"])
        if not pairs:
            return ""
        selected_rev: List[str] = []
        used = len("前页语境：")
        for src, zh in reversed(pairs):
            item = f"{src}={zh}"
            added = len(item) + (3 if selected_rev else 0)
            if used + added > self.max_chars:
                if not selected_rev:
                    continue
                break
            selected_rev.append(item)
            used += added
        if not selected_rev:
            return ""
        selected_rev.reverse()
        return "前页语境：" + " / ".join(selected_rev)

    def record(self, gallery_key: str, groups: List[BubbleGroup]) -> None:
        key = (gallery_key or "").strip() or "_recent"
        new_pairs: List[Tuple[str, str]] = []
        for grp in groups:
            if grp.untranslated:
                continue
            src = grp.source_text.replace("\n", " ").strip()
            zh = grp.translated_text.replace("\n", " ").strip()
            if len(src) < 2 or not zh:
                continue
            new_pairs.append((src[:28], zh[:28]))
        if not new_pairs:
            return
        now = time.monotonic()
        with self._lock:
            self._prune_expired_locked(now)
            entry = self._store.pop(key, None)
            existing = list(entry["pairs"]) if entry else []
            merged = (existing + new_pairs)[-self.max_pairs :]
            self._store[key] = {"ts": now, "pairs": merged}
            while len(self._store) > self.max_galleries:
                oldest = next(iter(self._store))
                self._store.pop(oldest, None)


def _box_region_label(labels: np.ndarray, b: "TextBox") -> int:
    """Dominant light-region label inside a text box (the bubble interior between glyph strokes).

    Returns 0 when the box is mostly on a dark/busy background (unknown -> no constraint).
    """
    patch = labels[b.y1 : b.y2 : 2, b.x1 : b.x2 : 2]
    if patch.size == 0:
        return 0
    nz = patch[patch > 0]
    if nz.size < patch.size * 0.3:
        return 0
    vals, counts = np.unique(nz, return_counts=True)
    return int(vals[int(np.argmax(counts))])


def _boxes_should_merge(a: TextBox, b: TextBox) -> bool:
    # Allow small square trailing punctuation/kana boxes to merge with an adjacent vertical column
    a_vert = a.is_vertical
    b_vert = b.is_vertical
    if a_vert != b_vert:
        small, big = (a, b) if (a.w * a.h) < (b.w * b.h) else (b, a)
        if big.is_vertical and small.w <= big.w * 1.6 and small.h <= big.w * 2.0:
            x_overlap = min(a.x2, b.x2) - max(a.x1, b.x1)
            y_gap = max(0, max(a.y1, b.y1) - min(a.y2, b.y2))
            if x_overlap >= -big.w * 0.25 and y_gap <= big.w * 0.8:
                return True
        return False

    if a_vert:
        y_overlap = min(a.y2, b.y2) - max(a.y1, b.y1)
        min_h = min(a.h, b.h)
        max_w = max(a.w, b.w)
        x_gap = max(0, max(a.x1, b.x1) - min(a.x2, b.x2))
        y_gap = max(0, max(a.y1, b.y1) - min(a.y2, b.y2))
        if y_overlap >= min_h * 0.25 and x_gap <= max_w * 1.45:
            return True
        if y_gap <= max(a.h, b.h) * 0.35 and x_gap <= max_w * 0.6:
            return True
        return False

    x_overlap = min(a.x2, b.x2) - max(a.x1, b.x1)
    min_w = min(a.w, b.w)
    max_h = max(a.h, b.h)
    y_gap = max(0, max(a.y1, b.y1) - min(a.y2, b.y2))
    x_gap = max(0, max(a.x1, b.x1) - min(a.x2, b.x2))
    if x_overlap >= min_w * 0.20 and y_gap <= max_h * 1.15:
        return True
    if x_gap <= max_h * 1.2 and y_gap <= max_h * 0.35:
        return True
    return False


def _is_meaningful_text(text: str) -> bool:
    s = text.strip()
    if not s:
        return False
    if _PURE_NUMBER_RE.match(s):
        return False
    if _PUNCT_ONLY_RE.match(s):
        return False
    return True


def _wrap_text(text: str, draw: ImageDraw.ImageDraw, font: ImageFont.FreeTypeFont, max_width: int) -> List[str]:
    lines: List[str] = []
    for paragraph in text.splitlines():
        p = paragraph.strip()
        if not p:
            continue
        current = ""
        i = 0
        while i < len(p):
            ch = p[i]
            # Keep ASCII words together when possible
            if ch.isascii() and ch.isalnum():
                j = i + 1
                while j < len(p) and p[j].isascii() and (p[j].isalnum() or p[j] in "'-"):
                    j += 1
                token = p[i:j]
                i = j
            else:
                token = ch
                i += 1

            candidate = (current + token) if current else token
            bbox = draw.textbbox((0, 0), candidate, font=font)
            width = bbox[2] - bbox[0]
            if width <= max_width or not current:
                current = candidate
            elif token in _NO_LINE_START:
                # Kinsoku: closing punctuation never starts a line; let it hang on the current line.
                current = candidate
            else:
                lines.append(current.strip())
                current = token.lstrip()
        if current.strip():
            lines.append(current.strip())
    return lines or [text]


_COLOR_BIN_STEP = 8
_COLOR_LINF_TOL = 14.0
_SOLID_BG_MIN_COVERAGE = 0.78


def _sample_border_background(
    img_bgr: np.ndarray,
    boxes: List[TextBox],
    all_boxes_mask: np.ndarray,
) -> Tuple[bool, np.ndarray, np.ndarray]:
    """Sample pixels in a 4..8px outer ring around `boxes` (excluding other text boxes) to classify solid vs complex bg."""
    h_img, w_img = img_bgr.shape[:2]
    gx1 = max(0, min(b.x1 for b in boxes) - 12)
    gy1 = max(0, min(b.y1 for b in boxes) - 12)
    gx2 = min(w_img, max(b.x2 for b in boxes) + 12)
    gy2 = min(h_img, max(b.y2 for b in boxes) + 12)
    rw, rh = max(1, gx2 - gx1), max(1, gy2 - gy1)

    inner = np.zeros((rh, rw), dtype=np.uint8)
    for b in boxes:
        cv2.rectangle(
            inner,
            (max(0, b.x1 - gx1), max(0, b.y1 - gy1)),
            (max(0, b.x2 - gx1 - 1), max(0, b.y2 - gy1 - 1)),
            255,
            thickness=-1,
        )

    other_roi = all_boxes_mask[gy1:gy2, gx1:gx2]
    ring_px: Optional[np.ndarray] = None
    dil_in = cv2.dilate(inner, np.ones((5, 5), dtype=np.uint8))
    for radius in (6, 8):
        kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (2 * radius + 1, 2 * radius + 1))
        dil_out = cv2.dilate(inner, kernel)
        ring = (dil_out > 0) & (dil_in == 0) & (other_roi == 0)
        if int(np.count_nonzero(ring)) < 16:
            ring = (dil_out > 0) & (inner == 0) & (other_roi == 0)
        if int(np.count_nonzero(ring)) >= 16:
            ring_px = img_bgr[gy1:gy2, gx1:gx2][ring]
            break

    if ring_px is None or ring_px.size == 0:
        fallback_mask = (inner == 0) & (other_roi == 0)
        if not np.any(fallback_mask):
            fallback_mask = inner == 0
        if np.any(fallback_mask):
            ring_px = img_bgr[gy1:gy2, gx1:gx2][fallback_mask]
        else:
            default_bg = np.array([255, 255, 255], dtype=np.uint8)
            return True, default_bg, np.empty((0, 3), dtype=np.uint8)

    bins = (ring_px // _COLOR_BIN_STEP).astype(np.int32)
    keys = bins[:, 0] * 1024 + bins[:, 1] * 32 + bins[:, 2]
    uniq, counts = np.unique(keys, return_counts=True)
    dom_key = uniq[int(np.argmax(counts))]
    seed = np.median(ring_px[keys == dom_key].astype(np.float32), axis=0)
    in_dom = np.max(np.abs(ring_px.astype(np.float32) - seed), axis=1) <= _COLOR_LINF_TOL
    coverage = float(in_dom.mean())
    chosen = ring_px[in_dom] if np.any(in_dom) else ring_px
    med_bgr = np.median(chosen.astype(np.float32), axis=0).round().astype(np.uint8)
    return coverage >= _SOLID_BG_MIN_COVERAGE, med_bgr, ring_px


def _build_cielab_stroke_mask(
    img_bgr: np.ndarray,
    boxes: List[TextBox],
    bg_bgr: np.ndarray,
    all_boxes_mask: np.ndarray,
) -> Tuple[np.ndarray, Optional[Tuple[int, int, int]]]:
    """Extract descreened CIELAB stroke mask + core ink RGB color with black/white snapping."""
    h_img, w_img = img_bgr.shape[:2]
    mask_full = np.zeros((h_img, w_img), dtype=np.uint8)
    bg_lab_global = cv2.cvtColor(
        bg_bgr.reshape(1, 1, 3).astype(np.float32) / 255.0,
        cv2.COLOR_BGR2LAB,
    ).reshape(3)
    collected_ink_bgr: List[np.ndarray] = []

    for b in boxes:
        pad_ctx = 6
        rx1 = max(0, b.x1 - pad_ctx)
        ry1 = max(0, b.y1 - pad_ctx)
        rx2 = min(w_img, b.x2 + pad_ctx)
        ry2 = min(h_img, b.y2 + pad_ctx)
        if rx2 <= rx1 or ry2 <= ry1:
            continue

        roi_bgr = img_bgr[ry1:ry2, rx1:rx2]
        rh, rw = roi_bgr.shape[:2]
        box_local = np.zeros((rh, rw), dtype=np.uint8)
        lx1, ly1 = max(0, b.x1 - rx1), max(0, b.y1 - ry1)
        lx2, ly2 = min(rw, b.x2 - rx1), min(rh, b.y2 - ry1)
        if lx2 <= lx1 or ly2 <= ly1:
            continue
        box_local[ly1:ly2, lx1:lx2] = 255

        ring_excl = cv2.dilate(box_local, np.ones((5, 5), dtype=np.uint8))
        ring_mask = (ring_excl == 0) & (all_boxes_mask[ry1:ry2, rx1:rx2] == 0)
        has_ring = int(np.count_nonzero(ring_mask)) >= 16

        blurred = cv2.GaussianBlur(roi_bgr, (5, 5), 0)
        blur_lab = cv2.cvtColor(blurred.astype(np.float32) / 255.0, cv2.COLOR_BGR2LAB)
        raw_lab = cv2.cvtColor(roi_bgr.astype(np.float32) / 255.0, cv2.COLOR_BGR2LAB)

        if has_ring:
            ref_lab = np.median(blur_lab[ring_mask], axis=0)
            bg_de = np.linalg.norm(blur_lab[ring_mask] - ref_lab, axis=1)
            if float(np.percentile(bg_de, 90)) >= 7.0:
                # Coarse halftone/screentone background: strengthen descreening blur.
                blurred = cv2.GaussianBlur(roi_bgr, (9, 9), 2.2)
                blur_lab = cv2.cvtColor(blurred.astype(np.float32) / 255.0, cv2.COLOR_BGR2LAB)
                ref_lab = np.median(blur_lab[ring_mask], axis=0)
                bg_de = np.linalg.norm(blur_lab[ring_mask] - ref_lab, axis=1)
            noise_floor = float(np.percentile(bg_de, 92))
        else:
            ref_lab = bg_lab_global
            noise_floor = 0.0

        de = np.linalg.norm(blur_lab - ref_lab, axis=2)

        scope = np.zeros((rh, rw), dtype=bool)
        sx1, sy1 = max(0, lx1 - 2), max(0, ly1 - 2)
        sx2, sy2 = min(rw, lx2 + 2), min(rh, ly2 + 2)
        scope[sy1:sy2, sx1:sx2] = True

        strong_thr = max(18.0, noise_floor + 11.0)
        weak_thr = max(9.0, noise_floor + 5.0)
        strong = (de >= strong_thr) & scope
        weak = (de >= weak_thr) & scope
        if not np.any(strong):
            continue

        count, labels = cv2.connectedComponents(weak.astype(np.uint8), connectivity=8)
        valid = np.zeros(count, dtype=bool)
        valid[labels[strong]] = True
        comp_sizes = np.bincount(labels.ravel(), minlength=count)
        valid &= comp_sizes >= 4
        valid[0] = False
        kept = valid[labels]
        if not np.any(kept):
            continue

        core_mask = strong & kept
        eroded_core = cv2.erode(core_mask.astype(np.uint8), np.ones((2, 2), dtype=np.uint8)) > 0
        ink_sample_mask = eroded_core if int(np.count_nonzero(eroded_core)) >= 8 else core_mask
        if np.any(ink_sample_mask):
            collected_ink_bgr.append(roi_bgr[ink_sample_mask])

        # High-contrast outline halo reclaim (white halo around dark text, or black halo around light text)
        halo_scope = np.zeros((rh, rw), dtype=bool)
        hx1, hy1 = max(0, lx1 - 3), max(0, ly1 - 3)
        hx2, hy2 = min(rw, lx2 + 3), min(rh, ly2 + 3)
        halo_scope[hy1:hy2, hx1:hx2] = True
        med_l = float(np.median(raw_lab[kept, 0]))
        near = (cv2.dilate(kept.astype(np.uint8), cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5))) > 0) & (~kept) & halo_scope
        if np.any(near):
            raw_c = np.hypot(raw_lab[..., 1], raw_lab[..., 2])
            if med_l <= 50.0:
                halo = near & (raw_lab[..., 0] >= 84.0) & (raw_c <= 14.0)
                kept = kept | halo
            elif med_l >= 65.0:
                halo = near & (raw_lab[..., 0] <= 26.0) & (raw_c <= 18.0)
                kept = kept | halo

        short = min(b.w, b.h)
        dil_r = 2 if short <= 18 else 3
        dil_kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (2 * dil_r + 1, 2 * dil_r + 1))
        dilated = cv2.dilate(kept.astype(np.uint8), dil_kernel)
        mask_full[ry1:ry2, rx1:rx2] = np.maximum(mask_full[ry1:ry2, rx1:rx2], dilated * 255)

    sampled_rgb: Optional[Tuple[int, int, int]] = None
    if collected_ink_bgr:
        all_ink = np.concatenate(collected_ink_bgr, axis=0)
        med_ink_bgr = np.median(all_ink.astype(np.float32), axis=0).round().astype(np.uint8)
        ink_lab = cv2.cvtColor(
            med_ink_bgr.reshape(1, 1, 3).astype(np.float32) / 255.0,
            cv2.COLOR_BGR2LAB,
        ).reshape(3)
        l_val, a_val, b_val = float(ink_lab[0]), float(ink_lab[1]), float(ink_lab[2])
        chroma = math.hypot(a_val, b_val)
        if l_val <= 30.0 and chroma <= 18.0:
            sampled_rgb = (18, 18, 18)
        elif l_val >= 82.0 and chroma <= 14.0:
            sampled_rgb = (250, 250, 250)
        else:
            sampled_rgb = (int(med_ink_bgr[2]), int(med_ink_bgr[1]), int(med_ink_bgr[0]))

    return mask_full, sampled_rgb


def _compute_bubble_layout_box(
    grp: BubbleGroup,
    region_labels: Optional[np.ndarray],
    shared_labels: set,
    img_shape: Tuple[int, int],
) -> Tuple[int, int, int, int, Optional[np.ndarray]]:
    """Compute a bubble-interior safe layout box via distance transform + inset bubble mask."""
    h_img, w_img = img_shape
    fallback = (grp.x1, grp.y1, grp.x2, grp.y2, None)
    if grp.region_label <= 0 or grp.region_label in shared_labels or region_labels is None:
        return fallback

    ys, xs = np.where(region_labels == grp.region_label)
    if ys.size == 0 or ys.size > int(w_img * h_img * 0.38):
        return fallback

    rx1, rx2 = int(xs.min()), int(xs.max()) + 1
    ry1, ry2 = int(ys.min()), int(ys.max()) + 1
    rw, rh = rx2 - rx1, ry2 - ry1
    if rw <= 16 or rh <= 16 or (rw > w_img * 0.85 and rh > h_img * 0.85):
        return fallback

    crop_pad = np.zeros((rh + 2, rw + 2), dtype=np.uint8)
    crop_pad[ys - ry1 + 1, xs - rx1 + 1] = 255
    contours, _ = cv2.findContours(crop_pad, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    filled_pad = np.zeros_like(crop_pad)
    if contours:
        cv2.drawContours(filled_pad, contours, -1, 255, thickness=cv2.FILLED)
    else:
        filled_pad = crop_pad

    inset = max(3, min(10, int(min(rw, rh) * 0.045)))
    erode_kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (2 * inset + 1, 2 * inset + 1))
    eroded_pad = cv2.erode(filled_pad, erode_kernel)
    eroded = eroded_pad[1:-1, 1:-1]

    inset_mask_full = np.zeros((h_img, w_img), dtype=np.uint8)
    inset_mask_full[ry1:ry2, rx1:rx2] = eroded
    if int(cv2.countNonZero(eroded)) < 100:
        return (grp.x1, grp.y1, grp.x2, grp.y2, inset_mask_full)

    inside_bin = (eroded > 0).astype(np.uint8)
    dist = cv2.distanceTransform(inside_bin, cv2.DIST_L2, 5)
    py, px = np.unravel_index(int(np.argmax(dist)), dist.shape)
    lx1, lx2 = max(0, int(px) - 2), min(rw, int(px) + 3)
    ly1, ly2 = max(0, int(py) - 2), min(rh, int(py) + 3)

    step = 2
    while True:
        best_dir: Optional[str] = None
        best_score = (-1.0, -1)
        cur_w = lx2 - lx1
        cur_h = ly2 - ly1

        candidates = []
        if lx1 > 0:
            nx1 = max(0, lx1 - step)
            candidates.append(("left", nx1, ly1, lx2, ly2, float(inside_bin[ly1:ly2, nx1:lx1].mean()), cur_w))
        if lx2 < rw:
            nx2 = min(rw, lx2 + step)
            candidates.append(("right", lx1, ly1, nx2, ly2, float(inside_bin[ly1:ly2, lx2:nx2].mean()), cur_w))
        if ly1 > 0:
            ny1 = max(0, ly1 - step)
            candidates.append(("up", lx1, ny1, lx2, ly2, float(inside_bin[ny1:ly1, lx1:lx2].mean()), cur_h))
        if ly2 < rh:
            ny2 = min(rh, ly2 + step)
            candidates.append(("down", lx1, ly1, lx2, ny2, float(inside_bin[ly2:ny2, lx1:lx2].mean()), cur_h))

        for name, cx1, cy1, cx2, cy2, strip_cov, axis_len in candidates:
            if strip_cov < 0.92:
                continue
            box_cov = float(inside_bin[cy1:cy2, cx1:cx2].mean())
            if box_cov < 0.99:
                continue
            score = (round(strip_cov, 3), -axis_len)
            if score > best_score:
                best_score = score
                best_dir = name

        if best_dir is None:
            break
        if best_dir == "left":
            lx1 = max(0, lx1 - step)
        elif best_dir == "right":
            lx2 = min(rw, lx2 + step)
        elif best_dir == "up":
            ly1 = max(0, ly1 - step)
        elif best_dir == "down":
            ly2 = min(rh, ly2 + step)

    out_x1 = max(0, rx1 + lx1)
    out_y1 = max(0, ry1 + ly1)
    out_x2 = min(w_img, rx1 + lx2)
    out_y2 = min(h_img, ry1 + ly2)
    ocr_area = max(1, (grp.x2 - grp.x1) * (grp.y2 - grp.y1))
    layout_area = max(0, out_x2 - out_x1) * max(0, out_y2 - out_y1)
    if (out_x2 - out_x1) >= 16 and (out_y2 - out_y1) >= 16 and layout_area >= ocr_area * 0.85:
        return out_x1, out_y1, out_x2, out_y2, inset_mask_full
    return grp.x1, grp.y1, grp.x2, grp.y2, inset_mask_full


def _tokenize_vertical(text: str) -> List[str]:
    norm = text.replace("\r\n", "\n").replace("\r", "\n")
    norm = norm.replace("……", "︙").replace("...", "︙")
    norm = norm.replace("——", "︱").replace("--", "︱")
    tokens: List[str] = []
    i = 0
    n = len(norm)
    while i < n:
        ch = norm[i]
        if ch == "\n":
            tokens.append("\n")
            i += 1
            continue
        if ch.isspace():
            i += 1
            continue
        if i + 1 < n and norm[i : i + 2] in _VERTICAL_TWO_CHAR_TOKENS:
            pair = norm[i : i + 2]
            tokens.append(_VERTICAL_TWO_CHAR_DISPLAY.get(pair, pair))
            i += 2
            continue
        if ch.isascii() and ch.isdigit():
            if i + 1 < n and norm[i + 1].isascii() and norm[i + 1].isdigit():
                if i + 2 >= n or not (norm[i + 2].isascii() and norm[i + 2].isdigit()):
                    tokens.append(norm[i : i + 2])
                    i += 2
                    continue
        tokens.append(_VERTICAL_PUNCT_MAP.get(ch, ch))
        i += 1
    return tokens


def _should_render_vertical(grp: BubbleGroup, text: str, bw: int, bh: int) -> bool:
    if not grp.is_vertical or bh < bw * 1.12 or not _CJK_OR_KANA_RE.search(text):
        return False
    compact = re.sub(r"\s+", "", text)
    if not compact:
        return False
    ascii_letters = sum(1 for c in compact if c.isascii() and c.isalpha())
    return (ascii_letters / len(compact)) < 0.45


def _wrap_vertical_columns(tokens: List[str], font_size: int, max_col_h: int) -> List[List[str]]:
    step_y = max(1, int(font_size * 1.06))
    cap = max(1, max_col_h // step_y)
    cols: List[List[str]] = []
    cur: List[str] = []
    for tok in tokens:
        if tok == "\n":
            if cur:
                cols.append(cur)
                cur = []
            continue
        if len(cur) < cap:
            cur.append(tok)
        elif tok in _NO_LINE_START and cur:
            # Kinsoku: punctuation hangs on the bottom of the current column instead of starting a new column.
            cur.append(tok)
        else:
            cols.append(cur)
            cur = [tok]
    if cur:
        cols.append(cur)
    return cols or [[]]


def _choose_vertical_layout(
    tokens: List[str],
    inner_w: int,
    inner_h: int,
    min_font: int,
    max_font: int,
) -> Tuple[int, List[List[str]]]:
    chosen_size = min_font
    chosen_cols = _wrap_vertical_columns(tokens, min_font, inner_h)
    lo, hi = min_font, max_font
    while lo <= hi:
        mid = (lo + hi) // 2
        col_step = max(1, int(mid * 1.16))
        step_y = max(1, int(mid * 1.06))
        cols = _wrap_vertical_columns(tokens, mid, inner_h)
        total_w = len(cols) * col_step
        max_col_h = max((len(c) for c in cols), default=1) * step_y
        if total_w <= inner_w and max_col_h <= inner_h:
            chosen_size = mid
            chosen_cols = cols
            lo = mid + 1
        else:
            hi = mid - 1
    return chosen_size, chosen_cols


def _draw_vertical_text(
    draw: ImageDraw.ImageDraw,
    bx1: int,
    by1: int,
    bx2: int,
    by2: int,
    img_h: int,
    font_size: int,
    cols: List[List[str]],
    font_getter,
    text_color: Tuple[int, int, int],
    stroke_w: int,
    stroke_fill: Optional[Tuple[int, int, int]],
) -> None:
    col_step = max(1, int(font_size * 1.16))
    step_y = max(1, int(font_size * 1.06))
    total_w = len(cols) * col_step
    max_col_h = max((len(c) for c in cols), default=1) * step_y
    center_x = (bx1 + bx2) // 2
    right_col_cx = center_x + total_w // 2 - col_step // 2
    start_y = max(0, by1 + (by2 - by1 - max_col_h) // 2)
    if start_y + max_col_h > img_h:
        start_y = max(0, img_h - max_col_h)

    main_font = font_getter(font_size)
    small_font = font_getter(max(10, int(font_size * 0.78)))

    for col_idx, col in enumerate(cols):
        col_cx = right_col_cx - col_idx * col_step
        for row_idx, tok in enumerate(col):
            cell_y = start_y + row_idx * step_y
            tok_font = main_font
            if len(tok) > 1:
                tb = draw.textbbox((0, 0), tok, font=main_font)
                if (tb[2] - tb[0]) > col_step * 0.94:
                    tok_font = small_font
            bbox = draw.textbbox((0, 0), tok, font=tok_font)
            gw = bbox[2] - bbox[0]
            gh = bbox[3] - bbox[1]
            gx = col_cx - gw // 2 - bbox[0]
            gy = cell_y + (step_y - gh) // 2 - bbox[1]
            if tok in _VERTICAL_RIGHT_SHIFT_PUNCT:
                gx += max(1, int(font_size * 0.22))
                gy -= max(1, int(font_size * 0.22))
            draw.text(
                (gx, gy),
                tok,
                font=tok_font,
                fill=text_color,
                stroke_width=stroke_w,
                stroke_fill=stroke_fill,
            )


class MangaTranslatorPipeline:
    def __init__(self) -> None:
        self.rapid_ocr = RapidOCR(text_score=0.0, box_thresh=0.3, unclip_ratio=1.8)
        self._manga_ocr = None
        self._manga_ocr_lock = threading.Lock()
        self._manga_ocr_failed = False
        self.font_path = _resolve_font_path()
        self._font_cache: dict[int, ImageFont.FreeTypeFont] = {}
        self._skill_mtime: Optional[float] = None
        self._skill_prompt_cache: str = _DEFAULT_SKILL_PROMPT
        self._glossary_mtime: Optional[float] = None
        self._glossary_entries: List[Tuple[str, str]] = []
        self._context_memory = _ContextMemory()
        self._ctd = ComicTextDetectorOnnx() if ComicTextDetectorOnnx is not None else None
        self._lama = LamaInpainterOnnx() if LamaInpainterOnnx is not None else None

    def _load_skill_prompt(self) -> str:
        try:
            mtime = os.path.getmtime(SKILL_FILE_PATH)
            if self._skill_mtime != mtime:
                with open(SKILL_FILE_PATH, "r", encoding="utf-8") as f:
                    content = f.read().strip()
                if content:
                    self._skill_prompt_cache = content
                self._skill_mtime = mtime
        except OSError:
            pass
        return self._skill_prompt_cache

    def _load_glossary(self) -> List[Tuple[str, str]]:
        try:
            mtime = os.path.getmtime(GLOSSARY_FILE_PATH)
            if self._glossary_mtime != mtime:
                with open(GLOSSARY_FILE_PATH, "r", encoding="utf-8") as f:
                    data = json.load(f)
                entries: List[Tuple[str, str]] = []
                if isinstance(data, dict):
                    for key, val in data.items():
                        if isinstance(val, dict):
                            for k, v in val.items():
                                if isinstance(k, str) and isinstance(v, str) and k.strip() and v.strip():
                                    entries.append((k.strip(), v.strip()))
                        elif isinstance(val, str) and key.strip() and val.strip():
                            entries.append((key.strip(), val.strip()))
                entries.sort(key=lambda pair: len(pair[0]), reverse=True)
                self._glossary_entries = entries
                self._glossary_mtime = mtime
        except Exception as exc:
            if self._glossary_mtime is None:
                print(f"[WARN] Failed to load glossary.json: {exc}")
        return self._glossary_entries

    def _match_glossary(self, texts: List[str], limit: int = 25) -> List[Tuple[str, str]]:
        entries = self._load_glossary()
        if not entries or not texts:
            return []
        joined = "\n".join(texts)
        joined_lower = joined.lower()
        matched: List[Tuple[str, str]] = []
        for src_term, zh_term in entries:
            if src_term.isascii():
                if src_term.lower() in joined_lower:
                    matched.append((src_term, zh_term))
            elif src_term in joined:
                matched.append((src_term, zh_term))
            if len(matched) >= limit:
                break
        return matched

    def ocr_engine_label(self) -> str:
        parts: List[str] = []
        if self._ctd is not None and self._ctd.is_available():
            lbl = self._ctd.status_label()
            if lbl:
                parts.append(lbl)
        if self._manga_ocr is not None:
            parts.append("manga-ocr(CPU)")
        elif not self._manga_ocr_failed:
            parts.append("manga-ocr(lazy-CPU)")
        parts.append("rapidocr")
        if self._lama is not None and self._lama.is_available():
            lbl = self._lama.status_label()
            if lbl:
                parts.append(lbl)
        return "+".join(parts)

    def _get_manga_ocr(self):
        if self._manga_ocr is not None:
            return self._manga_ocr
        if self._manga_ocr_failed:
            return None
        with self._manga_ocr_lock:
            if self._manga_ocr is not None:
                return self._manga_ocr
            if self._manga_ocr_failed:
                return None
            try:
                from manga_ocr import MangaOcr

                self._manga_ocr = MangaOcr(force_cpu=True)
            except Exception as exc:
                print(f"[WARN] Failed to load MangaOcr on CPU, falling back to RapidOCR: {exc}")
                self._manga_ocr_failed = True
                return None
        return self._manga_ocr

    def _get_font(self, size: int) -> ImageFont.ImageFont:
        if self.font_path is None:
            return ImageFont.load_default()
        cached = self._font_cache.get(size)
        if cached is not None:
            return cached
        font = ImageFont.truetype(self.font_path, size=size)
        self._font_cache[size] = font
        return font

    def detect_and_group(self, img_bgr: np.ndarray, source_lang: str) -> List[BubbleGroup]:
        groups, _ = self.detect_and_group_with_mask(img_bgr, source_lang)
        return groups

    def _cluster_rapid_boxes(
        self,
        boxes: List[TextBox],
        gray: np.ndarray,
        region_labels: Optional[np.ndarray],
    ) -> List[BubbleGroup]:
        if not boxes:
            return []
        n = len(boxes)
        try:
            box_regions = [_box_region_label(region_labels, b) for b in boxes] if region_labels is not None else [0] * n
        except Exception:
            box_regions = [0] * n
        visited = [False] * n
        groups: List[BubbleGroup] = []
        for i in range(n):
            if visited[i]:
                continue
            visited[i] = True
            queue = [i]
            cluster_indices: List[int] = []
            while queue:
                cur = queue.pop(0)
                cluster_indices.append(cur)
                for j in range(n):
                    if visited[j]:
                        continue
                    ra, rb = box_regions[cur], box_regions[j]
                    if ra and rb and ra != rb:
                        continue
                    if (ra == 0 or rb == 0) and _separated_by_panel_border(gray, boxes[cur], boxes[j]):
                        continue
                    if _boxes_should_merge(boxes[cur], boxes[j]):
                        visited[j] = True
                        queue.append(j)
            cluster = [boxes[idx] for idx in cluster_indices]
            label_counts: dict[int, int] = {}
            for idx in cluster_indices:
                lbl = box_regions[idx]
                if lbl > 0:
                    label_counts[lbl] = label_counts.get(lbl, 0) + 1
            dom_label = max(label_counts.items(), key=lambda kv: kv[1])[0] if label_counts else 0
            grp = BubbleGroup(boxes=cluster, region_label=dom_label)
            grp.recompute_bounds()
            groups.append(grp)
        return groups

    def detect_and_group_with_mask(
        self, img_bgr: np.ndarray, source_lang: str
    ) -> Tuple[List[BubbleGroup], Optional[np.ndarray]]:
        h_img, w_img = img_bgr.shape[:2]

        ctd_blocks = []
        seg_mask: Optional[np.ndarray] = None
        if self._ctd is not None and self._ctd.is_available():
            try:
                t_ctd = time.perf_counter()
                ctd_blocks, raw_seg = self._ctd.detect(img_bgr)
                if raw_seg is not None and int(cv2.countNonZero(raw_seg)) > 0:
                    seg_mask = raw_seg
                _log(
                    f"[CTD检测] 检出 {len(ctd_blocks)} 处漫画文本块"
                    f"（掩码像素 {int(cv2.countNonZero(raw_seg)) if raw_seg is not None else 0} · "
                    f"{time.perf_counter() - t_ctd:.2f}s）"
                )
            except Exception as exc:
                _log(f"[警告] CTD 检测异常，回退 RapidOCR：{exc}")
                ctd_blocks = []
                seg_mask = None

        result, _ = self.rapid_ocr(img_bgr)
        boxes: List[TextBox] = []
        if result:
            for item in result:
                poly, text, score = item[0], item[1], float(item[2])
                xs = [int(round(pt[0])) for pt in poly]
                ys = [int(round(pt[1])) for pt in poly]
                x1 = max(0, min(xs))
                y1 = max(0, min(ys))
                x2 = min(w_img, max(xs))
                y2 = min(h_img, max(ys))
                if (x2 - x1) < 12 or (y2 - y1) < 12:
                    continue
                clean_text = str(text or "").strip()
                if (x2 - x1) * (y2 - y1) < 180 and not _is_meaningful_text(clean_text):
                    continue
                boxes.append(TextBox(x1, y1, x2, y2, clean_text, score))

        if not boxes and not ctd_blocks:
            return [], seg_mask

        # Two boxes that sit in *different* enclosed light regions belong to different bubbles even if
        # they are geometrically close. Unknown (0) or shared regions fall back to geometric + panel border rules.
        gray = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2GRAY)
        try:
            region_labels = _light_region_labels(gray)
        except Exception:
            region_labels = None

        groups: List[BubbleGroup] = []
        if ctd_blocks:
            used_rapid = [False] * len(boxes)
            for blk in ctd_blocks:
                blk_area = float(max(1, blk.w * blk.h))
                matched_boxes: List[TextBox] = []
                for idx, rb in enumerate(boxes):
                    if used_rapid[idx]:
                        continue
                    ix1 = max(blk.x1, rb.x1)
                    iy1 = max(blk.y1, rb.y1)
                    ix2 = min(blk.x2, rb.x2)
                    iy2 = min(blk.y2, rb.y2)
                    inter = max(0, ix2 - ix1) * max(0, iy2 - iy1)
                    rb_area = float(max(1, rb.w * rb.h))
                    rcx = (rb.x1 + rb.x2) * 0.5
                    rcy = (rb.y1 + rb.y2) * 0.5
                    inside = (blk.x1 - 4 <= rcx <= blk.x2 + 4) and (blk.y1 - 4 <= rcy <= blk.y2 + 4)
                    if (inter / min(rb_area, blk_area)) >= 0.45 or inside:
                        used_rapid[idx] = True
                        matched_boxes.append(rb)

                if matched_boxes:
                    grp = BubbleGroup(boxes=matched_boxes)
                    grp.recompute_bounds()
                    # If CTD detected a noticeably larger block containing extra text strokes, keep CTD bounds for MangaOcr.
                    if seg_mask is not None:
                        sub_seg = seg_mask[blk.y1 : blk.y2, blk.x1 : blk.x2]
                        if sub_seg.size > 0 and (np.count_nonzero(sub_seg) / float(sub_seg.size)) >= 0.015:
                            grp.x1 = min(grp.x1, blk.x1)
                            grp.y1 = min(grp.y1, blk.y1)
                            grp.x2 = max(grp.x2, blk.x2)
                            grp.y2 = max(grp.y2, blk.y2)
                    grp.is_vertical = grp.is_vertical or blk.is_vertical
                else:
                    # Rescued manga text block missed by RapidOCR (e.g., vertical/stylized/screentone text).
                    if seg_mask is not None:
                        sub_seg = seg_mask[blk.y1 : blk.y2, blk.x1 : blk.x2]
                        fg_px = int(np.count_nonzero(sub_seg))
                        fg_ratio = fg_px / float(max(1, sub_seg.size))
                        if fg_px < 36 or fg_ratio < 0.015:
                            continue
                    tb = TextBox(blk.x1, blk.y1, blk.x2, blk.y2, rapid_text="", score=blk.score)
                    grp = BubbleGroup(boxes=[tb], x1=blk.x1, y1=blk.y1, x2=blk.x2, y2=blk.y2, is_vertical=blk.is_vertical)

                if region_labels is not None:
                    label_counts: dict[int, int] = {}
                    for b in grp.boxes:
                        lbl = _box_region_label(region_labels, b)
                        if lbl > 0:
                            label_counts[lbl] = label_counts.get(lbl, 0) + 1
                    grp.region_label = max(label_counts.items(), key=lambda kv: kv[1])[0] if label_counts else 0
                groups.append(grp)

            leftover = [rb for idx, rb in enumerate(boxes) if not used_rapid[idx]]
            if leftover:
                groups.extend(self._cluster_rapid_boxes(leftover, gray, region_labels))
        else:
            groups = self._cluster_rapid_boxes(boxes, gray, region_labels)

        if not groups:
            return [], seg_mask

        # Sort in natural reading order
        band_h = max(40, int(h_img * 0.14))
        rtl = source_lang == "ja" or (
            source_lang == "auto" and sum(1 for g in groups if g.is_vertical) >= len(groups) * 0.4
        )
        if rtl:
            groups.sort(key=lambda g: (((g.y1 + g.y2) // 2) // band_h, -((g.x1 + g.x2) // 2)))
        else:
            groups.sort(key=lambda g: (((g.y1 + g.y2) // 2) // band_h, (g.x1 + g.x2) // 2))
        return groups, seg_mask

    def extract_text(self, img_rgb: Image.Image, groups: List[BubbleGroup], source_lang: str) -> List[BubbleGroup]:
        w_img, h_img = img_rgb.size
        active_groups: List[BubbleGroup] = []

        for grp in groups:
            max_score = max((b.score for b in grp.boxes), default=1.0)
            joined_rapid = " ".join(b.rapid_text for b in grp.boxes if b.rapid_text).strip()
            # Filter horizontal screentone noise where RapidOCR neither scored well nor saw meaningful text.
            if not grp.is_vertical and max_score < 0.25 and not _is_meaningful_text(joined_rapid):
                continue

            use_manga_ocr = False
            if source_lang == "ja":
                use_manga_ocr = True
            elif source_lang == "auto":
                if grp.is_vertical or _CJK_OR_KANA_RE.search(joined_rapid) or not _LATIN_RE.search(joined_rapid):
                    use_manga_ocr = True

            extracted = ""
            if use_manga_ocr:
                mocr = self._get_manga_ocr()
                if mocr is not None:
                    pad = 6
                    crop = img_rgb.crop(
                        (
                            max(0, grp.x1 - pad),
                            max(0, grp.y1 - pad),
                            min(w_img, grp.x2 + pad),
                            min(h_img, grp.y2 + pad),
                        )
                    )
                    try:
                        extracted = (mocr(crop) or "").strip()
                    except Exception:
                        extracted = ""

            if not extracted:
                ordered = sorted(
                    grp.boxes,
                    key=(lambda b: (-b.x2, b.y1)) if grp.is_vertical else (lambda b: (b.y1, b.x1)),
                )
                sep = "" if grp.is_vertical else " "
                extracted = sep.join(b.rapid_text for b in ordered if b.rapid_text).strip()

            if _is_meaningful_text(extracted):
                grp.source_text = extracted
                active_groups.append(grp)

        return active_groups

    def _call_llm_lines(
        self,
        system_prompt: str,
        numbered_user_text: str,
        line_count: int,
        temperature: float = 0.25,
        timeout: float = 90.0,
    ) -> dict[int, str]:
        payload = {
            "model": "qwen4",
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": _FEW_SHOT_USER},
                {"role": "assistant", "content": _FEW_SHOT_ASSISTANT},
                {"role": "user", "content": numbered_user_text},
            ],
            "temperature": temperature,
            "top_p": 0.85,
            "repeat_penalty": 1.05,
            "max_tokens": min(1536, max(180, line_count * 56)),
            "chat_template_kwargs": {"enable_thinking": False},
        }
        resp = httpx.post(LLM_CHAT_URL, json=payload, timeout=max(5.0, timeout))
        resp.raise_for_status()
        content = resp.json()["choices"][0]["message"]["content"]
        return _parse_numbered_lines(content)

    def _call_llm_single(self, src_text: str, lang_hint: str, timeout: float = 60.0) -> str:
        payload = {
            "model": "qwen4",
            "messages": [
                {
                    "role": "system",
                    "content": (
                        f"你是漫画汉化组翻译。将这句{lang_hint}气泡台词直接译成简短自然的简体中文。"
                        "禁止思考或解释，禁止保留任何日文假名，只输出中文译文。"
                    ),
                },
                {"role": "user", "content": "おっぱいでけー"},
                {"role": "assistant", "content": "胸部好大"},
                {"role": "user", "content": src_text.replace("\n", " ").strip()},
            ],
            "temperature": 0.1,
            "max_tokens": 80,
            "chat_template_kwargs": {"enable_thinking": False},
        }
        resp = httpx.post(LLM_CHAT_URL, json=payload, timeout=max(5.0, timeout))
        resp.raise_for_status()
        raw = _strip_thinking(resp.json()["choices"][0]["message"]["content"])
        for line in raw.splitlines():
            cand = _clean_line_value(line)
            if cand:
                return cand
        return ""

    def translate_with_llm(
        self,
        groups: List[BubbleGroup],
        source_lang: str,
        target_lang: str,
        gallery_key: str = "_recent",
    ) -> int:
        """Translate groups in place. Returns the number of bubbles that are still untranslated."""
        if not groups:
            return 0

        lang_hint = {
            "ja": "日语漫画",
            "en": "英语漫画",
            "auto": "外语漫画（可能是日语或英语）",
        }.get(source_lang, "外语漫画")

        skill_prompt = self._load_skill_prompt()

        # Keep system prompt 100% static across pages & chunks so llama-server reuses the KV cache prefix.
        system_prompt = f"{skill_prompt}\n\n当前漫画语言类型：{lang_hint}。"
        ctx_hint = self._context_memory.get_hint(gallery_key)

        t_llm = time.perf_counter()
        # Whole-page LLM budget: avoids one dense page blocking the single llama slot for many minutes
        # (and the phone timing out while the PC keeps working on an abandoned request).
        deadline = t_llm + PAGE_LLM_BUDGET_SEC

        def remaining() -> float:
            return deadline - time.perf_counter()

        mapping: dict[int, str] = {}
        chunk_size = 10
        chunk_count = 0
        total_glossary_hits = 0
        last_error: Optional[Exception] = None

        # Pass 1: Chunked numbered lines (replaces fragile whole-page JSON arrays).
        for offset in range(0, len(groups), chunk_size):
            chunk = groups[offset : offset + chunk_size]
            chunk_count += 1
            if remaining() < 5.0:
                _log(f"[超时保护] 页预算 {PAGE_LLM_BUDGET_SEC:.0f}s 已用完，跳过第 {chunk_count} 段")
                break
            chunk_terms = self._match_glossary([g.source_text for g in chunk], limit=12)
            total_glossary_hits += len(chunk_terms)
            lines_text = "\n".join(
                f"{offset + i + 1}|{g.source_text.replace(chr(10), ' ').strip()}"
                for i, g in enumerate(chunk)
            )
            msg_parts: List[str] = []
            if offset == 0 and ctx_hint:
                msg_parts.append(ctx_hint)
            if chunk_terms:
                msg_parts.append("参考词：" + "；".join(f"{src}={zh}" for src, zh in chunk_terms))
            msg_parts.append(lines_text)
            user_msg = "\n".join(msg_parts)
            try:
                parsed = self._call_llm_lines(
                    system_prompt, user_msg, len(chunk), temperature=0.25, timeout=min(90.0, remaining())
                )
            except httpx.ConnectError:
                raise
            except (httpx.HTTPError, KeyError, ValueError) as exc:
                last_error = exc
                _log(f"[警告] 第 {chunk_count} 段翻译失败：{exc!r}，交给补翻流程")
                continue
            mapping.update(_filter_chunk_ids(parsed, offset, len(chunk)))

        if not mapping and last_error is not None:
            # Nothing at all came back -> surface the real error instead of rendering an untranslated page.
            raise last_error

        # Pass 2: Detect missing translations or Japanese kana leaks and repair in small clean batches.
        repaired_count = 0
        bad_ids = [
            idx + 1
            for idx, grp in enumerate(groups)
            if _needs_repair(grp.source_text, mapping.get(idx + 1, ""))
        ]
        if bad_ids:
            _log(f"[质检] 发现 {len(bad_ids)} 句漏译或残留原文，正在自动定向补翻...")
            repair_sys = (
                f"你是漫画汉化组精校。把每条带编号的{lang_hint}直接译成纯简体中文口语。"
                "严禁输出任何思考或解释，译文中绝不能包含任何日文平假名或片假名，严格按「编号|中文译文」逐行输出。"
            )
            for offset in range(0, len(bad_ids), 6):
                if remaining() < 5.0:
                    break
                sub_ids = bad_ids[offset : offset + 6]
                repair_lines = "\n".join(
                    f"{gid}|{groups[gid - 1].source_text.replace(chr(10), ' ').strip()}"
                    for gid in sub_ids
                )
                try:
                    rep = self._call_llm_lines(
                        repair_sys, repair_lines, len(sub_ids), temperature=0.15, timeout=min(90.0, remaining())
                    )
                except httpx.ConnectError:
                    raise
                except (httpx.HTTPError, KeyError, ValueError) as exc:
                    _log(f"[警告] 补翻批次失败：{exc!r}")
                    continue
                for gid in sub_ids:
                    cand = rep.get(gid, "")
                    if not cand:
                        continue
                    old = mapping.get(gid, "")
                    src = groups[gid - 1].source_text
                    if not _needs_repair(src, cand) or (old == "" or _kana_count(cand) < _kana_count(old)):
                        mapping[gid] = cand
                        repaired_count += 1

        # Pass 3: Last-resort single-bubble fallback for any stubborn leaked lines.
        still_bad = [
            idx + 1
            for idx, grp in enumerate(groups)
            if _needs_repair(grp.source_text, mapping.get(idx + 1, ""))
        ]
        for gid in still_bad[:6]:
            if remaining() < 5.0:
                break
            src = groups[gid - 1].source_text
            try:
                cand = self._call_llm_single(src, lang_hint, timeout=min(60.0, remaining()))
            except httpx.ConnectError:
                raise
            except (httpx.HTTPError, KeyError, ValueError) as exc:
                _log(f"[警告] 单句补翻失败：{exc!r}")
                continue
            old = mapping.get(gid, "")
            if cand and (not _needs_repair(src, cand) or not old or _kana_count(cand) < _kana_count(old)):
                mapping[gid] = cand
                repaired_count += 1

        untranslated = 0
        done_groups: List[BubbleGroup] = []
        for idx, grp in enumerate(groups):
            zh = mapping.get(idx + 1, "")
            # Do not erase+redraw bubbles that failed: the renderer keeps the original artwork for them.
            grp.untranslated = _needs_repair(grp.source_text, zh)
            if grp.untranslated:
                untranslated += 1
            else:
                done_groups.append(grp)
            grp.translated_text = zh if zh else grp.source_text

        if done_groups:
            self._context_memory.record(gallery_key, done_groups)

        llm_ms = int((time.perf_counter() - t_llm) * 1000)
        repair_info = f"，补翻 {repaired_count} 句" if bad_ids else ""
        fail_info = f"，仍有 {untranslated} 句未译出(保留原图)" if untranslated else ""
        _log(
            f"[翻译完成] Qwen4 分 {chunk_count} 段耗时 {llm_ms / 1000.0:.2f}s"
            f"（{len(groups)} 个气泡{repair_info}{fail_info}，命中术语 {total_glossary_hits} 条），正在嵌字回传..."
        )
        for idx, grp in enumerate(groups):
            src_short = grp.source_text.replace("\n", " ")[:48]
            zh_short = grp.translated_text.replace("\n", " ")[:48]
            mark = " [未译]" if grp.untranslated else ""
            print(f"  [#{idx + 1}] {src_short} => {zh_short}{mark}", flush=True)
        return untranslated

    def render_translations(
        self,
        img_bgr: np.ndarray,
        groups: List[BubbleGroup],
        seg_mask: Optional[np.ndarray] = None,
    ) -> np.ndarray:
        if not groups:
            return img_bgr

        h_img, w_img = img_bgr.shape[:2]
        out_bgr = img_bgr.copy()
        inpaint_mask = np.zeros((h_img, w_img), dtype=np.uint8)
        all_boxes_mask = np.zeros((h_img, w_img), dtype=np.uint8)
        for grp in groups:
            for b in grp.boxes:
                cv2.rectangle(
                    all_boxes_mask,
                    (max(0, b.x1), max(0, b.y1)),
                    (min(w_img - 1, max(0, b.x2 - 1)), min(h_img - 1, max(0, b.y2 - 1))),
                    255,
                    thickness=-1,
                )

        try:
            region_labels = _light_region_labels(img_bgr)
        except Exception:
            region_labels = None

        label_freq: dict[int, int] = {}
        for grp in groups:
            if grp.region_label > 0:
                label_freq[grp.region_label] = label_freq.get(grp.region_label, 0) + 1
        shared_labels = {lbl for lbl, cnt in label_freq.items() if cnt > 1}

        render_plans: List[Tuple[bool, Tuple[int, int, int], Optional[Tuple[int, int, int]], Tuple[int, int, int, int]]] = []
        need_inpaint = False

        for grp in groups:
            is_solid_bg, med_bgr, _ = _sample_border_background(out_bgr, grp.boxes, all_boxes_mask)
            stroke_mask, sampled_rgb = _build_cielab_stroke_mask(out_bgr, grp.boxes, med_bgr, all_boxes_mask)
            lx1, ly1, lx2, ly2, inset_mask = _compute_bubble_layout_box(
                grp, region_labels, shared_labels, (h_img, w_img)
            )
            bg_rgb = (int(med_bgr[2]), int(med_bgr[1]), int(med_bgr[0]))
            render_plans.append((is_solid_bg, bg_rgb, sampled_rgb, (lx1, ly1, lx2, ly2)))

            if is_solid_bg:
                erase_mask = np.zeros((h_img, w_img), dtype=np.uint8)
                for b in grp.boxes:
                    pad = 4
                    px1 = max(0, b.x1 - pad)
                    py1 = max(0, b.y1 - pad)
                    px2 = min(w_img, b.x2 + pad)
                    py2 = min(h_img, b.y2 + pad)
                    if px2 > px1 and py2 > py1:
                        erase_mask[py1:py2, px1:px2] = 255
                if inset_mask is not None:
                    clipped = cv2.bitwise_and(erase_mask, inset_mask)
                    orig_nz = int(np.count_nonzero(erase_mask))
                    clip_nz = int(np.count_nonzero(clipped))
                    if orig_nz > 0 and clip_nz >= orig_nz * 0.60:
                        erase_mask = clipped
                alpha = cv2.GaussianBlur(erase_mask.astype(np.float32) / 255.0, (3, 3), 0)[..., None]
                fill_vec = med_bgr.astype(np.float32).reshape(1, 1, 3)
                out_bgr = np.clip(out_bgr.astype(np.float32) * (1.0 - alpha) + fill_vec * alpha, 0, 255).astype(np.uint8)
            else:
                need_inpaint = True
                group_mask = stroke_mask.copy()
                if seg_mask is not None:
                    seg_scope = np.zeros((h_img, w_img), dtype=np.uint8)
                    for b in grp.boxes:
                        px1 = max(0, b.x1 - 4)
                        py1 = max(0, b.y1 - 4)
                        px2 = min(w_img, b.x2 + 4)
                        py2 = min(h_img, b.y2 + 4)
                        if px2 > px1 and py2 > py1:
                            seg_scope[py1:py2, px1:px2] = seg_mask[py1:py2, px1:px2]
                    if int(cv2.countNonZero(seg_scope)) > 0:
                        seg_dil = cv2.dilate(seg_scope, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5)))
                        group_mask = np.maximum(group_mask, seg_dil)
                if int(cv2.countNonZero(group_mask)) > 0:
                    inpaint_mask = np.maximum(inpaint_mask, group_mask)
                else:
                    for b in grp.boxes:
                        pad = 3
                        px1 = max(0, b.x1 - pad)
                        py1 = max(0, b.y1 - pad)
                        px2 = min(w_img, b.x2 + pad)
                        py2 = min(h_img, b.y2 + pad)
                        cv2.rectangle(inpaint_mask, (px1, py1), (px2, py2), 255, thickness=-1)

        if need_inpaint:
            if self._lama is not None and self._lama.is_available():
                try:
                    t_inp = time.perf_counter()
                    out_bgr = self._lama.inpaint(out_bgr, inpaint_mask)
                    _log(f"[LaMa补底] 已完成复杂背景无痕修复 ({time.perf_counter() - t_inp:.2f}s)")
                except Exception as exc:
                    _log(f"[警告] LaMa 补底失败，回退 OpenCV TELEA：{exc}")
                    out_bgr = cv2.inpaint(out_bgr, inpaint_mask, 4, cv2.INPAINT_TELEA)
            else:
                out_bgr = cv2.inpaint(out_bgr, inpaint_mask, 4, cv2.INPAINT_TELEA)

        pil_img = Image.fromarray(cv2.cvtColor(out_bgr, cv2.COLOR_BGR2RGB))
        draw = ImageDraw.Draw(pil_img)

        for grp, (is_solid_bg, bg_rgb, sampled_rgb, layout_box) in zip(groups, render_plans):
            text = grp.translated_text.strip()
            if not text:
                continue

            lx1, ly1, lx2, ly2 = layout_box
            if lx1 == grp.x1 and ly1 == grp.y1 and lx2 == grp.x2 and ly2 == grp.y2:
                expand_x = 4 if is_solid_bg else 2
                expand_y = 2
                bx1 = max(0, lx1 - expand_x)
                by1 = max(0, ly1 - expand_y)
                bx2 = min(w_img, lx2 + expand_x)
                by2 = min(h_img, ly2 + expand_y)
            else:
                bx1, by1, bx2, by2 = lx1, ly1, lx2, ly2

            bw = max(24, bx2 - bx1)
            bh = max(24, by2 - by1)

            pad_x = max(3, min(10, bw // 14))
            pad_y = max(3, min(10, bh // 14))
            inner_w = max(16, bw - pad_x * 2)
            inner_h = max(16, bh - pad_y * 2)

            use_vertical = _should_render_vertical(grp, text, bw, bh)
            min_font = 12
            max_font = min(46, max(18, int(min(inner_w, inner_h) * 0.45)))

            if use_vertical:
                tokens = _tokenize_vertical(text)
                font_size, cols = _choose_vertical_layout(tokens, inner_w, inner_h, min_font, max_font)
            else:
                chosen_font = self._get_font(min_font)
                chosen_lines = _wrap_text(text, draw, chosen_font, inner_w)
                lo, hi = min_font, max_font
                while lo <= hi:
                    mid = (lo + hi) // 2
                    fnt = self._get_font(mid)
                    lines = _wrap_text(text, draw, fnt, inner_w)
                    line_h = int(mid * 1.24)
                    total_h = line_h * len(lines)
                    max_line_w = max((draw.textbbox((0, 0), ln, font=fnt)[2] for ln in lines), default=0)
                    if total_h <= inner_h and max_line_w <= inner_w:
                        chosen_font = fnt
                        chosen_lines = lines
                        lo = mid + 1
                    else:
                        hi = mid - 1
                font_size = getattr(chosen_font, "size", min_font)

            lum_bg = 0.299 * bg_rgb[0] + 0.587 * bg_rgb[1] + 0.114 * bg_rgb[2]
            text_color = sampled_rgb if sampled_rgb is not None else ((18, 18, 18) if lum_bg >= 140 else (250, 250, 250))
            lum_fg = 0.299 * text_color[0] + 0.587 * text_color[1] + 0.114 * text_color[2]
            if is_solid_bg and abs(lum_fg - lum_bg) < 70.0:
                text_color = (18, 18, 18) if lum_bg >= 140 else (250, 250, 250)
                lum_fg = 0.299 * text_color[0] + 0.587 * text_color[1] + 0.114 * text_color[2]

            if is_solid_bg and abs(lum_fg - lum_bg) >= 110.0:
                stroke_w = 0
                stroke_fill = None
            else:
                stroke_w = max(2, min(4, font_size // 10))
                stroke_fill = (250, 250, 250) if lum_fg < 128 else (18, 18, 18)

            if use_vertical:
                _draw_vertical_text(
                    draw,
                    bx1 + pad_x,
                    by1 + pad_y,
                    bx2 - pad_x,
                    by2 - pad_y,
                    h_img,
                    font_size,
                    cols,
                    self._get_font,
                    text_color,
                    stroke_w,
                    stroke_fill,
                )
            else:
                line_h = int(font_size * 1.24)
                total_h = line_h * len(chosen_lines)
                # If even the minimum font overflows, centre the overflow instead of spilling only downwards.
                start_y = max(0, by1 + (bh - total_h) // 2)
                if start_y + total_h > h_img:
                    start_y = max(0, h_img - total_h)
                center_x = (bx1 + bx2) // 2
                for idx, line in enumerate(chosen_lines):
                    bbox = draw.textbbox((0, 0), line, font=chosen_font)
                    lw = bbox[2] - bbox[0]
                    lx = center_x - lw // 2 - bbox[0]
                    ly = start_y + idx * line_h - bbox[1]
                    draw.text(
                        (lx, ly),
                        line,
                        font=chosen_font,
                        fill=text_color,
                        stroke_width=stroke_w,
                        stroke_fill=stroke_fill,
                    )

        return cv2.cvtColor(np.array(pil_img), cv2.COLOR_RGB2BGR)

    def process_image_bytes(
        self,
        image_bytes: bytes,
        source_lang: str = "auto",
        target_lang: str = "zh-CN",
        gallery_key: str = "_recent",
    ) -> Tuple[bytes, int, int, int]:
        """Returns (jpeg_bytes, translated_block_count, elapsed_ms, untranslated_block_count)."""
        t0 = time.perf_counter()
        size_kb = max(1, len(image_bytes) // 1024)
        _log(f"[收到请求] 图片 {size_kb} KB，正在检测气泡与 OCR 识图...")

        arr = np.frombuffer(image_bytes, dtype=np.uint8)
        # Read the header first so a decompression bomb is rejected before allocating the full bitmap.
        try:
            with Image.open(io.BytesIO(image_bytes)) as probe:
                pw, ph = probe.size
            if pw * ph > MAX_IMAGE_PIXELS:
                raise ValueError(f"Image too large: {pw}x{ph} exceeds {MAX_IMAGE_PIXELS} pixels")
        except ValueError:
            raise
        except Exception:
            pass  # Let cv2 decide below
        img_bgr = cv2.imdecode(arr, cv2.IMREAD_COLOR)
        if img_bgr is None:
            raise ValueError("Unable to decode uploaded image")

        groups, seg_mask = self.detect_and_group_with_mask(img_bgr, source_lang)
        if not groups:
            ok, encoded = cv2.imencode(".jpg", img_bgr, [cv2.IMWRITE_JPEG_QUALITY, 92])
            if not ok:
                raise RuntimeError("Failed to encode image")
            elapsed_ms = int((time.perf_counter() - t0) * 1000)
            _log(f"[无需翻译] 未检测到气泡 ({elapsed_ms / 1000.0:.2f}s)，直接返回原图。")
            return encoded.tobytes(), 0, elapsed_ms, 0

        img_rgb = Image.fromarray(cv2.cvtColor(img_bgr, cv2.COLOR_BGR2RGB))
        active_groups = self.extract_text(img_rgb, groups, source_lang)
        if not active_groups:
            ok, encoded = cv2.imencode(".jpg", img_bgr, [cv2.IMWRITE_JPEG_QUALITY, 92])
            if not ok:
                raise RuntimeError("Failed to encode image")
            elapsed_ms = int((time.perf_counter() - t0) * 1000)
            _log(f"[无需翻译] 未提取到有效对白 ({elapsed_ms / 1000.0:.2f}s)，直接返回原图。")
            return encoded.tobytes(), 0, elapsed_ms, 0

        ocr_sec = time.perf_counter() - t0
        _log(f"[OCR完成] 提取 {len(active_groups)} 个气泡 ({ocr_sec:.2f}s)，正在发送给 Qwen4 翻译...")

        untranslated = self.translate_with_llm(active_groups, source_lang, target_lang, gallery_key=gallery_key)
        done_groups = [g for g in active_groups if not g.untranslated]
        if not done_groups:
            raise PageUntranslatedError(
                f"OCR found {len(active_groups)} bubbles but none could be translated (LLM timeout or kana leak)"
            )
        rendered = self.render_translations(img_bgr, done_groups, seg_mask=seg_mask)

        ok, encoded = cv2.imencode(".jpg", rendered, [cv2.IMWRITE_JPEG_QUALITY, 92])
        if not ok:
            raise RuntimeError("Failed to encode translated JPEG")
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        _log(
            f"[全部完成] 共 {len(active_groups)} 个气泡（译出 {len(done_groups)}，未译 {untranslated}），"
            f"总耗时 {elapsed_ms / 1000.0:.2f}s，已回传手机。"
        )
        return encoded.tobytes(), len(done_groups), elapsed_ms, untranslated
