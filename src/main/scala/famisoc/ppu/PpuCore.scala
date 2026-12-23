package famisoc.ppu

import chisel3._
import chisel3.util._
import famisoc.bus.DevicePort

/** One asynchronous PPU memory port. Addresses are the physical 14-bit PPU
  * address before cartridge/CIRAM mirroring. The memory owner decides CHR and
  * nametable mapping; palette RAM lives inside the PPU.
  */
class PpuMemoryPort extends Bundle {
  val address = Output(UInt(14.W))
  val read = Output(Bool())
  val write = Output(Bool())
  val writeData = Output(UInt(8.W))
  val readData = Input(UInt(8.W))
}

/** Pixel edge emitted at the native 256x240 raster. `valid` is a one-master-
  * clock edge enable, so consumers must sample it on the active clock edge.
  */
class PpuPixel extends Bundle {
  val valid = Bool()
  val x = UInt(8.W)
  val y = UInt(8.W)
  val color = UInt(6.W)
  val emphasis = UInt(3.W)
  val frameStart = Bool()
  val frameEnd = Bool()
}

class PpuDebug extends Bundle {
  val dot = UInt(9.W)
  val scanline = UInt(9.W)
  val frame = UInt(32.W)
  val vramAddress = UInt(15.W)
  val control = UInt(8.W)
  val mask = UInt(8.W)
  val status = UInt(8.W)
}

/** The parent only asserts the PPU's reset on power-up or a front-loader
  * reset. Famicom's reset button leaves the entire PPU running. The native
  * loader seeds OAM and palette RAM through the existing memory write ports
  * while holding cold reset, independently of CPU register accesses.
  */
class PpuPowerOn extends Bundle {
  val softReset = Bool()
  val flags = UInt(8.W) // 7 = VBlank, 5 = overflow, 1 = board RAM image, 0 = frame parity
  val loadOam = Bool()
  val loadPalette = Bool()
  val address = UInt(8.W)
  val data = UInt(8.W)
}

/** NTSC 2C02 register file, raster timing, background and sprite renderer.
  *
  * Background fetches follow the real eight-dot sequence, including loopy
  * scrolling transfers, vblank/NMI and odd-frame shortening. Sprite evaluation
  * selects the first eight sprites for each scanline and supports 8x8/8x16
  * patterns, flipping, priority, clipping, sprite-zero hit and overflow.
  */
class PpuCore(inspector: Boolean = false, preload: Boolean = false) extends Module {
  val io = IO(new Bundle {
    val enable = Input(Bool())
    val power = Input(new PpuPowerOn)
    val cpu = Flipped(new DevicePort)
    val memory = new PpuMemoryPort
    val nmi = Output(Bool())
    val pixel = Output(new PpuPixel)
    val debug = Output(new PpuDebug)
    val inspectAddress = if (inspector) Some(Input(UInt(5.W))) else None
    val inspectData = if (inspector) Some(Output(UInt(6.W))) else None
  })

