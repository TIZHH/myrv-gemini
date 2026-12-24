# MyRV-Gemini top-level Makefile
MILL         := mill
VERILATOR    := verilator
YOSYS        := yosys
RISCV_PREFIX := riscv64-unknown-elf-
RISCV_GCC    := $(RISCV_PREFIX)gcc
RISCV_OBJCPY := $(RISCV_PREFIX)objcopy
RISCV_OBJDMP := $(RISCV_PREFIX)objdump
RISCV_NM     := $(RISCV_PREFIX)nm

SIM_GEN_DIR   := generated/sim
SYNTH_GEN_DIR := generated/synth
BUILD_DIR     := build
SIM_BIN       := $(BUILD_DIR)/VMyRvSocTop
SW_BUILD_DIR  := sw/build

CHISEL_ARGS   ?=
MEM_LATENCY   ?= 0

.PHONY: all verilog verilog-synth sim synth synth-fpga test-fpga test-fpga-boot coremark rtos rtos-interactive vm-os smoke test test-rv32i exp-bp exp-cache exp-superscalar exp-sb exp-ooo clean

all: sim

verilog:
	$(MILL) myrv.run --sim --target-dir $(SIM_GEN_DIR) $(CHISEL_ARGS)

verilog-synth:
	$(MILL) myrv.run --synth --target-dir $(SYNTH_GEN_DIR) $(CHISEL_ARGS)

$(SIM_BIN): verilog sim/sim_main.cpp
	@mkdir -p $(BUILD_DIR)
	$(VERILATOR) --cc --exe --build --trace-fst -j 0 \
		--Wno-UNUSED --Wno-UNDRIVEN --Wno-WIDTH \
		-Mdir $(BUILD_DIR)/obj_dir \
		-o ../VMyRvSocTop \
		$(SIM_GEN_DIR)/MyRvSocTop.sv sim/sim_main.cpp

sim: $(SIM_BIN)

synth: verilog-synth
	@mkdir -p $(BUILD_DIR)
	$(YOSYS) -q -l $(BUILD_DIR)/yosys.log -s scripts/yosys_check.ys
	@grep -A 40 "Printing statistics." $(BUILD_DIR)/yosys.log || tail -n 30 $(BUILD_DIR)/yosys.log

smoke: sim
	@mkdir -p $(SW_BUILD_DIR)/smoke
	$(RISCV_GCC) -march=rv32i -mabi=ilp32 -nostdlib -Wl,--no-warn-rwx-segments -T sw/common/link.ld \
		sw/tests/smoke/smoke.S -o $(SW_BUILD_DIR)/smoke/smoke.elf
	$(RISCV_OBJCPY) -O binary $(SW_BUILD_DIR)/smoke/smoke.elf $(SW_BUILD_DIR)/smoke/smoke.bin
	$(SIM_BIN) --bin $(SW_BUILD_DIR)/smoke/smoke.bin --max-cycles 16 \
		--commit-log $(SW_BUILD_DIR)/smoke/commit.log \
		--trace $(SW_BUILD_DIR)/smoke/smoke.fst
	@head -n 8 $(SW_BUILD_DIR)/smoke/commit.log

test-rv32i: sim
	python3 scripts/run_tests.py --suite rv32i    --march rv32i --mem-latency $(MEM_LATENCY)
	python3 scripts/run_tests.py --suite pipeline --march rv32i --mem-latency $(MEM_LATENCY)
	python3 scripts/run_tests.py --suite apps     --march rv32i --mem-latency $(MEM_LATENCY) --show-uart

test: sim
	python3 scripts/run_tests.py --suite all --march rv32ima_zicsr --mem-latency $(MEM_LATENCY) --show-uart

coremark: sim
	@mkdir -p $(SW_BUILD_DIR)/coremark
	$(RISCV_GCC) -march=rv32im_zicsr -mabi=ilp32 -O2 -funroll-loops -ffreestanding -nostdlib \
		-Wl,--no-warn-rwx-segments -Isw/common -Isw/apps/coremark -T sw/common/link.ld \
		sw/common/crt0.S sw/common/runtime.c \
		sw/apps/coremark/core_list_join.c sw/apps/coremark/core_main.c \
		sw/apps/coremark/core_matrix.c sw/apps/coremark/core_state.c \
		sw/apps/coremark/core_util.c sw/apps/coremark/core_portme.c \
		-lgcc -o $(SW_BUILD_DIR)/coremark/coremark.elf
	$(RISCV_OBJCPY) -O binary $(SW_BUILD_DIR)/coremark/coremark.elf $(SW_BUILD_DIR)/coremark/coremark.bin
	@TOHOST=$$($(RISCV_NM) $(SW_BUILD_DIR)/coremark/coremark.elf | awk '$$3=="tohost"{print "0x"$$1}'); \
	$(SIM_BIN) --bin $(SW_BUILD_DIR)/coremark/coremark.bin --tohost-addr $$TOHOST \
		--mem-latency $(MEM_LATENCY) --max-cycles 10000000

