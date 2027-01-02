# Sources

Per the first-principles rule (CLAUDE.md, PLAN.md §1): we read the reference
docs and the *ideas* behind prior VMs, but write every line ourselves. This file
logs what informed each piece so encodings and boot facts are auditable.

## A64 instruction encodings (asm/A64.java)

- **ARM Architecture Reference Manual, ARMv8-A (A-profile), A64 Instruction Set.**
  Chapter C6 (A64 Base Instruction Descriptions) and C4 (encoding index).
  - Hint space (NOP/YIELD/WFE/WFI/SEV/SEVL) — C6.2, "HINT". Base `0xD503201F`,
    (CRm:op2) selects the hint.
  - Unconditional branch (immediate) B/BL — C6.2. `imm26 = offset >> 2`,
    PC-relative, signed, ±128 MiB.
  - Unconditional branch (register) BR/RET — C6.2.
  - Wide moves MOVZ/MOVK/MOVN — C6.2. `hw` selects the 16-bit lane (shift hw*16).
  - System register move MRS/MSR — C5.2/C6.2. Fields (L at [21], o0 at [19],
    op1/CRn/CRm/op2); the (op0,op1,CRn,CRm,op2) tuples for the boot registers are
    from the ARM ARM system-register index. Layout solved and checked against the
    two anchors MPIDR_EL1=`0xD53800A0` and HCR_EL2=`0xD51C1100`.
  - ERET, barriers DSB/DMB/ISB — C6.2 (SY option = 0b1111).
  - Load/store unsigned-offset LDR/STR/LDRB/STRB — C6 (imm12 scaled by size).
  - ADD/SUB immediate; MOV(reg)=ORR alias; MOV SP via ADD — C6.
  - Branches B.cond / CBZ/CBNZ / TBZ/TBNZ — C6.2 (imm19/imm14 = offset>>2).
  - Every constant above is pinned in `test/asm/A64Test.java` (61 checks) and
    re-derived from the field layout, not copied from a disassembler.

## Boot / target facts (config.txt, CodeBuffer.LOAD_ADDRESS)

- **Raspberry Pi 4 boot / config.txt docs** — `arm_64bit=1` required for AArch64;
  raw `kernel8.img` loaded at `0x80000`; firmware enters at EL2.
- **BCM2711 ARM Peripherals** — MMIO base `0xFE000000`. AUX mini-UART (UART1)
  register map at `0xFE215000` and its init sequence (enable, 8-bit LCR, clear
  FIFOs, baud divisor, CNTL tx/rx enable), plus GPIO GPFSEL1 ALT5 for GPIO14/15
  and the BCM2711 `GPIO_PUP_PDN_CNTRL_REG0` pull register — all in
  `board/bcm2711/Bcm2711.java`, used by M1 `board/bcm2711/EmitBoot.java`. Baud divisor for
  115200 depends on the pinned core clock and needs on-silicon calibration.

## QEMU `virt` target (board/Board.java, writer/VirtPrelude.java)

- **QEMU `virt` machine memory map** (QEMU documentation, `docs/system/arm/virt.rst`, and observed with
  `-d in_asm`): RAM at `0x4000_0000`, a raw `-kernel` image loaded and entered at `0x4008_0000` at EL1 with the
  MMU off and the DTB address in x0; GICv2 distributor `0x0800_0000`, CPU interface `0x0801_0000`; PL011 UART
  `0x0900_0000` on SPI 1 (INTID 33).
- **ARM PrimeCell UART (PL011) Technical Reference Manual** (ARM DDI 0183) -- DR, FR (RXFE/TXFF), LCR_H, CR,
  IMSC, ICR offsets and bits used by `Uart`'s PL011 path.
- **Virtual I/O Device (VIRTIO) Version 1.x** (OASIS spec) -- §2.1 device status, §2.6 split virtqueues
  (descriptor table, driver/available ring, device/used ring), §4.2.2 the MMIO register layout (version 2), §5.4
  the entropy device (ID 4) -- for `board/virt/VirtioRng.java`. QEMU virt's 32 virtio-mmio transports at
  `0x0A00_0000` + 0x200 each; `virtio-mmio.force-legacy` defaults to true, so runners pass false.
