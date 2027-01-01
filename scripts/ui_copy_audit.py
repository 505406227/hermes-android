#!/usr/bin/env python3
"""Full-app UI copy scanner and declutter gate for Hermes Android.

Scans:
1. app/src/main/res/values{,-b+zh+Hans,-en,-ar,-ja,-ko,-de,-fr,-es,-pt-rBR}/*.xml (<string> and <plurals> <item> resources)
2. app/src/main/java/app/hermes/android/**/*.kt (Han text inventory and flagged Chinese, English and Arabic literals)
3. Verifies retired meta-info XML keys stay unreferenced in app/src/main Kotlin code.

Modes:
  --dump <path>  Write a Markdown inventory grouped by file (flagged entries first).
  --check        Exit 0 only when zero unallowlisted UI strings violate declutter rules.
"""

from __future__ import annotations

import argparse
import pathlib
import re
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict

ROOT = pathlib.Path(__file__).resolve().parent.parent
RES_DIR = ROOT / "app/src/main/res"
XML_DIRS = [
    RES_DIR / "values",
    RES_DIR / "values-b+zh+Hans",
    RES_DIR / "values-en",
    RES_DIR / "values-ar",
    RES_DIR / "values-ja",
    RES_DIR / "values-ko",
    RES_DIR / "values-de",
    RES_DIR / "values-fr",
    RES_DIR / "values-es",
    RES_DIR / "values-pt-rBR",
]
KT_DIR = ROOT / "app/src/main/java/app/hermes/android"

# Files intentionally excluded from literal scans:
# - PhoneContextPrompt.kt / MobileReadingPreset.kt are objective prompt/model templates
# - AboutHermes.kt carries mandatory attribution, origin story, and upstream licenses
SKIP_KT_FILES = {
    "PhoneContextPrompt.kt",
    "MobileReadingPreset.kt",
    "AboutHermes.kt",
}

CJK_RE = re.compile(r"[\u4e00-\u9fff]")
REGEX_PREFIX = re.compile(r"\bRegex\(\s*$")


def _scan_kotlin(body: str) -> tuple[str, list[tuple[int, int, str]]]:
    """Single-pass linear Kotlin lexer tracking nested comments, quotes, and ${...} interpolations.

    Returns:
      - code_only: same length as body with comments, char literals, and string prose replaced by spaces
      - literals: list of (open_offset, start_line, prose_text) for every string literal (including nested)
    """
    n = len(body)
    code_chars = list(body)
    literals: list[tuple[int, int, str]] = []
    # Stack frames:
    #   ("str", open_offset, start_line, is_raw, parts_list)
    #   ("interp", brace_depth)
    stack: list[list] = []
    i = 0
    line = 1

    def mask(start: int, end: int) -> None:
        for k in range(start, end):
            if code_chars[k] != "\n":
                code_chars[k] = " "

    def emit_str(frame: list) -> None:
        literals.append((frame[1], frame[2], "".join(frame[4])))

    while i < n:
        top = stack[-1] if stack else None
        if top is not None and top[0] == "str":
            is_raw = top[3]
            ch = body[i]
            if is_raw:
                if body.startswith('"""', i):
                    q_end = i
                    while q_end < n and body[q_end] == '"':
                        q_end += 1
                    extra = q_end - i - 3
                    if extra > 0:
                        top[4].append('"' * extra)
                    mask(i, q_end)
                    emit_str(stack.pop())
                    i = q_end
                    continue
                if body.startswith("${", i):
                    stack.append(["interp", 1])
                    i += 2
                    continue
                top[4].append(ch)
                if ch == "\n":
                    line += 1
                else:
                    code_chars[i] = " "
                i += 1
                continue
            # Regular double-quoted string
            if ch == "\\":
                end = min(n, i + 2)
                if i + 1 < n and body[i + 1] == "\n":
                    top[4].append("\\")
                    code_chars[i] = " "
                    i += 1
                    continue
                top[4].append(body[i:end])
                mask(i, end)
                i = end
                continue
            if ch == '"':
                code_chars[i] = " "
                emit_str(stack.pop())
                i += 1
                continue
            if ch == "\n":
                emit_str(stack.pop())
                line += 1
                i += 1
                continue
            if body.startswith("${", i):
                stack.append(["interp", 1])
                i += 2
                continue
            top[4].append(ch)
            code_chars[i] = " "
            i += 1
            continue

        # Code mode (top-level or inside ${...})
        ch = body[i]
        if ch == "\n":
            line += 1
            i += 1
            continue
        if body.startswith("//", i):
            j = body.find("\n", i)
            end = n if j == -1 else j
            mask(i, end)
            i = end
            continue
        if body.startswith("/*", i):
            depth = 1
            j = i + 2
            while j < n and depth > 0:
                if body.startswith("/*", j):
                    depth += 1
                    j += 2
                elif body.startswith("*/", j):
                    depth -= 1
                    j += 2
                else:
                    if body[j] == "\n":
                        line += 1
                    j += 1
            mask(i, j)
            i = j
            continue
        if ch == "'":
            j = i + 1
            while j < n:
                if body[j] == "\\":
                    j = min(n, j + 2)
                    continue
                if body[j] == "'":
                    j += 1
                    break
                if body[j] == "\n":
                    break
                j += 1
            mask(i, j)
            i = j
            continue
        if body.startswith('"""', i):
            mask(i, i + 3)
            stack.append(["str", i, line, True, []])
            i += 3
            continue
        if ch == '"':
            code_chars[i] = " "
            stack.append(["str", i, line, False, []])
            i += 1
            continue
        if top is not None and top[0] == "interp":
            if ch == "{":
                top[1] += 1
            elif ch == "}":
                top[1] -= 1
                if top[1] == 0:
                    stack.pop()
        i += 1

    while stack:
        frame = stack.pop()
        if frame[0] == "str":
            emit_str(frame)
    return "".join(code_chars), literals

