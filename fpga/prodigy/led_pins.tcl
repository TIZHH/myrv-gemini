# Arguments are the observed supply indicators, in J5 then J8 order (manual p.23).
proc make_led_xdc {j5 j8} {
    set j5map {LED19 LVCMOS18 LED20 LVCMOS15 LED22 LVCMOS12}
    set j8map {LED31 LVCMOS18 LED32 LVCMOS15 LED34 LVCMOS12}
    if {![dict exists $j5map $j5] || ![dict exists $j8map $j8]} {
        error "Verify J5 and J8 indicators (manual p.23). Unknown or 1.35 V settings need separate electrical review."
    }
    set file "prodigy_${j5}_${j8}.xdc"
    set fd [open $file w]
    puts $fd [string map [list @J5@ [dict get $j5map $j5] @J8@ [dict get $j8map $j8]] {
# Single VU v1.00 table 5-1. Clock pair 4, 50 MHz, internal termination.
set_property PACKAGE_PIN BB26 [get_ports clk_p]
set_property PACKAGE_PIN BB27 [get_ports clk_n]
set_property IOSTANDARD LVDS [get_ports {clk_p clk_n}]
set_property DIFF_TERM_ADV TERM_100 [get_ports clk_p]
create_clock -name sys_clk -period 20.000 [get_ports clk_p]
# Tables 5-13 and 5-16. PCM P_SW4 and P_J6.1, Bank65.
set_property PACKAGE_PIN BC27 [get_ports reset_n]
set_property PACKAGE_PIN AY28 [get_ports tx]
set_property IOSTANDARD LVCMOS18 [get_ports {reset_n tx}]
# Table 5-15. User LEDs 35, 36, 37 respectively, all active high.
set_property PACKAGE_PIN BL52 [get_ports heartbeat]
set_property PACKAGE_PIN BC54 [get_ports pass_led]
set_property PACKAGE_PIN BK53 [get_ports fail_led]
set_property IOSTANDARD @J8@ [get_ports heartbeat]
set_property IOSTANDARD @J5@ [get_ports {pass_led fail_led}]
set_false_path -from [get_ports reset_n]
set_false_path -to [get_ports {tx heartbeat pass_led fail_led}]
}]
    close $fd
    return $file
}
