#!/usr/bin/env bash
# Renders the 3D picture in small pieces on disk. Safe to stop and run again: finished pieces are kept.
ad=$(cd "$(dirname "$0")" && pwd); cd "${BLOODSHOT:-$ad/../../bloodshot}" || exit 1; d=$PWD/.deps; o=$ad/out/seg; mkdir -p "$o"
export LD_LIBRARY_PATH=$d/ff/lib:$d/wgpu/lib:$d/root/usr/lib PATH=$d/bin:$d/ff/bin:$PATH WGPU_HOME=$d/wgpu
for i in $(seq 0 41); do a=$((i * 42)); f=$o/$(printf %02d "$i").mp4; [ -s "$f" ] && continue
  BLOODSHOT_SPP=8 ./target/hands_off --set "assets=$ad/assets" --size 1280x720 --scale 1 --fps 60 --no-verify --no-audio --crf 6 --from "f$a" --to "f$((a + 42))" -o "$o/tmp.mp4" > "$o/log" 2>&1 && sync "$o/tmp.mp4" && mv "$o/tmp.mp4" "$f" || { echo "piece $i failed"; exit 1; }
done; echo done
