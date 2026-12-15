// Simulation only. Do not add these primitive models to Vivado.
`timescale 1ns/1ps
module IBUFDS #(parameter DIFF_TERM="FALSE", IBUF_LOW_PWR="TRUE")
  (input I, IB, output O);
  assign O = I;
endmodule
module BUFG(input I, output O);
  assign O = I;
endmodule
module BoardTest;
  bit clk=0, rst_n=1;
  wire tx, led;
  always #5 clk = !clk;
  ProdigyTop dut(clk,!clk,rst_n,tx,led);
  // Sample the external pin at the receiver's nominal baud, independent of DUT divider.
  task automatic expect_text(input string text);
    byte unsigned data;
    for (int n=0; n<text.len(); n++) begin
      @(negedge tx);
      #4340;
      if (tx) $fatal(1,"invalid start");
      for (int b=0; b<8; b++) begin
        #8681;
        data[b] = tx;
      end
      #8681;
      if (!tx || data != text[n]) $fatal(1,"UART byte %0d got %02x expected %02x",n,data,text[n]);
      $write("%c",data);
    end
  endtask
  initial begin
    string hello, result;
    hello="[hello_c] MyRV RV32I bare-metal C test\nfib(20) = 6765\nsorted  = -100, -7, 0, 7, 13, 13, 42, 99\n[hello_c] OK!\n";
    result="\r\nMyRV Phase7 OK\r\n";
    repeat(100) @(posedge clk);
    expect_text(hello);
    expect_text(result);
    expect_text(result);
    if (!led) $fatal(1,"LED36 off");
    rst_n=0;
    repeat(100) @(posedge clk);
    if (led || !dut.reset) $fatal(1,"SW2 reset failed");
    rst_n=1;
    expect_text(hello);
    expect_text(result);
    repeat(2000) @(posedge clk);
    if (!led) $fatal(1,"LED36 off after reboot");
    $display("PASS 100 MHz SoC, 115200 8N1, periodic report, SW2 reboot, LED36");
    $finish;
  end
  initial begin
    repeat(200) #1000000;
    $fatal(1,"UART timeout");
  end
endmodule
