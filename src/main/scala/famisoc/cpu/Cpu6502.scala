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
  val Slo = 22.U(6.W); val Rla = 23.U(6.W); val Sre = 24.U(6.W); val Rra = 25.U(6.W)
  val Sax = 26.U(6.W); val Lax = 27.U(6.W); val Dcp = 28.U(6.W); val Isc = 29.U(6.W)
  val Anc = 30.U(6.W); val Alr = 31.U(6.W); val Arr = 32.U(6.W); val Xaa = 33.U(6.W)
  val Lxa = 34.U(6.W); val Axs = 35.U(6.W); val Ahx = 36.U(6.W); val Shx = 37.U(6.W)
  val Shy = 38.U(6.W); val Tas = 39.U(6.W); val Las = 40.U(6.W)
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
  * remains software-visible but arithmetic is always binary. Undocumented
  * instructions retain their addressing, dummy accesses and NMOS bus quirks;
  * the twelve KIL opcodes stop the core until reset.
  */
class Cpu6502(configurable: Boolean = false) extends Module {
  val power = if (configurable) Some(IO(Input(new famisoc.PowerOn))) else None
  val sampleNmi = if (configurable) Some(IO(Input(Bool()))) else None
  val io = IO(new Bundle {
    val bus = Flipped(new CpuPort)
    val irq = Input(Bool())
    val nmi = Input(Bool())
    val dmaHalt = Input(Bool())
    val debug = Output(new CpuDebug)
  })

  val C = 0; val Z = 1; val I = 2; val D = 3; val B = 4; val U = 5; val V = 6; val N = 7
  // Reset performs three non-writing stack cycles, taking S from $00 to $FD.
  val soft = power.map(_.softReset).getOrElse(false.B)
  val (pc, sp, a, x, y, p) = withReset(reset.asBool && !soft) {
    (RegInit(0.U(16.W)), RegInit(0.U(8.W)), RegInit(0.U(8.W)),
      RegInit(0.U(8.W)), RegInit(0.U(8.W)), RegInit("h24".U(8.W)))
  }
  when(reset.asBool && soft) { p := p | 4.U }
  val opcode = RegInit(0.U(8.W))
  val operand = Reg(UInt(8.W)); val low = Reg(UInt(8.W)); val pointer = Reg(UInt(8.W))
  val effective = Reg(UInt(16.W)); val baseHigh = Reg(UInt(8.W)); val memoryData = Reg(UInt(8.W))
  val originalMemoryData = Reg(UInt(8.W))
  val operation = RegInit(0.U(6.W)); val mode = RegInit(AddressMode.Imp)
  val instructionKind = RegInit(CpuInstructionKind.KImplied)
  val storing = instructionKind === CpuInstructionKind.KStore
  val modifying = instructionKind === CpuInstructionKind.KRmw
  val compound = operation === CpuOperation.Slo || operation === CpuOperation.Rla ||
    operation === CpuOperation.Sre || operation === CpuOperation.Rra ||
    operation === CpuOperation.Dcp || operation === CpuOperation.Isc
  val arithmetic = operation === CpuOperation.Adc || operation === CpuOperation.Sbc ||
    operation === CpuOperation.Rra || operation === CpuOperation.Isc
  val pageCross = RegInit(false.B); val interruptVector = RegInit("hfffe".U(16.W))
  val interruptBreak = RegInit(false.B)
  val sample = sampleNmi.getOrElse(true.B)
  val nmiLast = RegEnable(io.nmi, false.B, sample)
  val nmiPending = RegInit(false.B)
  when(sample && io.nmi && !nmiLast) { nmiPending := true.B }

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
  val irqPolled = RegInit(false.B)
  val nmiPolled = RegInit(false.B)
  when(io.bus.accept && state =/= fetch && state =/= branchTaken &&
      state =/= vectorLow && state =/= vectorHigh && state < interruptDummy) {
    irqPolled := (io.irq && !p(I)) || (state === branchCross && irqPolled)
    nmiPolled := nmiPending || (state === branchCross && nmiPolled)
  }