  val coldReset = reset.asBool && !io.power.softReset
  // Native models always receive a complete RAM image. A board opting in
  // holds bit 1 throughout cold reset and supplies all 32 + 256 bytes.
  val seedMemory = if (inspector) true.B else if (preload) io.power.flags(1) else false.B
  val warmingUp = RegInit(true.B)
  val control = RegInit(0.U(8.W))
  val maskWrite = RegInit(0.U(8.W))
  val mask = RegInit(0.U(8.W))
  when(io.enable) { mask := maskWrite }
  val vblank = withReset(coldReset) { RegInit(io.power.flags(7)) }
  val spriteZeroHit = RegInit(false.B)
  val spriteOverflow = withReset(coldReset) { RegInit(io.power.flags(5)) }
  val overflowEvent = WireDefault(false.B)
  val overflowPending = RegEnable(overflowEvent, false.B, io.enable)
  when(io.enable && overflowPending) { spriteOverflow := true.B }
  val ioLatch = RegInit(0.U(8.W))
  // The dynamic I/O latch decays without refresh. Use a deterministic ~20-frame
  // time constant; status/palette reads refresh only the bits they drive.
  // Bits 0-4, bit 5, and bits 6-7 have three distinct refresh histories. Bits
  // within each group always reset, refresh, and decay together.
  val latchAge = RegInit(VecInit(Seq.fill(3)(0.U(21.W))))
  for (group <- 0 until 3) {
    when(io.enable && latchAge(group) =/= 0.U) { latchAge(group) := latchAge(group) - 1.U }
  }
  val oamAddress = withReset(coldReset) { RegInit(0.U(8.W)) }
  val cpuRegister = io.cpu.address(2, 0)
  // A synchronous read/write CPU port plus a streaming renderer read port lets
  // Cyclone-class FPGAs place OAM in one true-dual-port block RAM.
  val oam = SyncReadMem(32, Vec(8, UInt(8.W)))
  val firstOamRow = withReset(coldReset && !seedMemory) { RegInit(VecInit(Seq.fill(8)(0.U(8.W)))) }
  val corruptOam = WireDefault(false.B)
  val corruptRow = WireDefault(0.U(5.W))
  val oamRendering = Wire(Bool())
  val oamBus = Wire(UInt(8.W))
  // OAM's dynamic read buffer latches in the second half of a dot. CPU
  // reads see that latched byte, not the combinational row decoder output.
  val oamReadLatch = RegEnable(oamBus, 255.U, io.enable)
  val loadOam = coldReset && seedMemory && io.power.loadOam
  val cpuOamWrite = loadOam || (!reset.asBool && io.cpu.write && cpuRegister === 4.U && !oamRendering)
  val cpuOamAddress = Mux(loadOam, io.power.address,
    Mux(io.cpu.write && cpuRegister === 3.U, io.cpu.writeData, oamAddress))
  val oamWriteData = Mux(loadOam, io.power.data, io.cpu.writeData) &
    Mux(cpuOamAddress(1, 0) === 2.U, "he3".U, "hff".U)
  val rowWrite = Wire(Vec(8, UInt(8.W)))
  val rowMask = Wire(Vec(8, Bool()))
  for (i <- 0 until 8) {
    rowWrite(i) := Mux(corruptOam, firstOamRow(i), oamWriteData)
    rowMask(i) := corruptOam || cpuOamAddress(2, 0) === i.U
    when(cpuOamWrite && cpuOamAddress === i.U) { firstOamRow(i) := oamWriteData }
  }
  val cpuOamRow = oam.readWrite(Mux(corruptOam, corruptRow, cpuOamAddress(7, 3)), rowWrite,
    rowMask, !reset.asBool || loadOam, cpuOamWrite || corruptOam)
  val cpuOamData = cpuOamRow(RegNext(cpuOamAddress(2, 0)))

  // 2C02 scrolling registers: current v, temporary t, fine X and write latch.
  val v = withReset(coldReset) { RegInit(0.U(15.W)) }
  val t = RegInit(0.U(15.W))
  val fineX = RegInit(0.U(3.W))
  val secondWrite = RegInit(false.B)
  val readBuffer = RegInit(0.U(8.W))
  val addressLoad = RegInit(0.U(2.W))
  val addressValue = RegInit(0.U(15.W))
  val dataReadPipeline = RegInit(0.U(3.W))

  val dot = RegInit(0.U(9.W))
  val scanline = RegInit(0.U(9.W))
  val oddFrame = RegInit(!io.power.softReset && io.power.flags(0))
  val frame = RegInit(0.U(32.W))
  val suppressVblank = RegInit(false.B)
  val suppressNmi = RegInit(false.B)
  val statusRead = io.cpu.readStart && cpuRegister === 2.U
  val statusVblank = RegInit(false.B)
  when(statusRead) {
    statusVblank := vblank; vblank := false.B; secondWrite := false.B
    suppressNmi := true.B
  }
  when(statusRead && scanline === 241.U && dot <= 1.U) { suppressVblank := true.B }

  val nextTile = RegInit(0.U(8.W))
  val nextAttribute = RegInit(0.U(2.W))
  val nextPatternLow = RegInit(0.U(8.W))
  val nextPatternHigh = RegInit(0.U(8.W))
  val patternLow = RegInit(0.U(16.W))
  val patternHigh = RegInit(0.U(16.W))
  val attributeLow = RegInit(0.U(16.W))
  val attributeHigh = RegInit(0.U(16.W))

