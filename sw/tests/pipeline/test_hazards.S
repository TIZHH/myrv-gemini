#include "../rv32i/test_macros.h"

TEST_HEADER
    # ------------------------------------------------------------
    # 1. Back-to-back EX->EX forwarding chain
    # ------------------------------------------------------------
    li   t0, 1
    add  t0, t0, t0   # 2
    add  t0, t0, t0   # 4
    add  t0, t0, t0   # 8
    addi t0, t0, 5    # 13
    EXPECT_EQ(t0, 13, 1)

    # ------------------------------------------------------------
    # 2. Priority check: MEM vs WB writing same register (MEM must win)
    # ------------------------------------------------------------
    li   t1, 100      # reaches WB when 'add' is in EX
    li   t1, 200      # reaches MEM when 'add' is in EX (newer!)
    addi t2, t1, 7    # must read 200, not 100
    EXPECT_EQ(t2, 207, 2)

    # ------------------------------------------------------------
    # 3. WB -> ID internal RegFile bypass (2-instruction separation)
    # ------------------------------------------------------------
    li   t3, 0x1234
    nop
    nop
    addi t4, t3, 1
    EXPECT_EQ(t4, 0x1235, 3)

    # ------------------------------------------------------------
    # 4. x0 forwarding trap (writing to x0 must never forward non-zero)
    # ------------------------------------------------------------
    addi x0, x0, 99
    addi t0, x0, 5
    EXPECT_EQ(t0, 5, 4)

    # ------------------------------------------------------------
    # 5. Load-Use hazards: ALU, Store data, Store base, Branch
    # ------------------------------------------------------------
    la   s0, scratch
    li   t0, 0x11223344
    sw   t0, 0(s0)

    # Load -> immediate ALU use (rs1 and rs2)
    lw   t1, 0(s0)
    addi t2, t1, 1
    EXPECT_EQ(t2, 0x11223345, 5)

    # Load -> immediate Store data (rs2)
    lw   t1, 0(s0)
    sw   t1, 4(s0)
    lw   t2, 4(s0)
    EXPECT_EQ(t2, 0x11223344, 6)

    # Load -> immediate Store base address (rs1)
    la   t0, scratch
    addi t0, t0, 8
    sw   t0, 4(s0)
    li   t3, 0x55667788
    lw   t1, 4(s0)
    sw   t3, 0(t1)
    lw   t2, 8(s0)
    EXPECT_EQ(t2, 0x55667788, 7)

    # Load -> immediate Branch compare
    li   t0, 77
    sw   t0, 0(s0)
    li   t3, 77
    lw   t1, 0(s0)
    beq  t1, t3, 1f
    TEST_FAIL(8)
1:

    # ------------------------------------------------------------
    # 6. Branch / Jump flush safety (wrong-path instructions must not commit)
    # ------------------------------------------------------------
    li   s1, 0xaaaa
    beq  x0, x0, skip_poison
    li   s1, 0xbad1        # must be flushed!
    sw   s1, 0(s0)         # must be flushed!
skip_poison:
    EXPECT_EQ(s1, 0xaaaa, 9)
    lw   t2, 0(s0)
    EXPECT_EQ(t2, 77, 10)

    # ------------------------------------------------------------
    # 7. JAL link register immediate forwarding (MEM->EX pc4 forward!)
    # ------------------------------------------------------------
    jal  ra, check_ra_fwd
ret_addr_expected:
    EXPECT_EQ(a0, 0, 11)

    # ------------------------------------------------------------
    # 8. Load -> immediate JALR target
    # ------------------------------------------------------------
    la   t0, jalr_ok
    sw   t0, 12(s0)
    lw   t1, 12(s0)
    jalr x0, t1, 0
    TEST_FAIL(12)

jalr_ok:
    TEST_PASS

check_ra_fwd:
    # Immediately use ra produced by JAL in previous cycle!
    la   t0, ret_addr_expected
    sub  a0, ra, t0
    jalr x0, ra, 0

.section .data
.align 4
scratch:
    .word 0, 0, 0, 0
