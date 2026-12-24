"""Launcher texts in Vietnamese, English and Spanish.

The source code holds the Vietnamese text. assets/languages/launcher.json, shared with the Android launcher,
maps it to [English, Spanish]. {} marks the values. A text without a translation stays Vietnamese.
"""

import ctypes
import json
import os
import re
import sys

LANGUAGES = {"vi": "Tiếng Việt", "en": "English", "es": "Español"}
_COLUMNS = {"en": 0, "es": 1}
_language = "vi"


def _load():
    for base in (getattr(sys, "_MEIPASS", ""), os.path.dirname(os.path.abspath(__file__))):
        path = os.path.join(base, "assets", "languages", "launcher.json")
        if base and os.path.isfile(path):
            with open(path, encoding="utf-8") as file:
                return json.load(file)
    return {}


_texts = _load()


def system_language():
    """Vietnamese or Spanish when Windows is shown in that language, else English."""
    try:
        primary = ctypes.windll.kernel32.GetUserDefaultUILanguage() & 0x3FF
    except (AttributeError, OSError):
        return "en"
    return {0x2A: "vi", 0x0A: "es"}.get(primary, "en")


def set_language(choice):
    """Use the saved choice; any other value follows the system."""
    global _language
    _language = choice if choice in LANGUAGES else system_language()


def current_language():
    return _language


def tr(text, *values):
    if _language in _COLUMNS and text in _texts:
        text = _texts[text][_COLUMNS[_language]]
    values = iter(values)
    return re.sub(r"\{\}", lambda match: str(next(values, match[0])), text)


def release_notes(body):
    """The part of the release notes in the current language. Spanish falls back to English."""
    sections = {}
    name = None
    for line in (body or "").splitlines():
        heading = line.strip().removeprefix("### ") if line.startswith("### ") else None
        if heading in LANGUAGES.values():
            name = heading
            sections[name] = []
        elif name:
            sections[name].append(line)
    for language in (_language, "en", "vi"):
        notes = "\n".join(sections.get(LANGUAGES[language], [])).strip()
        if notes:
            return notes
    return ("" if sections else (body or "").strip()) or tr("Cập nhật tính năng và sửa lỗi.")
