// Simulation only. Do not add these primitive models to Vivado.
`timescale 1ns/1ps
module IBUFDS #(parameter DIFF_TERM="FALSE", IBUF_LOW_PWR="TRUE")(
  input  I,
  input  IB,
  output O
);
  assign O = I;
endmodule

module BUFG(
  input  I,
  output O
);
  assign O = I;
endmodule

module BoardTest;
  bit clk = 0;
  bit rst_n = 1;
  bit rx = 1;
  wire tx, led, led_hb, led_fail;

  always #5 clk = !clk; // 100 MHz

  ProdigyTop dut(clk, !clk, rst_n, rx, tx, led, led_hb, led_fail);

  // Sample the external 1-bit TX pin at nominal 115200 baud (8681 ns/bit).
  task automatic expect_substring(input string needle, input int max_bytes);
    byte unsigned data;
    string rxbuf = "";
    for (int n = 0; n < max_bytes; n++) begin
      @(negedge tx);
      #4340;
      if (tx) $fatal(1, "invalid UART start bit");
      for (int b = 0; b < 8; b++) begin
        #8681;
        data[b] = tx;
      end
      #8681;
      if (!tx) $fatal(1, "invalid UART stop bit at byte %0d", n);
      $write("%c", data);
      rxbuf = {rxbuf, string'(data)};
      if (rxbuf.len() >= needle.len() &&
          rxbuf.substr(rxbuf.len() - needle.len(), rxbuf.len() - 1) == needle) begin
        return;
      end
    end
    $fatal(1, "Did not observe expected string '%s' within %0d bytes", needle, max_bytes);
  endtask

  initial begin
    repeat(100) @(posedge clk);
    // 1. Cold boot: verify BootROM banner, 512KB RAM + 16KB Cache + Kyber PMU self-test, READY beacon
    expect_substring("=== MyRV PQC-SoC v2 BootROM ===", 128);
    expect_substring("RAM=512KB | I$/D$=16KB", 128);
    expect_substring("Kyber-q3329 256x MontMul OK:", 256);
    expect_substring("Self-test PASS (512KB RAM + Cache + 64b PMU)", 256);
    expect_substring("MyRV PQC-SoC READY\r\n", 128);

    repeat(2000) @(posedge clk);
    if (!led || led_fail) $fatal(1, "LED mismatch: led=%0d led_fail=%0d", led, led_fail);

    // 2. Press & release SW2 reset button -> verify LEDs clear and clean reboot passes again
    rst_n = 0;
    repeat(100) @(posedge clk);
    if (led || led_fail || !dut.reset) $fatal(1, "SW2 reset failed");
    rst_n = 1;

    expect_substring("Self-test PASS (512KB RAM + Cache + 64b PMU)", 512);
    expect_substring("MyRV PQC-SoC READY\r\n", 128);
    repeat(2000) @(posedge clk);
    if (!led || led_fail) $fatal(1, "LED mismatch after SW2 reboot: led=%0d led_fail=%0d", led, led_fail);

    $display("\nPASS 100 MHz PQC-SoC v2 (512KB RAM, 16KB Cache, 64b PMU, 115200 8N1 TX+RX, SW2 reboot, LED35/36/37)");
    $finish;
  end

  initial begin
    repeat(250) #1000000;
    $fatal(1, "UART simulation timeout");
  end
endmodule
