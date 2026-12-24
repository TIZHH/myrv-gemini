# Single VU Prodigy (XCVU440-FLGA2892-2-e) constraints for MyRV PQC-SoC v2.
set_property BITSTREAM.GENERAL.COMPRESS TRUE [current_design]

# 100 MHz differential board clock (CLK6, Bank45) -> IBUFDS -> BUFG -> SoC
set_property PACKAGE_PIN Y47 [get_ports clk_p]
set_property PACKAGE_PIN Y48 [get_ports clk_n]
set_property IOSTANDARD LVDS [get_ports {clk_p clk_n}]
create_clock -period 10.000 -name board_clk [get_ports clk_p]

# Bidirectional Legacy J1 serial adapter: TX = B10 (J1.H28), RX = A10 (J1.H29), Bank73
set_property PACKAGE_PIN B10 [get_ports uart_tx]
set_property PACKAGE_PIN A10 [get_ports uart_rx]

# Reset push button: SW2 = AM41 (Bank43, active-LOW)
set_property PACKAGE_PIN AM41 [get_ports rstn_fpga]

# User Status LEDs (active-HIGH, Table 5-15):
#   LED35 (BL52, Bank39) = Heartbeat blink (~3 Hz @ 100 MHz)
#   LED36 (BC54, Bank40) = Self-test / App PASS
#   LED37 (BK53, Bank40) = Self-test / App FAIL
set_property PACKAGE_PIN BL52 [get_ports led_hb]
set_property PACKAGE_PIN BC54 [get_ports led]
set_property PACKAGE_PIN BK53 [get_ports led_fail]

set_property IOSTANDARD LVCMOS18 [get_ports {uart_tx uart_rx rstn_fpga led led_hb led_fail}]

# Asynchronous external inputs & outputs (internally 2-FF synchronized where needed)
set_false_path -from [get_ports {rstn_fpga uart_rx}]
set_false_path -to [get_ports {uart_tx led led_hb led_fail}]
