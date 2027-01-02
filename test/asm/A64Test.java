/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-07-18
 */
package asm;

import harness.T;

import java.util.List;

/**
 * Bit-for-bit encoding tests against known-good A64 words from the ARM
 * Architecture Reference Manual (ARMv8-A), via the dependency-free {@link T}
 * harness. A single wrong bit here corrupts memory or hangs the board invisibly
 * (PLAN.md §6), so every encoding the writer/compiler relies on must appear below.
 *
 * Run: {@code java asm.A64Test}
 */
public final class A64Test
{

    public static void main(String[] args)
    {
        // ---- hints (C6.2, HINT space) --------------------------------------
        T.eqWord("NOP",  0xD503201F, A64.nop());
        T.eqWord("YIELD",0xD503203F, A64.yield());
        T.eqWord("WFE",  0xD503205F, A64.wfe());
        T.eqWord("WFI",  0xD503207F, A64.wfi());
        T.eqWord("SEV",  0xD503209F, A64.sev());
        T.eqWord("SEVL", 0xD50320BF, A64.sevl());

        // ---- unconditional branch (immediate) ------------------------------
        T.eqWord("B .",     0x14000000, A64.b(0));      // branch to self
        T.eqWord("B .-4",   0x17FFFFFF, A64.b(-4));     // spin: back one instruction
        T.eqWord("B .+4",   0x14000001, A64.b(4));
        T.eqWord("B .+256", 0x14000040, A64.b(256));
        T.eqWord("BL .",    0x94000000, A64.bl(0));
        T.eqWord("BL .-4",  0x97FFFFFF, A64.bl(-4));

        // ---- branch/return (register) --------------------------------------
        T.eqWord("RET (x30)", 0xD65F03C0, A64.ret());
        T.eqWord("RET x0",    0xD65F0000, A64.ret(0));
        T.eqWord("BR x1",     0xD61F0020, A64.br(1));
        T.eqWord("BLR x16",   0xD63F0200, A64.blr(16));

        // ---- wide moves (64-bit) -------------------------------------------
        T.eqWord("MOVZ x0,#0",        0xD2800000, A64.movz(0, 0, 0));
        T.eqWord("MOVZ x0,#1",        0xD2800020, A64.movz(0, 1, 0));
        T.eqWord("MOVZ x0,#0xFFFF",   0xD29FFFE0, A64.movz(0, 0xFFFF, 0));
        T.eqWord("MOVZ x1,#1,LSL#16", 0xD2A00021, A64.movz(1, 1, 1));
        T.eqWord("MOVK x0,#1,LSL#48", 0xF2E00020, A64.movk(0, 1, 3));
        T.eqWord("MOVN x0,#0",        0x92800000, A64.movn(0, 0, 0));
        T.eqWord("MOVN x16,#0 (Enc)", 0x92800010, asm.A64Enc.movn(16, 0, 0));
        T.eqWord("MOVN x3,#5,LSL16 (Enc = A64)", A64.movn(3, 5, 1), asm.A64Enc.movn(3, 5, 1));

        // ---- loadImm64 composition -----------------------------------------
        // 0x80000 = 0x0008_0000 -> MOVZ x0,#0x8,LSL#16 (single word).
        int[] ld = A64.loadImm64(0, 0x80000L);
        T.eq("loadImm64(0x80000).size==1", 1, ld.length);
        T.eqWord("loadImm64(0x80000)[0]", 0xD2A00100, ld[0]);
        // 0 -> single MOVZ #0.
        T.eq("loadImm64(0).size==1", 1, A64.loadImm64(3, 0).length);
        T.eqWord("loadImm64(0)[0]", 0xD2800003, A64.loadImm64(3, 0)[0]);
        // full 64-bit value touches all four lanes.
        T.eq("loadImm64(0x1122...).size==4", 4, A64.loadImm64(0, 0x1122_3344_5566_7788L).length);

        // ---- little-endian serialization -----------------------------------
        byte[] b = A64.wordsToLittleEndian(new int[] {0xD503205F, 0x17FFFFFF});
        T.eqBytes("spin loop bytes",
                  new byte[] {0x5F, 0x20, 0x03, (byte) 0xD5, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x17},
                  b);

        // ---- system register moves (MRS/MSR) -------------------------------
        T.eqWord("MRS x0,MPIDR_EL1", 0xD53800A0, A64.mrs(0, A64.MPIDR_EL1));
        T.eqWord("MRS x0,CurrentEL", 0xD5384240, A64.mrs(0, A64.CurrentEL));   // S3_0_C4_C2_2 (op2=2)
        T.eqWord("MSR HCR_EL2,x0",   0xD51C1100, A64.msr(A64.HCR_EL2, 0));
        T.eqWord("MSR SCTLR_EL1,x0", 0xD5181000, A64.msr(A64.SCTLR_EL1, 0));
        T.eqWord("MSR CPACR_EL1,x0", 0xD5181040, A64.msr(A64.CPACR_EL1, 0));
        T.eqWord("ERET",             0xD69F03E0, A64.eret());
        T.eqWord("HVC #0",           0xD4000002, asm.A64Enc.hvc0());
        T.eqWord("TLBI VMALLE1",     0xD508871F, asm.A64Enc.tlbiVmalle1());     // ARM ARM: SYS #0, C8, C7, #0
        T.eqWord("TLBI VMALLE1IS",   0xD508831F, asm.A64Enc.tlbiVmalle1is());   // ARM ARM: SYS #0, C8, C3, #0
        // generic timer: physical (the Pi) and virtual (QEMU virt) -- ARM ARM D23.8 encodings, as objdump prints them
        T.eqWord("MRS x0,CNTPCT_EL0",    0xD53BE020, asm.A64Enc.mrs(0, asm.A64Enc.CNTPCT_EL0));
        T.eqWord("MSR CNTP_CTL_EL0,x0",  0xD51BE220, asm.A64Enc.msr(asm.A64Enc.CNTP_CTL_EL0, 0));
        T.eqWord("MSR CNTP_TVAL_EL0,x0", 0xD51BE200, asm.A64Enc.msr(asm.A64Enc.CNTP_TVAL_EL0, 0));
        T.eqWord("MRS x0,CNTVCT_EL0",    0xD53BE040, asm.A64Enc.mrs(0, asm.A64Enc.CNTVCT_EL0));
        T.eqWord("MSR CNTV_CTL_EL0,x0",  0xD51BE320, asm.A64Enc.msr(asm.A64Enc.CNTV_CTL_EL0, 0));
        T.eqWord("MRS x0,CNTV_CTL_EL0",  0xD53BE320, asm.A64Enc.mrs(0, asm.A64Enc.CNTV_CTL_EL0));
        T.eqWord("MSR CNTV_TVAL_EL0,x0", 0xD51BE300, asm.A64Enc.msr(asm.A64Enc.CNTV_TVAL_EL0, 0));
        // TPIDR_EL1, S3_0_C13_C0_4: the running task's stack limit (vm.StackGuard) -- llvm-mc's encodings
        T.eqWord("MRS x16,TPIDR_EL1",    0xD538D090, asm.A64Enc.mrs(16, asm.A64Enc.TPIDR_EL1));
        T.eqWord("MSR TPIDR_EL1,x3",     0xD518D083, asm.A64Enc.msr(asm.A64Enc.TPIDR_EL1, 3));
        // TPIDR_EL0, S3_3_C13_C0_2: the running task's id + 1 (thin locks) -- llvm-mc's encodings
        T.eqWord("MRS x16,TPIDR_EL0",    0xD53BD050, asm.A64Enc.mrs(16, asm.A64Enc.TPIDR_EL0));
        T.eqWord("MSR TPIDR_EL0,x3",     0xD51BD043, asm.A64Enc.msr(asm.A64Enc.TPIDR_EL0, 3));
        // performance monitors (vm.Pmu) and MDCR_EL2 (the EL2 drop) -- llvm-mc's encodings
        T.eqWord("MSR MDCR_EL2,x6",       0xD51C1126, asm.A64Enc.msr(asm.A64Enc.MDCR_EL2, 6));
        T.eqWord("MRS x6,PMCR_EL0",       0xD53B9C06, asm.A64Enc.mrs(6, asm.A64Enc.PMCR_EL0));
        T.eqWord("MSR PMCR_EL0,x0",       0xD51B9C00, asm.A64Enc.msr(asm.A64Enc.PMCR_EL0, 0));
        T.eqWord("MSR PMCNTENSET_EL0,x0", 0xD51B9C20, asm.A64Enc.msr(asm.A64Enc.PMCNTENSET_EL0, 0));
        T.eqWord("MRS x0,PMCCNTR_EL0",    0xD53B9D00, asm.A64Enc.mrs(0, asm.A64Enc.PMCCNTR_EL0));
        T.eqWord("MSR PMCCFILTR_EL0,xzr", 0xD51BEFFF, asm.A64Enc.msr(asm.A64Enc.PMCCFILTR_EL0, 31));
        T.eqWord("MSR PMEVTYPER0_EL0,x0", 0xD51BEC00, asm.A64Enc.msr(asm.A64Enc.pmevtyper(0), 0));
        T.eqWord("MSR PMEVTYPER3_EL0,x0", 0xD51BEC60, asm.A64Enc.msr(asm.A64Enc.pmevtyper(3), 0));
        T.eqWord("MRS x0,PMEVCNTR0_EL0",  0xD53BE800, asm.A64Enc.mrs(0, asm.A64Enc.pmevcntr(0)));
        T.eqWord("MRS x0,PMEVCNTR3_EL0",  0xD53BE860, asm.A64Enc.mrs(0, asm.A64Enc.pmevcntr(3)));
        T.eqWord("CMP SP,x16",           0xEB3063FF, asm.A64Enc.cmpSpReg(16));   // SUBS XZR, SP, X16, UXTX

        // ---- barriers ------------------------------------------------------
        T.eqWord("DSB SY", 0xD5033F9F, A64.dsb());
        T.eqWord("DMB SY", 0xD5033FBF, A64.dmb());
        T.eqWord("DMB ISH", 0xD5033BBF, asm.A64Enc.dmbIsh());
        T.eqWord("DMB ISH via A64", A64.dmb(0b1011), asm.A64Enc.dmbIsh());
        T.eqWord("ISB",    0xD5033FDF, A64.isb());

        // ---- cache maintenance ---------------------------------------------
        T.eqWord("PRFM PLDL1KEEP [x0]", 0xF9800000, asm.A64Enc.prfmPldl1keep(0));
        T.eqWord("PRFM PLDL1KEEP [x9]", 0xF9800120, asm.A64Enc.prfmPldl1keep(9));
        T.eqWord("DC CIVAC x0",  0xD50B7E20, asm.A64Enc.dcCivac(0));   // SYS #3,c7,c14,#1
        T.eqWord("DC CIVAC x9",  0xD50B7E29, asm.A64Enc.dcCivac(9));

        // ---- load/store (unsigned offset) ----------------------------------
        T.eqWord("STR  w0,[x1]",   0xB9000020, A64.strw(0, 1, 0));
        T.eqWord("STR  w1,[x0]",   0xB9000001, A64.strw(1, 0, 0));
        T.eqWord("LDR  w0,[x1]",   0xB9400020, A64.ldrw(0, 1, 0));
        T.eqWord("LDRSW x0,[x1]",  0xB9800020, A64.ldrsw(0, 1, 0));
        T.eqWord("STR  x0,[x1]",   0xF9000020, A64.strx(0, 1, 0));
        T.eqWord("LDR  x0,[x1]",   0xF9400020, A64.ldrx(0, 1, 0));
        T.eqWord("STRB w0,[x1]",   0x39000020, A64.strb(0, 1, 0));
        T.eqWord("STRB wzr,[x16,x9]", 0x38296A1F, asm.A64Enc.strbReg(31, 16, 9));   // llvm-mc
        T.eqWord("STRB w0,[x1,x2]",   0x38226820, asm.A64Enc.strbReg(0, 1, 2));     // llvm-mc
        T.eqWord("LDRB w0,[x1]",   0x39400020, A64.ldrb(0, 1, 0));
        T.eqWord("LDRSB x0,[x1]",  0x39800020, asm.A64Enc.ldrsb(0, 1, 0));
        T.eqWord("LDRSB x9,[x10,#3]", 0x39800D49, asm.A64Enc.ldrsb(9, 10, 3));
        T.eqWord("STRH w0,[x1]",   0x79000020, A64.strh(0, 1, 0));
        T.eqWord("LDRH w0,[x1]",   0x79400020, A64.ldrh(0, 1, 0));
        T.eqWord("LDRH w0,[x1,#2]", 0x79400420, A64.ldrh(0, 1, 2));  // imm12 scaled by 2
        T.throwsIAE("LDRH odd offset", () -> A64.ldrh(0, 1, 1));      // must be halfword-aligned
        T.eqWord("STR  w0,[x1,#4]",0xB9000420, A64.strw(0, 1, 4));   // imm12 scaled by 4

        // ---- add/sub immediate + moves -------------------------------------
        T.eqWord("ADD x0,x1,#0",  0x91000020, A64.addImm(0, 1, 0));
        T.eqWord("ADD x1,x1,#1",  0x91000421, A64.addImm(1, 1, 1));
        T.eqWord("SUB x2,x2,#1",  0xD1000442, A64.subImm(2, 2, 1));
        T.eqWord("ADD x1,x1,#1,LSL#12", 0x91400421, A64Enc.addImmLsl12(1, 1, 1));
        T.eqWord("SUB x2,x2,#8,LSL#12", 0xD1402042, A64Enc.subImmLsl12(2, 2, 8));
        T.eqWord("ADD x16,x16,#0xFFF",  0x913FFE10, A64Enc.addImm(16, 16, 0xFFF));
        // The pure encoders refuse what does not fit instead of masking it into another instruction.
        T.throwsIAE("A64Enc.addImm #0x1000", () -> A64Enc.addImm(1, 1, 0x1000));
        T.throwsIAE("A64Enc.subImm #-1", () -> A64Enc.subImm(1, 1, -1));
        T.throwsIAE("A64Enc.movz #0x10000", () -> A64Enc.movz(1, 0x10000, 0));
        T.throwsIAE("A64Enc.movk hw=4", () -> A64Enc.movk(1, 1, 4));
        T.throwsIAE("A64Enc.ldrx [sp,#32768]", () -> A64Enc.ldrx(1, 31, 32768));
        T.throwsIAE("A64Enc.ldrx [sp,#4] misaligned", () -> A64Enc.ldrx(1, 31, 4));
        T.throwsIAE("A64Enc.strx [sp,#-8]", () -> A64Enc.strx(1, 31, -8));
        T.throwsIAE("A64Enc.ldrsw [x0,#16384]", () -> A64Enc.ldrsw(1, 0, 16384));
        T.throwsIAE("A64Enc.bcond +2^18 words", () -> A64Enc.bcond(A64Enc.EQ, 1 << 18));
        T.throwsIAE("A64Enc.b -2^25-1 words", () -> A64Enc.b(-(1 << 25) - 1));
        T.throwsIAE("A64Enc.tbz bit 64", () -> A64Enc.tbz(1, 64, 0));
        T.eqWord("LDR x1,[sp,#32760]", 0xF97FFFE1, A64Enc.ldrx(1, 31, 32760));
        T.eqWord("NOP (A64Enc)", 0xD503201F, A64Enc.nop());
        T.eqWord("LDR x0,.+8 (literal)",   0x58000040, A64Enc.ldrLitX(0, 8));
        T.eqWord("LDR x16,.+12 (literal)", 0x58000070, A64Enc.ldrLitX(16, 12));
        T.eqWord("LDR x1,.-4 (literal)",   0x58FFFFE1, A64Enc.ldrLitX(1, -4));
        T.throwsIAE("A64Enc.ldrLitX misaligned", () -> A64Enc.ldrLitX(16, 6));
        T.throwsIAE("A64Enc.ldrLitX +1 MiB", () -> A64Enc.ldrLitX(16, 1 << 20));
        T.eqWord("B.EQ -2^18 words", 0x54800000, A64Enc.bcond(A64Enc.EQ, -(1 << 18)));
        T.eqWord("MOV SP,x0",     0x9100001F, A64.movToSp(0));
        T.eqWord("MOV x0,x1",     0xAA0103E0, A64.movReg(0, 1));

        // ---- data-processing (shifted register) ----------------------------
        T.eqWord("ADD x0,x1,x2", 0x8B020020, A64.addReg(0, 1, 2));
        T.eqWord("ADD x0,x1,x2,LSL#2", 0x8B020820, A64.addRegLsl(0, 1, 2, 2));
        T.eqWord("SUB x0,x1,x2", 0xCB020020, A64.subReg(0, 1, 2));
        T.eqWord("AND x0,x1,x2", 0x8A020020, A64.andReg(0, 1, 2));
        T.eqWord("ORR x0,x1,x2", 0xAA020020, A64.orrReg(0, 1, 2));
        T.eqWord("EOR x0,x1,x2", 0xCA020020, A64.eorReg(0, 1, 2));
        T.eqWord("MUL x0,x1,x2", 0x9B027C20, A64.mulReg(0, 1, 2));
        // SMULH/UMULH (ARM ARM C6.2, data-processing 3-source: sf=1 op54=00 11011 U 10 Rm o0=0 Ra=11111 Rn Rd);
        // the four words agree with clang's arm64 assembler, used only to cross-check these constants.
        T.eqWord("SMULH x0,x1,x2", 0x9B427C20, A64.smulh(0, 1, 2));
        T.eqWord("UMULH x0,x1,x2", 0x9BC27C20, A64.umulh(0, 1, 2));
        T.eqWord("SMULH x3,x17,x30", 0x9B5E7E23, A64.smulh(3, 17, 30));
        T.eqWord("UMULH x30,x29,x0", 0x9BC07FBE, A64.umulh(30, 29, 0));
        T.eqWord("FSQRT d0,d1", 0x1E61C020, A64Enc.fsqrtd(0, 1));          // llvm-mc: [0x20,0xc0,0x61,0x1e]
        T.eqWord("FSQRT s2,s3", 0x1E21C062, A64Enc.fsqrts(2, 3));          // llvm-mc: [0x62,0xc0,0x21,0x1e]
        T.eqWord("FSQRT d31,d30", 0x1E61C3DF, A64Enc.fsqrtd(31, 30));
        T.eqWord("FMOV d0,d1", 0x1E604020, A64Enc.fmovDD(0, 1));           // llvm-mc: [0x20,0x40,0x60,0x1e]
        T.eqWord("FMOV d31,d30", 0x1E6043DF, A64Enc.fmovDD(31, 30));       // llvm-mc: [0xdf,0x43,0x60,0x1e]
        T.eqWord("LDR d0,[sp,#272]", 0xFD408BE0, A64Enc.ldrd(0, 31, 272)); // llvm-mc: [0xe0,0x8b,0x40,0xfd]
        T.eqWord("LDR d31,[x1,#520]", 0xFD41043F, A64Enc.ldrd(31, 1, 520)); // llvm-mc: [0x3f,0x04,0x41,0xfd]
        T.eqWord("STR d0,[sp,#272]", 0xFD008BE0, A64Enc.strd(0, 31, 272)); // llvm-mc: [0xe0,0x8b,0x00,0xfd]
        T.eqWord("STR d31,[x1,#520]", 0xFD01043F, A64Enc.strd(31, 1, 520)); // llvm-mc: [0x3f,0x04,0x01,0xfd]
        T.eqWord("FMOV d5,xzr", 0x9E6703E5, A64Enc.fmovXtoD(5, 31));       // llvm-mc: [0xe5,0x03,0x67,0x9e]
        T.eqWord("FMOV d0,#1.0", 0x1E6E1000,
                 A64Enc.fmovDimm(0, A64Enc.fpImm8D(Double.doubleToRawLongBits(1.0))));     // [0x00,0x10,0x6e,0x1e]
        T.eqWord("FMOV d31,#-2.5", 0x1E70901F,
                 A64Enc.fmovDimm(31, A64Enc.fpImm8D(Double.doubleToRawLongBits(-2.5))));   // [0x1f,0x90,0x70,0x1e]
        T.eqWord("FMOV d3,#0.125", 0x1E681003,
                 A64Enc.fmovDimm(3, A64Enc.fpImm8D(Double.doubleToRawLongBits(0.125))));   // [0x03,0x10,0x68,0x1e]
        T.eqWord("FMOV d4,#31.0", 0x1E67F004,
                 A64Enc.fmovDimm(4, A64Enc.fpImm8D(Double.doubleToRawLongBits(31.0))));    // [0x04,0xf0,0x67,0x1e]
        T.eqWord("FMOV s0,#1.0", 0x1E2E1000,
                 A64Enc.fmovSimm(0, A64Enc.fpImm8S(Float.floatToRawIntBits(1.0f))));       // [0x00,0x10,0x2e,0x1e]
        T.eqWord("FMOV s31,#-0.5", 0x1E3C101F,
                 A64Enc.fmovSimm(31, A64Enc.fpImm8S(Float.floatToRawIntBits(-0.5f))));     // [0x1f,0x10,0x3c,0x1e]
        T.eqWord("CSEL x0,x1,x2,eq", 0x9A820020, A64Enc.csel(0, 1, 2, A64Enc.EQ));      // llvm-mc: [0x20,0x00,0x82,0x9a]
        T.eqWord("CSEL x30,x29,x28,lt", 0x9A9CB3BE, A64Enc.csel(30, 29, 28, A64Enc.LT)); // llvm-mc: [0xbe,0xb3,0x9c,0x9a]
        T.eqWord("FCSEL d0,d1,d2,eq", 0x1E620C20, A64Enc.fcseld(0, 1, 2, A64Enc.EQ));   // llvm-mc: [0x20,0x0c,0x62,0x1e]
        T.eqWord("FCSEL d31,d30,d29,hi", 0x1E7D8FDF, A64Enc.fcseld(31, 30, 29, A64Enc.HI)); // [0xdf,0x8f,0x7d,0x1e]
        T.eqWord("no imm8: 0.0", -1, A64Enc.fpImm8D(0L));
        T.eqWord("no imm8: 0.1", -1, A64Enc.fpImm8D(Double.doubleToRawLongBits(0.1)));
        T.eqWord("no imm8: 32.0", -1, A64Enc.fpImm8D(Double.doubleToRawLongBits(32.0)));
        T.eqWord("no imm8: 0.0625", -1, A64Enc.fpImm8D(Double.doubleToRawLongBits(0.0625)));
        T.eqWord("no imm8: 0.0f", -1, A64Enc.fpImm8S(0));
        T.eqWord("no imm8: 32.0f", -1, A64Enc.fpImm8S(Float.floatToRawIntBits(32.0f)));
        T.eqWord("LDR s0,[sp,#4]", 0xBD4007E0, A64Enc.ldrs(0, 31, 4));          // llvm-mc: [0xe0,0x07,0x40,0xbd]
        T.eqWord("LDR s31,[x1,#16380]", 0xBD7FFC3F, A64Enc.ldrs(31, 1, 16380)); // llvm-mc: [0x3f,0xfc,0x7f,0xbd]
        T.eqWord("STR s0,[sp,#4]", 0xBD0007E0, A64Enc.strs(0, 31, 4));          // llvm-mc: [0xe0,0x07,0x00,0xbd]
        T.eqWord("STR s31,[x1,#16380]", 0xBD3FFC3F, A64Enc.strs(31, 1, 16380)); // llvm-mc: [0x3f,0xfc,0x3f,0xbd]
        T.eqWord("MSUB x0,x1,x2,x3", 0x9B028C20, A64.msub(0, 1, 2, 3));
        T.eqWord("LSL x0,x1,x2", 0x9AC22020, A64.lslv(0, 1, 2));
        T.eqWord("LSR x0,x1,x2", 0x9AC22420, A64.lsrv(0, 1, 2));
        T.eqWord("ASR x0,x1,x2", 0x9AC22820, A64.asrv(0, 1, 2));
        T.eqWord("CMP x1,x2",    0xEB02003F, A64.cmpReg(1, 2));
        T.eqWord("CMP x0,#0",    0xF100001F, A64.cmpImm(0, 0));
        T.eqWord("SXTB x0,w0",   0x93401C00, A64.sxtb(0, 0));
        T.eqWord("SXTH x0,w0",   0x93403C00, A64.sxth(0, 0));
        T.eqWord("UXTH w0,w0",   0x53003C00, A64.uxth(0, 0));
        // SXTW = SBFM Xd,Xn,#0,#31 -- how an overflowed int is put back into its canonical sign-extended form.
        // AND (immediate), bitmask form: N=1, immr=0, imms=lowBits-1 -- a run of low ones. Masking an int
        // shift COUNT to 5 bits is the JVM's `s & 0x1f` (a 64-bit shift instruction would use 6).
        T.eqWord("AND x0,x0,#31",  0x92401000, A64.andLowBits(0, 0, 5));
        T.eqWord("AND x9,x9,#31",  0x92401129, A64.andLowBits(9, 9, 5));
        T.eqWord("AND x0,x0,#63",  0x92401400, A64.andLowBits(0, 0, 6));
        // AND/ORR/EOR (immediate), the general bitmask form; expected words from llvm-mc -show-encoding.
        T.eqWord("AND x25,x0,#-8",  0x927DF019, A64.logicalImm(0, 25, 0, -8L));
        T.eqWord("AND x1,x2,#1",    0x92400041, A64.logicalImm(0, 1, 2, 1L));
        T.eqWord("ORR x3,x4,#0xff00", 0xB2781C83, A64.logicalImm(1, 3, 4, 0xFF00L));
        T.eqWord("EOR x5,x6,#0x5555..", 0xD200F0C5, A64.logicalImm(2, 5, 6, 0x5555555555555555L));
        T.eqWord("AND x7,x8,#0x7ff..fe", 0x927FF507, A64.logicalImm(0, 7, 8, 0x7FFFFFFFFFFFFFFEL));
        T.eqWord("ORR x9,x10,#0xffff0000ffff0000", 0xB2103D49, A64.logicalImm(1, 9, 10, 0xFFFF0000FFFF0000L));
        T.eqWord("AND x0,x0,#0xfffffffffff", 0x9240AC00, A64.logicalImm(0, 0, 0, 0xFFFFFFFFFFFL));
        T.eqWord("EOR x11,x12,#1<<63", 0xD241018B, A64.logicalImm(2, 11, 12, 0x8000000000000000L));
        T.eqWord("AND x13,x14,#0xffffffff80000000", 0x926181CD, A64.logicalImm(0, 13, 14, 0xFFFFFFFF80000000L));
        T.eqWord("no imm for 0",    -1, A64Enc.logicalImm(0L));
        T.eqWord("no imm for -1",   -1, A64Enc.logicalImm(-1L));
        T.eqWord("no imm for 5",    -1, A64Enc.logicalImm(5L));
        T.eqWord("no imm for 0x1234", -1, A64Enc.logicalImm(0x1234L));
        T.eqWord("SXTW x0,w0",   0x93407C00, A64.sxtw(0, 0));
        T.eqWord("SXTW x9,w9",   0x93407D29, A64.sxtw(9, 9));
        T.eqWord("CSET x0,EQ",   0x9A9F17E0, A64.cset(0, A64.EQ));
        T.eqWord("CSINV x0,x0,xzr,GE", 0xDA9FA000, A64.csinv(0, 0, 31, A64.GE));

        // ---- conditional / compare / test branches -------------------------
        T.eqWord("B.EQ .",     0x54000000, A64.bcond(A64.EQ, 0));
        T.eqWord("B.NE .+4",   0x54000021, A64.bcond(A64.NE, 4));
        T.eqWord("CBZ x2,.",   0xB4000002, A64.cbz(2, 0));
        T.eqWord("CBNZ x0,.",  0xB5000000, A64.cbnz(0, 0));
        T.eqWord("TBZ x0,#0,.",0x36000000, A64.tbz(0, 0, 0));
        T.eqWord("TBZ x3,#5,.",0x36280003, A64.tbz(3, 5, 0));
        T.eqWord("TBNZ x0,#40,.",0xB7400000, A64.tbnz(0, 40, 0));
        // Words from llvm-mc -show-encoding (word offsets: -8 bytes = -2, 64 = 16, 32764 = 8191, imm14's top).
        T.eqWord("TBZ x3,#0,-8",     0x3607FFC3, A64Enc.tbz(3, 0, -2));
        T.eqWord("TBNZ x19,#45,+64", 0xB7680213, A64Enc.tbnz(19, 45, 16));
        T.eqWord("TBZ x0,#31,+32764", 0x36FBFFE0, A64Enc.tbz(0, 31, 8191));
        T.eqWord("TST x5,#0x100",    0xF27800BF, A64Enc.logicalImmOp(3, 31, 5, A64Enc.logicalImm(0x100L)));

        // ---- load/store exclusive (the CAS primitives) ----------------------
        // Pinned bit-for-bit against the ARM ARM because a mis-encoded exclusive corrupts memory INVISIBLY:
        // a wrong size field writes 4 bytes where 8 were meant (or the reverse), and a wrong Rs reports the
        // store's success in the wrong register, so the retry loop either spins for ever or -- far worse --
        // believes a failed store succeeded. The 32-bit pair had shipped with NO test at all; they back
        // Magic.spinLock, which every scheduler lock goes through.
        //
        // C6.2.{LDAXR,STLXR}: size(31:30) = 10 for 32-bit, 11 for 64-bit; Rs(20:16), Rn(9:5), Rt(4:0).
        T.eqWord("LDAXR w0,[x0]",  0x885FFC00, A64Enc.ldaxrw(0, 0));
        T.eqWord("LDAXR w17,[x3]", 0x885FFC71, A64Enc.ldaxrw(17, 3));
        T.eqWord("STLXR w0,w0,[x0]",   0x8800FC00, A64Enc.stlxrw(0, 0, 0));
        T.eqWord("STLXR w17,w16,[x3]", 0x8811FC70, A64Enc.stlxrw(17, 16, 3));
        T.eqWord("LDAXR x0,[x0]",  0xC85FFC00, A64Enc.ldaxr(0, 0));
        T.eqWord("LDAXR x17,[x3]", 0xC85FFC71, A64Enc.ldaxr(17, 3));
        T.eqWord("STLXR w0,x0,[x0]",   0xC800FC00, A64Enc.stlxr(0, 0, 0));
        T.eqWord("STLXR w17,x16,[x3]", 0xC811FC70, A64Enc.stlxr(17, 16, 3));
        T.eqWord("LDP x16,x17,[x3],#16", 0xA8C14470, A64Enc.ldpPostX(16, 17, 3, 16));   // llvm-mc
        T.eqWord("STP x16,x17,[x5],#16", 0xA88144B0, A64Enc.stpPostX(16, 17, 5, 16));   // llvm-mc
        T.eqWord("STP x0,x1,[x2],#16",   0xA8810440, A64Enc.stpPostX(0, 1, 2, 16));     // llvm-mc
        T.eqWord("SUBS x4,x4,#16",       0xF1004084, A64Enc.subsImm(4, 4, 16));         // llvm-mc
        T.eqWord("LDXR x16,[x17]",  0xC85F7E30, A64Enc.ldxr(16, 17));      // llvm-mc
        T.eqWord("LDXR x0,[x0]",    0xC85F7C00, A64Enc.ldxr(0, 0));
        T.eqWord("STXR w3,x16,[x17]", 0xC8037E30, A64Enc.stxr(3, 16, 17));  // llvm-mc
        T.eqWord("CLREX",          0xD5033F5F, A64Enc.clrex());
        // The 64-bit forms differ from the 32-bit ONLY in the size field -- assert that rather than trust it.
        T.eqWord("LDAXR size bit", 0x40000000, A64Enc.ldaxr(5, 7) ^ A64Enc.ldaxrw(5, 7));
        T.eqWord("STLXR size bit", 0x40000000, A64Enc.stlxr(5, 6, 7) ^ A64Enc.stlxrw(5, 6, 7));

        // ---- range checks throw --------------------------------------------
        T.throwsIAE("B unaligned",     () -> A64.b(3));
        T.throwsIAE("MOVZ bad hw",     () -> A64.movz(0, 0, 4));
        T.throwsIAE("MOVZ imm too big",() -> A64.movz(0, 0x10000, 0));
        T.throwsIAE("STR bad align",   () -> A64.strw(0, 1, 2));
        T.throwsIAE("ADD imm too big", () -> A64.addImm(0, 1, 0x1000));

        T.summary("A64");
    }
}
