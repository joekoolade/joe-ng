/*
 * Copyright (c) 2026 Joseph Kulig.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Created: 2026-07-19
 */
package asm;

/**
 * The A64 instruction encodings, as pure integer arithmetic — the half of the
 * assembler that can live in both worlds (M5).
 *
 * <p>{@link A64} is the writer-side assembler: it validates operands and throws
 * with a helpful message when an encoding would be malformed. That validation is
 * exactly what we want while building an image on the seed JVM, and exactly what
 * cannot be compiled into the image — the messages need String concatenation,
 * which lowers to {@code invokedynamic} and has no runtime on bare metal.
 *
 * <p>So the encodings live here, free of validation, JDK types and exceptions,
 * and {@code A64} keeps the checks and delegates the arithmetic. The on-metal
 * JIT calls this class directly, which means the machine code it emits comes from
 * encoders verified bit-for-bit against the ARM ARM (via A64's tests) rather than
 * from hand-written hex literals — the difference between a checked encoding and
 * a typo that corrupts memory invisibly.
 *
 * <p>Operand conventions: register numbers are raw (31 means SP or XZR depending
 * on the instruction), load/store offsets are in <em>bytes</em> and scaled
 * internally, and branch displacements are in <em>words</em> (A64 is fixed-width,
 * and the JIT computes them that way). {@link A64} still gives the writer its
 * detailed messages; this class refuses an operand that does not fit its field
 * (a constant-message {@link IllegalArgumentException}, no concatenation).
 * Masking it instead encodes a DIFFERENT instruction -- an {@code iinc} of 4096
 * compiled to {@code add #0} for the life of the project that way.
 */
public final class A64Enc
{
    private A64Enc() {}

    /** {@code v} must fit an unsigned field of {@code bits} bits. */
    private static int unsigned(int v, int bits)
    {
        if (v < 0 || v >= (1 << bits))
        {
            throw new IllegalArgumentException("A64Enc: unsigned immediate out of range");
        }
        return v;
    }
    /** {@code v} must fit a two's-complement field of {@code bits} bits; returns it masked to that field. */
    private static int signed(int v, int bits)
    {
        int half = 1 << (bits - 1);
        if (v < -half || v >= half)
        {
            throw new IllegalArgumentException("A64Enc: branch displacement out of range");
        }
        return v & ((1 << bits) - 1);
    }
    /** A byte offset for the unsigned-offset load/store forms: non-negative, a multiple of the access size, and at most 4095 accesses. */
    private static int scaledOffset(int byteOffset, int size)
    {
        if (byteOffset < 0 || (byteOffset & ((1 << size) - 1)) != 0 || (byteOffset >> size) > 0xFFF)
        {
            throw new IllegalArgumentException("A64Enc: load/store offset out of range");
        }
        return byteOffset >> size;
    }

    // ----- register aliases + condition codes (ARM-defined) ----------------
    /** Zero register / SP slot, encoding 31. */
    public static final int XZR = 31;
    public static final int EQ = 0;
    public static final int NE = 1;
    public static final int HS = 2;
    public static final int LO = 3;
    public static final int MI = 4;
    public static final int PL = 5;
    public static final int VS = 6;
    public static final int VC = 7;
    public static final int HI = 8;
    public static final int LS = 9;
    public static final int GE = 10;
    public static final int LT = 11;
    public static final int GT = 12;
    public static final int LE = 13;
    public static final int AL = 14;

    // ----- wide immediate moves --------------------------------------------
    /** {@code MOVZ Xd, #imm16, LSL #(hw*16)}. */
    public static int movz(int rd, int imm16, int hw)
    {
        return 0xD280_0000 | (unsigned(hw, 2) << 21) | (unsigned(imm16, 16) << 5) | rd;
    }
    /** {@code MOVN Xd, #imm16, LSL #(hw*16)} — the NOT of the immediate ({@code movn xd, #0} is -1). */
    public static int movn(int rd, int imm16, int hw)
    {
        return 0x9280_0000 | (unsigned(hw, 2) << 21) | (unsigned(imm16, 16) << 5) | rd;
    }
    /** {@code MOVK Xd, #imm16, LSL #(hw*16)} — insert, keeping the other lanes. */
    public static int movk(int rd, int imm16, int hw)
    {
        return 0xF280_0000 | (unsigned(hw, 2) << 21) | (unsigned(imm16, 16) << 5) | rd;
    }
    /** {@code MOV Xd, Xm} — alias of ORR Xd, XZR, Xm. */
    public static int movReg(int rd, int rm)
    {
        return 0xAA00_03E0 | (rm << 16) | rd;
    }