# Phrases that indicate meta-info disclaimers, lecturing, or tech-spec bragging.
# Note: mandatory safety/privacy reminders (e.g. "请勿输入敏感信息", "正文与文件名保持原样")
# are intentionally NOT flagged here.
ZH_DECLUTTER_RE = re.compile(
    r"即时生效|无需重启|点选立即生效|适用于本机所有账号|不会修改授权|"
    r"取消后会保留|返回仍保留|勾选后会包含整条|"
    r"支持 Android \d+\+ 原生|无需手动向 BotFather|首次发送时验证对话权限|"
    r"与 Android 系统应用语言保持一致|聊天和草稿不变|"
    r"不会补传旧记录|移除后可点击「撤销」恢复|"
    r"你的字号、字体、动效与壁纸偏好会保留|点击开始后，可直接在本机打开"
)
EN_AR_DECLUTTER_RE = re.compile(
    r"Permissions, models and notifications stay the same|"
    r"native per-app language|"
    r"Canceling keeps your setup and chats|"
    r"Going back keeps your setup and chats|"
    r"Chat access is verified on first send|"
    r"Follows Android system language|"
    r"لن تتغير الأذونات أو النماذج أو الإشعارات|"
    r"الإلغاء يحتفظ بالإعداد والمحادثات|"
    r"العودة تحتفظ بالإعداد والمحادثات|"
    r"يتبع لغة نظام Android",
    re.IGNORECASE,
)

# XML keys retained in strings_parity.xml purely for catalog/resource parity.
# --check enforces that NONE of these R.string.* names are referenced in app/src/main.
RETIRED_XML_NAMES = {
    "parity_preset_scope",
    "parity_language_native_note",
    "parity_share_complete",
    "parity_start_replay",
    "parity_start_local_help",
    "parity_start_server_help",
}