- **ARM ARM, generic timer** -- CNTVCT_EL0 / CNTV_CTL_EL0 / CNTV_TVAL_EL0 encodings (virtual timer, PPI 27);
  under QEMU `-accel hvf` the physical-timer registers are not emulated, so a `virt` image uses the virtual
  timer. Encodings checked against objdump in `test/asm/A64Test.java`.

## Classfile format + bytecode (classfile/ClassFile.java, compiler/BaselineCompiler.java)

- **The Java Virtual Machine Specification (JVMS), Java SE** — §4 ClassFile
  structure and constant pool, fields and method access flags, §4.7.3 the Code
  attribute, and §6 the instruction set. Opcodes lowered so far: nop/return/
  Xreturn, goto, const pushes, local load/store + iinc, add/sub/and,
  i2l/l2i/i2b/i2c, add/sub/mul/and, if/if_icmp branches,
  invokestatic/invokespecial/invokevirtual, new, dup, getfield/putfield,
  aload/astore, newarray, arraylength, array load/store (b/i/l/a), ldc of int
  and String constants (strings interned as byte[] objects), getstatic/putstatic
  (image statics area), lcmp, instanceof/checkcast (Type superclass-chain walk),
  invokeinterface (per-class itables, inline directory search), add/or/xor/shift,
  athrow + try/catch
  with cross-method unwinding (JVMS §2.10/§4.7.3 exception table). The runtime
  on-metal loader (`vm/Loader`) parses classfiles per JVMS §4 and JIT-compiles
  methods with locals/arithmetic/control-flow (matching methods by name+descriptor;
  depth-tracked branch merges). It runs a real `java.base` method
  (`java.lang.Math.max`) extracted from the seed JDK's module image. New code is
  published with DSB+ISB (caches off, so no DC/IC maintenance — ARM ARM cache
  rules). The unwinder
  walks frames using writer-built handler/frame tables (machine-PC ranges);
  callee-saved locals are not restored during the walk (our simplification).
  Static initializers (`<clinit>`) run eagerly at boot via
  a writer-generated init sequence (JVMS §5.5 initialization, simplified to
  closed-world eager order). Class hierarchies use a flattened vtable (superclass
  slots first, overrides in place) — JVMS §5.4.5 overriding, our own
  single-inheritance vtable layout. The parser and lowering are written from the
  spec; the object layout (`objectmodel`), the calling convention, and the
  `magic.Magic` intrinsic set + A64 lowering are ours.

## Zip / jar / DEFLATE (zip/Inflate.java, zip/Huff.java, zip/ZipDir.java, zip/Crc32.java)

- **RFC 1951 — DEFLATE Compressed Data Format Specification version 1.3.** The
  block structure (stored / fixed-Huffman / dynamic-Huffman), the canonical
  Huffman code construction, the length/distance code tables (§3.2.5) and the
  code-length alphabet ordering (§3.2.7). `zip/Inflate` is written from this
  document; it is a streaming, resumable decoder of our own design (mark/rewind
  of the bit position, 32 KiB mirror window), not a port.
- **PKWARE .ZIP File Format Specification (APPNOTE.TXT)** — the End Of Central
  Directory record, the central-directory file header, and the local file header
  layouts `zip/ZipDir` parses. Zip64 and encryption are deliberately unsupported.
- **IEEE 802.3 / ITU-T V.42 CRC-32** — the reflected polynomial `0xEDB88320` and
  the standard `0xCBF43926` check value for `"123456789"`, both pinned in
  `test/hosttest/ZipTest`.
- Cross-validation, not code: `test/hosttest/ZipTest` builds archives with the seed
  JDK's `java.util.zip`/`java.util.jar` writers and compares our reader against
  them byte-for-byte.

