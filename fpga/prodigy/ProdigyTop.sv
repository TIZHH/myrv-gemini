`timescale 1ns/1ps
module ProdigyTop(
  input wire clk_p, clk_n, rstn_fpga,
  output wire uart_tx, led
);
  wire raw_clk, clk;
  IBUFDS #(.DIFF_TERM("FALSE"), .IBUF_LOW_PWR("TRUE"))
    ibuf (.I(clk_p), .IB(clk_n), .O(raw_clk));
  // CLK6 directly drives the SoC at 100 MHz (868 cycles per UART bit).
  BUFG gbuf (.I(raw_clk), .O(clk));

  (* ASYNC_REG = "TRUE" *) reg [1:0] rst_sync = 2'b11;
  reg [15:0] hold_count = 16'hffff;
  always @(posedge clk) begin
    rst_sync <= {rst_sync[0], !rstn_fpga};
    if (rst_sync[1]) hold_count <= 16'hffff;
    else if (hold_count != 0) hold_count <= hold_count - 1'b1;
  end
  wire reset = |hold_count;
  wire passed, failed;
  MyRvFpgaTop soc (.clock(clk), .reset(reset), .io_uartTx(uart_tx),
    .io_ledHeartbeat(), .io_ledPass(passed), .io_ledFail(failed));
  // Keep LED36 on between periodic UART messages once the self-test passed.
  reg success = 1'b0;
  always @(posedge clk) begin
    if (reset || failed) success <= 1'b0;
    else if (passed) success <= 1'b1;
  end
  assign led = success;
endmodule
