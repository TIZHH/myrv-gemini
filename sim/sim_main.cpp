#include <verilated.h>
#include <verilated_fst_c.h>
#include "VMyRvSocTop.h"

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <fstream>
#include <iostream>
#include <poll.h>
#include <string>
#include <unistd.h>
#include <vector>

static constexpr uint32_t RAM_BASE   = 0x80000000u;
static constexpr uint32_t RAM_SIZE   = 16u * 1024u * 1024u; // 16 MB
static constexpr uint32_t UART_TX    = 0x10000000u;
static constexpr uint32_t UART_LSR   = 0x10000005u; // NS16550 LSR (bit0=DR, bit5..6=TX empty 0x60)

struct SimConfig {
  std::string bin_path;
  std::string trace_path;
  std::string commit_log_path;
  std::string uart_input;
  uint32_t tohost_addr = 0;
  uint64_t max_cycles  = 2000000;
  uint32_t mem_latency = 0; // 0 = combinational (same-cycle), >=1 = registered multi-cycle latency
  bool quiet_uart      = false;
  bool interactive     = false;
};

struct Memory {
  std::vector<uint8_t> ram;
  std::deque<uint8_t>  uart_rx;

  Memory() : ram(RAM_SIZE, 0) {}

  void push_uart_rx(const std::string& s) {
    for (size_t i = 0; i < s.size(); ++i) {
      if (s[i] == '\\' && i + 1 < s.size() && s[i + 1] == 'n') {
        uart_rx.push_back('\n');
        ++i;
      } else {
        uart_rx.push_back(static_cast<uint8_t>(s[i]));
      }
    }
  }

  void poll_stdin() {
    struct pollfd pfd;
    pfd.fd     = STDIN_FILENO;
    pfd.events = POLLIN;
    while (poll(&pfd, 1, 0) > 0 && (pfd.revents & POLLIN)) {
      uint8_t ch = 0;
      ssize_t n  = read(STDIN_FILENO, &ch, 1);
      if (n == 1) {
        uart_rx.push_back(ch);
      } else {
        break;
      }
    }
  }

  bool load_bin(const std::string& path) {
    std::ifstream f(path, std::ios::binary | std::ios::ate);
    if (!f) {
      std::fprintf(stderr, "[sim] ERROR: cannot open binary '%s'\n", path.c_str());
      return false;
    }
    std::streamsize sz = f.tellg();
    if (sz < 0 || static_cast<uint64_t>(sz) > RAM_SIZE) {
      std::fprintf(stderr, "[sim] ERROR: binary too large (%lld bytes)\n", (long long)sz);
      return false;
    }
    f.seekg(0, std::ios::beg);
    if (!f.read(reinterpret_cast<char*>(ram.data()), sz)) {
      std::fprintf(stderr, "[sim] ERROR: failed to read binary '%s'\n", path.c_str());
      return false;
    }
    return true;
  }

  uint32_t read_word(uint32_t addr) const {
    uint32_t aligned = addr & ~0x3u;
    if (aligned >= RAM_BASE && (aligned - RAM_BASE + 4) <= RAM_SIZE) {
      uint32_t off = aligned - RAM_BASE;
      return static_cast<uint32_t>(ram[off]) |
             (static_cast<uint32_t>(ram[off + 1]) << 8) |
             (static_cast<uint32_t>(ram[off + 2]) << 16) |
             (static_cast<uint32_t>(ram[off + 3]) << 24);
    }
    if (aligned == UART_TX) {
      // RBR at byte offset 0 (0x10000000): peek oldest RX byte (popped on commit)
      return uart_rx.empty() ? 0u : static_cast<uint32_t>(uart_rx.front());
    }
    if (aligned == 0x10000004u) {
      // LSR at byte offset 1 (0x10000005): bit 0 = Data Ready, bits 5..6 = TX Empty (0x60)
      uint32_t lsr = 0x60u | (uart_rx.empty() ? 0x00u : 0x01u);
      return lsr << 8;
    }
    return 0;
  }

  void on_read_commit(uint32_t addr) {
    if ((addr & ~0x3u) == UART_TX && !uart_rx.empty()) {
      uart_rx.pop_front();
    }
  }