## Optimizing compiler (compiler/opt)

- **Cooper, Harvey, Kennedy, "A Simple, Fast Dominance Algorithm"** (Rice University, 2001) -- the iterative
  immediate-dominator computation in `compiler/opt/Dominators.java` (intersect processed predecessors in reverse
  postorder to a fixpoint).
- **JVMS 21 §4.7.16** (`RuntimeInvisibleAnnotations`, `element_value`) -- reading the `@magic.Optimize` pragma in
  `classfile/ClassFile.java`; **JVMS §4.10.1** (type merging at joins, category-2 values as two slots) -- the
  builder's per-slot state and the HI marker in `compiler/opt/SsaBuilder.java`.
- **Cytron et al., "Efficiently Computing Static Single Assignment Form and the Control Dependence Graph"**
  (TOPLAS 1991) -- *concept only*: SSA form itself. The construction here is not theirs (no dominance frontiers):
  a phi per slot at every join, created when the first predecessor finishes, then trivial phis removed.
- **Poletto and Sarkar, "Linear Scan Register Allocation"** (TOPLAS 1999) -- the allocation in
  `compiler/opt/LinearScan.java`: intervals by start, spill the one ending furthest away. The spill-and-rescan loop
  (reload/store temporaries that are never spilled) is the classic iterative rewrite, written here.
- **Briggs, Cooper, Harvey, Simpson, "Practical Improvements to the Construction and Destruction of SSA Form"**
  (SP&E 1998) -- *concept only*: phis become parallel copies on (split) edges, sequentialized with a temporary
  for cycles (`compiler/opt/PhiElim.java`).
- **ARM ARM (DDI 0487), A64 base instructions and the shared pseudocode** (`DecodeBitMasks`, `AddWithCarry`,
  the bitfield moves, `ConditionHolds`) -- the host-test emulator `test/asm/A64Emu.java`, checked against Java's own
  arithmetic by `test/asm/A64EmuTest.java`.
- **Intel SDM Vol. 2 (IDIV, two-operand ADD/IMUL, shift by CL)** and the **System V AMD64 ABI** (argument
  registers, caller-saved set) -- the constraints the test-only x86-64-shaped register file in
  `test/compiler/opt/AllocTest.java` imposes; no x86 code is generated.

## Concepts (not code) referenced

- **Jikes RVM** and **JOE / bare-metal JVM** writeups — *ideas only* for the
  boot-image writer, VM magic (unboxed Address/Word), TIB / object model, and
  baseline compiler shape. No code is ported; those ISAs were IA-32/PPC anyway.
- **Jikes RVM source** (local: `~/git/JOE/rvm/src/org/jikesrvm`, pragmas in `~/git/JOE/common/vmmagic/src/org/vmmagic/pragma`):
  the guide for the memory-frame / precise-GC arc (PLAN.md) -- baseline frame layout, `BuildReferenceMaps`,
  `BaselineGCMapIterator`, yieldpoints, `@Uninterruptible`. Concepts and structure only; every line is written here.
- **Boehm–Demers–Weiser conservative GC** — *concept only* for the conservative
  mark-sweep: scan the stack/registers/statics for anything that looks like a
  heap pointer, no precise stack maps, non-moving. Our collector is written from
  scratch (size-in-status heap walk, free-list reuse).
- **jzlib** (a pure-Java zlib) — *pointer only, no code read or ported.* joe-ng's
  rule is that every line is ours (CLAUDE.md), so `zip/Inflate` is written from
  RFC 1951; jzlib is noted here as a cross-check should a stream ever disagree.
- **JVMS (Java SE 26) 4.10.1 "Verification by Type Checking" and 4.7.4 "The StackMapTable Attribute"** -- the
  rules `classfile/BytecodeVerifier` implements, instruction by instruction. **HotSpot's split verifier
  (`ClassVerifier`)** -- *concept and oracle only, no code read or ported:* where the spec and HotSpot's known
  behaviour differ (an interface target is checked like `Object`; boot-class-path classes are trusted) the
  verifier follows HotSpot, and `test/classfile/VerifyCorpus` compares verdicts with the seed JVM's own verifier
  on mutated classes.
