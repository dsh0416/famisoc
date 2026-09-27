package famisoc.cpu

import chisel3._
import chisel3.util._

object CpuInstructionKind {
  val KRead = 0.U(4.W); val KStore = 1.U(4.W); val KRmw = 2.U(4.W); val KBranch = 3.U(4.W)
  val KImplied = 4.U(4.W); val KAcc = 5.U(4.W); val KJmp = 6.U(4.W); val KJmpInd = 7.U(4.W)
  val KJsr = 8.U(4.W); val KRts = 9.U(4.W); val KRti = 10.U(4.W); val KBrk = 11.U(4.W)
  val KPush = 12.U(4.W); val KPull = 13.U(4.W); val KJam = 14.U(4.W)
}

/** NMOS 6502 decode, including the undocumented instruction families. */
class CpuDecoder extends Module {
  val io = IO(new Bundle {
    val code = Input(UInt(8.W))
    val kind = Output(UInt(4.W))
    val operation = Output(UInt(6.W))
    val mode = Output(UInt(4.W))
  })
  import CpuInstructionKind._
  def entry(kind: UInt, operation: UInt = CpuOperation.Nop, mode: UInt = AddressMode.Imp): BigInt =
    (kind.litValue << 10) | (operation.litValue << 4) | mode.litValue
  val entries = Array.fill(256)(entry(KImplied))
  // cc=01 ALU group.
  val group1Ops = Seq(CpuOperation.Ora, CpuOperation.And, CpuOperation.Eor, CpuOperation.Adc,
    CpuOperation.Sta, CpuOperation.Lda, CpuOperation.Cmp, CpuOperation.Sbc)
  val group1Modes = Seq(AddressMode.IndX, AddressMode.Zp, AddressMode.Imm, AddressMode.Abs,
    AddressMode.IndY, AddressMode.ZpX, AddressMode.AbsY, AddressMode.AbsX)
  for (aaa <- 0 until 8; bbb <- 0 until 8 if !(aaa == 4 && bbb == 2)) {
    entries((aaa << 5) | (bbb << 2) | 1) =
      entry(if (aaa == 4) KStore else KRead, group1Ops(aaa), group1Modes(bbb))
  }
  val readInstructions = Seq(
    (0x24, CpuOperation.Bit, AddressMode.Zp), (0x2c, CpuOperation.Bit, AddressMode.Abs),
    (0xa0, CpuOperation.Ldy, AddressMode.Imm), (0xa4, CpuOperation.Ldy, AddressMode.Zp),
    (0xb4, CpuOperation.Ldy, AddressMode.ZpX), (0xac, CpuOperation.Ldy, AddressMode.Abs),
    (0xbc, CpuOperation.Ldy, AddressMode.AbsX), (0xa2, CpuOperation.Ldx, AddressMode.Imm),
    (0xa6, CpuOperation.Ldx, AddressMode.Zp), (0xb6, CpuOperation.Ldx, AddressMode.ZpY),
    (0xae, CpuOperation.Ldx, AddressMode.Abs), (0xbe, CpuOperation.Ldx, AddressMode.AbsY),
    (0xc0, CpuOperation.Cpy, AddressMode.Imm), (0xc4, CpuOperation.Cpy, AddressMode.Zp),
    (0xcc, CpuOperation.Cpy, AddressMode.Abs), (0xe0, CpuOperation.Cpx, AddressMode.Imm),
    (0xe4, CpuOperation.Cpx, AddressMode.Zp), (0xec, CpuOperation.Cpx, AddressMode.Abs))
  for ((c, o, m) <- readInstructions) entries(c) = entry(KRead, o, m)
  val stores = Seq((0x84, CpuOperation.Sty, AddressMode.Zp), (0x94, CpuOperation.Sty, AddressMode.ZpX),
    (0x8c, CpuOperation.Sty, AddressMode.Abs), (0x86, CpuOperation.Stx, AddressMode.Zp),
    (0x96, CpuOperation.Stx, AddressMode.ZpY), (0x8e, CpuOperation.Stx, AddressMode.Abs))
  for ((c, o, m) <- stores) entries(c) = entry(KStore, o, m)
  val rmws = Seq(
    (0x06, CpuOperation.Asl, AddressMode.Zp), (0x16, CpuOperation.Asl, AddressMode.ZpX), (0x0e, CpuOperation.Asl, AddressMode.Abs), (0x1e, CpuOperation.Asl, AddressMode.AbsX),
    (0x26, CpuOperation.Rol, AddressMode.Zp), (0x36, CpuOperation.Rol, AddressMode.ZpX), (0x2e, CpuOperation.Rol, AddressMode.Abs), (0x3e, CpuOperation.Rol, AddressMode.AbsX),
    (0x46, CpuOperation.Lsr, AddressMode.Zp), (0x56, CpuOperation.Lsr, AddressMode.ZpX), (0x4e, CpuOperation.Lsr, AddressMode.Abs), (0x5e, CpuOperation.Lsr, AddressMode.AbsX),
    (0x66, CpuOperation.Ror, AddressMode.Zp), (0x76, CpuOperation.Ror, AddressMode.ZpX), (0x6e, CpuOperation.Ror, AddressMode.Abs), (0x7e, CpuOperation.Ror, AddressMode.AbsX),
    (0xc6, CpuOperation.Dec, AddressMode.Zp), (0xd6, CpuOperation.Dec, AddressMode.ZpX), (0xce, CpuOperation.Dec, AddressMode.Abs), (0xde, CpuOperation.Dec, AddressMode.AbsX),
    (0xe6, CpuOperation.Inc, AddressMode.Zp), (0xf6, CpuOperation.Inc, AddressMode.ZpX), (0xee, CpuOperation.Inc, AddressMode.Abs), (0xfe, CpuOperation.Inc, AddressMode.AbsX))
  for ((c, o, m) <- rmws) entries(c) = entry(KRmw, o, m)
  val accOps = Seq((0x0a, CpuOperation.Asl), (0x2a, CpuOperation.Rol), (0x4a, CpuOperation.Lsr), (0x6a, CpuOperation.Ror))
  for ((c, o) <- accOps) entries(c) = entry(KAcc, o, AddressMode.Acc)
  for (c <- Seq(0x10,0x30,0x50,0x70,0x90,0xb0,0xd0,0xf0)) entries(c) = entry(KBranch, mode = AddressMode.Rel)
  entries(0x4c) = entry(KJmp, mode = AddressMode.Abs)
  entries(0x6c) = entry(KJmpInd, mode = AddressMode.Abs)
  entries(0x20) = entry(KJsr, mode = AddressMode.Abs)
  entries(0x60) = entry(KRts)
  entries(0x40) = entry(KRti)
  entries(0x00) = entry(KBrk)
  for (c <- Seq(0x48, 0x08)) entries(c) = entry(KPush)
  for (c <- Seq(0x68, 0x28)) entries(c) = entry(KPull)
  for (c <- Seq(0x02,0x12,0x22,0x32,0x42,0x52,0x62,0x72,0x92,0xb2,0xd2,0xf2)) entries(c) = entry(KJam)

