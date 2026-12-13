import io
import json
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
    "【铁律】严禁输出任何分析、思考过程或解释！严格按「编号|中文译文」格式逐行输出，"
    "每行一条，行数与编号必须与输入完全一致；译文中禁止保留任何日文平假名或片假名！\n"
    "【规则】\n"
    "1. 结合整页气泡语境保持人称、称谓（前辈/学长/老师/哥哥/主人等）与语气连贯；\n"
    "2. 亲密或成人向词汇与身体词按常见中文汉化组用语直白自然表达，不回避不说教、不用生硬书面词；\n"
    "3. 保留喘息断句与省略号，拟声词精简为1~3字中文音效（如ビクッ→一颤、パンパン→啪啪），单字母（如F）保持原样。"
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
    r"C:\Windows\Fonts\msyhbd.ttc",
    r"C:\Windows\Fonts\Noto Sans SC Bold (TrueType).otf",
    r"C:\Windows\Fonts\simhei.ttf",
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
_NO_LINE_START = set("！？!?。，、,.…：:；;）)」』】》〉~～ー—")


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
    gray = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2GRAY)
    light = (gray >= 200).astype(np.uint8)
    _, labels = cv2.connectedComponents(light, connectivity=4)
    return labels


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
        if self._manga_ocr is not None:
            return "manga-ocr(CPU)+rapidocr"
        if self._manga_ocr_failed:
            return "rapidocr"
        return "manga-ocr(lazy-CPU)+rapidocr"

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
        h_img, w_img = img_bgr.shape[:2]
        result, _ = self.rapid_ocr(img_bgr)
        if not result:
            return []

        boxes: List[TextBox] = []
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

        if not boxes:
            return []

        n = len(boxes)
        # Two boxes that sit in *different* enclosed light regions belong to different bubbles even if
        # they are geometrically close. Unknown (0) or shared regions fall back to the geometric rules.
        try:
            region_labels = _light_region_labels(img_bgr)
            box_regions = [_box_region_label(region_labels, b) for b in boxes]
        except Exception:
            box_regions = [0] * n
        visited = [False] * n
        groups: List[BubbleGroup] = []
        for i in range(n):
            if visited[i]:
                continue
            visited[i] = True
            queue = [i]
            cluster = []
            while queue:
                cur = queue.pop(0)
                cluster.append(boxes[cur])
                for j in range(n):
                    if visited[j]:
                        continue
                    ra, rb = box_regions[cur], box_regions[j]
                    if ra and rb and ra != rb:
                        continue
                    if _boxes_should_merge(boxes[cur], boxes[j]):
                        visited[j] = True
                        queue.append(j)
            grp = BubbleGroup(boxes=cluster)
            grp.recompute_bounds()
            groups.append(grp)

        # Sort in natural reading order
        band_h = max(40, int(h_img * 0.14))
        rtl = source_lang == "ja" or (
            source_lang == "auto" and sum(1 for g in groups if g.is_vertical) >= len(groups) * 0.4
        )
        if rtl:
            groups.sort(key=lambda g: (((g.y1 + g.y2) // 2) // band_h, -((g.x1 + g.x2) // 2)))
        else:
            groups.sort(key=lambda g: (((g.y1 + g.y2) // 2) // band_h, (g.x1 + g.x2) // 2))
        return groups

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

    def translate_with_llm(self, groups: List[BubbleGroup], source_lang: str, target_lang: str) -> int:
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
            if chunk_terms:
                hint = "参考词：" + "；".join(f"{src}={zh}" for src, zh in chunk_terms)
                user_msg = f"{hint}\n{lines_text}"
            else:
                user_msg = lines_text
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
        for idx, grp in enumerate(groups):
            zh = mapping.get(idx + 1, "")
            # Do not erase+redraw bubbles that failed: the renderer keeps the original artwork for them.
            grp.untranslated = _needs_repair(grp.source_text, zh)
            if grp.untranslated:
                untranslated += 1
            grp.translated_text = zh if zh else grp.source_text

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

    def render_translations(self, img_bgr: np.ndarray, groups: List[BubbleGroup]) -> np.ndarray:
        if not groups:
            return img_bgr

        h_img, w_img = img_bgr.shape[:2]
        out_bgr = img_bgr.copy()
        inpaint_mask = np.zeros((h_img, w_img), dtype=np.uint8)
        bubble_styles: List[Tuple[bool, Tuple[int, int, int]]] = []
        need_inpaint = False

        for grp in groups:
            border_pixels = []
            for b in grp.boxes:
                bx1 = max(0, b.x1 - 4)
                by1 = max(0, b.y1 - 4)
                bx2 = min(w_img, b.x2 + 4)
                by2 = min(h_img, b.y2 + 4)
                if by2 > by1 and bx2 > bx1:
                    top_strip = out_bgr[by1 : min(by2, by1 + 3), bx1:bx2]
                    bot_strip = out_bgr[max(by1, by2 - 3) : by2, bx1:bx2]
                    left_strip = out_bgr[by1:by2, bx1 : min(bx2, bx1 + 3)]
                    right_strip = out_bgr[by1:by2, max(bx1, bx2 - 3) : bx2]
                    for strip in (top_strip, bot_strip, left_strip, right_strip):
                        if strip.size > 0:
                            border_pixels.append(strip.reshape(-1, 3))

            if border_pixels:
                all_px = np.concatenate(border_pixels, axis=0)
                med_bgr = np.median(all_px, axis=0).astype(np.uint8)
            else:
                med_bgr = np.array([255, 255, 255], dtype=np.uint8)

            lum = 0.114 * med_bgr[0] + 0.587 * med_bgr[1] + 0.299 * med_bgr[2]
            is_light_bubble = lum >= 180.0
            bg_rgb = (int(med_bgr[2]), int(med_bgr[1]), int(med_bgr[0]))
            bubble_styles.append((is_light_bubble, bg_rgb))

            if is_light_bubble:
                fill_color = (int(med_bgr[0]), int(med_bgr[1]), int(med_bgr[2]))
                for b in grp.boxes:
                    pad = 4
                    px1 = max(0, b.x1 - pad)
                    py1 = max(0, b.y1 - pad)
                    px2 = min(w_img, b.x2 + pad)
                    py2 = min(h_img, b.y2 + pad)
                    cv2.rectangle(out_bgr, (px1, py1), (px2, py2), fill_color, thickness=-1)
            else:
                need_inpaint = True
                for b in grp.boxes:
                    pad = 5
                    px1 = max(0, b.x1 - pad)
                    py1 = max(0, b.y1 - pad)
                    px2 = min(w_img, b.x2 + pad)
                    py2 = min(h_img, b.y2 + pad)
                    cv2.rectangle(inpaint_mask, (px1, py1), (px2, py2), 255, thickness=-1)

        if need_inpaint:
            out_bgr = cv2.inpaint(out_bgr, inpaint_mask, 5, cv2.INPAINT_TELEA)

        pil_img = Image.fromarray(cv2.cvtColor(out_bgr, cv2.COLOR_BGR2RGB))
        draw = ImageDraw.Draw(pil_img)

        for grp, (is_light_bubble, bg_rgb) in zip(groups, bubble_styles):
            text = grp.translated_text.strip()
            if not text:
                continue

            # Expand drawing area slightly on light bubbles for cleaner horizontal Chinese layout
            expand_x = 4 if is_light_bubble else 2
            expand_y = 2
            bx1 = max(0, grp.x1 - expand_x)
            by1 = max(0, grp.y1 - expand_y)
            bx2 = min(w_img, grp.x2 + expand_x)
            by2 = min(h_img, grp.y2 + expand_y)
            bw = max(24, bx2 - bx1)
            bh = max(24, by2 - by1)

            # For narrow single-column vertical bubbles inside light bubbles, widen safely if surrounding pixels are light
            if is_light_bubble and bw < 100 and bh > bw * 1.6:
                target_w = min(110, max(bw, int(bh * 0.52)))
                extra = (target_w - bw) // 2
                cand_x1 = max(0, bx1 - extra)
                cand_x2 = min(w_img, bx2 + extra)
                # Check top/middle/bottom sample points at expanded edges stay light (inside the speech bubble)
                mid_y = (by1 + by2) // 2
                left_px = out_bgr[mid_y, cand_x1]
                right_px = out_bgr[mid_y, min(w_img - 1, cand_x2 - 1)]
                left_lum = 0.114 * left_px[0] + 0.587 * left_px[1] + 0.299 * left_px[2]
                right_lum = 0.114 * right_px[0] + 0.587 * right_px[1] + 0.299 * right_px[2]
                if left_lum >= 180.0 and right_lum >= 180.0:
                    bx1, bx2 = cand_x1, cand_x2
                    bw = max(24, bx2 - bx1)

            pad_x = max(3, min(10, bw // 14))
            pad_y = max(3, min(10, bh // 14))
            inner_w = max(16, bw - pad_x * 2)
            inner_h = max(16, bh - pad_y * 2)

            max_font = min(42, max(16, int(min(inner_w, inner_h) * 0.42)))
            min_font = 12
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
            line_h = int(font_size * 1.24)
            total_h = line_h * len(chosen_lines)
            # If even the minimum font overflows, centre the overflow instead of spilling only downwards.
            start_y = max(0, by1 + (bh - total_h) // 2)
            if start_y + total_h > h_img:
                start_y = max(0, h_img - total_h)
            center_x = (bx1 + bx2) // 2

            if is_light_bubble:
                text_color = (20, 20, 20)
                stroke_w = 0
                stroke_fill = None
            else:
                lum = 0.299 * bg_rgb[0] + 0.587 * bg_rgb[1] + 0.114 * bg_rgb[2]
                if lum < 140:
                    text_color = (250, 250, 250)
                    stroke_fill = (15, 15, 15)
                else:
                    text_color = (15, 15, 15)
                    stroke_fill = (250, 250, 250)
                stroke_w = 2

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
        self, image_bytes: bytes, source_lang: str = "auto", target_lang: str = "zh-CN"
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

        groups = self.detect_and_group(img_bgr, source_lang)
        if not groups:
            ok, encoded = cv2.imencode(".jpg", img_bgr, [cv2.IMWRITE_JPEG_QUALITY, 90])
            if not ok:
                raise RuntimeError("Failed to encode image")
            elapsed_ms = int((time.perf_counter() - t0) * 1000)
            _log(f"[无需翻译] 未检测到气泡 ({elapsed_ms / 1000.0:.2f}s)，直接返回原图。")
            return encoded.tobytes(), 0, elapsed_ms, 0

        img_rgb = Image.fromarray(cv2.cvtColor(img_bgr, cv2.COLOR_BGR2RGB))
        active_groups = self.extract_text(img_rgb, groups, source_lang)
        if not active_groups:
            ok, encoded = cv2.imencode(".jpg", img_bgr, [cv2.IMWRITE_JPEG_QUALITY, 90])
            if not ok:
                raise RuntimeError("Failed to encode image")
            elapsed_ms = int((time.perf_counter() - t0) * 1000)
            _log(f"[无需翻译] 未提取到有效对白 ({elapsed_ms / 1000.0:.2f}s)，直接返回原图。")
            return encoded.tobytes(), 0, elapsed_ms, 0

        ocr_sec = time.perf_counter() - t0
        _log(f"[OCR完成] 提取 {len(active_groups)} 个气泡 ({ocr_sec:.2f}s)，正在发送给 Qwen4 翻译...")

        untranslated = self.translate_with_llm(active_groups, source_lang, target_lang)
        done_groups = [g for g in active_groups if not g.untranslated]
        if not done_groups:
            raise PageUntranslatedError(
                f"OCR found {len(active_groups)} bubbles but none could be translated (LLM timeout or kana leak)"
            )
        rendered = self.render_translations(img_bgr, done_groups)

        ok, encoded = cv2.imencode(".jpg", rendered, [cv2.IMWRITE_JPEG_QUALITY, 88])
        if not ok:
            raise RuntimeError("Failed to encode translated JPEG")
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        _log(
            f"[全部完成] 共 {len(active_groups)} 个气泡（译出 {len(done_groups)}，未译 {untranslated}），"
            f"总耗时 {elapsed_ms / 1000.0:.2f}s，已回传手机。"
        )
        return encoded.tobytes(), len(done_groups), elapsed_ms, untranslated
