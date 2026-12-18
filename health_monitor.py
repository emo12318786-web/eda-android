#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Offline EDA health-data analyzer.

This module analyzes a normalized JSON snapshot. It deliberately does not pretend
that a Termux/Python process can read Health Connect directly: a native Android
Health Connect bridge must obtain permissions and produce the snapshot first.
No diagnosis is made; alerts are prompts to recheck a measurement and seek care
when symptoms or persistently concerning readings warrant it.
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

DEFAULT_DATA = Path.home() / ".eda" / "health_snapshot.json"
DEFAULT_STATE = Path.home() / ".eda" / "health_alert_state.json"


def load_json(path: Path) -> dict[str, Any]:
    try:
        with path.open("r", encoding="utf-8") as handle:
            value = json.load(handle)
        return value if isinstance(value, dict) else {}
    except (OSError, json.JSONDecodeError):
        return {}


def number(value: Any) -> float | None:
    if isinstance(value, bool):
        return None
    try:
        result = float(value)
        return result if result == result and abs(result) != float("inf") else None
    except (TypeError, ValueError):
        return None


def analyze(snapshot: dict[str, Any]) -> dict[str, Any]:
    """Return a summary and conservative, non-diagnostic alerts.

    Expected keys: generated_at, steps_today, sleep_hours_last_night,
    heart_rate_bpm, heart_rate_context ('rest' or 'activity'), resting_hr_bpm,
    hrv_ms, spo2_percent, stress_score, source, sample_time.
    Missing values are reported as unavailable, never treated as zero.
    """
    metrics = snapshot.get("metrics", snapshot)
    if not isinstance(metrics, dict):
        metrics = {}
    alerts: list[dict[str, str]] = []
    notes: list[str] = []

    hr = number(metrics.get("heart_rate_bpm"))
    context = str(metrics.get("heart_rate_context", "unknown")).lower()
    resting_hr = number(metrics.get("resting_hr_bpm"))
    spo2 = number(metrics.get("spo2_percent"))
    sleep = number(metrics.get("sleep_hours_last_night"))
    steps = number(metrics.get("steps_today"))
    hrv = number(metrics.get("hrv_ms"))
    stress = number(metrics.get("stress_score"))

    # Prefer an explicitly recorded resting-heart-rate value when the latest
    # sample has unknown context; do not misclassify activity heart rate as rest.
    alert_hr = hr if context == "rest" else resting_hr
    if alert_hr is not None:
        if alert_hr >= 150:
            alerts.append({"level": "high", "code": "very_high_hr_at_rest",
                           "message": "ضربان قلب ثبت‌شده در حالت استراحت بسیار بالاست. بنشین، اندازه‌گیری را دوباره بررسی کن؛ اگر ادامه دارد یا علائم داری، فوراً کمک پزشکی بگیر."})
        elif alert_hr >= 120:
            alerts.append({"level": "caution", "code": "high_hr_at_rest",
                           "message": "ضربان قلب در حالت استراحت بالاتر از حد معمول است. چند دقیقه آرام بنشین و دوباره اندازه بگیر؛ اگر ادامه دارد یا حالت بد است، کمک پزشکی بگیر."})
        elif alert_hr <= 40:
            alerts.append({"level": "caution", "code": "low_hr_at_rest",
                           "message": "ضربان قلب ثبت‌شده در استراحت پایین است. دقت حسگر را بررسی کن؛ اگر سرگیجه، ضعف، درد قفسه سینه یا تنگی نفس داری، فوراً کمک پزشکی بگیر."})
        elif context not in ("rest", "activity"):
            notes.append("زمینهٔ اندازه‌گیری ضربان قلب مشخص نیست؛ برای تفسیر بهتر، حالت استراحت یا فعالیت باید ثبت شود.")

    if spo2 is not None and 0 < spo2 <= 90:
        alerts.append({"level": "high", "code": "low_spo2",
                       "message": "اکسیژن خون ثبت‌شده پایین است. حسگر را درست روی پوست قرار بده و دوباره اندازه بگیر؛ اگر مقدار تکرار شد یا تنگی نفس/درد قفسه سینه داری، فوراً کمک پزشکی بگیر."})

    if sleep is not None and sleep < 5:
        notes.append("خواب ثبت‌شده کمتر از ۵ ساعت است؛ اگر این وضعیت تکرار می‌شود، زمان خواب و استراحت را تنظیم کن.")
    if steps is not None and steps < 1000:
        notes.append("تعداد قدم‌ها تا این لحظه کم است؛ اگر امروز هنوز فعال نبوده‌ای و شرایطت اجازه می‌دهد، کمی حرکت سبک داشته باش.")
    if resting_hr is not None and hrv is not None:
        notes.append("ضربان استراحت و HRV را فقط در مقایسه با خط پایهٔ شخصی و روند چندروزه تفسیر کن؛ یک اندازه‌گیری به‌تنهایی تشخیص پزشکی نیست.")
    if stress is not None:
        notes.append("امتیاز استرس وابسته به سازندهٔ مچ‌بند است و معیار تشخیص بیماری یا وضعیت روانی نیست.")

    return {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "source": snapshot.get("source", "unknown"),
        "sample_time": snapshot.get("sample_time"),
        "metrics": {
            "heart_rate_bpm": hr, "heart_rate_context": context,
            "resting_hr_bpm": resting_hr, "spo2_percent": spo2,
            "sleep_hours_last_night": sleep, "steps_today": steps,
            "hrv_ms": hrv, "stress_score": stress,
        },
        "alerts": alerts,
        "notes": notes,
        "status": "alerts" if alerts else ("observations" if notes else "no_data"),
        "limitations": "Wellness trend screening only; not a diagnosis or emergency monitor. Missing or delayed samples are not proof of normal health.",
    }


def speak_alerts(report: dict[str, Any]) -> bool:
    """Speak alerts using Termux:API, without cloud services."""
    alerts = report.get("alerts") or []
    if not alerts:
        return False
    command = ["termux-tts-speak", "-l", "fa-IR", "-r", "1.0", alerts[0]["message"]]
    try:
        completed = subprocess.run(command, check=False, timeout=20,
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        return completed.returncode == 0
    except (OSError, subprocess.TimeoutExpired):
        return False


def main() -> int:
    parser = argparse.ArgumentParser(description="EDA offline health snapshot analyzer")
    parser.add_argument("--data", type=Path, default=DEFAULT_DATA,
                        help="normalized JSON snapshot written by the Android bridge")
    parser.add_argument("--speak", action="store_true",
                        help="speak the first alert with Termux:API (no sound if none)")
    parser.add_argument("--output", type=Path, help="optional report JSON output path")
    args = parser.parse_args()

    snapshot = load_json(args.data)
    if not snapshot:
        print(json.dumps({
            "status": "no_data",
            "message": "دادهٔ سلامت EDA موجود نیست. اتصال بومی Health Connect هنوز باید نصب، مجوزدهی و آزمایش شود.",
            "expected_file": str(args.data),
        }, ensure_ascii=False, indent=2))
        return 2

    report = analyze(snapshot)
    rendered = json.dumps(report, ensure_ascii=False, indent=2)
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(rendered + "\n", encoding="utf-8")
    print(rendered)
    if args.speak:
        if not speak_alerts(report) and report.get("alerts"):
            print("Audio alert failed: verify Termux:API and termux-tts-speak.", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
