#!/bin/bash
# Heavy IO churn: write/read/gzip/tar large files repeatedly.
DURATION="${1:-100}"
D=/sdcard/heavy-io
mkdir -p "$D"
end=$(( $(date +%s) + DURATION ))
i=0
while [ "$(date +%s)" -lt "$end" ]; do
  f="$D/blob_$((i % 6)).bin"
  dd if=/dev/urandom of="$f" bs=1M count=64 2>/dev/null
  gzip -c "$f" > "$f.gz" 2>/dev/null
  cat "$f.gz" > /dev/null 2>&1
  tar czf "$D/arch_$((i % 3)).tar.gz" "$f" 2>/dev/null
  i=$((i+1))
done
echo "HEAVY_IO_DONE rounds=$i"