    // ----- add/subtract ----------------------------------------------------
    /** {@code ADD Xd, Xn, #imm12} (register 31 = SP here). */
    public static int addImm(int rd, int rn, int imm12)
    {
        return 0x9100_0000 | (unsigned(imm12, 12) << 10) | (rn << 5) | rd;
    }
    /** {@code SUB Xd, Xn, #imm12} (register 31 = SP here). */
    public static int subImm(int rd, int rn, int imm12)
    {
        return 0xD100_0000 | (unsigned(imm12, 12) << 10) | (rn << 5) | rd;
    }
    /** {@code SUBS Xd, Xn, #imm12} -- subtract and set flags (64-bit). */
    public static int subsImm(int rd, int rn, int imm12)
    {
        return 0xF100_0000 | (unsigned(imm12, 12) << 10) | (rn << 5) | rd;
    }
    /** {@code LDP Xt, Xt2, [Xn], #imm} -- load a pair, then add {@code imm} (a multiple of 8) to Xn. Xn must not be Xt or Xt2. */
    public static int ldpPostX(int rt, int rt2, int rn, int imm)
    {
        return 0xA8C0_0000 | (signed(imm >> 3, 7) << 15) | (rt2 << 10) | (rn << 5) | rt;
    }
    /** {@code STP Xt, Xt2, [Xn], #imm} -- store a pair, then add {@code imm} (a multiple of 8) to Xn. */
    public static int stpPostX(int rt, int rt2, int rn, int imm)
    {
        return 0xA880_0000 | (signed(imm >> 3, 7) << 15) | (rt2 << 10) | (rn << 5) | rt;
    }
    /** {@code ADD Xd, Xn, #imm12, LSL #12} -- the shifted form ({@code sh}, bit 22): adds {@code imm12 << 12}. */
    public static int addImmLsl12(int rd, int rn, int imm12)
    {
        return 0x9140_0000 | (unsigned(imm12, 12) << 10) | (rn << 5) | rd;
    }
    /** {@code SUB Xd, Xn, #imm12, LSL #12} -- subtracts {@code imm12 << 12}. */
    public static int subImmLsl12(int rd, int rn, int imm12)
    {
        return 0xD140_0000 | (unsigned(imm12, 12) << 10) | (rn << 5) | rd;
    }
    /** {@code MOV SP, Xn} — via ADD SP, Xn, #0 (reg 31 = SP in add-immediate). */
    public static int movToSp(int rn)
    {
        return addImm(31, rn, 0);
    }
    /** {@code LSR Xd, Xn, #shift} — logical shift right (UBFM Xd, Xn, #shift, #63). */
    public static int lsrImm(int rd, int rn, int shift)
    {
        return 0xD340_0000 | ((shift & 0x3F) << 16) | (0x3F << 10) | (rn << 5) | rd;
    }
    /** {@code LSL Xd, Xn, #shift} — logical shift left (UBFM Xd, Xn, #(-shift%64), #(63-shift)). */
    public static int lslImm(int rd, int rn, int shift)
    {
        int immr = (64 - (shift & 0x3F)) & 0x3F;
        int imms = 63 - (shift & 0x3F);
        return 0xD340_0000 | (immr << 16) | (imms << 10) | (rn << 5) | rd;
    }
    /** {@code MOV Xd, SP} — via ADD Xd, SP, #0. */
    public static int movFromSp(int rd)
    {
        return addImm(rd, 31, 0);
    }
    /** {@code ADD Xd, Xn, Xm}. */
    public static int addReg(int rd, int rn, int rm)
    {
        return 0x8B00_0000 | (rm << 16) | (rn << 5) | rd;
    }
    /** {@code SUB Xd, Xn, Xm}. */
    public static int subReg(int rd, int rn, int rm)
    {
        return 0xCB00_0000 | (rm << 16) | (rn << 5) | rd;
    }
    /** {@code MUL Xd, Xn, Xm} — alias of MADD Xd, Xn, Xm, XZR. */
    public static int mulReg(int rd, int rn, int rm)
    {
        return 0x9B00_7C00 | (rm << 16) | (rn << 5) | rd;
    }
    /** {@code SMULH Xd, Xn, Xm} — high 64 bits of the signed 128-bit product (ARM ARM C6.2: U=0, Ra=XZR). */
    public static int smulh(int rd, int rn, int rm)
    {
        return 0x9B40_7C00 | (rm << 16) | (rn << 5) | rd;
    }
    /** {@code UMULH Xd, Xn, Xm} — high 64 bits of the unsigned 128-bit product (as SMULH with U, bit 23, set). */
    public static int umulh(int rd, int rn, int rm)
    {
        return 0x9BC0_7C00 | (rm << 16) | (rn << 5) | rd;
    }
    /** {@code MSUB Xd, Xn, Xm, Xa} — {@code Xd = Xa - Xn*Xm} (used to synthesize irem). */
    public static int msub(int rd, int rn, int rm, int ra)
    {
        return 0x9B00_8000 | (rm << 16) | (ra << 10) | (rn << 5) | rd;
    }

    // ----- compare (flag-setting subtract into XZR) -------------------------
    /** {@code CMP Xn, Xm} — alias of SUBS XZR, Xn, Xm. */
    public static int cmpReg(int rn, int rm)
    {
        return 0xEB00_0000 | (rm << 16) | (rn << 5) | 31;
    }
    /** {@code CMP SP, Xm} — SUBS XZR, SP, Xm, UXTX: the extended-register form, the only CMP that reads SP. */
    public static int cmpSpReg(int rm)
    {
        return 0xEB20_63FF | (rm << 16);
    }
    /** {@code CMP Xn, #imm12} — alias of SUBS XZR, Xn, #imm12. */
    public static int cmpImm(int rn, int imm12)
    {
        return 0xF100_0000 | (unsigned(imm12, 12) << 10) | (rn << 5) | 31;
    }