- **JVMS 4.10.2 "Verification by Type Inference"** -- the data-flow verifier for classes older than version 50
  (`BytecodeVerifier`'s inference mode). **OpenJDK 26 `java.base/share/native/libverify/check_code.c`** (HotSpot's
  old verifier) and **`hotspot/share/classfile/stackMapTable.cpp`** -- *READ, for behaviour; no code copied.* The
  spec does not say what two reference types merge to, nor which StackMapTable faults stop HotSpot from failing
  over to inference at version 50, and mutation testing showed verdicts differing on exactly those points. Three
  things were taken from reading: `merge_fullinfo_types`'s rules (nearest common superclass, an interface as
  `Object`, an array of primitives as an `Object` of one dimension fewer, `Cloneable`/`Serializable`), that the
  old verifier refuses frame-independent faults in unreached code, and `StackMapReader`'s order of checks (which
  faults are a thrown `ClassFormatError` and which are recorded). The Java here was written from those rules.
- **JVMS 4.10.1.8 "Type Checking for protected Members"** and the final rules of 4.10 / 5.3.5 -- the verifier's
  protected check and the two class-level final checks. **OpenJDK 26 `hotspot/share/classfile/verifier.cpp`**
  (`is_protected_access` and its three callers), **`classFileParser.cpp`** (`check_super_class_access`,
  `check_final_method_override`) and **`libverify/check_code.c`** (`set_protected`) -- *READ, for behaviour; no
  code copied.* Taken from reading: where the member is looked for (the named class, then up its superclasses);
  that the type checker counts the class itself among its superclasses and the old verifier does not; the array
  `clone()` exemption; that the old verifier refuses a protected superclass constructor on any new object; that a
  final method is overridden only when the subclass could access it; and that both final rules throw
  `IncompatibleClassChangeError`, not `VerifyError`. `test/classfile/VerifyAccess` checks each against the seed JVM.
- **Sealed classes, supertype access and subroutines (2026-12-21).** **OpenJDK 26
  `hotspot/share/classfile/classFileParser.cpp`** (`check_super_class_access`, `check_super_interface_access`,
  the `PermittedSubclasses` parse), **`hotspot/share/oops/instanceKlass.cpp`** (`has_as_permitted_subclass`,
  `is_sealed`) and **`java.base/share/native/libverify/check_code.c`** (the `jsr`/`ret` handling:
  `update_registers`, `merge_into_successors`, `merge_into_one_successor`, `merge_registers`) -- *READ, for
  behaviour; no code copied.* JVMS 4.10.2.5 for subroutines, 4.7.31 for `PermittedSubclasses`, 5.4.4 for class
  access.
