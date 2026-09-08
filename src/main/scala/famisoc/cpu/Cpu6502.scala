package famisoc.cpu

import chisel3._
import chisel3.util._
import famisoc.bus.CpuPort

object CpuOperation {
  val Nop = 0.U(5.W); val Ora = 1.U(5.W); val And = 2.U(5.W); val Eor = 3.U(5.W)
  val Adc = 4.U(5.W); val Sta = 5.U(5.W); val Lda = 6.U(5.W); val Cmp = 7.U(5.W)
  val Sbc = 8.U(5.W); val Asl = 9.U(5.W); val Rol = 10.U(5.W); val Lsr = 11.U(5.W)
  val Ror = 12.U(5.W); val Stx = 13.U(5.W); val Ldx = 14.U(5.W); val Dec = 15.U(5.W)
  val Inc = 16.U(5.W); val Bit = 17.U(5.W); val Sty = 18.U(5.W); val Ldy = 19.U(5.W)
  val Cpy = 20.U(5.W); val Cpx = 21.U(5.W)
}

object AddressMode {
  val Imp = 0.U(4.W); val Acc = 1.U(4.W); val Imm = 2.U(4.W); val Zp = 3.U(4.W)
  val ZpX = 4.U(4.W); val ZpY = 5.U(4.W); val Abs = 6.U(4.W); val AbsX = 7.U(4.W)
  val AbsY = 8.U(4.W); val IndX = 9.U(4.W); val IndY = 10.U(4.W); val Rel = 11.U(4.W)
}

class CpuDebug extends Bundle {
  val pc = UInt(16.W)
  val a = UInt(8.W)
  val x = UInt(8.W)
  val y = UInt(8.W)
  val sp = UInt(8.W)
  val status = UInt(8.W)
  val opcode = UInt(8.W)
  val sync = Bool()
  val jammed = Bool()
}

/** Cycle-stepped Ricoh 2A03 CPU core.
  *
  * All documented NMOS 6502 instructions and addressing modes are implemented,
  * including dummy bus accesses, page-cross penalties, the indirect-JMP wrap
  * bug, interrupt entry, and read/modify/write double writes. The decimal flag
  * remains software-visible but arithmetic is always binary. Unknown opcodes
  * execute as two-cycle NOPs; the twelve KIL opcodes stop the core until reset.
  */
class Cpu6502 extends Module {
  val io = IO(new Bundle {
    val bus = Flipped(new CpuPort)
    val irq = Input(Bool())
    val nmi = Input(Bool())
    val debug = Output(new CpuDebug)
  })

  val C = 0; val Z = 1; val I = 2; val D = 3; val B = 4; val U = 5; val V = 6; val N = 7
  // Reset performs three non-writing stack cycles, taking S from $00 to $FD.
  val pc = RegInit(0.U(16.W)); val sp = RegInit(0.U(8.W))
  val a = RegInit(0.U(8.W)); val x = RegInit(0.U(8.W)); val y = RegInit(0.U(8.W))
  val p = RegInit("h24".U(8.W)); val opcode = RegInit(0.U(8.W))
  val operand = Reg(UInt(8.W)); val low = Reg(UInt(8.W)); val pointer = Reg(UInt(8.W))
  val effective = Reg(UInt(16.W)); val baseHigh = Reg(UInt(8.W)); val memoryData = Reg(UInt(8.W))
  val originalMemoryData = Reg(UInt(8.W))
  val operation = RegInit(CpuOperation.Nop); val mode = RegInit(AddressMode.Imp)
  val pageCross = RegInit(false.B); val interruptVector = RegInit("hfffe".U(16.W))
  val interruptBreak = RegInit(false.B)
  val nmiLast = RegNext(io.nmi, false.B); val nmiPending = RegInit(false.B)
  when(io.nmi && !nmiLast) { nmiPending := true.B }

