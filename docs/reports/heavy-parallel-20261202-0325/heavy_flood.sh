#!/bin/bash
# Heavy text flood to drive VT parse + render: ANSI colored lines at full speed.
DURATION="${1:-100}"
end=$(( $(date +%s) + DURATION ))
i=0
while [ "$(date +%s)" -lt "$end" ]; do
  seq 1 500 | awk -v base="$i" '{
    c = ($1 % 6) + 31
    printf "\033[%dmFLOOD base=%05d line=%05d %s\033[0m\n", c, base, $1, ($1%2==0?"ALPHA":"beta")
  }'
  i=$((i+500))
done
echo "HEAVY_FLOOD_DONE lines=$i"
