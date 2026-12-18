#!/data/data/com.termux/files/usr/bin/bash
# Refresh the shared-storage snapshot from the native companion app, then run EDA's offline analyzer.
set -euo pipefail
SHARED="$HOME/storage/shared/Download/EDA/health_snapshot.json"
DEST="$HOME/.eda/health_snapshot.json"
HERE="$(cd "$(dirname "$0")" && pwd)"
if [[ ! -r "$SHARED" ]]; then
  echo "دادهٔ سلامت پیدا نشد: $SHARED"
  echo "ابتدا برنامه EDA Health Bridge را باز کن و «خواندن داده و ذخیره برای EDA» را بزن."
  echo "در Termux نیز یک‌بار termux-setup-storage را اجرا و مجوز فایل را تأیید کن."
  exit 2
fi
mkdir -p "$HOME/.eda"
cp "$SHARED" "$DEST"
python "$HERE/health_monitor.py" --data "$DEST" --speak
