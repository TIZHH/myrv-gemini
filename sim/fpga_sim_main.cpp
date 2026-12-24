#include <verilated.h>
#include <verilated_fst_c.h>
#include "VMyRvFpgaTop.h"

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <string>
#include <vector>

static uint32_t crc32_buf(const std::vector<uint8_t>& buf) {
  uint32_t crc = 0xFFFFFFFFu;
  for (uint8_t b : buf) {
    crc ^= b;
    for (int i = 0; i < 8; ++i) {
      uint32_t mask = -(crc & 1u);
      crc = (crc >> 1) ^ (0xEDB88320u & mask);
    }
  }
  return crc ^ 0xFFFFFFFFu;
}

static void push_u32_le(std::vector<uint8_t>& dst, uint32_t v) {
  dst.push_back(static_cast<uint8_t>(v & 0xFFu));
  dst.push_back(static_cast<uint8_t>((v >> 8) & 0xFFu));
  dst.push_back(static_cast<uint8_t>((v >> 16) & 0xFFu));
  dst.push_back(static_cast<uint8_t>((v >> 24) & 0xFFu));
}

/**
  * Physical-Pin Standalone FPGA SoC Testbench (TX + optional 1-bit RX binary upload).
  *
  * Connects ONLY to physical board pins (clock, reset, io_uartTx, io_uartRx, io_ledPass, io_ledFail).
  */
int main(int argc, char** argv) {
  Verilated::commandArgs(argc, argv);

  int         uart_div   = 8;
  uint64_t    max_cycles = 500000;
  std::string trace_path;
  std::string upload_bin;
  std::string expect_str = "[hello_c] OK!";
  uint32_t    load_addr  = 0x80000000u;

  for (int i = 1; i < argc; ++i) {
    std::string a = argv[i];
    if (a == "--uart-div" && i + 1 < argc) {
      uart_div = std::atoi(argv[++i]);
    } else if (a == "--max-cycles" && i + 1 < argc) {
      max_cycles = std::stoull(argv[++i]);
    } else if (a == "--trace" && i + 1 < argc) {
      trace_path = argv[++i];
    } else if (a == "--uart-upload" && i + 1 < argc) {
      upload_bin = argv[++i];
    } else if (a == "--expect" && i + 1 < argc) {
      expect_str = argv[++i];
    } else if (a == "--load-addr" && i + 1 < argc) {
      load_addr = static_cast<uint32_t>(std::stoul(argv[++i], nullptr, 0));
    }
  }

  // Optional framed binary stream to bit-bang into io_uartRx once BootROM prints "READY"
  std::vector<uint8_t> tx_frame;
  if (!upload_bin.empty()) {
    std::ifstream ifs(upload_bin, std::ios::binary);
    if (!ifs) {
      std::fprintf(stderr, "[fpga_sim] ERROR: cannot open upload binary %s\n", upload_bin.c_str());
      return 2;
    }
    std::vector<uint8_t> payload((std::istreambuf_iterator<char>(ifs)), std::istreambuf_iterator<char>());
    uint32_t crc = crc32_buf(payload);
    tx_frame.push_back('M');
    tx_frame.push_back('Y');
    tx_frame.push_back('R');
    tx_frame.push_back('V');
    push_u32_le(tx_frame, load_addr);
    push_u32_le(tx_frame, static_cast<uint32_t>(payload.size()));
    push_u32_le(tx_frame, crc);
    tx_frame.insert(tx_frame.end(), payload.begin(), payload.end());
    std::fprintf(stderr, "[fpga_sim] Prepared %zu-byte UART RX upload frame (payload=%zu, crc=0x%08x)\n",
                 tx_frame.size(), payload.size(), crc);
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

  // Hold reset for 6 cycles; keep UART RX idle HIGH
  top->io_uartRx = 1;
  top->reset = 1;
  for (int i = 0; i < 6; ++i) step();
  top->reset = 0;

  // Real 8N1 UART RX bit-level sampler (decoding DUT io_uartTx)
  enum RxState { RX_IDLE, RX_START, RX_DATA, RX_STOP };
  RxState  rx_state = RX_IDLE;
  int      rx_cnt   = 0;
  int      rx_bit   = 0;
  uint8_t  rx_byte  = 0;
  bool     prev_tx  = true;
  std::string captured;

  // Real 8N1 UART TX bit-banger (driving DUT io_uartRx)
  bool   upload_started = false;
  bool   upload_done    = tx_frame.empty();
  size_t tx_idx         = 0;
  int    tx_phase       = 0; // 0=start, 1..8=data, 9=stop, 10=inter-byte gap
  int    tx_cnt         = 0;

  uint64_t cycles = 0;
  bool passed = false;
  bool failed = false;

  for (cycles = 0; cycles < max_cycles; ++cycles) {
    // Drive 1-bit io_uartRx when upload is active
    if (!upload_done) {
      if (!upload_started) {
        if (captured.find("MyRV PQC-SoC READY") != std::string::npos) {
          upload_started = true;
          tx_idx   = 0;
          tx_phase = 0;
          tx_cnt   = uart_div;
          std::fprintf(stderr, "\n[fpga_sim] BootROM READY detected at cycle %llu; streaming %zu bytes over 1-bit io_uartRx...\n",
                       (unsigned long long)cycles, tx_frame.size());
        }
        top->io_uartRx = 1;
      } else {
        uint8_t cur = tx_frame[tx_idx];
        if (tx_phase == 0) {
          top->io_uartRx = 0; // start bit
        } else if (tx_phase >= 1 && tx_phase <= 8) {
          top->io_uartRx = (cur >> (tx_phase - 1)) & 1u;
        } else {
          top->io_uartRx = 1; // stop bit + gap
        }
        if (--tx_cnt <= 0) {
          tx_cnt = uart_div;
          tx_phase++;
          if (tx_phase > 10) {
            tx_phase = 0;
            tx_idx++;
            if (tx_idx >= tx_frame.size()) {
              upload_done = true;
              top->io_uartRx = 1;
              std::fprintf(stderr, "[fpga_sim] Finished streaming upload frame at cycle %llu\n",
                           (unsigned long long)cycles);
            }
          }
        }
      }
    } else {
      top->io_uartRx = 1;
    }

    step();

    bool tx = (top->io_uartTx != 0);
    switch (rx_state) {
      case RX_IDLE:
        if (prev_tx && !tx) {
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

    if (tx_frame.empty()) {
      if (top->io_ledPass) {
        passed = true;
        break;
      }
    } else {
      // In BootROM upload mode, wait until upload completes AND downloaded app prints expected string
      if (upload_done && captured.find(expect_str) != std::string::npos) {
        passed = true;
        break;
      }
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

  if (passed && captured.find(expect_str) != std::string::npos) {
    std::fprintf(stderr, "\n[fpga_sim] PASS! decoded %zu bytes over 1-bit 8N1 UART in %llu cycles\n",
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