  private val states = chisel3.util.Enum(53)
  val Seq(reset0, reset1, resetStack0, resetStack1, resetStack2, vectorLow, vectorHigh,
    fetch, implied, accumulator, immediate, zeroPage, zeroIndex, absoluteLow, absoluteHigh,
    indexedCheck, indirectXDummy, indirectXLow, indirectXHigh, indirectYLow) = states.take(20)
  val Seq(indirectYHigh, memoryRead, memoryWrite, rmwRead, rmwDummy, rmwWrite, branchOffset,
    branchTaken, branchCross, jmpIndirectLow, jmpIndirectHigh, jsrDummy, jsrPushHigh, jsrPushLow,
    jsrTargetHigh, stackPush, stackPullDummy, stackPull, rtsDummy, rtsStackDummy) = states.slice(20, 40)
  val Seq(rtsPullLow, rtsPullHigh, rtsFinish, rtiDummy, rtiStackDummy, rtiPullStatus, rtiPullLow,
    rtiPullHigh, interruptDummy, interruptPushHigh, interruptPushLow, interruptPushStatus,
    jammed) = states.drop(40)
  val state = RegInit(reset0)

  val KRead = 0.U(4.W); val KStore = 1.U(4.W); val KRmw = 2.U(4.W); val KBranch = 3.U(4.W)
  val KImplied = 4.U(4.W); val KAcc = 5.U(4.W); val KJmp = 6.U(4.W); val KJmpInd = 7.U(4.W)
  val KJsr = 8.U(4.W); val KRts = 9.U(4.W); val KRti = 10.U(4.W); val KBrk = 11.U(4.W)
  val KPush = 12.U(4.W); val KPull = 13.U(4.W); val KJam = 14.U(4.W)
  val decodedKind = WireDefault(KImplied); val decodedOp = WireDefault(CpuOperation.Nop)
  val decodedMode = WireDefault(AddressMode.Imp)
  val code = io.bus.readData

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

  val alu = Module(new CpuAlu)
  alu.io.left := a; alu.io.right := io.bus.readData; alu.io.carryIn := p(C); alu.io.operation := AluOp.Pass
  switch(operation) {
    is(CpuOperation.Ora) { alu.io.operation := AluOp.Or }
    is(CpuOperation.And) { alu.io.operation := AluOp.And }
    is(CpuOperation.Eor) { alu.io.operation := AluOp.Xor }
    is(CpuOperation.Adc) { alu.io.operation := AluOp.Adc }
    is(CpuOperation.Sbc) { alu.io.operation := AluOp.Sbc }
    is(CpuOperation.Cmp) { alu.io.operation := AluOp.Sbc; alu.io.carryIn := true.B }
    is(CpuOperation.Cpx) { alu.io.left := x; alu.io.operation := AluOp.Sbc; alu.io.carryIn := true.B }
    is(CpuOperation.Cpy) { alu.io.left := y; alu.io.operation := AluOp.Sbc; alu.io.carryIn := true.B }
    is(CpuOperation.Asl) { alu.io.operation := AluOp.Asl }
    is(CpuOperation.Lsr) { alu.io.operation := AluOp.Lsr }
    is(CpuOperation.Rol) { alu.io.operation := AluOp.Rol }
    is(CpuOperation.Ror) { alu.io.operation := AluOp.Ror }
  }
  val rmwInput = Mux(state === accumulator, a, io.bus.readData)
  when(state === accumulator || state === rmwRead) { alu.io.right := rmwInput }
  when(operation === CpuOperation.Dec) { alu.io.right := rmwInput - 1.U; alu.io.operation := AluOp.Pass }
  when(operation === CpuOperation.Inc) { alu.io.right := rmwInput + 1.U; alu.io.operation := AluOp.Pass }

