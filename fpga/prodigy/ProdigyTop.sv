`timescale 1ns/1ps
module ProdigyTop(
  input  wire clk_p,
  input  wire clk_n,
  input  wire rstn_fpga,
  input  wire uart_rx,
  output wire uart_tx,
  output wire led,
  output wire led_hb,
  output wire led_fail
);
  wire raw_clk, clk;
  IBUFDS #(.DIFF_TERM("FALSE"), .IBUF_LOW_PWR("TRUE"))
    ibuf (.I(clk_p), .IB(clk_n), .O(raw_clk));
  // CLK6 directly drives the SoC at 100 MHz (868 cycles per 115200-baud UART bit).
  BUFG gbuf (.I(raw_clk), .O(clk));

  (* ASYNC_REG = "TRUE" *) reg [1:0] rst_sync = 2'b11;
  reg [15:0] hold_count = 16'hffff;
  always @(posedge clk) begin
    rst_sync <= {rst_sync[0], !rstn_fpga};
    if (rst_sync[1]) hold_count <= 16'hffff;
    else if (hold_count != 0) hold_count <= hold_count - 1'b1;
  end
  wire reset = |hold_count;

  wire passed, failed, heartbeat;
  MyRvFpgaTop soc (
    .clock          (clk),
    .reset          (reset),
    .io_uartTx      (uart_tx),
    .io_uartRx      (uart_rx),
    .io_ledHeartbeat(heartbeat),
    .io_ledPass     (passed),
    .io_ledFail     (failed)
  );

  // Latch LED36 (PASS) & LED37 (FAIL) cleanly across UART traffic; LED35 blinks live heartbeat.
  reg success      = 1'b0;
  reg fail_latched = 1'b0;
  always @(posedge clk) begin
    if (reset) begin
      success      <= 1'b0;
      fail_latched <= 1'b0;
    end else if (failed) begin
      success      <= 1'b0;
      fail_latched <= 1'b1;
    end else if (passed) begin
      success      <= 1'b1;
      fail_latched <= 1'b0;
    end
  end

  assign led      = success;
  assign led_hb   = heartbeat;
  assign led_fail = fail_latched;
endmodule