# XML keys permitted to remain detailed (mandatory confirmations, disclosures, and on-demand Usage Guide).
ALLOW_XML_NAMES = {
    "parity_start_remove_impact",
    "parity_menu_delete_impact",
    "parity_control_scope",
    "parity_start_unofficial",
    "parity_start_unofficial_short",
    "parity_share_check_private",
    "parity_start_connect_hint",
    "parity_start_chat_hint",
    "parity_start_phone_hint",
    "parity_start_first_hint",
    "parity_start_direct_hint",
    "parity_start_read_hint",
    "parity_start_activity_hint",
    "parity_start_activity_rtl",
    "parity_start_review_hint",
    "parity_start_approval_hint",
    "parity_start_queue_hint",
    "parity_start_group_hint",
    "parity_start_commands_hint",
    "parity_start_look_hint",
}
ALLOW_XML_PREFIXES = (
    "about_origin_",
    "about_license_",
    "about_story_",
    "third_party_notice_",
)

# Explicit Kotlin allowlist: (filename, exact_max_len, required_substring)
ALLOW_KT_ENTRIES = (
    ("CrossDeviceInputHistory.kt", 60, "明文写入此 Bot 的 .hermes_history"),
    ("CrossDeviceInputHistory.kt", 48, "不会删除 Hermes 上的记录"),
    ("DataAndStorage.kt", 40, "不含登录信息、聊天记录、权限"),
    ("SystemDiagnosticsScreen.kt", 110, "自动删除期限"),
    ("SessionBatchReviewSheet.kt", 110, "将删除"),
    ("ScheduledTaskViews.kt", 100, "永久恢复"),
    ("PhonePermissions.kt", 90, "Hermes-original-"),
    ("PhonePermissions.kt", 90, "Hermes-${review.key}.tmp"),
)


def is_allowed_xml(
    name: str,
    kind: str = "string",
) -> bool:
    if name in ALLOW_XML_NAMES:
        return True
    if kind == "string" and name in RETIRED_XML_NAMES:
        return True
    return name.startswith(ALLOW_XML_PREFIXES)


def is_allowed_kt(filename: str, text: str) -> bool:
    return any(f == filename and len(text) <= max_len and sub in text for f, max_len, sub in ALLOW_KT_ENTRIES)


def check_retired_keys_unused() -> list[dict]:
    hits = []
    needles = [
        (
            xml_name,
            re.compile(rf"\bR\s*\.\s*string\s*\.\s*{re.escape(xml_name)}\b"),
        )
        for xml_name in sorted(RETIRED_XML_NAMES)
    ]

    for path in sorted(KT_DIR.rglob("*.kt")):
        raw = path.read_text(encoding="utf-8")
        if not any(xml_name in raw for xml_name, _ in needles):
            continue
        body, _ = _scan_kotlin(raw)
        for xml_name, pattern in needles:
            for match in pattern.finditer(body):
                idx = 1 + body.count("\n", 0, match.start())
                reference = " ".join(match[0].split())
                hits.append(
                    {
                        "source": path.relative_to(KT_DIR).as_posix(),
                        "loc": f"L{idx}",
                        "text": f"Retired key {xml_name} is referenced again: {reference}",
                        "length": len(reference),
                        "flagged": True,
                        "long": False,
                    }
                )
    return hits


def collect_xml_entries() -> list[dict]:
    entries = []
    for xml_dir in XML_DIRS:
        if not xml_dir.is_dir():
            continue
        is_zh = xml_dir.name == "values-b+zh+Hans"
        pattern = ZH_DECLUTTER_RE if is_zh else EN_AR_DECLUTTER_RE
        for path in sorted(xml_dir.glob("*.xml")):
            root = ET.parse(path).getroot()
            for elem in root.findall("string"):
                name = elem.attrib.get("name", "")
                text = "".join(elem.itertext()).strip()
                if not text:
                    continue
                flagged = bool(pattern.search(text)) and not is_allowed_xml(name, kind="string")
                entries.append(
                    {
                        "source": f"res/{xml_dir.name}/{path.name}",
                        "loc": name,
                        "text": text,
                        "length": len(text),
                        "flagged": flagged,
                        "long": is_zh and len(text) >= 24,
                    }
                )
            for elem in root.findall("plurals"):
                name = elem.attrib.get("name", "")
                for item in elem.findall("item"):
                    quantity = item.attrib.get("quantity", "")
                    text = "".join(item.itertext()).strip()
                    if not text:
                        continue
                    flagged = bool(pattern.search(text)) and not is_allowed_xml(name, kind="plurals")
                    entries.append(
                        {
                            "source": f"res/{xml_dir.name}/{path.name}",
                            "loc": f"{name}[{quantity}]",
                            "text": text,
                            "length": len(text),
                            "flagged": flagged,
                            "long": is_zh and len(text) >= 24,
                        }
                    )
    return entries


