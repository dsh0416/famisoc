#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../../../.."
board=fpga/boards/alinx-ax4010
mkdir -p build/ax4010
# Nominal NTSC, a faster producer, and a slower producer exercise both frame
# dropping and frame repetition without relying on equal clock frequencies.
for period in 23280 22000 24000; do
  model="build/ax4010/sim-$period"
  verilator --binary --timing --assert --top-module video_tb -j 4 \
    -GCORE_HALF_PS="$period" --Mdir "$model" \
    "$board/tests/video_tb.sv" "$board/ax4010_video.sv" \
    "$board/ax4010_sdram.sv" "$board/ax4010_palette.sv" \
    > "build/ax4010/sim-$period-build.log" 2>&1
  "$model/Vvideo_tb" | tee "build/ax4010/sim-$period.log"
done