    // ----- load/store (immediate, unsigned offset) --------------------------
    /** size = log2(access bytes); opc 0 = store, 1 = zero-extending load. */
    static int ldst(int size, int opc, int rt, int rn, int byteOffset)
    {
        int base = (size << 30) | (0b111 << 27) | (0b01 << 24) | (opc << 22);
        return base | (scaledOffset(byteOffset, size) << 10) | (rn << 5) | rt;
    }
    /** {@code STR Xt, [Xn, #off]} — 64-bit. */
    public static int strx(int rt, int rn, int off)
    {
        return ldst(3, 0, rt, rn, off);
    }
    /** {@code LDR Xt, [Xn, #off]} — 64-bit. */
    public static int ldrx(int rt, int rn, int off)
    {
        return ldst(3, 1, rt, rn, off);
    }
    /** {@code NOP} (HINT #0). ARM ARM C6.2.238. */
    public static int nop()
    {
        return 0xD503201F;
    }
    /**
     * {@code LDR Xt, <label>} — 64-bit LDR (literal): loads the doubleword at {@code pc + byteOff}. ARM ARM
     * C6.2.167: {@code 0 1 0 1 1 0 0 0 | imm19 | Rt}, imm19 = byteOff / 4, so byteOff is a multiple of 4 within
     * +-1 MiB.
     */
    public static int ldrLitX(int rt, int byteOff)
    {
        if ((byteOff & 3) != 0 || byteOff < -(1 << 20) || byteOff >= (1 << 20))
        {
            throw new IllegalArgumentException("ldr literal offset");
        }
        return 0x58000000 | (((byteOff >> 2) & 0x7FFFF) << 5) | (rt & 31);
    }
    /** {@code STR Wt, [Xn, #off]} — 32-bit. */
    public static int strw(int rt, int rn, int off)
    {
        return ldst(2, 0, rt, rn, off);
    }
    /** {@code LDRSW Xt, [Xn, #off]} — 32-bit, sign-extended to 64. */
    public static int ldrsw(int rt, int rn, int off)
    {
        return 0xB980_0000 | (scaledOffset(off, 2) << 10) | (rn << 5) | rt;
    }
    /** {@code STRH Wt, [Xn, #off]} — store halfword (char/short elements). */
    public static int strh(int rt, int rn, int off)
    {
        return ldst(1, 0, rt, rn, off);
    }
    /** {@code LDRH Wt, [Xn, #off]} — load halfword, zero-extended (char is unsigned). */
    public static int ldrh(int rt, int rn, int off)
    {
        return ldst(1, 1, rt, rn, off);
    }
    /** {@code LDRSH Xt, [Xn, #off]} — load halfword, sign-extended to 64 (short is signed). */
    public static int ldrsh(int rt, int rn, int off)
    {
        return ldst(1, 2, rt, rn, off);
    }
    /** {@code LDRSB Xt, [Xn, #off]} — load byte, sign-extended to 64 (JVM baload semantics: byte is signed). */
    public static int ldrsb(int rt, int rn, int off)
    {
        return ldst(0, 2, rt, rn, off);
    }

    // ----- branches (displacements in words) --------------------------------
    /** {@code B #wordOffset}. */
    public static int b(int wordOffset)
    {
        return 0x1400_0000 | signed(wordOffset, 26);
    }
    /** {@code BL #wordOffset} — branch with link. */
    public static int bl(int wordOffset)
    {
        return 0x9400_0000 | signed(wordOffset, 26);
    }
    /** {@code BLR Xn} — branch-with-link to a register (virtual dispatch). */
    public static int blr(int rn)
    {
        return 0xD63F_0000 | (rn << 5);
    }
    /** {@code RET} — return to LR (x30). */
    public static int ret()
    {
        return 0xD65F_0000 | (30 << 5);
    }
    /** {@code CBZ Xt, #wordOffset} — branch if the register is zero. */
    public static int cbz(int rt, int wordOffset)
    {
        return 0xB400_0000 | (signed(wordOffset, 19) << 5) | rt;
    }
    /** {@code B.cond #wordOffset}. */
    public static int bcond(int cond, int wordOffset)
    {
        return 0x5400_0000 | (signed(wordOffset, 19) << 5) | (cond & 0xF);
    }
    /** {@code CBNZ Xt, #wordOffset} — branch if the register is non-zero. */
    public static int cbnz(int rt, int wordOffset)
    {
        return 0xB500_0000 | (signed(wordOffset, 19) << 5) | rt;
    }
    /** Test-and-branch encoding shared by TBZ/TBNZ; displacement in words (imm14). */
    static int tbit(int base, int rt, int bit, int wordOffset)
    {
        unsigned(bit, 6);
        return base | ((bit & 0x20) << 26) | ((bit & 0x1F) << 19)
             | (signed(wordOffset, 14) << 5) | rt;
    }
    /** {@code TBZ Xt, #bit, #wordOffset} — branch if the bit is clear. */
    public static int tbz(int rt, int bit, int wordOffset)
    {
        return tbit(0x3600_0000, rt, bit, wordOffset);
    }
    /** {@code TBNZ Xt, #bit, #wordOffset} — branch if the bit is set. */
    public static int tbnz(int rt, int bit, int wordOffset)
    {
        return tbit(0x3700_0000, rt, bit, wordOffset);
    }
    /** {@code BR Xn} — branch to address in register. */
    public static int br(int rn)
    {
        return 0xD61F_0000 | (rn << 5);
    }
    /** {@code RET Xn} — return via a register. */
    public static int ret(int rn)
    {
        return 0xD65F_0000 | (rn << 5);
    }

    // ----- data-processing (shifted register), 64-bit ----------------------
    /** {@code ADD Xd, Xn, Xm, LSL #shift} — array element addressing (base + index<<scale). */
    public static int addRegLsl(int rd, int rn, int rm, int shift)
    {
        return 0x8B00_0000 | (rm << 16) | (shift << 10) | (rn << 5) | rd;
    }
    /** {@code AND Xd, Xn, Xm}. */
    /**
     * {@code AND Xd, Xn, #((1 << lowBits) - 1)} — mask off all but the low {@code lowBits} bits, using the
     * logical-immediate form (no scratch register). Encoded as N=1, immr=0, imms={@code lowBits - 1}, which is
     * the bitmask-immediate for a run of {@code lowBits} consecutive low ones (ARM ARM C4.1.4 "Logical
     * (immediate)"). {@code lowBits} must be 1..63.
     */
    public static int andLowBits(int rd, int rn, int lowBits)
    {
        return 0x9240_0000 | (1 << 22) | ((lowBits - 1) << 10) | (rn << 5) | rd;
    }
    /**
     * The 13-bit {@code N:immr:imms} field of a 64-bit logical immediate for {@code v}, or -1 if {@code v} has none
     * (ARM ARM C4.1.4 "Logical (immediate)", the inverse of DecodeBitMasks): {@code v} must repeat an element of
     * 2, 4, 8, 16, 32 or 64 bits, and that element must be a rotated run of ones -- so 0 and -1 never encode.
     */
    public static int logicalImm(long v)
    {
        if (v == 0L || v == -1L)
        {
            return -1;
        }
        int size = 64;
        while (size > 2)
        {
            int half = size / 2;
            long mask = (1L << half) - 1L;
            if ((v & mask) != ((v >>> half) & mask))
            {
                break;
            }
            size = half;
        }
        long eltMask = size == 64 ? -1L : (1L << size) - 1L;
        long elt = v & eltMask;
        int ones = Long.bitCount(elt);
        long run = ones == 64 ? -1L : (1L << ones) - 1L;
        for (int r = 0; r < size; r++)
        {
            long rot = r == 0 ? run : ((run >>> r) | (run << (size - r))) & eltMask;
            if (rot == elt)
            {
                int n = size == 64 ? 1 : 0;
                int imms = ((~(size - 1) << 1) & 0x3F) | (ones - 1);
                return (n << 12) | (r << 6) | imms;
            }
        }
        return -1;
    }

