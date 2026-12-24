# Run with:
#   vivado -mode batch -source fpga/prodigy/build.tcl
# Optional args:
#   -tclargs gui      : create project only (open myrv.xpr in Vivado GUI)
#   -tclargs rx       : enable USE_UART_RX (requires uart_rx pin uncommented in prodigy.xdc)
#   -tclargs gui rx   : create project with USE_UART_RX enabled
set src [file dirname [file normalize [info script]]]
set part xcvu440-flga2892-2-e

set gui_only 0
set use_rx   0
foreach a $argv {
    if {$a eq "gui"} {
        set gui_only 1
    } elseif {$a eq "rx"} {
        set use_rx 1
    } else {
        error "Unknown argument '$a' (expected optional 'gui' and/or 'rx')"
    }
}

if {![llength [get_parts -quiet $part]]} {
    error "Install Vivado device support for $part"
}

set mem [file join $src bootrom.mem]
set f [open $mem r]
set words [split [string trim [read $f]] \n]
close $f
if {[llength $words] != 4096 || [lsearch -not -regexp $words {^[[:xdigit:]]{8}\r?$}] >= 0} {
    error "Expected 4096 32-bit words in $mem"
}

set out [file join $src results [clock format [clock seconds] -format %Y%m%d-%H%M%S]-[pid]]
create_project myrv $out -part $part
add_files -norecurse [list [file join $src MyRvFpgaTop.sv] [file join $src ProdigyTop.sv] $mem]
set_property file_type {Memory Initialization Files} [get_files bootrom.mem]
set_property top ProdigyTop [get_filesets sources_1]

set defines {ENABLE_INITIAL_MEM_=1}
if {$use_rx} {
    lappend defines USE_UART_RX=1
}
set_property verilog_define $defines [get_filesets sources_1]

add_files -fileset constrs_1 -norecurse [file join $src prodigy.xdc]
update_compile_order -fileset sources_1
puts "PROJECT: [file join $out myrv.xpr]"
if {$gui_only} {return}

proc run_to_completion {name args} {
    launch_runs $name -jobs 4 {*}$args
    wait_on_run $name
    set status [get_property STATUS [get_runs $name]]
    if {![string match {*Complete*} $status] || [get_property PROGRESS [get_runs $name]] ne "100%"} {
        error "$name failed: $status. See [get_property DIRECTORY [get_runs $name]]/runme.log"
    }
}

run_to_completion synth_1
run_to_completion impl_1 -to_step route_design
open_run impl_1
report_clocks -file $out/clocks.rpt
report_utilization -file $out/utilization.rpt
report_route_status -file $out/route.rpt
report_timing_summary -report_unconstrained -file $out/timing.rpt
report_drc -file $out/drc.rpt
report_io -file $out/io.rpt

foreach kind {min max} {
    set worst [get_timing_paths -delay_type $kind -max_paths 1]
    if {![llength $worst] || [get_property SLACK $worst] < 0} {
        error "Check $kind timing in $out/timing.rpt"
    }
}

write_bitstream $out/myrv.bit
puts "BITSTREAM: $out/myrv.bit"