  // Sprites selected on the preceding scanline and rendered on this one.
  val spriteValid = RegInit(VecInit(Seq.fill(8)(false.B)))
  val spriteX = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val spriteCounting = RegInit(VecInit(Seq.fill(8)(false.B)))
  val spriteAttribute = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val spriteTile = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val spriteY = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val spriteRow = RegInit(VecInit(Seq.fill(8)(0.U(4.W))))
  val spriteIndex = RegInit(VecInit(Seq.fill(8)(0.U(6.W))))
  val spritePatternLow = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val spritePatternHigh = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val secondaryOam = RegInit(VecInit(Seq.fill(32)(255.U(8.W))))
  val secondaryAddress = RegInit(0.U(5.W))
  val secondaryFull = RegInit(false.B)
  val evaluationCopy = RegInit(0.U(2.W))
  val evaluationDone = RegInit(false.B)
  val overflowCopy = RegInit(0.U(2.W))
  val overflowFound = RegInit(false.B)
  val evaluatedZero = RegInit(false.B)
  val evaluationLatch = RegInit(255.U(8.W))

  val palette = Mem(32, UInt(6.W))
  // Native models load all 32 physical bytes explicitly. Boards without an
  // initializer mask unwritten entries until their first write since power-up.
  val paletteWritten = withReset(coldReset) { RegInit(Fill(32, seedMemory)) }
  private def readPalette(index: UInt): UInt = Mux(paletteWritten(index), palette(index), 0.U(6.W))
  if (inspector) io.inspectData.get := readPalette(io.inspectAddress.get)
  def paletteIndex(address: UInt): UInt = {
    val raw = address(4, 0)
    Mux(raw(4) && raw(1, 0) === 0.U, Cat(0.U(1.W), raw(3, 0)), raw)
  }

  val rendering = mask(3) || mask(4)
  val renderingLine = scanline < 240.U || scanline === 261.U
  oamRendering := rendering && renderingLine
  val fetchDot = (dot >= 1.U && dot <= 256.U) || (dot >= 321.U && dot <= 336.U)
  val fetch = rendering && renderingLine && fetchDot
  val phase = dot(2, 0)

  val spriteFetch = rendering && renderingLine && dot >= 257.U && dot <= 320.U
  val spriteFetchOffset = dot - 257.U
  val spriteSlot = spriteFetchOffset(5, 3)
  val spritePhase = spriteFetchOffset(2, 0)
  val selectedSpriteTile = spriteTile(spriteSlot)
  val selectedSpriteRow = spriteRow(spriteSlot)
  val sprite8x16Tile = Cat(selectedSpriteTile(7, 1), selectedSpriteRow(3))
  val spritePatternBase = Mux(control(5),
    Cat(0.U(1.W), selectedSpriteTile(0), sprite8x16Tile, 0.U(4.W)),
    Cat(0.U(1.W), control(3), selectedSpriteTile, 0.U(4.W)))
  val spritePatternAddress = spritePatternBase + selectedSpriteRow(2, 0) +
    Mux(spritePhase >= 6.U, 8.U, 0.U)
  val spritePatternFetch = spriteFetch && (spritePhase === 5.U || spritePhase === 7.U)

  val nameAddress = "h2000".U(14.W) | v(11, 0)
  val attributeAddress = "h23c0".U(14.W) | Cat(v(11, 10), 0.U(10.W)) |
    Cat(0.U(6.W), v(9, 7), 0.U(3.W)) | Cat(0.U(9.W), v(4, 2))
  val patternAddress = Cat(control(4), nextTile, 0.U(4.W)) + v(14, 12)
  val renderAddress = MuxLookup(phase, nameAddress)(Seq(
    0.U -> (patternAddress + 8.U),
    1.U -> nameAddress,
    2.U -> nameAddress,
    3.U -> attributeAddress,
    4.U -> attributeAddress,
    5.U -> patternAddress,
    6.U -> patternAddress,
    7.U -> (patternAddress + 8.U)
  ))

  val cpuDataRead = io.cpu.read && cpuRegister === 7.U
  val cpuDataWrite = io.cpu.write && cpuRegister === 7.U
  val cpuPpuAddress = v(13, 0)
  val cpuPalette = cpuPpuAddress >= "h3f00".U
  // Palette reads also refresh the delayed buffer from the mirrored nametable.
  val cpuMemoryAddress = Mux(cpuDataRead && cpuPalette, cpuPpuAddress - "h1000".U, cpuPpuAddress)

