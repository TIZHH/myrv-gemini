// Simulation only. These models check wiring, not electrical behavior.
module IBUFDS(input I, IB, output O); assign O = I; endmodule
module BUFG(input I, output O); assign O = I; endmodule
module BoardTest;
  bit clk = 0, rst_n = 1;
  wire tx,hb,ok,fail;
  always #10 clk = !clk;
  ProdigyTop dut(clk,!clk,rst_n,tx,hb,ok,fail);
  task automatic boot;
    repeat(50) @(negedge clk);
    if (!dut.soc.reset || ok) $fatal(1,"reset failed");
    rst_n=1;
    repeat(600000) begin
      @(negedge clk);
      if (fail) $fatal(1,"firmware failed");
      if (ok) return;
    end
    $fatal(1,"timeout");
  endtask
  initial begin
    boot(); rst_n=0; boot();
    $display("PASS power-up and physical reset input"); $finish;
  end
endmodule