  def setNZ(value: UInt): Unit = { p := Cat(value(7), p(6, 2), value === 0.U, p(0)) }
  def executeRead(value: UInt): Unit = {
    alu.io.right := value
    when(operation === CpuOperation.Lda) { a := value; setNZ(value) }
      .elsewhen(operation === CpuOperation.Ldx) { x := value; setNZ(value) }
      .elsewhen(operation === CpuOperation.Ldy) { y := value; setNZ(value) }
      .elsewhen(operation === CpuOperation.Bit) { p := Cat(value(7, 6), p(5, 2), (a & value) === 0.U, p(0)) }
      .elsewhen(operation === CpuOperation.Cmp || operation === CpuOperation.Cpx || operation === CpuOperation.Cpy) {
        p := Cat(alu.io.negative, p(6, 2), alu.io.zero, alu.io.carry)
      }.otherwise {
        a := alu.io.result
        p := Cat(alu.io.negative, Mux(operation === CpuOperation.Adc || operation === CpuOperation.Sbc, alu.io.overflow, p(V)),
          p(5, 2), alu.io.zero, Mux(operation === CpuOperation.Adc || operation === CpuOperation.Sbc, alu.io.carry, p(C)))
      }
  }
  val storeValue = MuxLookup(operation, a)(Seq(CpuOperation.Stx -> x, CpuOperation.Sty -> y))

  val stackAddress = Cat("h01".U(8.W), sp)
  io.bus.valid := state =/= jammed
  io.bus.write := false.B; io.bus.address := pc; io.bus.writeData := 0.U
  switch(state) {
    is(resetStack0) { io.bus.address := stackAddress }
    is(resetStack1) { io.bus.address := stackAddress }
    is(resetStack2) { io.bus.address := stackAddress }
    is(vectorLow) { io.bus.address := interruptVector }
    is(vectorHigh) { io.bus.address := interruptVector + 1.U }
    is(zeroIndex) { io.bus.address := operand }
    is(indexedCheck) { io.bus.address := Cat(baseHigh, effective(7, 0)) }
    is(indirectXDummy) { io.bus.address := operand }
    is(indirectXLow) { io.bus.address := pointer }
    is(indirectXHigh) { io.bus.address := (pointer + 1.U)(7, 0) }
    is(indirectYLow) { io.bus.address := operand }
    is(indirectYHigh) { io.bus.address := (operand + 1.U)(7, 0) }
    is(memoryRead) { io.bus.address := effective }
    is(memoryWrite) { io.bus.address := effective; io.bus.write := true.B; io.bus.writeData := storeValue }
    is(rmwRead) { io.bus.address := effective }
    is(rmwDummy) { io.bus.address := effective; io.bus.write := true.B; io.bus.writeData := originalMemoryData }
    is(rmwWrite) { io.bus.address := effective; io.bus.write := true.B; io.bus.writeData := memoryData }
    is(branchTaken) { io.bus.address := pc }
    is(branchCross) { io.bus.address := Cat(pc(15, 8), effective(7, 0)) }
    is(jmpIndirectLow) { io.bus.address := effective }
    is(jmpIndirectHigh) { io.bus.address := Cat(effective(15, 8), effective(7, 0) + 1.U) }
    is(jsrDummy) { io.bus.address := stackAddress }
    is(jsrPushHigh) { io.bus.address := stackAddress; io.bus.write := true.B; io.bus.writeData := pc(15, 8) }
    is(jsrPushLow) { io.bus.address := stackAddress; io.bus.write := true.B; io.bus.writeData := pc(7, 0) }
    is(stackPush) { io.bus.address := stackAddress; io.bus.write := true.B; io.bus.writeData := Mux(opcode === "h48".U, a, p | "h30".U) }
    is(stackPullDummy) { io.bus.address := stackAddress }
    is(stackPull) { io.bus.address := Cat("h01".U(8.W), sp + 1.U) }
    is(rtsStackDummy) { io.bus.address := stackAddress }
    is(rtsPullLow) { io.bus.address := Cat("h01".U(8.W), sp + 1.U) }
    is(rtsPullHigh) { io.bus.address := Cat("h01".U(8.W), sp + 1.U) }
    is(rtsFinish) { io.bus.address := pc }
    is(rtiStackDummy) { io.bus.address := stackAddress }
    is(rtiPullStatus) { io.bus.address := Cat("h01".U(8.W), sp + 1.U) }
    is(rtiPullLow) { io.bus.address := Cat("h01".U(8.W), sp + 1.U) }
    is(rtiPullHigh) { io.bus.address := Cat("h01".U(8.W), sp + 1.U) }
    is(interruptPushHigh) { io.bus.address := stackAddress; io.bus.write := true.B; io.bus.writeData := pc(15, 8) }
    is(interruptPushLow) { io.bus.address := stackAddress; io.bus.write := true.B; io.bus.writeData := pc(7, 0) }
    is(interruptPushStatus) {
      io.bus.address := stackAddress; io.bus.write := true.B
      io.bus.writeData := Mux(interruptBreak, p | "h30".U, (p | "h20".U) & "hef".U)
    }
  }