    /** {@code AND/ORR/EOR Xd, Xn, #imm}: {@code opc} 0 AND, 1 ORR, 2 EOR; {@code field} from {@link #logicalImm}. */
    public static int logicalImmOp(int opc, int rd, int rn, int field)
    {
        return 0x9200_0000 | (opc << 29) | (field << 10) | (rn << 5) | rd;
    }

    public static int andReg(int rd, int rn, int rm)
    {
        return 0x8A00_0000 | (rm << 16) | (rn << 5) | rd;
    }
    /** {@code ORR Xd, Xn, Xm}. */
    public static int orrReg(int rd, int rn, int rm)
    {
        return 0xAA00_0000 | (rm << 16) | (rn << 5) | rd;
    }
    /** {@code EOR Xd, Xn, Xm}. */
    public static int eorReg(int rd, int rn, int rm)
    {
        return 0xCA00_0000 | (rm << 16) | (rn << 5) | rd;
    }
    /** {@code SDIV Xd, Xn, Xm} — signed divide (÷0 yields 0, per the ARM ARM). */
    public static int sdivReg(int rd, int rn, int rm)
    {
        return 0x9AC0_0C00 | (rm << 16) | (rn << 5) | rd;
    }
    /** {@code LSL Xd, Xn, Xm} — logical shift left by a register (LSLV). */
    public static int lslv(int rd, int rn, int rm)
    {
        return 0x9AC0_2000 | (rm << 16) | (rn << 5) | rd;
    }
    /** {@code LSR Xd, Xn, Xm} — logical shift right by a register (LSRV). */
    public static int lsrv(int rd, int rn, int rm)
    {
        return 0x9AC0_2400 | (rm << 16) | (rn << 5) | rd;
    }
    /** {@code ASR Xd, Xn, Xm} — arithmetic shift right by a register (ASRV). */
    public static int asrv(int rd, int rn, int rm)
    {
        return 0x9AC0_2800 | (rm << 16) | (rn << 5) | rd;
    }
    /** {@code SXTB Xd, Wn} — sign-extend byte (i2b). */
    public static int sxtb(int rd, int rn)
    {
        return 0x9340_1C00 | (rn << 5) | rd;
    }
    /** {@code SXTH Xd, Wn} — sign-extend halfword (i2s). */
    public static int sxth(int rd, int rn)
    {
        return 0x9340_3C00 | (rn << 5) | rd;
    }
    /** {@code SXTW Xd, Wn} — sign-extend word 32→64 (i2l). */
    public static int sxtw(int rd, int rn)
    {
        return 0x9340_7C00 | (rn << 5) | rd;
    }
    /** {@code UXTH Wd, Wn} — zero-extend halfword (i2c). */
    public static int uxth(int rd, int rn)
    {
        return 0x5300_3C00 | (rn << 5) | rd;
    }
    /** {@code UXTW Xd, Wn} — zero-extend word 32→64 (UBFM Xd,Xn,#0,#31); treat an int as unsigned 32-bit. */
    public static int uxtw(int rd, int rn)
    {
        return 0xD340_7C00 | (rn << 5) | rd;
    }
    /** {@code CSET Xd, cond} — Xd = 1 if cond else 0 (alias of CSINC Xd, XZR, XZR, !cond). */
    public static int cset(int rd, int cond)
    {
        return 0x9A80_0400 | (31 << 16) | ((cond ^ 1) << 12) | (31 << 5) | rd;
    }
    /** {@code CSEL Xd, Xn, Xm, cond} -- Xd = cond ? Xn : Xm (ARM ARM C6.2). */
    public static int csel(int rd, int rn, int rm, int cond)
    {
        return 0x9A80_0000 | (rm << 16) | (cond << 12) | (rn << 5) | rd;
    }
    /** {@code FCSEL Dd, Dn, Dm, cond} -- Dd = cond ? Dn : Dm, all 64 bits (ARM ARM C7.2). */
    public static int fcseld(int rd, int rn, int rm, int cond)
    {
        return 0x1E60_0C00 | (rm << 16) | (cond << 12) | (rn << 5) | rd;
    }
    /** {@code CSINV Xd, Xn, Xm, cond} — Xd = cond ? Xn : ~Xm. */
    public static int csinv(int rd, int rn, int rm, int cond)
    {
        return 0xDA80_0000 | (rm << 16) | (cond << 12) | (rn << 5) | rd;
    }

