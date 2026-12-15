cd [file dirname [file normalize [info script]]]
set parts [get_parts -quiet xcvu440-flga2892-*]
if {$argc != 3 || [lsearch -exact $parts [lindex $argv 0]] < 0} {
    puts "Installed candidates: $parts"
    error "Use -tclargs PART J5_INDICATOR J8_INDICATOR. See README.md."
}
if {![file exists hello.mem] || [file size hello.mem] == 0} {error "Missing firmware"}
set part [lindex $argv 0]
source led_pins.tcl
set xdc [make_led_xdc [lindex $argv 1] [lindex $argv 2]]
set out [file normalize [file join results $part [file rootname $xdc] [clock seconds]]]
file mkdir $out
read_verilog -sv {MyRvFpgaTop.sv ProdigyTop.sv}
read_xdc $xdc
synth_design -top ProdigyTop -part $part -verilog_define ENABLE_INITIAL_MEM_=1
report_utilization -file $out/utilization.rpt
opt_design
place_design
route_design
write_checkpoint -force $out/routed.dcp
report_route_status -file $out/route.rpt
report_timing_summary -report_unconstrained -file $out/timing.rpt
report_drc -file $out/drc.rpt
report_io -file $out/io.rpt
foreach kind {min max} {
    set worst [get_timing_paths -delay_type $kind -max_paths 1]
    if {![llength $worst] || [get_property SLACK $worst] < 0} {error "Check $kind timing in $out/timing.rpt"}
}
write_bitstream -force $out/myrv.bit
puts "Review reports before programming: $out"