  // Returns true if tohost was written with a non-zero value
  bool write_word(uint32_t addr, uint32_t wdata, uint8_t wmask,
                  uint32_t tohost_addr, bool quiet_uart, uint32_t& tohost_val) {
    uint32_t aligned = addr & ~0x3u;
    if (aligned == UART_TX && (wmask & 0x1u)) {
      char ch = static_cast<char>(wdata & 0xFFu);
      if (!quiet_uart) {
        std::fputc(ch, stdout);
        std::fflush(stdout);
      }
      return false;
    }
    if (aligned >= RAM_BASE && (aligned - RAM_BASE + 4) <= RAM_SIZE) {
      uint32_t off = aligned - RAM_BASE;
      for (int b = 0; b < 4; ++b) {
        if ((wmask >> b) & 1u) {
          ram[off + b] = static_cast<uint8_t>((wdata >> (8 * b)) & 0xFFu);
        }
      }
      if (tohost_addr != 0 && aligned == (tohost_addr & ~0x3u)) {
        uint32_t v = read_word(aligned);
        if (v != 0) {
          tohost_val = v;
          return true;
        }
      }
    }
    return false;
  }
};

struct PendingBusOp {
  bool     active   = false;
  bool     is_write = false;
  uint32_t addr     = 0;
  uint32_t wdata    = 0;
  uint8_t  wmask    = 0;
  uint32_t wait_cnt = 0;
};

static bool parse_args(int argc, char** argv, SimConfig& cfg) {
  for (int i = 1; i < argc; ++i) {
    std::string a = argv[i];
    auto need_next = [&](const char* opt) -> const char* {
      if (i + 1 >= argc) {
        std::fprintf(stderr, "[sim] ERROR: missing value for %s\n", opt);
        std::exit(2);
      }
      return argv[++i];
    };
    if (a == "--bin") {
      cfg.bin_path = need_next("--bin");
    } else if (a == "--trace") {
      cfg.trace_path = need_next("--trace");
    } else if (a == "--commit-log") {
      cfg.commit_log_path = need_next("--commit-log");
    } else if (a == "--tohost-addr") {
      cfg.tohost_addr = static_cast<uint32_t>(std::stoul(need_next("--tohost-addr"), nullptr, 0));
    } else if (a == "--max-cycles") {
      cfg.max_cycles = std::stoull(need_next("--max-cycles"), nullptr, 0);
    } else if (a == "--mem-latency") {
      cfg.mem_latency = static_cast<uint32_t>(std::stoul(need_next("--mem-latency"), nullptr, 0));
    } else if (a == "--quiet-uart") {
      cfg.quiet_uart = true;
    } else if (a == "--uart-input") {
      cfg.uart_input = need_next("--uart-input");
    } else if (a == "--interactive") {
      cfg.interactive = true;
    } else if (a[0] != '-' && cfg.bin_path.empty()) {
      cfg.bin_path = a;
    } else {
      std::fprintf(stderr, "[sim] Unknown option: %s\n", a.c_str());
      return false;
    }
  }
  if (cfg.bin_path.empty()) {
    std::fprintf(stderr, "Usage: %s --bin <prog.bin> [--tohost-addr 0x...] [--commit-log out.log] [--trace out.fst] [--mem-latency N] [--max-cycles N]\n", argv[0]);
    return false;
  }
  return true;
}