    // ----- load/store (more sizes) -----------------------------------------
    /** {@code LDR Wt, [Xn, #off]} — 32-bit, zero-extended. */
    public static int ldrw(int rt, int rn, int off)
    {
        return ldst(2, 1, rt, rn, off);
    }
    /** {@code STRB Wt, [Xn, Xm]} — store byte, register offset (option LSL, no shift). */
    public static int strbReg(int rt, int rn, int rm)
    {
        return 0x38206800 | (rm << 16) | (rn << 5) | rt;
    }
    /** {@code STRB Wt, [Xn, #off]} — store byte. */
    public static int strb(int rt, int rn, int off)
    {
        return ldst(0, 0, rt, rn, off);
    }
    /** {@code LDRB Wt, [Xn, #off]} — load byte, zero-extended. */
    public static int ldrb(int rt, int rn, int off)
    {
        return ldst(0, 1, rt, rn, off);
    }

    // ----- barriers / hints / misc -----------------------------------------
    /** {@code DSB SY} — data synchronization barrier. */
    public static int dsb()
    {
        return 0xD503_3F9F;
    }
    /** {@code DMB ISH} — data memory barrier, inner shareable: the ordering point for a Java volatile access
     *  between cores (CRm 0b1011 = ISH). */
    public static int dmbIsh()
    {
        return 0xD503_3BBF;
    }
    /** {@code ISB} — instruction synchronization barrier. */
    public static int isb()
    {
        return 0xD503_3FDF;
    }
    /** {@code WFE} — wait for event. */
    public static int wfe()
    {
        return 0xD503_205F;
    }
    /** {@code SVC #0} — supervisor call: trap to the EL1 synchronous vector (used for yield). */
    public static int svc0()
    {
        return 0xD400_0001;
    }
    /** {@code SEV} — send event (wakes other cores from WFE; used to release secondaries). */
    public static int sev()
    {
        return 0xD503_209F;
    }
    /** {@code TLBI VMALLE1} — invalidate all EL1 stage-1 TLB entries (after installing page tables). */
    public static int tlbiVmalle1()
    {
        return 0xD508_871F;
    }
    /** {@code TLBI VMALLE1IS} — invalidate all EL1 stage-1 TLB entries on every core of the Inner Shareable domain. */
    public static int tlbiVmalle1is()
    {
        return 0xD508_831F;
    }
    /** {@code LDAXR Wt, [Xn]} — load-acquire exclusive (32-bit); starts a spinlock acquire. */
    public static int ldaxrw(int rt, int rn)
    {
        return 0x885F_FC00 | (rn << 5) | rt;
    }
    /** {@code STLXR Ws, Wt, [Xn]} — store-release exclusive (32-bit); Ws = 0 on success. */
    public static int stlxrw(int rs, int rt, int rn)
    {
        return 0x8800_FC00 | (rs << 16) | (rn << 5) | rt;
    }
    /**
     * {@code LDAXR Xt, [Xn]} — load-acquire exclusive (64-bit).
     *
     * <p>The 64-bit sibling of {@link #ldaxrw}: identical encoding with the size field (bits 31-30) 11 rather
     * than 10, i.e. the top nibble 0xC rather than 0x8. Needed for a compare-and-swap over a REFERENCE or a
     * long -- joe-ng's refs are 8-byte pointers, so the 32-bit pair that serves {@code Magic.spinLock} cannot
     * carry one.
     */
    public static int ldaxr(int rt, int rn)
    {
        return 0xC85F_FC00 | (rn << 5) | rt;
    }
    /** {@code STLXR Ws, Xt, [Xn]} — store-release exclusive (64-bit); Ws = 0 on success. */
    public static int stlxr(int rs, int rt, int rn)
    {
        return 0xC800_FC00 | (rs << 16) | (rn << 5) | rt;
    }
    /**
     * {@code LDXR Xt, [Xn]} -- load exclusive (64-bit), no acquire: {@link #ldaxr} with bit 15 (o0) clear. For an
     * atomic read-modify-write that orders nothing, such as the write barrier's bit OR into a log bitmap word.
     */
    public static int ldxr(int rt, int rn)
    {
        return 0xC85F_7C00 | (rn << 5) | rt;
    }
    /** {@code STXR Ws, Xt, [Xn]} -- store exclusive (64-bit), no release; Ws = 0 on success. Ws must differ from Xt and Xn. */
    public static int stxr(int rs, int rt, int rn)
    {
        return 0xC800_7C00 | (rs << 16) | (rn << 5) | rt;
    }
    /**
     * {@code CLREX} — clear the local exclusive monitor.
     *
     * <p>REQUIRED on the FAILURE path of a compare-and-swap, and its absence is not a performance question.
     * An {@code LDAXR} arms the monitor; if the CAS then bails out on the comparison without storing, the
     * monitor stays armed, and a LATER, UNRELATED {@code STLXR} on this core can succeed against it. The
     * corruption is then a store that should have failed silently taking effect somewhere else entirely.
     *
     * <p>C6.2.51: {@code CLREX #imm4}, imm4 in bits 11:8, defaulting to 15.
     */
    public static int clrex()
    {
        return 0xD503_3F5F;
    }
    /** {@code STLR Wt, [Xn]} — store-release (32-bit); releases a spinlock. */
    public static int stlrw(int rt, int rn)
    {
        return 0x889F_FC00 | (rn << 5) | rt;
    }
    /** {@code PRFM PLDL1KEEP, [Xn]} — prefetch the line at Xn for a load, into L1. A hint: it never faults. */
    public static int prfmPldl1keep(int rn)
    {
        return 0xF980_0000 | ((rn & 0x1F) << 5);
    }
    /** {@code DC CVAU, Xt} — clean data cache line by VA to the point of unification. */
    public static int dcCvau(int rt)
    {
        return 0xD50B_7B20 | (rt & 0x1F);
    }
    /** {@code DC CVAC, Xt} — clean data cache line by VA to the point of coherence (visible to other cores/DMA). */
    public static int dcCvac(int rt)
    {
        return 0xD50B_7A20 | (rt & 0x1F);
    }
    /** {@code IC IALLU} — invalidate all instruction cache to the point of unification. LOCAL to this PE:
     *  it does NOT reach the other cores' instruction caches (see {@link #icIvau}). */
    public static int icIallu()
    {
        return 0xD508_751F;
    }
    /**
     * {@code IC IVAU, Xt} — invalidate the instruction-cache line by VA to PoU (SYS #3,c7,c5,#1). Unlike
     * {@code IC IALLU}, maintenance BY VIRTUAL ADDRESS is broadcast to the whole Inner Shareable domain, so
     * this is the one that reaches the other cores — what publishing JIT'd code on an SMP system requires.
     */
    public static int icIvau(int rt)
    {
        return 0xD50B_7520 | (rt & 0x1F);
    }
    /** {@code DC CIVAC, Xt} — clean AND invalidate data cache line by VA to PoC (SYS #3,c7,c14,#1). Used to
     *  read a reply an uncached agent (DMA/mailbox firmware) wrote after our request write cleaned the line. */
    public static int dcCivac(int rt)
    {
        return 0xD50B_7E20 | (rt & 0x1F);
    }
    /** {@code HVC #0} -- hypervisor call: QEMU virt's PSCI conduit (CPU_ON) when the guest has no EL2. */
    public static int hvc0()
    {
        return 0xD400_0002;
    }
    /** {@code ERET} — exception return. */
    public static int eret()
    {
        return 0xD69F_03E0;
    }