  when(io.bus.accept) {
    switch(state) {
      is(reset0) { state := reset1 }
      is(reset1) { state := resetStack0 }
      is(resetStack0) { sp := sp - 1.U; state := resetStack1 }
      is(resetStack1) { sp := sp - 1.U; state := resetStack2 }
      is(resetStack2) { sp := sp - 1.U; interruptVector := "hfffc".U; state := vectorLow }
      is(vectorLow) { low := io.bus.readData; state := vectorHigh }
      is(vectorHigh) { pc := Cat(io.bus.readData, low); p := p | "h24".U; state := fetch }
      is(fetch) {
        when(nmiPending || (io.irq && !p(I))) {
          interruptVector := Mux(nmiPending, "hfffa".U, "hfffe".U); interruptBreak := false.B
          nmiPending := false.B; state := interruptDummy
        }.otherwise {
          opcode := io.bus.readData; pc := pc + 1.U; operation := decodedOp; mode := decodedMode
          switch(decodedKind) {
            is(KRead) {
              when(decodedMode === AddressMode.Imm) { state := immediate }
                .elsewhen(decodedMode === AddressMode.Zp || decodedMode === AddressMode.ZpX || decodedMode === AddressMode.ZpY || decodedMode === AddressMode.IndX || decodedMode === AddressMode.IndY) { state := zeroPage }
                .otherwise { state := absoluteLow }
            }
            is(KStore) { state := Mux(decodedMode === AddressMode.Zp || decodedMode === AddressMode.ZpX || decodedMode === AddressMode.ZpY || decodedMode === AddressMode.IndX || decodedMode === AddressMode.IndY, zeroPage, absoluteLow) }
            is(KRmw) { state := Mux(decodedMode === AddressMode.Zp || decodedMode === AddressMode.ZpX, zeroPage, absoluteLow) }
            is(KBranch) { state := branchOffset }
            is(KImplied) { state := implied }
            is(KAcc) { state := accumulator }
            is(KJmp) { state := absoluteLow }
            is(KJmpInd) { state := absoluteLow }
            is(KJsr) { state := absoluteLow }
            is(KRts) { state := rtsDummy }
            is(KRti) { state := rtiDummy }
            is(KBrk) { state := interruptDummy; interruptVector := "hfffe".U; interruptBreak := true.B }
            is(KPush) { state := implied }
            is(KPull) { state := implied }
            is(KJam) { state := jammed }
          }
        }
      }
      is(implied) {
        switch(opcode) {
          is("h18".U) { p := p.bitSet(C.U, false.B) }; is("h38".U) { p := p.bitSet(C.U, true.B) }
          is("h58".U) { p := p.bitSet(I.U, false.B) }; is("h78".U) { p := p.bitSet(I.U, true.B) }
          is("hb8".U) { p := p.bitSet(V.U, false.B) }; is("hd8".U) { p := p.bitSet(D.U, false.B) }; is("hf8".U) { p := p.bitSet(D.U, true.B) }
          is("haa".U) { x := a; setNZ(a) }; is("h8a".U) { a := x; setNZ(x) }
          is("ha8".U) { y := a; setNZ(a) }; is("h98".U) { a := y; setNZ(y) }
          is("hba".U) { x := sp; setNZ(sp) }; is("h9a".U) { sp := x }
          is("he8".U) { x := x + 1.U; setNZ(x + 1.U) }; is("hca".U) { x := x - 1.U; setNZ(x - 1.U) }
          is("hc8".U) { y := y + 1.U; setNZ(y + 1.U) }; is("h88".U) { y := y - 1.U; setNZ(y - 1.U) }
        }
        when(opcode === "h48".U || opcode === "h08".U) { state := stackPush }
          .elsewhen(opcode === "h68".U || opcode === "h28".U) { state := stackPullDummy }
          .otherwise { state := fetch }
      }
      is(accumulator) { a := alu.io.result; p := Cat(alu.io.negative, p(6, 2), alu.io.zero, alu.io.carry); state := fetch }
      is(immediate) { executeRead(io.bus.readData); pc := pc + 1.U; state := fetch }
      is(zeroPage) {
        operand := io.bus.readData; pc := pc + 1.U
        when(mode === AddressMode.Zp) { effective := Cat(0.U(8.W), io.bus.readData); state := Mux(operation === CpuOperation.Sta || operation === CpuOperation.Stx || operation === CpuOperation.Sty, memoryWrite, Mux(operation === CpuOperation.Dec || operation === CpuOperation.Inc || operation === CpuOperation.Asl || operation === CpuOperation.Rol || operation === CpuOperation.Lsr || operation === CpuOperation.Ror, rmwRead, memoryRead)) }
          .elsewhen(mode === AddressMode.ZpX || mode === AddressMode.ZpY) { state := zeroIndex }
          .elsewhen(mode === AddressMode.IndX) { state := indirectXDummy }
          .otherwise { state := indirectYLow }
      }
      is(zeroIndex) {
        effective := Cat(0.U(8.W), operand + Mux(mode === AddressMode.ZpY, y, x));
        state := Mux(operation === CpuOperation.Sta || operation === CpuOperation.Stx || operation === CpuOperation.Sty, memoryWrite,
          Mux(operation === CpuOperation.Dec || operation === CpuOperation.Inc || operation === CpuOperation.Asl || operation === CpuOperation.Rol || operation === CpuOperation.Lsr || operation === CpuOperation.Ror, rmwRead, memoryRead))
      }
      is(absoluteLow) { low := io.bus.readData; pc := pc + 1.U; state := Mux(opcode === "h20".U, jsrDummy, absoluteHigh) }
      is(absoluteHigh) {
        pc := pc + 1.U
        val sum = Cat(io.bus.readData, low) + Mux(mode === AddressMode.AbsX, x, Mux(mode === AddressMode.AbsY, y, 0.U))
        effective := sum; baseHigh := io.bus.readData; pageCross := sum(15, 8) =/= io.bus.readData
        when(opcode === "h4c".U) { pc := Cat(io.bus.readData, low); state := fetch }
          .elsewhen(opcode === "h6c".U) { effective := Cat(io.bus.readData, low); state := jmpIndirectLow }
          .elsewhen(mode === AddressMode.AbsX || mode === AddressMode.AbsY) { state := indexedCheck }
          .otherwise { state := Mux(operation === CpuOperation.Sta || operation === CpuOperation.Stx || operation === CpuOperation.Sty, memoryWrite, Mux(operation === CpuOperation.Dec || operation === CpuOperation.Inc || operation === CpuOperation.Asl || operation === CpuOperation.Rol || operation === CpuOperation.Lsr || operation === CpuOperation.Ror, rmwRead, memoryRead)) }
      }
      is(indexedCheck) {
        val modifying = operation === CpuOperation.Dec || operation === CpuOperation.Inc || operation === CpuOperation.Asl || operation === CpuOperation.Rol || operation === CpuOperation.Lsr || operation === CpuOperation.Ror
        val storing = operation === CpuOperation.Sta || operation === CpuOperation.Stx || operation === CpuOperation.Sty
        when(storing) { state := memoryWrite }.elsewhen(modifying) { state := rmwRead }
          .elsewhen(pageCross) { state := memoryRead }.otherwise { executeRead(io.bus.readData); state := fetch }
      }
      is(indirectXDummy) { pointer := operand + x; state := indirectXLow }
      is(indirectXLow) { low := io.bus.readData; state := indirectXHigh }
      is(indirectXHigh) { effective := Cat(io.bus.readData, low); state := Mux(operation === CpuOperation.Sta, memoryWrite, memoryRead) }
      is(indirectYLow) { low := io.bus.readData; state := indirectYHigh }
      is(indirectYHigh) {
        val sum = Cat(io.bus.readData, low) + y; effective := sum; baseHigh := io.bus.readData; pageCross := sum(15, 8) =/= io.bus.readData; state := indexedCheck
      }
      is(memoryRead) { executeRead(io.bus.readData); state := fetch }
      is(memoryWrite) { state := fetch }
      is(rmwRead) {
        originalMemoryData := io.bus.readData
        memoryData := alu.io.result
        p := Cat(alu.io.negative, p(6, 2), alu.io.zero,
          Mux(operation === CpuOperation.Inc || operation === CpuOperation.Dec, p(C), alu.io.carry))
        state := rmwDummy
      }
      is(rmwDummy) { state := rmwWrite }
      is(rmwWrite) { state := fetch }
      is(branchOffset) {
        pc := pc + 1.U; operand := io.bus.readData
        val condition = MuxLookup(opcode(7, 6), false.B)(Seq(
          0.U -> Mux(opcode(5), p(N), !p(N)), 1.U -> Mux(opcode(5), p(V), !p(V)),
          2.U -> Mux(opcode(5), p(C), !p(C)), 3.U -> Mux(opcode(5), p(Z), !p(Z))))
        state := Mux(condition, branchTaken, fetch)
      }
      is(branchTaken) {
        val target = pc + Cat(Fill(8, operand(7)), operand)
        effective := target; state := Mux(target(15, 8) === pc(15, 8), fetch, branchCross)
        when(target(15, 8) === pc(15, 8)) { pc := target }
      }
      is(branchCross) { pc := effective; state := fetch }
      is(jmpIndirectLow) { low := io.bus.readData; state := jmpIndirectHigh }
      is(jmpIndirectHigh) { pc := Cat(io.bus.readData, low); state := fetch }
      is(jsrDummy) { state := jsrPushHigh }
      is(jsrPushHigh) { sp := sp - 1.U; state := jsrPushLow }
      is(jsrPushLow) { sp := sp - 1.U; state := jsrTargetHigh }
      is(jsrTargetHigh) { pc := Cat(io.bus.readData, low); state := fetch }
      is(stackPush) { sp := sp - 1.U; state := fetch }
      is(stackPullDummy) { state := stackPull }
      is(stackPull) {
        sp := sp + 1.U
        when(opcode === "h68".U) { a := io.bus.readData; setNZ(io.bus.readData) }
          .otherwise { p := (io.bus.readData | "h20".U) & "hef".U }
        state := fetch
      }
      is(rtsDummy) { state := rtsStackDummy }
      is(rtsStackDummy) { state := rtsPullLow }
      is(rtsPullLow) { sp := sp + 1.U; low := io.bus.readData; state := rtsPullHigh }
      is(rtsPullHigh) { sp := sp + 1.U; pc := Cat(io.bus.readData, low); state := rtsFinish }
      is(rtsFinish) { pc := pc + 1.U; state := fetch }
      is(rtiDummy) { state := rtiStackDummy }
      is(rtiStackDummy) { state := rtiPullStatus }
      is(rtiPullStatus) { sp := sp + 1.U; p := (io.bus.readData | "h20".U) & "hef".U; state := rtiPullLow }
      is(rtiPullLow) { sp := sp + 1.U; low := io.bus.readData; state := rtiPullHigh }
      is(rtiPullHigh) { sp := sp + 1.U; pc := Cat(io.bus.readData, low); state := fetch }
      is(interruptDummy) {
        when(interruptBreak) { pc := pc + 1.U }
        state := interruptPushHigh
      }
      is(interruptPushHigh) { sp := sp - 1.U; state := interruptPushLow }
      is(interruptPushLow) { sp := sp - 1.U; state := interruptPushStatus }
      is(interruptPushStatus) { sp := sp - 1.U; p := p.bitSet(I.U, true.B); state := vectorLow }
    }
  }

  io.debug.pc := pc; io.debug.a := a; io.debug.x := x; io.debug.y := y; io.debug.sp := sp
  io.debug.status := p | "h20".U; io.debug.opcode := opcode; io.debug.sync := state === fetch
  io.debug.jammed := state === jammed
}