rtos: sim
	@mkdir -p $(SW_BUILD_DIR)/myrv_rtos
	$(RISCV_GCC) -march=rv32ima_zicsr -mabi=ilp32 -O2 -ffreestanding -nostdlib \
		-Wl,--no-warn-rwx-segments -Isw/common -T sw/common/link.ld \
		sw/os/myrv_rtos/trap.S sw/common/runtime.c sw/os/myrv_rtos/main.c \
		-o $(SW_BUILD_DIR)/myrv_rtos/myrv_rtos.elf
	$(RISCV_OBJCPY) -O binary $(SW_BUILD_DIR)/myrv_rtos/myrv_rtos.elf $(SW_BUILD_DIR)/myrv_rtos/myrv_rtos.bin
	@TOHOST=$$($(RISCV_NM) $(SW_BUILD_DIR)/myrv_rtos/myrv_rtos.elf | awk '$$3=="tohost"{print "0x"$$1}'); \
	$(SIM_BIN) --bin $(SW_BUILD_DIR)/myrv_rtos/myrv_rtos.bin --tohost-addr $$TOHOST \
		--mem-latency $(MEM_LATENCY) --max-cycles 2000000 \
		--uart-input "help\nps\nstats\nquit\n"

rtos-interactive: sim
	@mkdir -p $(SW_BUILD_DIR)/myrv_rtos
	$(RISCV_GCC) -march=rv32ima_zicsr -mabi=ilp32 -O2 -ffreestanding -nostdlib \
		-Wl,--no-warn-rwx-segments -Isw/common -T sw/common/link.ld \
		sw/os/myrv_rtos/trap.S sw/common/runtime.c sw/os/myrv_rtos/main.c \
		-o $(SW_BUILD_DIR)/myrv_rtos/myrv_rtos.elf
	$(RISCV_OBJCPY) -O binary $(SW_BUILD_DIR)/myrv_rtos/myrv_rtos.elf $(SW_BUILD_DIR)/myrv_rtos/myrv_rtos.bin
	@TOHOST=$$($(RISCV_NM) $(SW_BUILD_DIR)/myrv_rtos/myrv_rtos.elf | awk '$$3=="tohost"{print "0x"$$1}'); \
	$(SIM_BIN) --bin $(SW_BUILD_DIR)/myrv_rtos/myrv_rtos.bin --tohost-addr $$TOHOST \
		--mem-latency $(MEM_LATENCY) --max-cycles 100000000 --interactive

vm-os: sim
	@mkdir -p $(SW_BUILD_DIR)/myrv_vm_os
	$(RISCV_GCC) -march=rv32ima_zicsr -mabi=ilp32 -O2 -ffreestanding -nostdlib \
		-Wl,--no-warn-rwx-segments -Isw/common -T sw/common/link.ld \
		sw/os/myrv_vm_os/boot.S sw/common/runtime.c sw/os/myrv_vm_os/kernel.c \
		-o $(SW_BUILD_DIR)/myrv_vm_os/myrv_vm_os.elf
	$(RISCV_OBJCPY) -O binary $(SW_BUILD_DIR)/myrv_vm_os/myrv_vm_os.elf $(SW_BUILD_DIR)/myrv_vm_os/myrv_vm_os.bin
	@TOHOST=$$($(RISCV_NM) $(SW_BUILD_DIR)/myrv_vm_os/myrv_vm_os.elf | awk '$$3=="tohost"{print "0x"$$1}'); \
	$(SIM_BIN) --bin $(SW_BUILD_DIR)/myrv_vm_os/myrv_vm_os.bin --tohost-addr $$TOHOST \
		--mem-latency $(MEM_LATENCY) --max-cycles 2000000

exp-bp:
	python3 scripts/exp_bp.py

exp-cache:
	python3 scripts/exp_cache.py

exp-superscalar:
	python3 scripts/exp_superscalar.py

exp-sb:
	python3 scripts/exp_sb.py

exp-ooo:
	python3 scripts/exp_ooo.py

synth-fpga:
	@mkdir -p $(BUILD_DIR)
	$(MILL) myrv.run --fpga --target-dir generated/fpga_synth --width 2 --bp bht2 --cache 2way --uart-div 434
	$(YOSYS) -q -l $(BUILD_DIR)/yosys_fpga.log -s scripts/yosys_fpga.ys
	@grep -A 35 "design hierarchy" $(BUILD_DIR)/yosys_fpga.log | tail -n 30