  // External AD0-7 are multiplexed. ALE stores the low address for the next
  // read; the high address remains live, including a coincident $2006 load.
  val cadence = rendering && renderingLine && dot >= 1.U && dot <= 340.U
  val cadenceAddress = Mux(spriteFetch,
    Mux(spritePhase >= 4.U, spritePatternAddress, nameAddress),
    Mux(dot >= 337.U, nameAddress, renderAddress))
  // Dot 0 drives the aborted background pattern fetch, not v (whose
  // fine-Y bit would spuriously clock MMC3). After a skipped dot 340
  // it instead finishes the previous line's dummy nametable fetch.
  // Pre-render follows VBlank, so no fetch is in flight at its dot 0.
  val spriteCounterStart = RegInit(0.U(2.W))
  val idleAddress = Mux(spriteCounterStart(0), nameAddress, patternAddress)
  val addressBus = Mux(cadence, cadenceAddress,
    Mux(rendering && scanline < 240.U && dot === 0.U, idleAddress, cpuMemoryAddress))
  val ale = (cadence && dot(0)) || dataReadPipeline(0)
  val memoryRead = (cadence && !dot(0)) || dataReadPipeline(2)
  val octalLatch = RegInit(0.U(8.W))
  val lastMemoryData = RegInit(0.U(8.W))
  val externalLow = Mux(ale && memoryRead, lastMemoryData, octalLatch)
  io.memory.address := Mux(cpuDataWrite, cpuMemoryAddress,
    Cat(addressBus(13, 8), Mux(memoryRead, externalLow, addressBus(7, 0))))
  io.memory.read := memoryRead && !cpuDataWrite
  io.memory.write := cpuDataWrite && !cpuPalette
  io.memory.writeData := io.cpu.writeData
  when(io.enable) {
    dataReadPipeline := Cat(dataReadPipeline(1, 0), false.B)
    when(ale) { octalLatch := Mux(memoryRead, lastMemoryData, addressBus(7, 0)) }
    when(memoryRead) { lastMemoryData := io.memory.readData }
    when(addressLoad =/= 0.U) { addressLoad := addressLoad - 1.U }
  }
  when(cpuDataRead) { dataReadPipeline := Cat(dataReadPipeline(1, 0), true.B) }
  // PPUCTRL drives the NMI gate while /WR is active, before the CPU's end of
  // M2 data/side-effect edge. This matters for short pulses at vblank's end.
  when(io.cpu.writeStart && !warmingUp && cpuRegister === 0.U) { control := io.cpu.writeData }
  when(io.cpu.writeStart && !warmingUp && cpuRegister === 1.U) { maskWrite := io.cpu.writeData }

  val latchAlive = Cat(Fill(2, latchAge(2) =/= 0.U), latchAge(1) =/= 0.U,
    Fill(5, latchAge(0) =/= 0.U))
  val latchedBus = ioLatch & latchAlive
  val status = Cat(Mux(io.cpu.read, statusVblank, vblank), spriteZeroHit, spriteOverflow, latchedBus(4, 0))
  val paletteRead = Cat(latchedBus(7, 6), readPalette(paletteIndex(cpuPpuAddress)) & Mux(mask(0), "h30".U, "h3f".U))
  io.cpu.readData := MuxLookup(cpuRegister, latchedBus)(Seq(
    2.U -> status,
    4.U -> Mux(oamRendering, oamReadLatch, cpuOamData),
    7.U -> Mux(cpuPalette, paletteRead, readBuffer)
  ))
  io.cpu.readMask := "hff".U