int main(int argc, char** argv) {
  Verilated::commandArgs(argc, argv);

  SimConfig cfg;
  if (!parse_args(argc, argv, cfg)) return 2;

  Memory mem;
  if (!mem.load_bin(cfg.bin_path)) return 2;
  if (!cfg.uart_input.empty()) mem.push_uart_rx(cfg.uart_input);

  std::FILE* commit_fp = nullptr;
  if (!cfg.commit_log_path.empty()) {
    commit_fp = std::fopen(cfg.commit_log_path.c_str(), "w");
    if (!commit_fp) {
      std::fprintf(stderr, "[sim] ERROR: cannot open commit log '%s'\n", cfg.commit_log_path.c_str());
      return 2;
    }
  }

  auto* top = new VMyRvSocTop;
  VerilatedFstC* tfp = nullptr;
  if (!cfg.trace_path.empty()) {
    Verilated::traceEverOn(true);
    tfp = new VerilatedFstC;
    top->trace(tfp, 99);
    tfp->open(cfg.trace_path.c_str());
  }

  uint64_t sim_time = 0;
  auto dump_wave = [&]() {
    if (tfp) tfp->dump(sim_time);
    sim_time++;
  };

  // Initialize inputs
  top->clock = 0;
  top->reset = 1;
  top->io_imem_reqReady       = 0;
  top->io_imem_respValid      = 0;
  top->io_imem_respData       = 0;
  top->io_imem_respData1      = 0;
  top->io_imem_respSlot1Valid = 0;
  top->io_dmem_reqReady       = 0;
  top->io_dmem_respValid      = 0;
  top->io_dmem_respRdata      = 0;

  // Hold reset for 4 cycles
  for (int r = 0; r < 4; ++r) {
    top->clock = 0;
    top->eval();
    dump_wave();
    top->clock = 1;
    top->eval();
    dump_wave();
  }
  top->reset = 0;

  PendingBusOp imem_op;
  PendingBusOp dmem_op;

  // Registered responses for latency >= 1 mode
  bool     imem_resp_v   = false;
  uint32_t imem_resp_d   = 0;
  uint32_t imem_resp_d1  = 0;
  bool     imem_resp_s1v = false;
  bool     dmem_resp_v   = false;
  uint32_t dmem_resp_d   = 0;

  bool     halted     = false;
  uint32_t tohost_val = 0;
  uint64_t cycles     = 0;
  uint64_t retired    = 0;

  auto record_commits = [&]() {
    if (top->io_dbg_valid) {
      retired++;
      if (commit_fp) {
        if (top->io_dbg_rdWen && top->io_dbg_rdAddr != 0) {
          std::fprintf(commit_fp, "0x%08x 0x%08x x%u 0x%08x\n",
                       top->io_dbg_pc, top->io_dbg_inst,
                       static_cast<unsigned>(top->io_dbg_rdAddr),
                       top->io_dbg_rdData);
        } else {
          std::fprintf(commit_fp, "0x%08x 0x%08x\n",
                       top->io_dbg_pc, top->io_dbg_inst);
        }
      }
    }
    if (top->io_dbg_valid1) {
      retired++;
      if (commit_fp) {
        if (top->io_dbg_rdWen1 && top->io_dbg_rdAddr1 != 0) {
          std::fprintf(commit_fp, "0x%08x 0x%08x x%u 0x%08x\n",
                       top->io_dbg_pc1, top->io_dbg_inst1,
                       static_cast<unsigned>(top->io_dbg_rdAddr1),
                       top->io_dbg_rdData1);
        } else {
          std::fprintf(commit_fp, "0x%08x 0x%08x\n",
                       top->io_dbg_pc1, top->io_dbg_inst1);
        }
      }
    }
  };

  for (cycles = 0; cycles < cfg.max_cycles && !halted; ++cycles) {
    if (cfg.interactive && ((cycles & 1023u) == 0u)) {
      mem.poll_stdin();
    }
    top->clock = 0;

    if (cfg.mem_latency == 0) {
      // Combinational (0-cycle) memory response mode:
      top->io_imem_reqReady       = 1;
      top->io_dmem_reqReady       = 1;
      top->io_imem_respValid      = 0;
      top->io_imem_respSlot1Valid = 0;
      top->io_dmem_respValid      = 0;
      top->eval();

      // Combinational settle (2 passes handles both single-cycle IMEM->DMEM and pipelined DMEM->IMEM)
      for (int iter = 0; iter < 2; ++iter) {
        if (top->io_imem_reqValid) {
          top->io_imem_respValid      = 1;
          top->io_imem_respData       = mem.read_word(top->io_imem_reqAddr);
          top->io_imem_respData1      = mem.read_word(top->io_imem_reqAddr + 4u);
          top->io_imem_respSlot1Valid = 1;
        } else {
          top->io_imem_respValid      = 0;
          top->io_imem_respData       = 0;
          top->io_imem_respData1      = 0;
          top->io_imem_respSlot1Valid = 0;
        }
        if (top->io_dmem_reqValid) {
          top->io_dmem_respValid = 1;
          top->io_dmem_respRdata = top->io_dmem_reqWrite ? 0u : mem.read_word(top->io_dmem_reqAddr);
        } else {
          top->io_dmem_respValid = 0;
          top->io_dmem_respRdata = 0;
        }
        top->eval();
      }
    } else {
      // Registered multi-cycle memory latency mode (latency >= 1)
      top->io_imem_reqReady       = !imem_op.active;
      top->io_imem_respValid      = imem_resp_v;
      top->io_imem_respData       = imem_resp_d;
      top->io_imem_respData1      = imem_resp_d1;
      top->io_imem_respSlot1Valid = imem_resp_s1v;

      top->io_dmem_reqReady  = !dmem_op.active;
      top->io_dmem_respValid = dmem_resp_v;
      top->io_dmem_respRdata = dmem_resp_d;
      top->eval();
    }

    dump_wave();

    // Sample commit debug trace right before posedge clock (up to 2 commits/cycle)
    record_commits();

    // Commit memory side effects / advance latency state machines on posedge
    if (cfg.mem_latency == 0) {
      if (top->io_dmem_reqValid) {
        if (top->io_dmem_reqWrite) {
          if (mem.write_word(top->io_dmem_reqAddr, top->io_dmem_reqWdata,
                             static_cast<uint8_t>(top->io_dmem_reqWmask),
                             cfg.tohost_addr, cfg.quiet_uart, tohost_val)) {
            halted = true;
          }
        } else {
          mem.on_read_commit(top->io_dmem_reqAddr);
        }
      }
    } else {
      imem_resp_v   = false;
      imem_resp_s1v = false;
      dmem_resp_v   = false;

      // Accept new IMEM request
      if (!imem_op.active && top->io_imem_reqValid && top->io_imem_reqReady) {
        imem_op.active   = true;
        imem_op.addr     = top->io_imem_reqAddr;
        imem_op.wait_cnt = cfg.mem_latency;
      }
      if (imem_op.active) {
        if (imem_op.wait_cnt <= 1) {
          imem_resp_v    = true;
          imem_resp_d    = mem.read_word(imem_op.addr);
          imem_resp_d1   = mem.read_word(imem_op.addr + 4u);
          imem_resp_s1v  = true;
          imem_op.active = false;
        } else {
          imem_op.wait_cnt--;
        }
      }

      // Accept new DMEM request
      if (!dmem_op.active && top->io_dmem_reqValid && top->io_dmem_reqReady) {
        dmem_op.active   = true;
        dmem_op.is_write = top->io_dmem_reqWrite;
        dmem_op.addr     = top->io_dmem_reqAddr;
        dmem_op.wdata    = top->io_dmem_reqWdata;
        dmem_op.wmask    = static_cast<uint8_t>(top->io_dmem_reqWmask);
        // Uncached MMIO UART/tohost completes in 1 cycle; RAM obeys mem_latency
        bool is_mmio = (dmem_op.addr < RAM_BASE);
        dmem_op.wait_cnt = is_mmio ? 1u : cfg.mem_latency;
      }
      if (dmem_op.active) {
        if (dmem_op.wait_cnt <= 1) {
          dmem_resp_v = true;
          if (dmem_op.is_write) {
            dmem_resp_d = 0;
            if (mem.write_word(dmem_op.addr, dmem_op.wdata, dmem_op.wmask,
                               cfg.tohost_addr, cfg.quiet_uart, tohost_val)) {
              halted = true;
            }
          } else {
            dmem_resp_d = mem.read_word(dmem_op.addr);
            mem.on_read_commit(dmem_op.addr);
          }
          dmem_op.active = false;
        } else {
          dmem_op.wait_cnt--;
        }
      }
    }

    // Rising clock edge
    top->clock = 1;
    top->eval();
    dump_wave();

    if (halted) {
      cycles++; // count the cycle that wrote tohost
      // Drain 2 extra cycles so the tohost store retires cleanly in WB for pipelined DiffTest
      for (int drain = 0; drain < 2; ++drain) {
        cycles++;
        top->clock = 0;
        if (cfg.mem_latency == 0) {
          top->io_imem_reqReady  = 1;
          top->io_dmem_reqReady  = 1;
          top->io_imem_respValid = top->io_imem_reqValid ? 1 : 0;
          top->io_imem_respData  = top->io_imem_reqValid ? mem.read_word(top->io_imem_reqAddr) : 0;
          top->io_dmem_respValid = top->io_dmem_reqValid ? 1 : 0;
          top->io_dmem_respRdata = 0;
        } else {
          top->io_imem_reqReady  = 0;
          top->io_imem_respValid = 0;
          top->io_dmem_reqReady  = 0;
          top->io_dmem_respValid = dmem_resp_v;
          top->io_dmem_respRdata = 0;
          dmem_resp_v = false;
        }
        top->eval();
        dump_wave();
        record_commits();
        top->clock = 1;
        top->eval();
        dump_wave();
      }
      break;
    }
  }

  if (commit_fp) std::fclose(commit_fp);
  if (tfp) {
    tfp->close();
    delete tfp;
  }
  delete top;

  double ipc = (cycles > 0) ? (static_cast<double>(retired) / static_cast<double>(cycles)) : 0.0;

  if (cfg.tohost_addr == 0) {
    // Phase 0 smoke mode (no tohost halt expected)
    std::fprintf(stderr, "[sim] Finished %llu cycles, retired=%llu, IPC=%.3f\n",
                 (unsigned long long)cycles, (unsigned long long)retired, ipc);
    return 0;
  }

  if (!halted) {
    std::fprintf(stderr, "[sim] TIMEOUT after %llu cycles (retired=%llu)\n",
                 (unsigned long long)cycles, (unsigned long long)retired);
    return 1;
  }

  if (tohost_val == 1) {
    std::fprintf(stderr, "[sim] PASS (tohost=1) | cycles=%llu retired=%llu IPC=%.3f\n",
                 (unsigned long long)cycles, (unsigned long long)retired, ipc);
    return 0;
  } else {
    std::fprintf(stderr, "[sim] FAIL (tohost=0x%08x, test#%u) | cycles=%llu retired=%llu\n",
                 tohost_val, tohost_val >> 1,
                 (unsigned long long)cycles, (unsigned long long)retired);
    return 1;
  }
}