    /** Round up to a 16-byte boundary (AArch64 stack-pointer alignment). */
    public static int align16(int n)
    {
        return (n + 15) & ~15;
    }

    /** Little-endian byte serialization of an instruction-word stream (A64 is LE). */
    public static byte[] wordsToLittleEndian(int[] words)
    {
        byte[] b = new byte[words.length * 4];
        int i = 0;
        while (i < words.length)
        {
            int w = words[i];
            b[i * 4] = (byte) w;
            b[i * 4 + 1] = (byte) (w >>> 8);
            b[i * 4 + 2] = (byte) (w >>> 16);
            b[i * 4 + 3] = (byte) (w >>> 24);
            i += 1;
        }
        return b;
    }

    // ----- system-register moves (MRS/MSR) ---------------------------------
    // A system register is (op0,op1,CRn,CRm,op2); op0 is 2/3 and only its low bit
    // (o0) is encoded. sysReg packs the fixed field so msr/mrs just add L and Rt.
    // (A64 exposes these as a Sys record, whose synthesised equals/hashCode lower to
    // invokedynamic — unavailable on metal — so the shared path uses these ints.)
    public static int sysReg(int op0, int op1, int crn, int crm, int op2)
    {
        return ((op0 & 1) << 19) | ((op1 & 7) << 16) | ((crn & 0xF) << 12)
             | ((crm & 0xF) << 8) | ((op2 & 7) << 5);
    }
    /** {@code MSR sysreg, Xt} — write a general register into a system register. */
    public static int msr(int sysReg, int rt)
    {
        return 0xD510_0000 | sysReg | rt;
    }
    /** {@code MRS Xt, sysreg} — read a system register into a general register. */
    public static int mrs(int rt, int sysReg)
    {
        return 0xD510_0000 | (1 << 21) | sysReg | rt;
    }

    // Boot-path system registers (PLAN.md §5.1), packed for msr/mrs.
    public static final int CurrentEL   = sysReg(3, 0,  4, 2, 2);   // S3_0_C4_C2_2 (op2=2; op2=0 is SPSel)
    public static final int MPIDR_EL1   = sysReg(3, 0,  0, 0, 5);   // affinity: low bits = core id
    public static final int HCR_EL2     = sysReg(3, 4,  1, 1, 0);
    public static final int CPTR_EL2    = sysReg(3, 4,  1, 1, 2);
    public static final int CNTHCTL_EL2 = sysReg(3, 4, 14, 1, 0);
    public static final int CNTVOFF_EL2 = sysReg(3, 4, 14, 0, 3);
    public static final int MDCR_EL2    = sysReg(3, 4,  1, 1, 1);   // HPMN: event counters EL1/EL0 may use; TPM traps
    // The performance monitors (ARM ARM D13; Cortex-A72 TRM ch. 11): control, enable, cycle counter, filter
    public static final int PMCR_EL0       = sysReg(3, 3,  9, 12, 0);
    public static final int PMCNTENSET_EL0 = sysReg(3, 3,  9, 12, 1);
    public static final int PMCCNTR_EL0    = sysReg(3, 3,  9, 13, 0);
    public static final int PMCCFILTR_EL0  = sysReg(3, 3, 14, 15, 7);

    /** {@code PMEVTYPERn_EL0}: event counter {@code n}'s event (S3_3_C14_C(12 + n/8)_(n%8)). */
    public static int pmevtyper(int n)
    {
        return sysReg(3, 3, 14, 12 + (n >> 3), n & 7);
    }

