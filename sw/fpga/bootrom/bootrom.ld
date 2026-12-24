OUTPUT_ARCH("riscv")
ENTRY(_start)

MEMORY {
  BOOTROM (rwx) : ORIGIN = 0x00000000, LENGTH = 16K
}

SECTIONS {
  . = ORIGIN(BOOTROM);

  .text.init : {
    *(.text.init)
  } > BOOTROM

  .text : {
    *(.text .text.*)
  } > BOOTROM

  .rodata : {
    *(.rodata .rodata.*)
    *(.srodata .srodata.*)
  } > BOOTROM

  .data : {
    *(.data .data.*)
    *(.sdata .sdata.*)
  } > BOOTROM

  .bss (NOLOAD) : {
    . = ALIGN(4);
    __bss_start = .;
    *(.bss .bss.*)
    *(.sbss .sbss.*)
    *(COMMON)
    . = ALIGN(4);
    __bss_end = .;
  } > BOOTROM

  . = ALIGN(16);
  __stack_top = ORIGIN(BOOTROM) + LENGTH(BOOTROM);
  ASSERT(__bss_end <= __stack_top - 1024, "Reserve at least 1 KiB for BootROM stack")
}
