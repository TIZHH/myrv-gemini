# Single VU, same physical connections as the tested cpu_uart design.
set_property BITSTREAM.GENERAL.COMPRESS TRUE [current_design]
set_property PACKAGE_PIN Y47 [get_ports clk_p]
set_property PACKAGE_PIN Y48 [get_ports clk_n]
set_property IOSTANDARD LVDS [get_ports {clk_p clk_n}]
create_clock -period 10.000 -name board_clk [get_ports clk_p]
# IBUFDS -> BUFG -> SoC, no clock divider.

# Legacy J1 serial adapter (not the PCM P_J6 UART), SW2 and LED36.
set_property PACKAGE_PIN B10 [get_ports uart_tx]
set_property PACKAGE_PIN AM41 [get_ports rstn_fpga]
set_property PACKAGE_PIN BC54 [get_ports led]
set_property IOSTANDARD LVCMOS18 [get_ports {uart_tx rstn_fpga led}]
# SW2 feeds only the synchronizer. UART and LED are asynchronous outputs.
set_false_path -from [get_ports rstn_fpga]
set_false_path -to [get_ports {uart_tx led}]