  def incrementX(address: UInt): UInt = Mux(address(4, 0) === 31.U,
    Cat(address(14, 11), ~address(10), address(9, 5), 0.U(5.W)), address + 1.U)
  def incrementY(address: UInt): UInt = {
    val coarseY = address(9, 5)
    val nextY = Mux(coarseY === 29.U || coarseY === 31.U, 0.U(5.W), coarseY + 1.U)
    val nextNameY = Mux(coarseY === 29.U, ~address(11), address(11))
    Mux(address(14, 12) =/= 7.U, address + "h1000".U,
      Cat(0.U(3.W), nextNameY, address(10), nextY, address(4, 0)))
  }
  def incrementVramAddress(): Unit = {
    v := Mux(rendering && renderingLine, incrementY(incrementX(v)),
      v + Mux(control(2), 32.U, 1.U))
  }
  when(io.cpu.write) {
    ioLatch := io.cpu.writeData
    latchAge.foreach(_ := 1786840.U)
  }
  // Internal reset holds PPUCTRL, PPUMASK, scroll and address latches clear
  // through the first pre-render dot 1. The I/O bus still sees every write.
  val heldInReset = warmingUp && (cpuRegister < 2.U || cpuRegister === 5.U || cpuRegister === 6.U)
  when(io.cpu.write && !heldInReset) {
    switch(cpuRegister) {
      is(0.U) {
        control := io.cpu.writeData
        t := Cat(t(14, 12), io.cpu.writeData(1, 0), t(9, 0))
      }
      is(1.U) { maskWrite := io.cpu.writeData }
      is(3.U) { oamAddress := io.cpu.writeData }
      is(4.U) {
        oamAddress := Mux(oamRendering, (oamAddress + 4.U) & "hfc".U, oamAddress + 1.U)
      }
      is(5.U) {
        when(!secondWrite) {
          fineX := io.cpu.writeData(2, 0)
          t := Cat(t(14, 5), io.cpu.writeData(7, 3))
        }.otherwise {
          t := Cat(io.cpu.writeData(2, 0), t(11, 10), io.cpu.writeData(7, 3), t(4, 0))
        }
        secondWrite := !secondWrite
      }
      is(6.U) {
        when(!secondWrite) {
          t := Cat(0.U(1.W), io.cpu.writeData(5, 0), t(7, 0))
        }.otherwise {
          t := Cat(t(14, 8), io.cpu.writeData)
          addressValue := Cat(t(14, 8), io.cpu.writeData)
          addressLoad := 3.U
        }
        secondWrite := !secondWrite
      }
    }
  }
  val loadPalette = coldReset && seedMemory && io.power.loadPalette
  when(loadPalette || (!reset.asBool && cpuDataWrite && cpuPalette)) {
    val index = Mux(loadPalette, io.power.address(4, 0), paletteIndex(cpuPpuAddress))
    palette(index) := Mux(loadPalette, io.power.data, io.cpu.writeData)(5, 0)
    paletteWritten := paletteWritten.bitSet(index, true.B)
  }
  when(io.cpu.read) {
    switch(cpuRegister) {
      is(2.U) {
        ioLatch := status
        latchAge(1) := 1786840.U
        latchAge(2) := 1786840.U
      }
      is(4.U) { ioLatch := Mux(oamRendering, oamReadLatch, cpuOamData); latchAge.foreach(_ := 1786840.U) }
      is(7.U) {
        ioLatch := Mux(cpuPalette, paletteRead, readBuffer)
        latchAge(0) := 1786840.U
        latchAge(1) := 1786840.U
        when(!cpuPalette) { latchAge(2) := 1786840.U }
      }
    }
  }

