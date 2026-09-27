package famisoc.sim

import chisel3._
import chisel3.util._
import chisel3.simulator.scalatest.ChiselSim
import famisoc.cpu.{CpuDecoder, CpuOperation, AddressMode}
import org.scalatest.flatspec.AnyFlatSpec

/** Frozen pre-optimization priority decoder: independent of the new ROM table. */
class CpuDecodeEquivalence extends Module {
  val io = IO(new Bundle {
    val code = Input(UInt(8.W))
    val matches = Output(Bool())
  })
  val KRead = 0.U(4.W); val KStore = 1.U(4.W); val KRmw = 2.U(4.W); val KBranch = 3.U(4.W)
  val KImplied = 4.U(4.W); val KAcc = 5.U(4.W); val KJmp = 6.U(4.W); val KJmpInd = 7.U(4.W)
  val KJsr = 8.U(4.W); val KRts = 9.U(4.W); val KRti = 10.U(4.W); val KBrk = 11.U(4.W)
  val KPush = 12.U(4.W); val KPull = 13.U(4.W); val KJam = 14.U(4.W)
  val decodedKind = WireDefault(KImplied); val decodedOp = WireDefault(CpuOperation.Nop)
  val decodedMode = WireDefault(AddressMode.Imp)
  val code = io.code

  // cc=01 ALU group.
  val group1Ops = Seq(CpuOperation.Ora, CpuOperation.And, CpuOperation.Eor, CpuOperation.Adc,
    CpuOperation.Sta, CpuOperation.Lda, CpuOperation.Cmp, CpuOperation.Sbc)
  val group1Modes = Seq(AddressMode.IndX, AddressMode.Zp, AddressMode.Imm, AddressMode.Abs,
    AddressMode.IndY, AddressMode.ZpX, AddressMode.AbsY, AddressMode.AbsX)
  for (aaa <- 0 until 8; bbb <- 0 until 8 if !(aaa == 4 && bbb == 2)) {
    when(code === ((aaa << 5) | (bbb << 2) | 1).U) {
      decodedOp := group1Ops(aaa); decodedMode := group1Modes(bbb)
      decodedKind := Mux(aaa.U === 4.U, KStore, KRead)
    }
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
  for ((c, o, m) <- readInstructions) when(code === c.U) { decodedKind := KRead; decodedOp := o; decodedMode := m }
  val stores = Seq((0x84, CpuOperation.Sty, AddressMode.Zp), (0x94, CpuOperation.Sty, AddressMode.ZpX),
    (0x8c, CpuOperation.Sty, AddressMode.Abs), (0x86, CpuOperation.Stx, AddressMode.Zp),
    (0x96, CpuOperation.Stx, AddressMode.ZpY), (0x8e, CpuOperation.Stx, AddressMode.Abs))
  for ((c, o, m) <- stores) when(code === c.U) { decodedKind := KStore; decodedOp := o; decodedMode := m }
  val rmws = Seq(
    (0x06, CpuOperation.Asl, AddressMode.Zp), (0x16, CpuOperation.Asl, AddressMode.ZpX), (0x0e, CpuOperation.Asl, AddressMode.Abs), (0x1e, CpuOperation.Asl, AddressMode.AbsX),
    (0x26, CpuOperation.Rol, AddressMode.Zp), (0x36, CpuOperation.Rol, AddressMode.ZpX), (0x2e, CpuOperation.Rol, AddressMode.Abs), (0x3e, CpuOperation.Rol, AddressMode.AbsX),
    (0x46, CpuOperation.Lsr, AddressMode.Zp), (0x56, CpuOperation.Lsr, AddressMode.ZpX), (0x4e, CpuOperation.Lsr, AddressMode.Abs), (0x5e, CpuOperation.Lsr, AddressMode.AbsX),
    (0x66, CpuOperation.Ror, AddressMode.Zp), (0x76, CpuOperation.Ror, AddressMode.ZpX), (0x6e, CpuOperation.Ror, AddressMode.Abs), (0x7e, CpuOperation.Ror, AddressMode.AbsX),
    (0xc6, CpuOperation.Dec, AddressMode.Zp), (0xd6, CpuOperation.Dec, AddressMode.ZpX), (0xce, CpuOperation.Dec, AddressMode.Abs), (0xde, CpuOperation.Dec, AddressMode.AbsX),
    (0xe6, CpuOperation.Inc, AddressMode.Zp), (0xf6, CpuOperation.Inc, AddressMode.ZpX), (0xee, CpuOperation.Inc, AddressMode.Abs), (0xfe, CpuOperation.Inc, AddressMode.AbsX))
  for ((c, o, m) <- rmws) when(code === c.U) { decodedKind := KRmw; decodedOp := o; decodedMode := m }
  val accOps = Seq((0x0a, CpuOperation.Asl), (0x2a, CpuOperation.Rol), (0x4a, CpuOperation.Lsr), (0x6a, CpuOperation.Ror))
  for ((c, o) <- accOps) when(code === c.U) { decodedKind := KAcc; decodedOp := o; decodedMode := AddressMode.Acc }
  for (c <- Seq(0x10,0x30,0x50,0x70,0x90,0xb0,0xd0,0xf0)) when(code === c.U) { decodedKind := KBranch; decodedMode := AddressMode.Rel }
  when(code === "h4c".U) { decodedKind := KJmp; decodedMode := AddressMode.Abs }
  when(code === "h6c".U) { decodedKind := KJmpInd; decodedMode := AddressMode.Abs }
  when(code === "h20".U) { decodedKind := KJsr; decodedMode := AddressMode.Abs }
  when(code === "h60".U) { decodedKind := KRts }
  when(code === "h40".U) { decodedKind := KRti }
  when(code === "h00".U) { decodedKind := KBrk }
  for (c <- Seq(0x48, 0x08)) when(code === c.U) { decodedKind := KPush }
  for (c <- Seq(0x68, 0x28)) when(code === c.U) { decodedKind := KPull }
  for (c <- Seq(0x02,0x12,0x22,0x32,0x42,0x52,0x62,0x72,0x92,0xb2,0xd2,0xf2)) when(code === c.U) { decodedKind := KJam }

  val decoder = Module(new CpuDecoder)
  decoder.io.code := io.code
  io.matches := decoder.io.kind === decodedKind && decoder.io.operation === decodedOp && decoder.io.mode === decodedMode
}

class CpuDecodeSpec extends AnyFlatSpec with ChiselSim {
  "Decode ROM" should "preserve the official and KIL decodes while adding undocumented instructions" in {
    simulate(new CpuDecodeEquivalence) { dut =>
      val documented = OfficialOpcodes.hex.map(Integer.parseInt(_, 16))
      val kil = Seq(0x02,0x12,0x22,0x32,0x42,0x52,0x62,0x72,0x92,0xb2,0xd2,0xf2)
      for (code <- documented ++ kil) {
        dut.io.code.poke(code)
        dut.io.matches.expect(true)
      }
    }
  }
}