  import CpuInstructionKind._
  val decoder = Module(new CpuDecoder)
  decoder.io.code := io.bus.readData
  val decodedKind = decoder.io.kind
  val decodedOp = decoder.io.operation
  val decodedMode = decoder.io.mode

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
    is(CpuOperation.Slo) { alu.io.operation := Mux(state === rmwRead, AluOp.Asl, AluOp.Or) }
    is(CpuOperation.Rla) { alu.io.operation := Mux(state === rmwRead, AluOp.Rol, AluOp.And) }
    is(CpuOperation.Sre) { alu.io.operation := Mux(state === rmwRead, AluOp.Lsr, AluOp.Xor) }
    is(CpuOperation.Rra) { alu.io.operation := Mux(state === rmwRead, AluOp.Ror, AluOp.Adc) }
    is(CpuOperation.Dcp) { alu.io.operation := AluOp.Sbc; alu.io.carryIn := true.B }
    is(CpuOperation.Isc) { alu.io.operation := AluOp.Sbc }
  }
  val rmwInput = Mux(state === accumulator, a, io.bus.readData)
  when(state === accumulator || state === rmwRead) { alu.io.right := rmwInput }
  when(state === rmwRead) {
    when(operation === CpuOperation.Dec || operation === CpuOperation.Dcp) { alu.io.right := rmwInput - 1.U; alu.io.operation := AluOp.Pass }
    when(operation === CpuOperation.Inc || operation === CpuOperation.Isc) { alu.io.right := rmwInput + 1.U; alu.io.operation := AluOp.Pass }
  }

  def setNZ(value: UInt): Unit = { p := Cat(value(7), p(6, 2), value === 0.U, p(0)) }
  def executeRead(value: UInt): Unit = {
    alu.io.right := value
    when(operation === CpuOperation.Lda) { a := value; setNZ(value) }
      .elsewhen(operation === CpuOperation.Ldx) { x := value; setNZ(value) }
      .elsewhen(operation === CpuOperation.Ldy) { y := value; setNZ(value) }
      .elsewhen(operation === CpuOperation.Lax) { a := value; x := value; setNZ(value) }
      .elsewhen(operation === CpuOperation.Las) { val result = value & sp; a := result; x := result; sp := result; setNZ(result) }
      .elsewhen(operation === CpuOperation.Anc) {
        val result = a & value; a := result; p := Cat(result(7), p(6, 2), result === 0.U, result(7))
      }.elsewhen(operation === CpuOperation.Alr) {
        val combined = a & value; val result = Cat(0.U(1.W), combined(7, 1))
        a := result; p := Cat(false.B, p(6, 2), result === 0.U, combined(0))
      }.elsewhen(operation === CpuOperation.Arr) {
        val combined = a & value; val result = Cat(p(C), combined(7, 1))
        a := result; p := Cat(result(7), result(6) ^ result(5), p(5, 2), result === 0.U, result(6))
      }.elsewhen(operation === CpuOperation.Xaa || operation === CpuOperation.Lxa) {
        val magic = power.map(cfg => Mux(operation === CpuOperation.Xaa, cfg.aneMask, cfg.lxaMask)).getOrElse("hee".U)
        val result = (a | magic) & value & Mux(operation === CpuOperation.Xaa, x, "hff".U)
        a := result; when(operation === CpuOperation.Lxa) { x := result }; setNZ(result)
      }.elsewhen(operation === CpuOperation.Axs) {
        val result = (a & x) - value
        x := result; p := Cat(result(7), p(6, 2), result === 0.U, (a & x) >= value)
      }
      .elsewhen(operation === CpuOperation.Bit) { p := Cat(value(7, 6), p(5, 2), (a & value) === 0.U, p(0)) }
      .elsewhen(operation === CpuOperation.Cmp || operation === CpuOperation.Cpx || operation === CpuOperation.Cpy || operation === CpuOperation.Dcp) {
        p := Cat(alu.io.negative, p(6, 2), alu.io.zero, alu.io.carry)
      }.elsewhen(operation =/= CpuOperation.Nop) {
        a := alu.io.result
        p := Cat(alu.io.negative, Mux(arithmetic, alu.io.overflow, p(V)),
          p(5, 2), alu.io.zero, Mux(arithmetic, alu.io.carry, p(C)))
      }
  }
  val highStore = operation === CpuOperation.Ahx || operation === CpuOperation.Shx ||
    operation === CpuOperation.Shy || operation === CpuOperation.Tas
  val highMaskDisabled = RegInit(false.B)
  when(io.bus.accept && state === fetch) { highMaskDisabled := false.B }
  when(io.dmaHalt && state === indexedCheck) { highMaskDisabled := true.B }
  val highMask = Mux(highMaskDisabled, "hff".U, (baseHigh + 1.U)(7, 0))
  val storeValue = MuxLookup(operation, a)(Seq(CpuOperation.Stx -> x, CpuOperation.Sty -> y,
    CpuOperation.Sax -> (a & x), CpuOperation.Ahx -> (a & x & highMask),
    CpuOperation.Tas -> (a & x & highMask), CpuOperation.Shx -> (x & highMask), CpuOperation.Shy -> (y & highMask)))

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
    is(memoryWrite) {
      io.bus.address := Mux(highStore && pageCross, Cat(storeValue, effective(7, 0)), effective)
      io.bus.write := true.B; io.bus.writeData := storeValue
    }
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
        when(nmiPolled || irqPolled) {
          interruptVector := Mux(nmiPolled, "hfffa".U, "hfffe".U); interruptBreak := false.B
          when(nmiPolled) { nmiPending := false.B }
          irqPolled := false.B; nmiPolled := false.B; state := interruptDummy
        }.otherwise {
          opcode := io.bus.readData; pc := pc + 1.U; operation := decodedOp; mode := decodedMode; instructionKind := decodedKind
          switch(decodedKind) {
            is(KRead) {
              when(decodedMode === AddressMode.Imm) { state := immediate }
                .elsewhen(decodedMode === AddressMode.Zp || decodedMode === AddressMode.ZpX || decodedMode === AddressMode.ZpY || decodedMode === AddressMode.IndX || decodedMode === AddressMode.IndY) { state := zeroPage }
                .otherwise { state := absoluteLow }
            }
            is(KStore) { state := Mux(decodedMode === AddressMode.Zp || decodedMode === AddressMode.ZpX || decodedMode === AddressMode.ZpY || decodedMode === AddressMode.IndX || decodedMode === AddressMode.IndY, zeroPage, absoluteLow) }
            is(KRmw) { state := Mux(decodedMode === AddressMode.Zp || decodedMode === AddressMode.ZpX || decodedMode === AddressMode.IndX || decodedMode === AddressMode.IndY, zeroPage, absoluteLow) }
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
        when(mode === AddressMode.Zp) { effective := Cat(0.U(8.W), io.bus.readData); state := Mux(storing, memoryWrite, Mux(modifying, rmwRead, memoryRead)) }
          .elsewhen(mode === AddressMode.ZpX || mode === AddressMode.ZpY) { state := zeroIndex }
          .elsewhen(mode === AddressMode.IndX) { state := indirectXDummy }
          .otherwise { state := indirectYLow }
      }
      is(zeroIndex) {
        effective := Cat(0.U(8.W), operand + Mux(mode === AddressMode.ZpY, y, x));
        state := Mux(storing, memoryWrite,
          Mux(modifying, rmwRead, memoryRead))
      }
      is(absoluteLow) { low := io.bus.readData; pc := pc + 1.U; state := Mux(opcode === "h20".U, jsrDummy, absoluteHigh) }
      is(absoluteHigh) {
        pc := pc + 1.U
        val sum = Cat(io.bus.readData, low) + Mux(mode === AddressMode.AbsX, x, Mux(mode === AddressMode.AbsY, y, 0.U))
        effective := sum; baseHigh := io.bus.readData; pageCross := sum(15, 8) =/= io.bus.readData
        when(opcode === "h4c".U) { pc := Cat(io.bus.readData, low); state := fetch }
          .elsewhen(opcode === "h6c".U) { effective := Cat(io.bus.readData, low); state := jmpIndirectLow }
          .elsewhen(mode === AddressMode.AbsX || mode === AddressMode.AbsY) { state := indexedCheck }
          .otherwise { state := Mux(storing, memoryWrite, Mux(modifying, rmwRead, memoryRead)) }
      }
      is(indexedCheck) {
        when(storing) { state := memoryWrite }.elsewhen(modifying) { state := rmwRead }
          .elsewhen(pageCross) { state := memoryRead }.otherwise { executeRead(io.bus.readData); state := fetch }
      }
      is(indirectXDummy) { pointer := operand + x; state := indirectXLow }
      is(indirectXLow) { low := io.bus.readData; state := indirectXHigh }
      is(indirectXHigh) { effective := Cat(io.bus.readData, low); state := Mux(storing, memoryWrite, Mux(modifying, rmwRead, memoryRead)) }
      is(indirectYLow) { low := io.bus.readData; state := indirectYHigh }
      is(indirectYHigh) {
        val sum = Cat(io.bus.readData, low) + y; effective := sum; baseHigh := io.bus.readData; pageCross := sum(15, 8) =/= io.bus.readData; state := indexedCheck
      }
      is(memoryRead) { executeRead(io.bus.readData); state := fetch }
      is(memoryWrite) { when(operation === CpuOperation.Tas) { sp := a & x }; state := fetch }
      is(rmwRead) {
        originalMemoryData := io.bus.readData
        memoryData := alu.io.result
        p := Cat(alu.io.negative, p(6, 2), alu.io.zero,
          Mux(operation === CpuOperation.Inc || operation === CpuOperation.Dec || operation === CpuOperation.Dcp || operation === CpuOperation.Isc, p(C), alu.io.carry))
        state := rmwDummy
      }
      is(rmwDummy) { state := rmwWrite }
      is(rmwWrite) { when(compound) { executeRead(memoryData) }; state := fetch }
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
      is(interruptPushStatus) {
        sp := sp - 1.U; p := p.bitSet(I.U, true.B); state := vectorLow
        when(nmiPending) { interruptVector := "hfffa".U; nmiPending := false.B }
        nmiPolled := false.B; irqPolled := false.B
      }
    }
  }

  io.debug.pc := pc; io.debug.a := a; io.debug.x := x; io.debug.y := y; io.debug.sp := sp
  io.debug.status := p | "h20".U; io.debug.opcode := opcode; io.debug.sync := state === fetch
  io.debug.jammed := state === jammed
}