  // The primary OAM address is the same counter exposed by $2003. Odd dots
  // read primary OAM and even dots compare/copy one byte into secondary OAM.
  // There is no clear/evaluation on the pre-render line.
  val spriteHeight = Mux(control(5), 16.U(9.W), 8.U(9.W))
  val evaluating = rendering && scanline < 240.U && dot >= 65.U && dot <= 256.U
  val evaluationRead = io.enable && evaluating && dot(0)
  val evaluationRow = oam.read(oamAddress(7, 3), evaluationRead)
  val evaluationByte = evaluationRow(RegEnable(oamAddress(2, 0), evaluationRead))
  // SyncReadMem only guarantees data on the next clock. The dot-clocked
  // model consumes it immediately, the master-clocked model three ticks later.
  val evaluationValid = RegNext(evaluationRead, false.B)
  val heldByte = RegInit(0.U(8.W))
  when(io.enable) { heldByte := 0.U }
    .elsewhen(evaluationValid) { heldByte := evaluationByte }
  val evaluationData = Mux(evaluationValid, evaluationByte, heldByte)
  val inRange = scanline >= evaluationData && (scanline - evaluationData) < spriteHeight
  oamBus := Mux(evaluating && !dot(0), evaluationData, evaluationLatch)
  when(renderingLine && dot >= 2.U && dot <= 64.U) { oamBus := 255.U }
  when(io.enable && rendering && renderingLine && dot >= 257.U) {
    evaluationLatch := secondaryOam(secondaryAddress)
  }
  when(io.enable && rendering && renderingLine) {
    when(dot === 0.U || dot === 256.U) { secondaryAddress := 0.U }
    when(dot === 63.U || dot === 255.U || dot === 339.U) { secondaryFull := false.B }
  }
  when(io.enable && dataReadPipeline(2)) {
    readBuffer := io.memory.readData
  }
  when(io.enable && rendering && scanline < 240.U) {
    when(dot >= 1.U && dot <= 64.U) {
      when(!dot(0)) {
        secondaryOam(secondaryAddress) := 255.U
        secondaryAddress := secondaryAddress + 1.U
      }
      evaluationCopy := 0.U
      evaluationDone := false.B
      overflowCopy := 0.U
      overflowFound := false.B
      evaluatedZero := false.B
      evaluationLatch := 255.U
    }
    when(evaluating && !dot(0)) {
      evaluationLatch := Mux(secondaryFull || evaluationDone, secondaryOam(secondaryAddress), evaluationData)
      when(!evaluationDone) {
        when(!secondaryFull) {
          // Even a rejected Y byte is written; the secondary pointer advances
          // only for a matching sprite or the remaining three copied bytes.
          secondaryOam(secondaryAddress(4, 0)) := evaluationData
          when(evaluationCopy =/= 0.U || inRange) {
            secondaryAddress := secondaryAddress + 1.U
            when(secondaryAddress === 31.U) { secondaryFull := true.B }
            evaluationCopy := evaluationCopy + 1.U
            oamAddress := oamAddress + 1.U
            when(evaluationCopy === 3.U && !inRange) { oamAddress := (oamAddress + 1.U) & "hfc".U }
            when(dot === 66.U) { evaluatedZero := true.B }
            when(oamAddress === 255.U) { evaluationDone := true.B }
          }.otherwise {
            oamAddress := Cat(oamAddress(7, 2) + 1.U, 0.U(2.W))
            when(oamAddress(7, 2) === 63.U) { evaluationDone := true.B }
          }
        }.otherwise {
          // With secondary OAM full, the low two address bits erroneously
          // increment as well: tile/attribute/X bytes can be compared as Y.
          when(overflowCopy =/= 0.U) {
            oamAddress := oamAddress + 1.U
            overflowCopy := overflowCopy - 1.U
            when(overflowCopy === 1.U) {
              oamAddress := (oamAddress + 1.U) & "hfc".U
              overflowFound := true.B
            }
          }.elsewhen(overflowFound) {
            oamAddress := oamAddress + 4.U
          }.elsewhen(inRange) {
            overflowEvent := true.B
            oamAddress := oamAddress + 1.U
            overflowCopy := 3.U
          }.otherwise {
            oamAddress := Cat(oamAddress(7, 2) + 1.U, oamAddress(1, 0) + 1.U)
          }
          when(oamAddress(7, 2) === 63.U && overflowCopy === 0.U) { evaluationDone := true.B }
        }
      }.otherwise {
        oamAddress := Cat(oamAddress(7, 2) + 1.U, oamAddress(1, 0))
      }
    }
  }
  when(io.enable && spriteFetch) {
    oamAddress := 0.U
    val y = spriteY(spriteSlot)
    val delta = scanline(7, 0) - y
    val attributes = spriteAttribute(spriteSlot)
    val data = secondaryOam(secondaryAddress)
    when((spritePhase < 3.U || spritePhase === 7.U) && !secondaryFull) {
      secondaryAddress := secondaryAddress + 1.U
      when(secondaryAddress === 31.U) { secondaryFull := true.B }
    }
    when(spritePhase === 0.U) {
      spriteY(spriteSlot) := data
      spriteIndex(spriteSlot) := Mux(spriteSlot === 0.U && evaluatedZero, 0.U, 1.U)
    }
    when(spritePhase === 1.U) { spriteTile(spriteSlot) := data }
    when(spritePhase === 2.U) { spriteAttribute(spriteSlot) := data }
    when(spritePhase === 3.U) { spriteX(spriteSlot) := data }
    when(spritePhase === 3.U) {
      spriteValid(spriteSlot) := scanline(7, 0) >= y && delta < spriteHeight
      spriteRow(spriteSlot) := Mux(attributes(7),
        Mux(control(5), 15.U(4.W), 7.U(4.W)) ^ delta(3, 0), delta(3, 0))
    }
  }
  // A CPU OAMADDR write can redirect evaluation in the middle of a scanline.
  when(io.cpu.write && cpuRegister === 3.U) { oamAddress := io.cpu.writeData }

  when(io.enable && spritePatternFetch) {
    val pattern = Mux(spriteAttribute(spriteSlot)(6), Reverse(io.memory.readData), io.memory.readData)
    when(spritePhase === 5.U) { spritePatternLow(spriteSlot) := pattern }
    when(spritePhase === 7.U) { spritePatternHigh(spriteSlot) := pattern }
  }

