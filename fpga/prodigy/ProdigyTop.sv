`timescale 1ns/1ps
module ProdigyTop(
  input  wire clk_p,
  input  wire clk_n,
  input  wire rstn_fpga,
`ifdef USE_UART_RX
  input  wire uart_rx,
`endif
  output wire uart_tx,
  output wire led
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

`ifdef USE_UART_RX
  wire uart_rx_in = uart_rx;
`else
  // Tie RX idle HIGH when physical RX pin is not yet wired in prodigy.xdc
  wire uart_rx_in = 1'b1;
`endif

  wire passed, failed;
  MyRvFpgaTop soc (
    .clock          (clk),
    .reset          (reset),
    .io_uartTx      (uart_tx),
    .io_uartRx      (uart_rx_in),
    .io_ledHeartbeat(),
    .io_ledPass     (passed),
    .io_ledFail     (failed)
  );

  // Latch LED36 HIGH once BootROM / downloaded app reports PASS; clear on reset or FAIL.
  reg success = 1'b0;
  always @(posedge clk) begin
    if (reset || failed) success <= 1'b0;
    else if (passed) success <= 1'b1;
  end
  assign led = success;
endmodule