    /** {@code PMEVCNTRn_EL0}: event counter {@code n} (S3_3_C14_C(8 + n/8)_(n%8)). */
    public static int pmevcntr(int n)
    {
        return sysReg(3, 3, 14, 8 + (n >> 3), n & 7);
    }
    public static final int SCTLR_EL1   = sysReg(3, 0,  1, 0, 0);
    public static final int CPACR_EL1   = sysReg(3, 0,  1, 0, 2);
    public static final int MAIR_EL1    = sysReg(3, 0, 10, 2, 0);   // memory attribute indirection
    public static final int TCR_EL1     = sysReg(3, 0,  2, 0, 2);   // translation control
    public static final int TTBR0_EL1   = sysReg(3, 0,  2, 0, 0);   // translation table base
    public static final int SP_EL1      = sysReg(3, 4,  4, 1, 0);   // EL1 stack pointer (set from EL2)
    public static final int SPSR_EL2    = sysReg(3, 4,  4, 0, 0);
    public static final int ELR_EL2     = sysReg(3, 4,  4, 0, 1);
    public static final int VBAR_EL1    = sysReg(3, 0, 12, 0, 0);   // exception vector base
    public static final int ESR_EL1     = sysReg(3, 0,  5, 2, 0);   // exception syndrome
    public static final int ELR_EL1     = sysReg(3, 0,  4, 0, 1);   // faulting PC / return PC
    public static final int SPSR_EL1    = sysReg(3, 0,  4, 0, 0);   // saved PSTATE (for context switch)
    public static final int FAR_EL1     = sysReg(3, 0,  6, 0, 0);   // faulting address
    public static final int TPIDR_EL1   = sysReg(3, 0, 13, 0, 4);   // software thread id: the running task's stack limit
    public static final int TPIDR_EL0   = sysReg(3, 3, 13, 0, 2);   // software thread id: the running task's id + 1 (thin locks)
    public static final int CNTFRQ_EL0    = sysReg(3, 3, 14, 0, 0); // generic-timer frequency (Hz)
    public static final int CNTPCT_EL0    = sysReg(3, 3, 14, 0, 1); // physical count (free-running)
    public static final int CNTP_CTL_EL0  = sysReg(3, 3, 14, 2, 1); // EL1 physical timer control (enable/imask/istatus)
    public static final int CNTP_TVAL_EL0 = sysReg(3, 3, 14, 2, 0); // ... its countdown timer value
    // The VIRTUAL timer and count: what a guest under a hypervisor owns (QEMU virt with -accel hvf leaves the physical
    // timer unemulated -- an access is UNDEFINED). Baseline lowers the CNTP intrinsics to these when compiler.Target says so.
    public static final int CNTVCT_EL0    = sysReg(3, 3, 14, 0, 2); // virtual count
    public static final int CNTV_CTL_EL0  = sysReg(3, 3, 14, 3, 1); // EL1 virtual timer control
    public static final int CNTV_TVAL_EL0 = sysReg(3, 3, 14, 3, 0); // ... its countdown timer value
    public static final int DAIF          = sysReg(3, 3,  4, 2, 1); // interrupt mask state (bit7 = I)

    /** {@code MSR DAIFClr, #imm} — unmask the given DAIF bits (imm bit1 = IRQ). */
    public static int msrDaifClr(int imm4)
    {
        return 0xD500_401F | (3 << 16) | ((imm4 & 0xF) << 8) | (7 << 5);
    }
    /** {@code MSR DAIFSet, #imm} — mask the given DAIF bits (imm bit1 = IRQ). */
    public static int msrDaifSet(int imm4)
    {
        return 0xD500_401F | (3 << 16) | ((imm4 & 0xF) << 8) | (6 << 5);
    }

    /** Compose a 64-bit immediate into up to four MOVZ/MOVK words in x{@code rd}. */
    public static int[] loadImm64(int rd, long value)
    {
        int[] tmp = new int[4];
        int n = 0;
        for (int hw = 0; hw < 4; hw++)
        {
            int lane = (int) ((value >>> (hw * 16)) & 0xFFFF);
            if (lane == 0 && n > 0)
            {
                continue;
            }
            if (lane == 0 && hw != 3 && value != 0)
            {
                continue;
            }
            tmp[n] = n == 0 ? movz(rd, lane, hw) : movk(rd, lane, hw);
            n++;
        }
        if (n == 0)
        {
            tmp[n] = movz(rd, 0, 0);
            n++;
        }
        int[] out = new int[n];
        for (int i = 0; i < n; i++)
        {
            out[i] = tmp[i];
        }
        return out;
    }

    // ----- floating point (scalar S=32-bit, D=64-bit) -----
    // The operand stack stays in GP registers holding raw float/double BITS; each FP op moves the bits
    // into scratch FP regs (v0/v1), computes, and moves the result back. FMOV here is a bit copy (no
    // numeric conversion). Register numbers are the same 0..31 encoding for X/W and S/D/V.

    /** {@code FMOV Sd, Wn} — copy 32 GP bits into a single-precision reg (no conversion). */
    public static int fmovWtoS(int sd, int wn) { return 0x1E27_0000 | (wn << 5) | sd; }
    /** {@code FMOV Wd, Sn} — copy single-precision bits back to a GP reg. */
    public static int fmovStoW(int wd, int sn) { return 0x1E26_0000 | (sn << 5) | wd; }
    /** {@code FMOV Dd, Xn} — copy 64 GP bits into a double-precision reg. */
    public static int fmovXtoD(int dd, int xn) { return 0x9E67_0000 | (xn << 5) | dd; }
    /** {@code FMOV Xd, Dn} — copy double-precision bits back to a GP reg. */
    public static int fmovDtoX(int xd, int dn) { return 0x9E66_0000 | (dn << 5) | xd; }

    /** {@code FMOV Dd, Dn} -- a register copy (ARM ARM C7.2: FP data-processing, 1 source, opcode 000000). */
    public static int fmovDD(int dd, int dn)
    {
        return 0x1E60_4000 | (dn << 5) | dd;
    }

    /** {@code LDR Dt, [Xn|SP, #off]} -- unsigned scaled offset: a multiple of 8 in 0..32760. */
    public static int ldrd(int dt, int xn, int off)
    {
        return 0xFD40_0000 | ((off >> 3) << 10) | (xn << 5) | dt;
    }

    /** {@code STR Dt, [Xn|SP, #off]} -- as {@link #ldrd}. */
    public static int strd(int dt, int xn, int off)
    {
        return 0xFD00_0000 | ((off >> 3) << 10) | (xn << 5) | dt;
    }

