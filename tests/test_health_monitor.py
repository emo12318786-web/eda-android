import unittest

from health_monitor import analyze, number


class HealthMonitorTests(unittest.TestCase):
    def test_missing_data_is_not_zero_or_alert(self):
        report = analyze({})
        self.assertEqual(report["status"], "no_data")
        self.assertEqual(report["alerts"], [])
        self.assertIsNone(report["metrics"]["heart_rate_bpm"])

    def test_high_resting_heart_rate_creates_caution(self):
        report = analyze({"metrics": {"heart_rate_bpm": 125, "heart_rate_context": "rest"}})
        self.assertEqual(report["status"], "alerts")
        self.assertEqual(report["alerts"][0]["code"], "high_hr_at_rest")

    def test_activity_heart_rate_does_not_trigger_rest_alert(self):
        report = analyze({"metrics": {"heart_rate_bpm": 165, "heart_rate_context": "activity"}})
        self.assertEqual(report["alerts"], [])

    def test_low_spo2_creates_alert(self):
        report = analyze({"metrics": {"spo2_percent": 89}})
        self.assertEqual(report["alerts"][0]["code"], "low_spo2")

    def test_invalid_and_boolean_numbers_are_ignored(self):
        self.assertIsNone(number("not-a-number"))
        self.assertIsNone(number(True))
        report = analyze({"metrics": {"heart_rate_bpm": "unknown", "steps_today": None}})
        self.assertEqual(report["alerts"], [])
        self.assertIsNone(report["metrics"]["heart_rate_bpm"])

    def test_sleep_and_steps_are_notes_not_diagnoses(self):
        report = analyze({"metrics": {"sleep_hours_last_night": 4.5, "steps_today": 500}})
        self.assertEqual(report["alerts"], [])
        self.assertEqual(len(report["notes"]), 2)


if __name__ == "__main__":
    unittest.main()