test-fpga:
	@mkdir -p $(SW_BUILD_DIR)/fpga_hello $(BUILD_DIR)
	$(RISCV_GCC) -march=rv32im_zicsr -mabi=ilp32 -O2 -ffreestanding -nostdlib \
		-Wl,--no-warn-rwx-segments -Isw/common -T sw/common/link.ld \
		sw/common/crt0.S sw/common/runtime.c sw/apps/hello_c/main.c -lgcc \
		-o $(SW_BUILD_DIR)/fpga_hello/hello_c.elf
	$(RISCV_OBJCPY) -O binary $(SW_BUILD_DIR)/fpga_hello/hello_c.elf $(SW_BUILD_DIR)/fpga_hello/hello_c.bin
	python3 scripts/bin2hex.py $(SW_BUILD_DIR)/fpga_hello/hello_c.bin $(SW_BUILD_DIR)/fpga_hello/hello_c.hex
	@TOHOST=$$($(RISCV_NM) $(SW_BUILD_DIR)/fpga_hello/hello_c.elf | awk '$$3=="tohost"{print "0x"$$1}'); \
	$(MILL) myrv.run --fpga --target-dir generated/fpga_sim --width 2 --bp bht2 --cache 2way \
		--uart-div 8 --tohost $$TOHOST --init-hex $(CURDIR)/$(SW_BUILD_DIR)/fpga_hello/hello_c.hex
	$(VERILATOR) --cc --exe --build --trace-fst -j 0 \
		-DENABLE_INITIAL_MEM_ \
		--Wno-UNUSED --Wno-UNDRIVEN --Wno-WIDTH \
		-Mdir $(BUILD_DIR)/obj_fpga \
		-o ../VMyRvFpgaTop \
		generated/fpga_sim/MyRvFpgaTop.sv sim/fpga_sim_main.cpp
	$(BUILD_DIR)/VMyRvFpgaTop --uart-div 8 --trace $(SW_BUILD_DIR)/fpga_hello/fpga_uart.fst

FPGA_CORE_ARGS ?= --width 2 --bp tournament

test-fpga-boot:
	@mkdir -p $(SW_BUILD_DIR)/fpga_boot $(BUILD_DIR)
	$(RISCV_GCC) -march=rv32im_zicsr -mabi=ilp32 -O2 -ffreestanding -nostdlib \
		-Wl,--no-warn-rwx-segments -Isw/common -DBEACON_CYCLES=50000 \
		-T sw/fpga/bootrom/bootrom.ld \
		sw/fpga/bootrom/bootrom_crt0.S sw/common/runtime.c sw/fpga/bootrom/main.c -lgcc \
		-o $(SW_BUILD_DIR)/fpga_boot/bootrom.elf
	$(RISCV_OBJCPY) -O binary $(SW_BUILD_DIR)/fpga_boot/bootrom.elf $(SW_BUILD_DIR)/fpga_boot/bootrom.bin
	python3 scripts/bin2hex.py $(SW_BUILD_DIR)/fpga_boot/bootrom.bin $(SW_BUILD_DIR)/fpga_boot/bootrom.hex
	$(RISCV_GCC) -march=rv32im_zicsr -mabi=ilp32 -O2 -ffreestanding -nostdlib \
		-Wl,--no-warn-rwx-segments -Isw/common -T sw/fpga/fpga_ram512k.ld \
		sw/fpga/fpga_crt0.S sw/common/runtime.c sw/apps/hello_c/main.c -lgcc \
		-o $(SW_BUILD_DIR)/fpga_boot/app_hello.elf
	$(RISCV_OBJCPY) -O binary $(SW_BUILD_DIR)/fpga_boot/app_hello.elf $(SW_BUILD_DIR)/fpga_boot/app_hello.bin
	$(MILL) myrv.run --fpga --target-dir generated/fpga_boot_sim $(FPGA_CORE_ARGS) \
		--cache 16k --sb on --prefetch on --ram-kb 512 --bootrom-kb 16 \
		--uart-div 8 --init-hex $(CURDIR)/$(SW_BUILD_DIR)/fpga_boot/bootrom.hex
	$(VERILATOR) --cc --exe --build --trace-fst -j 0 \
		-DENABLE_INITIAL_MEM_ \
		--Wno-UNUSED --Wno-UNDRIVEN --Wno-WIDTH \
		-Mdir $(BUILD_DIR)/obj_fpga_boot \
		-o ../VMyRvFpgaBoot \
		generated/fpga_boot_sim/MyRvFpgaTop.sv sim/fpga_sim_main.cpp
	$(BUILD_DIR)/VMyRvFpgaBoot --uart-div 8 --max-cycles 2000000 \
		--uart-upload $(SW_BUILD_DIR)/fpga_boot/app_hello.bin --expect "[BOOT] APP RETURNED rc=0"

clean:
	rm -rf $(BUILD_DIR) generated $(SW_BUILD_DIR)