- **USB memory stick as the boot device (2026-12-27).** **xHCI 1.2** (Intel, "eXtensible Host Controller
  Interface for USB") sections 4.2, 4.3, 4.6, 4.9, 4.11, 5.3-5.6, 6.2, 6.4 -- `board.usb.Xhci`. **USB 2.0** chapter
  9 and **USB 3.2** 9.6.7 -- `board.usb.UsbDevice`. **USB 2.0** sections 11.23.2.1 and 11.24.2 (hub descriptor,
  hub class requests, port status) and **xHCI 1.2** 6.2.2 and 8.3 (hub and route-string fields of the slot
  context) -- `board.usb.UsbHub`; resetting a port again when it comes out disabled follows **Linux
  `drivers/usb/core/hub.c`** (`hub_port_reset`, `hub_port_wait_reset`), *recalled, not re-read*. Interrupts: **xHCI 1.2** 4.17 and 5.5.2 (interrupters, IMAN, IMOD);
  **QEMU `hw/arm/virt.c` and `hw/pci-host/gpex.c`** (INTx to SPI 3..6), **Linux v6.6 `bcm2711.dtsi`** (pcie0's
  interrupt-map: INTA = SPI 143) and `drivers/usb/host/xhci.c` (the 40 us moderation value), *numbers
  recalled from those files, not re-read this session; the two interrupt numbers were confirmed by the interrupt
  arriving on each board. No code copied*. **USB Mass Storage Class, Bulk-Only Transport 1.0** and the
  SCSI command blocks of SPC/SBC -- `board.usb.UsbStorage`. **PCI Local Bus 3.0** section 6 and **PCI Express
  Base** 7.2.2 (ECAM) -- `board.pci.Pci`. **QEMU `hw/arm/virt.c`** (the virt memory map: ECAM, the 32-bit PCI
  window) -- `board.virt.VirtUsb`. **Linux v6.6 `drivers/pci/controller/pcie-brcmstb.c`**,
  **`arch/arm/boot/dts/broadcom/bcm2711.dtsi`** and **`drivers/reset/reset-raspberrypi.c`** -- *READ, for the
  BCM2711 bridge's register offsets, bring-up order and delays, the outbound range, and the firmware tag that
  loads the VL805's code; no code copied.* The Java in `board.bcm2711.BrcmPcie` and `PiUsb` was written from
  those facts. Not taken: MSI, spread-spectrum clocking, the DT-driven window sizing (one fixed 1 GiB inbound
  window here).
- **Thin locks (2026-12-29).** Bacon, Konuru, Murthy, Serrano, *Thin Locks: Featherweight Synchronization for
  Java* (PLDI 1998) -- the idea: owner and recursion count in spare header bits, taken by compare-and-swap, a
  full monitor only on contention. **Jikes RVM `ThinLock`** and **HotSpot's lightweight locking**
  (`LightweightSynchronizer`) -- *concepts only: that the owner's release must be a swap for a contender to
  inflate a lock it does not own.* The code in `vm.VMScheduler` is ours; the lost wakeup it first had is too.
- **Doubles in floating-point registers (2026-12-31).** ARM ARM C7.2 (FP data-processing, `FMOV` register form)
  and C6.2 (`LDR`/`STR` SIMD&FP, unsigned offset) for `fmovDD`, `ldrd`, `strd`; the words in `A64Test` are
  llvm-mc's. **HotSpot's AArch64 register definition** (`aarch64.ad`: every v register save-on-call for compiled
  code) -- *concept only: no callee-saved floating-point register, so no prologue saves one and no unwinder
  restores one.* The boundary pass (`compiler.opt.FpLegal`) is ours.
- **Direct floating-point loads, stores and constants (2027-01-01).** ARM ARM C6.2 (`LDR`/`STR` SIMD&FP,
  32-bit form), C7.2 (`FMOV` scalar immediate) and the shared pseudocode `VFPExpandImm` for which values have
  an imm8; the words in `A64Test` are llvm-mc's.
- **If-conversion (2027-01-01).** ARM ARM C6.2 (`CSEL`), C7.2 (`FCSEL`, and `FCMP`'s NZCV for an unordered
  pair -- 0011 -- which is what decides the condition per `cmpl`/`cmpg` family). **HotSpot C2's `PhaseIdealLoop`
  conditional-move conversion (`ConditionalMoveLimit`)** and LLVM's early if-conversion -- *concepts only: the
  triangle and diamond shapes, and a small bound on what is speculated when there is no profile.* The pass
  (`compiler.opt.IfConvert`) is ours.
- **Lock elision (2027-01-01).** Choi, Gupta, Serrano, Sreedhar, Midkiff, *Escape Analysis for Java* (OOPSLA
  1999) and **HotSpot C2's escape analysis with `EliminateLocks`** -- *concepts only: a monitor on an object
  no other thread can reach is unobservable, and a callee is summarised by whether its receiver escapes.* Ours
  is far smaller (flow-insensitive, receivers only, no scalar replacement); `compiler.opt.Escape` is ours.