    /** {@code LDR St, [Xn|SP, #off]} -- unsigned scaled offset: a multiple of 4 in 0..16380 (ARM ARM C6.2). */
    public static int ldrs(int st, int xn, int off)
    {
        return 0xBD40_0000 | ((off >> 2) << 10) | (xn << 5) | st;
    }

    /** {@code STR St, [Xn|SP, #off]} -- as {@link #ldrs}. */
    public static int strs(int st, int xn, int off)
    {
        return 0xBD00_0000 | ((off >> 2) << 10) | (xn << 5) | st;
    }

    /** {@code FMOV Dd, #imm} -- the double {@link #fpImm8D} encodes as {@code imm8} (ARM ARM C7.2). */
    public static int fmovDimm(int dd, int imm8)
    {
        return 0x1E60_1000 | (imm8 << 13) | dd;
    }

    /** {@code FMOV Sd, #imm} -- the float {@link #fpImm8S} encodes as {@code imm8}; clears the rest of the register. */
    public static int fmovSimm(int sd, int imm8)
    {
        return 0x1E20_1000 | (imm8 << 13) | sd;
    }

    /**
     * The {@code imm8} of the double with these bits, or -1 when it has none. VFPExpandImm (ARM ARM, shared
     * pseudocode): sign : NOT(b) : b x 8 : cd : efgh : 48 zeros, for imm8 = a b c d e f g h.
     */
    public static int fpImm8D(long bits)
    {
        if ((bits & 0x0000_FFFF_FFFF_FFFFL) != 0L)
        {
            return -1;
        }
        int top = (int) (bits >>> 48);                       // sign, 11 exponent bits, 4 fraction bits
        int rep = (top >>> 6) & 0x1FF;                        // NOT(b) : b x 8
        if (rep != 0x100 && rep != 0x0FF)
        {
            return -1;
        }
        int b = rep == 0x0FF ? 1 : 0;
        return ((top >>> 15) << 7) | (b << 6) | (top & 0x3F);
    }

    /** As {@link #fpImm8D} for the float with these bits: sign : NOT(b) : b x 5 : cd : efgh : 19 zeros. */
    public static int fpImm8S(int bits)
    {
        if ((bits & 0x0007_FFFF) != 0)
        {
            return -1;
        }
        int top = bits >>> 19;                                // sign, 8 exponent bits, 4 fraction bits
        int rep = (top >>> 6) & 0x3F;                         // NOT(b) : b x 5
        if (rep != 0x20 && rep != 0x1F)
        {
            return -1;
        }
        int b = rep == 0x1F ? 1 : 0;
        return ((top >>> 12) << 7) | (b << 6) | (top & 0x3F);
    }

    public static int fadds(int d, int n, int m) { return 0x1E20_2800 | (m << 16) | (n << 5) | d; }
    public static int faddd(int d, int n, int m) { return 0x1E60_2800 | (m << 16) | (n << 5) | d; }
    public static int fsubs(int d, int n, int m) { return 0x1E20_3800 | (m << 16) | (n << 5) | d; }
    public static int fsubd(int d, int n, int m) { return 0x1E60_3800 | (m << 16) | (n << 5) | d; }
    public static int fmuls(int d, int n, int m) { return 0x1E20_0800 | (m << 16) | (n << 5) | d; }
    public static int fmuld(int d, int n, int m) { return 0x1E60_0800 | (m << 16) | (n << 5) | d; }
    public static int fdivs(int d, int n, int m) { return 0x1E20_1800 | (m << 16) | (n << 5) | d; }
    public static int fdivd(int d, int n, int m) { return 0x1E60_1800 | (m << 16) | (n << 5) | d; }
    public static int fnegs(int d, int n) { return 0x1E21_4000 | (n << 5) | d; }
    public static int fnegd(int d, int n) { return 0x1E61_4000 | (n << 5) | d; }
    /** {@code FSQRT Sd, Sn} -- IEEE 754 square root, correctly rounded (ARM ARM C7.2: FP data-processing, 1 source). */
    public static int fsqrts(int d, int n)
    {
        return 0x1E21_C000 | (n << 5) | d;
    }
    /** {@code FSQRT Dd, Dn} -- as {@link #fsqrts}, double precision (ftype 01). */
    public static int fsqrtd(int d, int n)
    {
        return 0x1E61_C000 | (n << 5) | d;
    }

    public static int scvtfSW(int sd, int wn) { return 0x1E22_0000 | (wn << 5) | sd; }   // i2f
    public static int scvtfDW(int dd, int wn) { return 0x1E62_0000 | (wn << 5) | dd; }   // i2d
    public static int scvtfSX(int sd, int xn) { return 0x9E22_0000 | (xn << 5) | sd; }   // l2f
    public static int scvtfDX(int dd, int xn) { return 0x9E62_0000 | (xn << 5) | dd; }   // l2d
    public static int fcvtzsWS(int wd, int sn) { return 0x1E38_0000 | (sn << 5) | wd; }  // f2i (saturating)
    public static int fcvtzsXS(int xd, int sn) { return 0x9E38_0000 | (sn << 5) | xd; }  // f2l
    public static int fcvtzsWD(int wd, int dn) { return 0x1E78_0000 | (dn << 5) | wd; }  // d2i
    public static int fcvtzsXD(int xd, int dn) { return 0x9E78_0000 | (dn << 5) | xd; }  // d2l
    public static int fcvtDS(int dd, int sn) { return 0x1E22_C000 | (sn << 5) | dd; }    // f2d
    public static int fcvtSD(int sd, int dn) { return 0x1E62_4000 | (dn << 5) | sd; }    // d2f

    public static int fcmps(int n, int m) { return 0x1E20_2000 | (m << 16) | (n << 5); } // FCMP Sn,Sm
    public static int fcmpd(int n, int m) { return 0x1E60_2000 | (m << 16) | (n << 5); } // FCMP Dn,Dm
}
