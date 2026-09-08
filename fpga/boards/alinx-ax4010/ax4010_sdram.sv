// H57V2562 / compatible 256-Mbit x16 SDR SDRAM, 50.4 MHz, CAS 3.
// Each transaction transfers 256 sequential words within one 512-word row.
// Closed-page scheduling bounds refresh deferral and read/write turnaround.
module ax4010_sdram #(
  parameter integer POWERUP_CYCLES = 14000
) (
  input wire clock, read_clock, reset,
  input wire request, write_request,
  input wire [16:0] word_address,
  output wire ready,
  input wire [8:0] write_data,
  output wire write_take,
  output wire [8:0] read_data,
  output reg read_valid, done,
  output wire initialized,
  output reg [12:0] sdram_addr,
  output wire [1:0] sdram_ba,
  output wire sdram_cke, sdram_cs_n,
  output reg sdram_ras_n, sdram_cas_n, sdram_we_n,
  output wire [1:0] sdram_dqm,
  inout wire [15:0] sdram_dq
);
  localparam [4:0] POWERUP=0, INIT_PRE=1, INIT_PRE_WAIT=2,
    INIT_REF=3, INIT_REF_WAIT=4, MODE=5, MODE_WAIT=6,
    IDLE=7, ACTIVE=8, ACTIVE_WAIT=9, WRITE_CMD=10, WRITE_DATA=11,
    READ_CMD=12, READ_WAIT=13, READ_DATA=14, STOP=15, STOP_WAIT=16,
    PRECHARGE=17, PRE_WAIT=18, REFRESH=19, REF_WAIT=20;
  reg [4:0] state;
  reg [14:0] powerup_count;
  reg [8:0] refresh_age;
  reg [2:0] wait_count, init_refreshes;
  reg [7:0] beat;
  reg [16:0] address;
  reg writing, init_done;
  // Unconditional input registers can be placed in the I/O cells. The valid
  // strobe qualifies these samples downstream without an input mux/reset path.
  reg [8:0] input_sample;
  // PLL phase +3 ns compensates the forwarded clock/pad flight time. The
  // following clock edge consumes the sample; both clocks remain STA-related.
  always @(posedge read_clock) input_sample <= sdram_dq[8:0];
  assign read_data = input_sample;
  reg [8:0] output_sample;
  always @(posedge clock) output_sample <= write_data;
  wire refresh_due = refresh_age >= 9'd90;
  assign initialized = init_done;
  assign ready = state == IDLE && !refresh_due && !reset;
  // Fetch one cycle ahead of the write command so the output data path also
  // ends in I/O registers rather than the FIFO RAM's address-to-data path.
  assign write_take = !reset && ((state == ACTIVE_WAIT && wait_count == 0 && writing) ||
      state == WRITE_CMD || (state == WRITE_DATA && beat != 255));
  wire write_drive = !reset && (state == WRITE_CMD || state == WRITE_DATA);
  assign sdram_dq = write_drive ? {7'b0,output_sample} : 16'bz;
  assign sdram_ba = 2'b00;
  assign sdram_cke = !reset;
  assign sdram_cs_n = reset;
  // FPGA reset does not reset the SDRAM. Mask a write burst that could have
  // been interrupted until initialization has precharged/reconfigured it.
  assign sdram_dqm = reset || !init_done ? 2'b11 : 2'b00;

  always @* begin
    {sdram_ras_n,sdram_cas_n,sdram_we_n} = 3'b111;
    sdram_addr = 13'b0;
    case (state)
      INIT_PRE, PRECHARGE: begin
        {sdram_ras_n,sdram_cas_n,sdram_we_n} = 3'b010;
        sdram_addr[10] = 1'b1;
      end
      INIT_REF, REFRESH: {sdram_ras_n,sdram_cas_n,sdram_we_n} = 3'b001;
      MODE: begin
        {sdram_ras_n,sdram_cas_n,sdram_we_n} = 3'b000;
        sdram_addr = 13'h037; // sequential full-page burst, CAS 3, burst writes
      end
      ACTIVE: begin
        {sdram_ras_n,sdram_cas_n,sdram_we_n} = 3'b011;
        sdram_addr = {5'b0,address[16:9]};
      end
      READ_CMD, WRITE_CMD: begin
        {sdram_ras_n,sdram_cas_n,sdram_we_n} = {2'b10,!writing};
        sdram_addr = {4'b0,address[8:0]}; // no auto-precharge
      end
      STOP: {sdram_ras_n,sdram_cas_n,sdram_we_n} = 3'b110;
      default: begin end
    endcase
  end

  always @(posedge clock) begin
    if (reset) begin
      state <= POWERUP;
      powerup_count <= 0;
      refresh_age <= 0;
      wait_count <= 0;
      init_refreshes <= 0;
      beat <= 0;
      address <= 0;
      writing <= 0;
      init_done <= 0;
      done <= 0;
      read_valid <= 0;
    end else begin
      done <= 0;
      read_valid <= 0;
      if (state == REFRESH || !init_done) refresh_age <= 0;
      else if (refresh_age != 9'h1ff) refresh_age <= refresh_age + 1'b1;
      case (state)
        POWERUP: if (powerup_count == 15'(POWERUP_CYCLES-1)) state <= INIT_PRE;
                 else powerup_count <= powerup_count + 1'b1;
        INIT_PRE: begin state <= INIT_PRE_WAIT; wait_count <= 2; end
        INIT_PRE_WAIT: if (wait_count == 0) state <= INIT_REF;
                       else wait_count <= wait_count - 1'b1;
        INIT_REF: begin state <= INIT_REF_WAIT; wait_count <= 4; end
        INIT_REF_WAIT: if (wait_count != 0) wait_count <= wait_count - 1'b1;
          else if (init_refreshes == 7) state <= MODE;
          else begin init_refreshes <= init_refreshes + 1'b1; state <= INIT_REF; end
        MODE: begin state <= MODE_WAIT; wait_count <= 2; end
        MODE_WAIT: if (wait_count == 0) begin state <= IDLE; init_done <= 1; end
                   else wait_count <= wait_count - 1'b1;
        IDLE: if (refresh_due) state <= REFRESH;
          else if (request) begin
            address <= word_address;
            writing <= write_request;
            state <= ACTIVE;
          end
        ACTIVE: begin state <= ACTIVE_WAIT; wait_count <= 1; end
        ACTIVE_WAIT: if (wait_count == 0) begin
            state <= writing ? WRITE_CMD : READ_CMD;
            beat <= 0;
          end else wait_count <= wait_count - 1'b1;
        WRITE_CMD: begin beat <= 1; state <= WRITE_DATA; end
        WRITE_DATA: if (beat == 255) state <= STOP;
                    else beat <= beat + 1'b1;
        // Commands are sampled by SDRAM on the falling edge of clock.
        // CAS 3 data is sampled on the next rising edge after its access time.
        READ_CMD: begin state <= READ_WAIT; wait_count <= 2; end
        READ_WAIT: if (wait_count != 0) wait_count <= wait_count - 1'b1;
          else begin
            read_valid <= 1;
            beat <= 1; state <= READ_DATA;
          end
        READ_DATA: begin
          read_valid <= 1;
          if (beat == 255) state <= STOP;
          else beat <= beat + 1'b1;
        end
        STOP: begin state <= STOP_WAIT; wait_count <= 3; end
        STOP_WAIT: if (wait_count == 0) state <= PRECHARGE;
                   else wait_count <= wait_count - 1'b1;
        PRECHARGE: begin state <= PRE_WAIT; wait_count <= 2; end
        PRE_WAIT: if (wait_count == 0) begin state <= IDLE; done <= 1; end
                  else wait_count <= wait_count - 1'b1;
        REFRESH: begin state <= REF_WAIT; wait_count <= 4; end
        REF_WAIT: if (wait_count == 0) state <= IDLE;
                  else wait_count <= wait_count - 1'b1;
        default: state <= POWERUP;
      endcase
    end
  end
endmodule
