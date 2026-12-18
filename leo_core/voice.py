"""Bilingual female voice synthesis (edge-tts Sinhala & English) and speech recognition for LEO."""

from __future__ import annotations

import asyncio
import re
import uuid
from pathlib import Path
from typing import Any

import edge_tts

from .config import AUDIO_CACHE_DIR, LeoConfig

SINHALA_CHAR_RE = re.compile(r"[\u0D80-\u0DFF]")
CODE_BLOCK_RE = re.compile(r"```[\s\S]*?```", re.MULTILINE)
INLINE_CODE_RE = re.compile(r"`([^`]+)`")
MARKDOWN_LINK_RE = re.compile(r"\[([^\]]+)\]\([^)]+\)")


def clean_text_for_speech(text: str) -> str:
    """Strip markdown formatting and code blocks so LEO speaks naturally."""
    cleaned = CODE_BLOCK_RE.sub(" I have prepared the code in the panel. ", text)
    cleaned = MARKDOWN_LINK_RE.sub(r"\1", cleaned)
    cleaned = INLINE_CODE_RE.sub(r"\1", cleaned)
    cleaned = re.sub(r"[*_#>~|]", " ", cleaned)
    cleaned = re.sub(r"\s+", " ", cleaned).strip()
    if len(cleaned) > 750:
        cleaned = cleaned[:740].rsplit(" ", 1)[0] + "."
    return cleaned


def pick_voice_for_text(text: str, cfg: LeoConfig) -> str:
    """Choose Sinhala or English female voice based on text script and user preference."""
    has_sinhala = bool(SINHALA_CHAR_RE.search(text))
    if has_sinhala or cfg.preferred_language == "si":
        return cfg.sinhala_voice or "si-LK-ThiliniNeural"
    return cfg.english_voice or "en-US-AvaMultilingualNeural"


async def synthesize_speech_file(text: str, cfg: LeoConfig) -> Path | None:
    """Synthesize spoken MP3 file using edge-tts and return its path."""
    spoken = clean_text_for_speech(text)
    if not spoken:
        return None
    voice = pick_voice_for_text(spoken, cfg)
    filename = f"leo_{uuid.uuid4().hex[:12]}.mp3"
    out_path = AUDIO_CACHE_DIR / filename

    # Prune old cached audio files (> 30) to keep disk tidy
    try:
        existing = sorted(AUDIO_CACHE_DIR.glob("leo_*.mp3"), key=lambda p: p.stat().st_mtime)
        for old in existing[:-30]:
            old.unlink(missing_ok=True)
    except Exception:
        pass

    try:
        communicate = edge_tts.Communicate(spoken, voice)
        await communicate.save(str(out_path))
        return out_path
    except Exception:
        # Fallback to English female voice if primary fails
        if voice != "en-US-JennyNeural":
            try:
                communicate = edge_tts.Communicate(spoken, "en-US-JennyNeural")
                await communicate.save(str(out_path))
                return out_path
            except Exception:
                return None
        return None


def transcribe_microphone_once(language: str = "si-LK", timeout: float = 5.0, phrase_limit: float = 12.0) -> dict[str, Any]:
    """Capture speech from the Windows microphone and transcribe via SpeechRecognition."""
    import sys

    try:
        import pyaudio  # noqa: F401
    except ImportError:
        try:
            import pyaudiowpatch  # type: ignore[import-not-found]

            sys.modules["pyaudio"] = pyaudiowpatch
        except ImportError:
            pass

    try:
        import speech_recognition as sr
    except ImportError as exc:
        return {"ok": False, "error": f"SpeechRecognition unavailable: {exc}"}

    recognizer = sr.Recognizer()
    recognizer.energy_threshold = 300
    recognizer.dynamic_energy_threshold = True
    recognizer.pause_threshold = 0.8

    try:
        with sr.Microphone() as source:
            recognizer.adjust_for_ambient_noise(source, duration=0.35)
            audio = recognizer.listen(source, timeout=timeout, phrase_time_limit=phrase_limit)
    except sr.WaitTimeoutError:
        return {"ok": False, "timeout": True, "text": ""}
    except Exception as exc:
        return {"ok": False, "error": f"Microphone error: {exc}"}

    # Try primary language first, then English fallback
    langs = [language] if language == "en-US" else [language, "en-US"]
    for lang in langs:
        try:
            text = recognizer.recognize_google(audio, language=lang)
            if text and text.strip():
                return {"ok": True, "text": text.strip(), "language": lang}
        except sr.UnknownValueError:
            continue
        except sr.RequestError as exc:
            return {"ok": False, "error": f"Speech API request failed: {exc}"}
    return {"ok": False, "text": "", "error": "Could not understand audio."}