  // CPU PPUDATA accesses overlap the rendering fetch cadence. Both consumers
  // observe the shared address/data bus, including ALE/read collisions.
  when(io.enable && fetch) {
    val shiftedPatternLow = Cat(patternLow(14, 0), 0.U(1.W))
    val shiftedPatternHigh = Cat(patternHigh(14, 0), 1.U(1.W))
    val shiftedAttributeLow = Cat(attributeLow(14, 0), 0.U(1.W))
    val shiftedAttributeHigh = Cat(attributeHigh(14, 0), 0.U(1.W))
    patternLow := shiftedPatternLow
    patternHigh := shiftedPatternHigh
    attributeLow := shiftedAttributeLow
    attributeHigh := shiftedAttributeHigh
    switch(phase) {
      is(2.U) { nextTile := io.memory.readData }
      is(4.U) {
        val shift = Cat(v(6), v(1), 0.U(1.W))
        nextAttribute := (io.memory.readData >> shift)(1, 0)
      }
      is(6.U) { nextPatternLow := io.memory.readData }
      is(0.U) {
        patternLow := Cat(patternLow(14, 7), nextPatternLow)
        patternHigh := Cat(patternHigh(14, 7), io.memory.readData)
        attributeLow := Cat(attributeLow(14, 7), Fill(8, nextAttribute(0)))
        attributeHigh := Cat(attributeHigh(14, 7), Fill(8, nextAttribute(1)))
        // Increment coarse X, wrapping into the horizontal nametable bit.
        when(v(4, 0) === 31.U) { v := Cat(v(14, 11), ~v(10), v(9, 5), 0.U(5.W)) }
          .otherwise { v := v + 1.U }
      }
    }
  }

  // Vertical increment at dot 256 and horizontal/vertical reloads from t.
  when(io.enable && rendering && renderingLine && dot === 256.U) {
    v := incrementY(incrementX(v))
  }
  when(io.enable && rendering && renderingLine && dot === 257.U) {
    v := Cat(v(14, 11), t(10), v(9, 5), t(4, 0))
  }
  when(io.enable && rendering && scanline === 261.U && dot >= 280.U && dot <= 304.U) {
    v := Cat(t(14, 11), v(10), t(9, 5), v(4, 0))
  }
  // The end-of-clear reset is independent of how many clear writes occurred;
  // forced blanking can skip writes without offsetting the next evaluation.
  when(io.enable && rendering && renderingLine && dot === 64.U) {
    secondaryAddress := 0.U
  }
  // The CPU's access clocks both scroll incrementers during rendering. Do
  // not lose the vertical clock when a normal coarse-X tick coincides.
  when(cpuDataWrite || (io.enable && dataReadPipeline(2))) { incrementVramAddress() }
  when(io.enable && addressLoad === 1.U) { v := addressValue }

  when(io.enable) {
    when(scanline === 241.U && dot === 1.U && !suppressVblank && !statusRead) {
      vblank := true.B; suppressNmi := false.B
    }
    when(scanline === 261.U && dot === 1.U) {
      warmingUp := false.B
      vblank := false.B
      spriteZeroHit := false.B
      spriteOverflow := false.B
      suppressVblank := false.B
    }

    val skipOddDot = rendering && oddFrame && scanline === 261.U && dot === 339.U
    when(skipOddDot || dot === 340.U) {
      dot := 0.U
      when(scanline === 261.U) {
        scanline := 0.U
        oddFrame := !oddFrame
        frame := frame + 1.U
      }.otherwise { scanline := scanline + 1.U }
    }.otherwise { dot := dot + 1.U }
  }

  val visible = scanline < 240.U && dot >= 1.U && dot <= 256.U
  val bit = 15.U - fineX
  val backgroundPixel = Cat((patternHigh >> bit)(0), (patternLow >> bit)(0))
  val backgroundPalette = Cat((attributeHigh >> bit)(0), (attributeLow >> bit)(0))
  val showBackground = mask(3) && (dot > 8.U || mask(1))
  val backgroundOpaque = showBackground && backgroundPixel =/= 0.U
  val backgroundPaletteAddress = Cat(0.U(1.W), backgroundPalette, backgroundPixel)

