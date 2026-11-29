#include <verilated.h>
#include <verilated_fst_c.h>
#include "VMyRvFpgaTop.h"

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <string>

/**
  * Physical-Pin Standalone FPGA SoC Testbench.
  *
  * Connects ONLY to physical board pins (clock, reset, io_uartTx, io_ledPass, io_ledFail).
  * Decodes the 1-bit 8N1 serial waveform on io_uartTx using a real mid-bit sampling
  * UART receiver and prints every received ASCII character!
  */
int main(int argc, char** argv) {
  Verilated::commandArgs(argc, argv);

  int      uart_div   = 8;
  uint64_t max_cycles = 500000;
  std::string trace_path;

  for (int i = 1; i < argc; ++i) {
    std::string a = argv[i];
    if (a == "--uart-div" && i + 1 < argc) {
      uart_div = std::atoi(argv[++i]);
    } else if (a == "--max-cycles" && i + 1 < argc) {
      max_cycles = std::stoull(argv[++i]);
    } else if (a == "--trace" && i + 1 < argc) {
      trace_path = argv[++i];
    }
  }

  auto* top = new VMyRvFpgaTop;
  VerilatedFstC* tfp = nullptr;
  if (!trace_path.empty()) {
    Verilated::traceEverOn(true);
    tfp = new VerilatedFstC;
    top->trace(tfp, 99);
    tfp->open(trace_path.c_str());
  }

  uint64_t sim_time = 0;
  auto step = [&]() {
    top->clock = 0;
    top->eval();
    if (tfp) tfp->dump(sim_time++);
    top->clock = 1;
    top->eval();
    if (tfp) tfp->dump(sim_time++);
  };

  // Hold reset for 6 cycles
  top->reset = 1;
  for (int i = 0; i < 6; ++i) step();
  top->reset = 0;

  // Real 8N1 UART RX bit-level sampler
  enum RxState { RX_IDLE, RX_START, RX_DATA, RX_STOP };
  RxState  rx_state = RX_IDLE;
  int      rx_cnt   = 0;
  int      rx_bit   = 0;
  uint8_t  rx_byte  = 0;
  bool     prev_tx  = true;
  std::string captured;

  uint64_t cycles = 0;
  bool passed = false;
  bool failed = false;

  for (cycles = 0; cycles < max_cycles; ++cycles) {
    step();

    bool tx = (top->io_uartTx != 0);
    switch (rx_state) {
      case RX_IDLE:
        if (prev_tx && !tx) {
          // Falling edge = start bit; sample mid-start bit in uart_div/2 cycles
          rx_state = RX_START;
          rx_cnt   = uart_div / 2 - 1;
        }
        break;
      case RX_START:
        if (rx_cnt <= 0) {
          if (!tx) {
            rx_state = RX_DATA;
            rx_cnt   = uart_div - 1;
            rx_bit   = 0;
            rx_byte  = 0;
          } else {
            rx_state = RX_IDLE;
          }
        } else {
          rx_cnt--;
        }
        break;
      case RX_DATA:
        if (rx_cnt <= 0) {
          if (tx) rx_byte |= static_cast<uint8_t>(1u << rx_bit);
          rx_bit++;
          rx_cnt = uart_div - 1;
          if (rx_bit == 8) {
            rx_state = RX_STOP;
          }
        } else {
          rx_cnt--;
        }
        break;
      case RX_STOP:
        if (rx_cnt <= 0) {
          if (tx) {
            char ch = static_cast<char>(rx_byte);
            captured.push_back(ch);
            std::fputc(ch, stdout);
            std::fflush(stdout);
          }
          rx_state = RX_IDLE;
        } else {
          rx_cnt--;
        }
        break;
    }
    prev_tx = tx;

    if (top->io_ledPass) {
      passed = true;
      break;
    }
    if (top->io_ledFail) {
      failed = true;
      break;
    }
  }

  if (tfp) {
    tfp->close();
    delete tfp;
  }
  delete top;

  if (passed && captured.find("[hello_c] OK!") != std::string::npos) {
    std::fprintf(stderr, "\n[fpga_sim] PASS! ledPass=1, decoded %zu bytes over 1-bit 8N1 UART TX in %llu cycles\n",
                 captured.size(), (unsigned long long)cycles);
    return 0;
  }
  if (failed) {
    std::fprintf(stderr, "\n[fpga_sim] FAIL! ledFail=1 after %llu cycles\n", (unsigned long long)cycles);
    return 1;
  }
  std::fprintf(stderr, "\n[fpga_sim] FAIL/TIMEOUT after %llu cycles (ledPass=%d, rx_bytes=%zu)\n",
               (unsigned long long)cycles, (int)passed, captured.size());
  return 1;
}
