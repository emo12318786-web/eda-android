# EDA Health Connect Bridge (experimental)

This is a separate native Android companion app for the Termux-based EDA project. It reads only these Health Connect record types after explicit permission grants: heart rate, resting heart rate, oxygen saturation, sleep sessions, and steps. It writes a normalized JSON snapshot to `Download/EDA/health_snapshot.json`.

## Important limitations
- This is a companion app, not yet embedded in the existing Termux/Python EDA launcher.
- User must open the companion app and tap **خواندن داده و ذخیره برای EDA** to refresh the snapshot. No background polling is implemented.
- Heart-rate samples are marked `unknown` context because Health Connect does not reliably label a sample as resting vs activity. The Python analyzer therefore must not treat it as a resting measurement.
- Data freshness and Zepp Life sync must be checked in the source apps. Health Connect being installed does not guarantee Mi Band data is present.
- The EDA Python analyzer currently expects `~/.eda/health_snapshot.json`. Copy the exported file from Android shared storage into that path in Termux, for example after `termux-setup-storage`:
  `mkdir -p ~/.eda && cp ~/storage/shared/Download/EDA/health_snapshot.json ~/.eda/health_snapshot.json`
- No medical diagnosis; this is wellness trend screening, not an emergency monitor.

## Build
Open this directory in Android Studio or run `gradle :app:assembleDebug` with Android SDK installed.
