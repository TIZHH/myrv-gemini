module ProdigyTop(
  input wire clk_p, clk_n, reset_n,
  output wire tx, heartbeat, pass_led, fail_led
);
  wire raw_clk, clk;
  IBUFDS ibuf (.I(clk_p), .IB(clk_n), .O(raw_clk));
  BUFG gbuf (.I(raw_clk), .O(clk));

  // Configuration-time initialization holds the core in reset even if
  // the programmable clock only starts after configuration.
  (* ASYNC_REG = "TRUE" *) reg [1:0] rst_sync = 2'b11;
  reg [15:0] hold_count = 16'hffff;
  always @(posedge clk) begin
    rst_sync <= {rst_sync[0], !reset_n};
    if (rst_sync[1]) hold_count <= 16'hffff;
    else if (hold_count != 0) hold_count <= hold_count - 1'b1;
  end
  MyRvFpgaTop soc (.clock(clk), .reset(|hold_count), .io_uartTx(tx),
    .io_ledHeartbeat(heartbeat), .io_ledPass(pass_led), .io_ledFail(fail_led));
endmodule
