`timescale 1ns/1ps

module timing_tb;
  reg clock = 0;
  reg reset = 1;
  wire cpuEnable, ppuEnable, apuEnable;
  integer cpuTicks = 0;
  integer ppuTicks = 0;

  FamiSoC dut (
    .clock(clock), .reset(reset),
    .io_cpuEnable(cpuEnable), .io_ppuEnable(ppuEnable),
    .io_apuEnable(apuEnable)
  );

  always #5 clock = ~clock;

  task check_reset;
    begin
      reset = 1;
      repeat (2) begin
        @(posedge clock);
        #1;
        if ({cpuEnable, ppuEnable, apuEnable} !== 3'b000)
          $fatal(1, "Enables must be low during reset");
      end
      @(negedge clock);
      reset = 0;
    end
  endtask

  task check_cycles(input integer count);
    integer cycle;
    begin
      for (cycle = 1; cycle <= count; cycle = cycle + 1) begin
        // Observe the enable sampled by downstream registers on this edge.
        @(posedge clock);
        if (cpuEnable !== (cycle % 12 == 0))
          $fatal(1, "CPU enable mismatch at master cycle %0d", cycle);
        if (ppuEnable !== (cycle % 4 == 0))
          $fatal(1, "PPU enable mismatch at master cycle %0d", cycle);
        if (apuEnable !== cpuEnable)
          $fatal(1, "APU must observe every CPU cycle");
        if (cpuEnable) cpuTicks = cpuTicks + 1;
        if (ppuEnable) ppuTicks = ppuTicks + 1;
        @(negedge clock);
      end
    end
  endtask

  initial begin
    check_reset();
    check_cycles(1200);
    if (cpuTicks != 100 || ppuTicks != 300)
      $fatal(1, "Unexpected clock ratio");
    // Reset away from the divider boundary and verify phase recovery.
    check_cycles(5);
    check_reset();
    check_cycles(120);
    $display("PASS: NTSC enables, 3:1 PPU/CPU ratio, reset and phase recovery");
    $finish;
  end

  initial begin
    #20000;
    $fatal(1, "Simulation timed out");
  end
endmodule