  val compoundModes = Seq(0x03 -> AddressMode.IndX, 0x07 -> AddressMode.Zp,
    0x0f -> AddressMode.Abs, 0x13 -> AddressMode.IndY, 0x17 -> AddressMode.ZpX,
    0x1b -> AddressMode.AbsY, 0x1f -> AddressMode.AbsX)
  for ((base, op) <- Seq(0x00 -> CpuOperation.Slo, 0x20 -> CpuOperation.Rla,
    0x40 -> CpuOperation.Sre, 0x60 -> CpuOperation.Rra, 0xc0 -> CpuOperation.Dcp, 0xe0 -> CpuOperation.Isc);
    (offset, addressMode) <- compoundModes) entries(base + offset) = entry(KRmw, op, addressMode)
  for ((code, addressMode) <- Seq(0x83 -> AddressMode.IndX, 0x87 -> AddressMode.Zp,
    0x8f -> AddressMode.Abs, 0x97 -> AddressMode.ZpY)) entries(code) = entry(KStore, CpuOperation.Sax, addressMode)
  for ((code, addressMode) <- Seq(0xa3 -> AddressMode.IndX, 0xa7 -> AddressMode.Zp,
    0xaf -> AddressMode.Abs, 0xb3 -> AddressMode.IndY, 0xb7 -> AddressMode.ZpY,
    0xbf -> AddressMode.AbsY)) entries(code) = entry(KRead, CpuOperation.Lax, addressMode)
  for ((code, op) <- Seq(0x0b -> CpuOperation.Anc, 0x2b -> CpuOperation.Anc,
    0x4b -> CpuOperation.Alr, 0x6b -> CpuOperation.Arr, 0x8b -> CpuOperation.Xaa,
    0xab -> CpuOperation.Lxa, 0xcb -> CpuOperation.Axs, 0xeb -> CpuOperation.Sbc))
    entries(code) = entry(KRead, op, AddressMode.Imm)
  for ((code, op, addressMode) <- Seq((0x93, CpuOperation.Ahx, AddressMode.IndY),
    (0x9f, CpuOperation.Ahx, AddressMode.AbsY), (0x9b, CpuOperation.Tas, AddressMode.AbsY),
    (0x9c, CpuOperation.Shy, AddressMode.AbsX), (0x9e, CpuOperation.Shx, AddressMode.AbsY)))
    entries(code) = entry(KStore, op, addressMode)
  entries(0xbb) = entry(KRead, CpuOperation.Las, AddressMode.AbsY)
  for ((codes, addressMode) <- Seq(
    Seq(0x80, 0x82, 0x89, 0xc2, 0xe2) -> AddressMode.Imm,
    Seq(0x04, 0x44, 0x64) -> AddressMode.Zp,
    Seq(0x14, 0x34, 0x54, 0x74, 0xd4, 0xf4) -> AddressMode.ZpX,
    Seq(0x0c) -> AddressMode.Abs,
    Seq(0x1c, 0x3c, 0x5c, 0x7c, 0xdc, 0xfc) -> AddressMode.AbsX);
    code <- codes) entries(code) = entry(KRead, CpuOperation.Nop, addressMode)

  // One packed lookup shares the address selection across all decode fields.
  val decoded = VecInit(entries.toSeq.map(_.U(16.W)))(io.code)
  io.kind := decoded(13, 10)
  io.operation := decoded(9, 4)
  io.mode := decoded(3, 0)
}