  val pixelX = (dot - 1.U)(7, 0)
  val spritePixels = Wire(Vec(8, UInt(2.W)))
  val spriteCandidates = Wire(Vec(8, Bool()))
  for (i <- 0 until 8) {
    spritePixels(i) := Cat(spritePatternHigh(i)(7), spritePatternLow(i)(7))
    spriteCandidates(i) := spriteValid(i) && !spriteCounting(i) && spritePixels(i) =/= 0.U
  }
  // The dot-339 decoder reaches the sprite counter latch after two dots.
  // Skipping dot 340 on an odd pre-render line leaves the first pixel at X=0
  // before counting starts; the remaining seven pixels use the normal X.
  when(io.enable) {
    spriteCounterStart := Cat(spriteCounterStart(0), rendering && renderingLine && dot === 339.U)
  }
  when(io.enable && spriteCounterStart(1)) {
    for (i <- 0 until 8) {
      spriteCounting(i) := spriteX(i) =/= 0.U
      when(visible && spriteX(i) =/= 0.U) {
        spriteX(i) := spriteX(i) - 1.U
        spriteCounting(i) := spriteX(i) > 1.U
      }
    }
  }
  // The dynamic OAM row decoder retains the secondary-OAM address when
  // rendering is turned off. Re-enabling the renderer copies row zero into
  // that row; keep the eight byte lanes together so this is one BRAM write.
  val wasRendering = RegEnable(rendering, false.B, io.enable)
  val corruptionPending = RegInit(false.B)
  val corruptionSeed = RegInit(0.U(5.W))
  val secondaryCursor = Mux(dot >= 65.U && dot <= 256.U,
    ((secondaryAddress + 3.U) & "h1c".U)(4, 0), secondaryAddress)
  when(io.enable && wasRendering && !rendering && renderingLine) {
    corruptionPending := true.B
    corruptionSeed := secondaryCursor
  }
  when(io.enable && rendering && renderingLine && corruptionPending) {
    corruptOam := true.B
    corruptRow := corruptionSeed
    secondaryOam(corruptionSeed) := secondaryOam(0)
    corruptionPending := false.B
  }
  when(io.enable && visible) {
    for (i <- 0 until 8) {
      when(spriteCounting(i)) {
        spriteX(i) := spriteX(i) - 1.U
        when(spriteX(i) === 1.U) { spriteCounting(i) := false.B }
      }.elsewhen(rendering) {
        spritePatternLow(i) := Cat(spritePatternLow(i)(6, 0), 0.U(1.W))
        spritePatternHigh(i) := Cat(spritePatternHigh(i)(6, 0), 0.U(1.W))
      }
    }
  }
  // Select the winning sprite's fields together, without encoding an index
  // and then dynamically extracting three separately packed vectors. Preserve
  // slot zero's fields when there is no candidate (the old encoder default).
  val spriteFields = (0 until 8).map(i => Cat(spriteAttribute(i), spriteIndex(i), spritePixels(i)))
  val selectedSprite = PriorityMux((0 until 8).map(i => spriteCandidates(i) -> spriteFields(i)) :+
    (true.B -> spriteFields.head))
  val selectedSpritePixel = selectedSprite(1, 0)
  val selectedSpriteAttribute = selectedSprite(15, 8)
  val selectedOriginalIndex = selectedSprite(7, 2)
  val showSprites = mask(4) && (dot > 8.U || mask(2))
  val spriteOpaque = showSprites && spriteCandidates.asUInt.orR
  val useSprite = spriteOpaque && (!backgroundOpaque || !selectedSpriteAttribute(5))
  val spritePaletteAddress = Cat(1.U(1.W), selectedSpriteAttribute(1, 0), selectedSpritePixel)
  val paletteAddress = Mux(useSprite, spritePaletteAddress,
    Mux(backgroundOpaque, backgroundPaletteAddress, 0.U(5.W)))

  val zeroHitPending = RegEnable(visible && backgroundOpaque && spriteOpaque &&
    selectedOriginalIndex === 0.U && dot =/= 256.U, false.B, io.enable)
  when(io.enable && zeroHitPending) {
    spriteZeroHit := true.B
  }

  io.pixel.valid := io.enable && visible
  io.pixel.x := pixelX
  io.pixel.y := scanline(7, 0)
  io.pixel.color := readPalette(paletteIndex(Mux(!rendering && cpuPalette, cpuPpuAddress, paletteAddress))) & Mux(mask(0), "h30".U, "h3f".U)
  io.pixel.emphasis := mask(7, 5)
  io.pixel.frameStart := io.pixel.valid && dot === 1.U && scanline === 0.U
  io.pixel.frameEnd := io.pixel.valid && dot === 256.U && scanline === 239.U
  val nmiDelay = RegInit(0.U(2.W))
  when(io.enable) { nmiDelay := Cat(nmiDelay(0), vblank && control(7)) }
  io.nmi := nmiDelay(1) && !suppressNmi && control(7)

  io.debug.dot := dot
  io.debug.scanline := scanline
  io.debug.frame := frame
  io.debug.vramAddress := v
  io.debug.control := control
  io.debug.mask := mask
  io.debug.status := status
}
