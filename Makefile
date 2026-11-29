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

.PHONY: all verilog verilog-synth sim synth smoke test test-rv32i exp-bp exp-cache exp-superscalar clean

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
	python3 scripts/run_tests.py --suite all --march rv32im_zicsr --mem-latency $(MEM_LATENCY) --show-uart

exp-bp:
	python3 scripts/exp_bp.py

exp-cache:
	python3 scripts/exp_cache.py

exp-superscalar:
	python3 scripts/exp_superscalar.py

clean:
	rm -rf $(BUILD_DIR) generated $(SW_BUILD_DIR)
