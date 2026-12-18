# EDA Health Monitor — implementation status

## What this branch contains

- `health_monitor.py`: offline, dependency-free analysis of a normalized JSON snapshot.
- `tests/test_health_monitor.py`: unit tests for missing data, cautious heart-rate alerts, low SpO2, and wellness notes.
- Spoken alerts are optional and use `termux-tts-speak`; no cloud AI is required.

**Important status:** this is the analysis layer, not a complete Health Connect integration. The repository's current architecture is Python + Termux and does not contain an Android Gradle application or a native Health Connect client. A Termux Python process cannot directly bypass Health Connect's Android permission system. Therefore this branch does not yet read live Mi Band/Zepp Life measurements, run a background Android monitor, or guarantee timely alerts.

## Data path required to finish device integration

1. Mi Band syncs to Zepp Life.
2. Zepp Life must actually write the supported data types to Health Connect. Verify the source and latest timestamp in Health Connect; installation alone is not proof of sync.
3. A native Android companion module must declare and request only the required Health Connect read permissions, then query records and write a normalized snapshot to the app-private bridge location.
4. The Python analyzer can read that snapshot and EDA can speak alerts locally using Termux:API.

Health Connect permissions are user-granted and revocable. Likely read scopes for this feature are heart rate, steps, sleep, and oxygen saturation; request resting heart rate / HRV only if supported by the selected SDK version and available from the source. Never request write permissions for a read-only monitor. Stress score is vendor-specific and may not be exposed through Health Connect; show it only if a real, timestamped source provides it.

## Snapshot format

The native bridge should atomically write UTF-8 JSON with a structure like:

```json
{
  "source": "Health Connect",
  "sample_time": "2026-12-19T00:30:00+03:30",
  "metrics": {
    "heart_rate_bpm": 78,
    "heart_rate_context": "rest",
    "resting_hr_bpm": 62,
    "spo2_percent": 97,
    "sleep_hours_last_night": 7.2,
    "steps_today": 4380,
    "hrv_ms": 42,
    "stress_score": null
  }
}
```

All fields are optional. Missing data must remain missing, never be converted to zero. The bridge should include timestamps and source metadata and avoid duplicate counting across sources.

## Run the analysis layer manually

In Termux, from the repository directory:

```sh
python health_monitor.py --data ~/.eda/health_snapshot.json
python health_monitor.py --data ~/.eda/health_snapshot.json --speak
python -m unittest discover -s tests -v
```

The `--speak` option speaks the first alert only, if an alert exists. It requires Termux:API and `termux-tts-speak`. This is not a continuous background service.

## Safety and alert design

- This feature is a wellness trend screener, not a diagnosis or emergency monitor.
- Heart-rate interpretation requires context: resting readings are treated differently from exercise readings.
- A single wearable reading can be inaccurate; recheck it and consider symptoms.
- Do not infer mental illness from a vendor stress score or disease from steps/sleep alone.
- Missing, delayed, or stale data must be surfaced as unavailable.
- The analyzer intentionally does not alert merely because exercise heart rate is high.
- Emergency symptoms such as chest pain, severe shortness of breath, fainting, or new neurological symptoms require urgent local medical help regardless of wearable readings.

## Native Android work still required

The next implementation step is a minimal Android companion module with:
- Health Connect SDK dependency and manifest declarations for read-only permissions;
- user-facing permission rationale and a privacy policy;
- a permission screen and explicit data-source freshness status;
- WorkManager for periodic, battery-aware refresh (not continuous sensor polling);
- Android audio / TTS playback for alerts and de-duplication / cooldown state;
- tests on the target Android version with actual Zepp Life records.

Do not describe the feature as live or clinically validated until that bridge and on-device tests are completed.


## Native companion status

The new Android Studio project is in `android-health-bridge/`. It requests explicit read permissions for heart rate, resting heart rate, oxygen saturation, sleep sessions, and steps, then writes `Download/EDA/health_snapshot.json`. The user must manually refresh it and run `bash eda-health.sh` in Termux. Background monitoring and automatic handoff into EDA's main voice loop are not implemented yet. The companion APK has not been built or tested on a physical phone in this change, so do not treat it as verified.
