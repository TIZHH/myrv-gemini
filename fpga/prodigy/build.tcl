# Run with:
#   vivado -mode batch -source fpga/prodigy/build.tcl                # Default: 2-Wide In-Order (100 MHz proven)
#   vivado -mode batch -source fpga/prodigy/build.tcl -tclargs ooo  # Out-of-Order (OooCore)
# Optional:
#   add 'gui' to create the Vivado project only (e.g. -tclargs gui, or -tclargs ooo gui)
set src [file dirname [file normalize [info script]]]
set part xcvu440-flga2892-2-e

set gui_only 0
set use_ooo  0
foreach a $argv {
    if {$a eq "gui"} {
        set gui_only 1
    } elseif {$a eq "ooo"} {
        set use_ooo 1
    } else {
        error "Unknown argument '$a' (expected optional 'ooo' and/or 'gui')"
    }
}

if {![llength [get_parts -quiet $part]]} {
    error "Install Vivado device support for $part"
}

set soc_sv [file join $src [expr {$use_ooo ? "MyRvFpgaTop_ooo.sv" : "MyRvFpgaTop.sv"}]]
set tag    [expr {$use_ooo ? "ooo" : "inorder"}]
if {![file exists $soc_sv]} {
    error "Missing $soc_sv"
}

set mem [file join $src bootrom.mem]
set f [open $mem r]
set words [split [string trim [read $f]] \n]
close $f
if {[llength $words] != 4096 || [lsearch -not -regexp $words {^[[:xdigit:]]{8}\r?$}] >= 0} {
    error "Expected 4096 32-bit words in $mem"
}

set out [file join $src results [clock format [clock seconds] -format %Y%m%d-%H%M%S]-${tag}-[pid]]
create_project myrv $out -part $part
add_files -norecurse [list $soc_sv [file join $src ProdigyTop.sv] $mem]
set_property file_type {Memory Initialization Files} [get_files bootrom.mem]
set_property top ProdigyTop [get_filesets sources_1]
set_property verilog_define {ENABLE_INITIAL_MEM_=1} [get_filesets sources_1]
add_files -fileset constrs_1 -norecurse [file join $src prodigy.xdc]
update_compile_order -fileset sources_1
puts "PROJECT: [file join $out myrv.xpr] (core=$tag)"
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

set worst_max [get_timing_paths -delay_type max -max_paths 1]
set worst_min [get_timing_paths -delay_type min -max_paths 1]
set wns [expr {[llength $worst_max] ? [get_property SLACK $worst_max] : -999.0}]
set whs [expr {[llength $worst_min] ? [get_property SLACK $worst_min] : -999.0}]
set fmax [expr {1000.0 / (10.0 - $wns)}]
puts "============================================================"
puts [format "CORE=%s | WNS=%.3f ns | WHS=%.3f ns | Est Fmax=%.1f MHz" $tag $wns $whs $fmax]
puts "============================================================"

if {$wns < 0 || $whs < 0} {
    error [format "Timing not met at 100 MHz (WNS=%.3f ns, WHS=%.3f ns, Est Fmax=%.1f MHz). See $out/timing.rpt" $wns $whs $fmax]
}

write_bitstream $out/myrv.bit
puts "BITSTREAM: $out/myrv.bit"
