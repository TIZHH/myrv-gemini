# Single VU Prodigy (XCVU440-FLGA2892-2-e) constraints for MyRV PQC-SoC v2.
set_property BITSTREAM.GENERAL.COMPRESS TRUE [current_design]

# 100 MHz differential board clock (CLK6) -> IBUFDS -> BUFG -> SoC (no clock divider)
set_property PACKAGE_PIN Y47 [get_ports clk_p]
set_property PACKAGE_PIN Y48 [get_ports clk_n]
set_property IOSTANDARD LVDS [get_ports {clk_p clk_n}]
create_clock -period 10.000 -name board_clk [get_ports clk_p]

# Verified physical IO: Legacy J1 serial TX (B10), SW2 reset (AM41), LED36 (BC54)
set_property PACKAGE_PIN B10 [get_ports uart_tx]
set_property PACKAGE_PIN AM41 [get_ports rstn_fpga]
set_property PACKAGE_PIN BC54 [get_ports led]
set_property IOSTANDARD LVCMOS18 [get_ports {uart_tx rstn_fpga led}]

# Async reset input & serial/LED outputs
set_false_path -from [get_ports rstn_fpga]
set_false_path -to [get_ports {uart_tx led}]

# -----------------------------------------------------------------------------
# Optional Bidirectional UART RX (uncomment once physical RX wire is confirmed,
# and build with: vivado -mode batch -source build.tcl -tclargs rx)
#
# Reference board manual UART pins on Single VU Prodigy:
#   - Legacy J1 adapter : set PACKAGE_PIN to your wired J1 RX pin (IOSTANDARD LVCMOS18)
#   - On-board J14 UART : TX=E33,  RX=D31  (Bank53, VCC_J1)
#   - On-board P_J6 PCM : TX=AY28, RX=BA27 (Bank65, LVCMOS18)
# -----------------------------------------------------------------------------
# set_property PACKAGE_PIN <YOUR_RX_PIN> [get_ports uart_rx]
# set_property IOSTANDARD LVCMOS18 [get_ports uart_rx]
# set_false_path -from [get_ports uart_rx]