def collect_kt_entries() -> list[dict]:
    entries = []
    for path in sorted(KT_DIR.rglob("*.kt")):
        if path.name in SKIP_KT_FILES:
            continue
        rel = path.relative_to(KT_DIR).as_posix()
        body = path.read_text(encoding="utf-8")
        _, literals = _scan_kotlin(body)
        for start, line, text in literals:
            if len(text) < 4 or "(?i)" in text or REGEX_PREFIX.search(body, max(0, start - 64), start):
                continue
            cjk = bool(CJK_RE.search(text))
            match = (cjk and ZH_DECLUTTER_RE.search(text)) or EN_AR_DECLUTTER_RE.search(text)
            flagged = bool(match) and not is_allowed_kt(path.name, text)
            if flagged or (cjk and len(text) >= 18):
                entries.append(
                    {
                        "source": rel,
                        "loc": f"L{line}",
                        "text": text,
                        "length": len(text),
                        "flagged": flagged,
                        "long": cjk and len(text) >= 28,
                    }
                )
    return entries


def write_dump(entries: list[dict], out_path: pathlib.Path) -> None:
    flagged = [e for e in entries if e["flagged"]]
    long_items = [e for e in entries if not e["flagged"] and e["long"]]
    grouped: dict[str, list[dict]] = defaultdict(list)
    for e in entries:
        if e["flagged"] or e["long"]:
            grouped[e["source"]].append(e)

    lines = [
        "# Hermes Android UI 文案全量巡检清单",
        "",
        f"- 扫描总条目（9 语 XML 字符串与复数条目 + Kotlin 中含汉字且 ≥18 字的字符串或三语命中项 + 已退役键复查）：`{len(entries)}`",
        f"- **拦截项（命中废话/免责声明/技术炫耀或已退役键复活）**：`{len(flagged)}`",
        f"- 较长提示项（仅供人工抽查，非阻断）：`{len(long_items)}`",
        "",
    ]
    if flagged:
        lines.append("## 拦截项（需清理或明确豁免理由）")
        lines.append("")
        for e in flagged:
            lines.append(f"- `{e['source']}:{e['loc']}` ({e['length']}字): {e['text']}")
        lines.append("")

    lines.append("## 按文件分组（含较长文案）")
    lines.append("")
    for src in sorted(grouped):
        lines.append(f"### {src} ({len(grouped[src])})")
        lines.append("")
        for e in sorted(grouped[src], key=lambda item: (-int(item["flagged"]), -item["length"])):
            tag = "**[拦截]** " if e["flagged"] else ""
            lines.append(f"- {tag}`{e['loc']}` ({e['length']}): {e['text']}")
        lines.append("")

    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text("\n".join(lines), encoding="utf-8")


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    parser = argparse.ArgumentParser(description="Audit Hermes Android UI copy for meta-info bloat.")
    parser.add_argument("--check", action="store_true", help="Exit non-zero if any unallowlisted declutter violation exists.")
    parser.add_argument("--dump", type=pathlib.Path, help="Write grouped Markdown copy inventory to this path.")
    args = parser.parse_args()

    entries = collect_xml_entries() + collect_kt_entries() + check_retired_keys_unused()
    if args.dump:
        write_dump(entries, args.dump)
        print(f"UI_COPY_DUMP_WRITTEN={args.dump} TOTAL={len(entries)}")

    flagged = [e for e in entries if e["flagged"]]
    print(f"UI_COPY_AUDIT_TOTAL={len(entries)} FLAGGED={len(flagged)}")
    for e in flagged:
        print(f"  FLAGGED {e['source']}:{e['loc']} ({e['length']}): {e['text']}")

    if args.check and flagged:
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
