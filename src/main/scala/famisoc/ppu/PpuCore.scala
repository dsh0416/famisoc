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

/** NTSC 2C02 register file, raster timing, background and sprite renderer.
  *
  * Background fetches follow the real eight-dot sequence, including loopy
  * scrolling transfers, vblank/NMI and odd-frame shortening. Sprite evaluation
  * selects the first eight sprites for each scanline and supports 8x8/8x16
  * patterns, flipping, priority, clipping, sprite-zero hit and overflow.
  */
class PpuCore(inspector: Boolean = false) extends Module {
  val io = IO(new Bundle {
    val enable = Input(Bool())
    val cpu = Flipped(new DevicePort)
    val memory = new PpuMemoryPort
    val nmi = Output(Bool())
    val pixel = Output(new PpuPixel)
    val debug = Output(new PpuDebug)
    val inspectAddress = if (inspector) Some(Input(UInt(5.W))) else None
    val inspectData = if (inspector) Some(Output(UInt(6.W))) else None
  })

  val control = RegInit(0.U(8.W))
  val mask = RegInit(0.U(8.W))
  val vblank = RegInit(false.B)
  val spriteZeroHit = RegInit(false.B)
  val spriteOverflow = RegInit(false.B)
  val ioLatch = RegInit(0.U(8.W))
  val oamAddress = RegInit(0.U(8.W))
  val cpuRegister = io.cpu.address(2, 0)
  // A synchronous read/write CPU port plus a streaming renderer read port lets
  // Cyclone-class FPGAs place OAM in one true-dual-port block RAM.
  val oam = SyncReadMem(256, UInt(8.W))
  val cpuOamWrite = io.cpu.write && cpuRegister === 4.U
  val cpuOamAddress = Mux(io.cpu.write && cpuRegister === 3.U, io.cpu.writeData, oamAddress)
  val cpuOamData = oam.readWrite(cpuOamAddress, io.cpu.writeData,
    !reset.asBool, cpuOamWrite)

  // 2C02 scrolling registers: current v, temporary t, fine X and write latch.
  val v = RegInit(0.U(15.W))
  val t = RegInit(0.U(15.W))
  val fineX = RegInit(0.U(3.W))
  val secondWrite = RegInit(false.B)
  val readBuffer = RegInit(0.U(8.W))

  val dot = RegInit(0.U(9.W))
  val scanline = RegInit(261.U(9.W))
  val oddFrame = RegInit(false.B)
  val frame = RegInit(0.U(32.W))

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
  val spriteAttribute = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val spriteTile = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val spriteRow = RegInit(VecInit(Seq.fill(8)(0.U(4.W))))
  val spriteIndex = RegInit(VecInit(Seq.fill(8)(0.U(6.W))))
  val spritePatternLow = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val spritePatternHigh = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val evaluatedValid = RegInit(VecInit(Seq.fill(8)(false.B)))
  val evaluatedX = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val evaluatedAttribute = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val evaluatedTile = RegInit(VecInit(Seq.fill(8)(0.U(8.W))))
  val evaluatedRow = RegInit(VecInit(Seq.fill(8)(0.U(4.W))))
  val evaluatedIndex = RegInit(VecInit(Seq.fill(8)(0.U(6.W))))
  val evaluatedCount = RegInit(0.U(4.W))

  val palette = Mem(32, UInt(6.W))
  // Keep reset-visible zeroes without packing the palette into a wide register.
  // A stored entry becomes visible only after it has been written since reset.
  val paletteWritten = RegInit(0.U(32.W))
  private def readPalette(index: UInt): UInt = Mux(paletteWritten(index), palette(index), 0.U(6.W))
  if (inspector) io.inspectData.get := readPalette(io.inspectAddress.get)
  def paletteIndex(address: UInt): UInt = {
    val raw = address(4, 0)
    Mux(raw(4) && raw(1, 0) === 0.U, Cat(0.U(1.W), raw(3, 0)), raw)
  }

  val rendering = mask(3) || mask(4)
  val renderingLine = scanline < 240.U || scanline === 261.U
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
    Mux(spritePhase === 7.U, 8.U, 0.U)
  val spritePatternFetch = spriteFetch && (spritePhase === 5.U || spritePhase === 7.U)

  val nameAddress = "h2000".U(14.W) | v(11, 0)
  val attributeAddress = "h23c0".U(14.W) | Cat(v(11, 10), 0.U(10.W)) |
    Cat(0.U(6.W), v(9, 7), 0.U(3.W)) | Cat(0.U(9.W), v(4, 2))
  val patternAddress = Cat(control(4), nextTile, 0.U(4.W)) + v(14, 12)
  val renderAddress = MuxLookup(phase, nameAddress)(Seq(
    1.U -> nameAddress,
    3.U -> attributeAddress,
    5.U -> patternAddress,
    7.U -> (patternAddress + 8.U)
  ))

  val cpuDataRead = io.cpu.read && cpuRegister === 7.U
  val cpuDataWrite = io.cpu.write && cpuRegister === 7.U
  val cpuDataAccess = cpuDataRead || cpuDataWrite
  val cpuPpuAddress = v(13, 0)
  val cpuPalette = cpuPpuAddress >= "h3f00".U
  // Palette reads also refresh the delayed buffer from the mirrored nametable.
  val cpuMemoryAddress = Mux(cpuDataRead && cpuPalette, cpuPpuAddress - "h1000".U, cpuPpuAddress)

  io.memory.address := Mux(cpuDataAccess, cpuMemoryAddress,
    Mux(spritePatternFetch, spritePatternAddress, Mux(fetch, renderAddress, 0.U)))
  io.memory.read := ((fetch || spritePatternFetch) && !cpuDataAccess) || cpuDataRead
  io.memory.write := cpuDataWrite && !cpuPalette
  io.memory.writeData := io.cpu.writeData

  val status = Cat(vblank, spriteZeroHit, spriteOverflow, ioLatch(4, 0))
  val paletteRead = Cat(ioLatch(7, 6), readPalette(paletteIndex(cpuPpuAddress)))
  io.cpu.readData := MuxLookup(cpuRegister, ioLatch)(Seq(
    2.U -> status,
    4.U -> cpuOamData,
    7.U -> Mux(cpuPalette, paletteRead, readBuffer)
  ))
  io.cpu.readMask := "hff".U

  def incrementVramAddress(): Unit = {
    v := v + Mux(control(2), 32.U, 1.U)
  }
  when(io.cpu.write) {
    ioLatch := io.cpu.writeData
    switch(cpuRegister) {
      is(0.U) {
        control := io.cpu.writeData
        t := Cat(t(14, 12), io.cpu.writeData(1, 0), t(9, 0))
      }
      is(1.U) { mask := io.cpu.writeData }
      is(3.U) { oamAddress := io.cpu.writeData }
      is(4.U) {
        oamAddress := oamAddress + 1.U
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
          v := Cat(t(14, 8), io.cpu.writeData)
        }
        secondWrite := !secondWrite
      }
      is(7.U) {
        when(cpuPalette) {
          val index = paletteIndex(cpuPpuAddress)
          palette(index) := io.cpu.writeData(5, 0)
          paletteWritten := paletteWritten.bitSet(index, true.B)
        }
        incrementVramAddress()
      }
    }
  }
  when(io.cpu.read) {
    switch(cpuRegister) {
      is(2.U) {
        ioLatch := status
        vblank := false.B
        secondWrite := false.B
      }
      is(4.U) { ioLatch := cpuOamData }
      is(7.U) {
        ioLatch := Mux(cpuPalette, paletteRead, readBuffer)
        readBuffer := io.memory.readData
        incrementVramAddress()
      }
    }
  }

  // Stream all 256 OAM bytes during dots 1-256. This keeps current-scanline
  // sprites intact, matches the real PPU's byte-serial secondary-OAM pass and
  // avoids both a 256-byte register file and its large asynchronous muxes. The
  // OAM Y byte is one less than the first covered scanline, including wrap.
  val targetScanline = Mux(scanline === 261.U, 0.U(9.W), scanline + 1.U)
  val spriteHeight = Mux(control(5), 16.U(5.W), 8.U(5.W))
  when(io.enable && rendering && renderingLine && dot === 1.U) {
    evaluatedCount := 0.U
    evaluatedValid.foreach(_ := false.B)
  }
  val evaluationRead = io.enable && rendering && renderingLine && dot >= 1.U && dot <= 256.U
  val evaluationAddress = (dot - 1.U)(7, 0)
  val evaluationData = oam.read(evaluationAddress, evaluationRead)
  val evaluationResponse = RegNext(evaluationRead, false.B)
  val evaluationResponseAddress = RegEnable(evaluationAddress, evaluationRead)
  val evaluationStore = RegInit(false.B)
  val evaluationSlot = RegInit(0.U(3.W))
  val evaluationDelta = RegInit(0.U(4.W))
  when(evaluationResponse) {
    switch(evaluationResponseAddress(1, 0)) {
      is(0.U) {
        val top = Wire(UInt(8.W))
        top := evaluationData + 1.U
        val delta = targetScanline -& top
        val hit = targetScanline < 240.U && delta < spriteHeight
        val store = hit && evaluatedCount < 8.U
        evaluationStore := store
        when(store) {
          val slot = evaluatedCount(2, 0)
          evaluationSlot := slot
          evaluationDelta := delta(3, 0)
          evaluatedValid(slot) := true.B
          evaluatedIndex(slot) := evaluationResponseAddress(7, 2)
        }
        when(hit && evaluatedCount >= 8.U) { spriteOverflow := true.B }
        when(hit && evaluatedCount < 9.U) { evaluatedCount := evaluatedCount + 1.U }
      }
      is(1.U) {
        when(evaluationStore) { evaluatedTile(evaluationSlot) := evaluationData }
      }
      is(2.U) {
        when(evaluationStore) {
          evaluatedAttribute(evaluationSlot) := evaluationData
          evaluatedRow(evaluationSlot) := Mux(evaluationData(7),
            Mux(control(5), 15.U(4.W), 7.U(4.W)) - evaluationDelta,
            evaluationDelta)
        }
      }
      is(3.U) {
        when(evaluationStore) { evaluatedX(evaluationSlot) := evaluationData }
      }
    }
  }

  when(io.enable && rendering && renderingLine && dot === 257.U) {
    for (slot <- 0 until 8) {
      spriteValid(slot) := evaluatedValid(slot)
      spriteTile(slot) := evaluatedTile(slot)
      spriteAttribute(slot) := evaluatedAttribute(slot)
      spriteX(slot) := evaluatedX(slot)
      spriteRow(slot) := evaluatedRow(slot)
      spriteIndex(slot) := evaluatedIndex(slot)
      spritePatternLow(slot) := 0.U
      spritePatternHigh(slot) := 0.U
    }
  }

  when(io.enable && spritePatternFetch && !cpuDataAccess) {
    val pattern = Mux(spriteAttribute(spriteSlot)(6), Reverse(io.memory.readData), io.memory.readData)
    when(spritePhase === 5.U) { spritePatternLow(spriteSlot) := pattern }
    when(spritePhase === 7.U) { spritePatternHigh(spriteSlot) := pattern }
  }

  // Rendering updates are suppressed for the one edge on which the CPU owns
  // the PPU memory port. Software normally accesses PPUDATA during blanking.
  when(io.enable && fetch && !cpuDataAccess) {
    val shiftedPatternLow = Cat(patternLow(14, 0), 0.U(1.W))
    val shiftedPatternHigh = Cat(patternHigh(14, 0), 0.U(1.W))
    val shiftedAttributeLow = Cat(attributeLow(14, 0), 0.U(1.W))
    val shiftedAttributeHigh = Cat(attributeHigh(14, 0), 0.U(1.W))
    patternLow := shiftedPatternLow
    patternHigh := shiftedPatternHigh
    attributeLow := shiftedAttributeLow
    attributeHigh := shiftedAttributeHigh
    switch(phase) {
      is(1.U) { nextTile := io.memory.readData }
      is(3.U) {
        val shift = Cat(v(6), v(1), 0.U(1.W))
        nextAttribute := (io.memory.readData >> shift)(1, 0)
      }
      is(5.U) { nextPatternLow := io.memory.readData }
      is(7.U) { nextPatternHigh := io.memory.readData }
      is(0.U) {
        patternLow := Cat(patternLow(14, 7), nextPatternLow)
        patternHigh := Cat(patternHigh(14, 7), nextPatternHigh)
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
    when(v(14, 12) =/= 7.U) { v := v + "h1000".U }
      .otherwise {
        val coarseY = v(9, 5)
        val nextY = Mux(coarseY === 29.U || coarseY === 31.U, 0.U, coarseY + 1.U)
        val nextNameY = Mux(coarseY === 29.U, ~v(11), v(11))
        v := Cat(0.U(3.W), nextNameY, v(10), nextY, v(4, 0))
      }
  }
  when(io.enable && rendering && renderingLine && dot === 257.U) {
    v := Cat(v(14, 11), t(10), v(9, 5), t(4, 0))
  }
  when(io.enable && rendering && scanline === 261.U && dot >= 280.U && dot <= 304.U) {
    v := Cat(t(14, 11), v(10), t(9, 5), v(4, 0))
  }

  when(io.enable) {
    when(scanline === 241.U && dot === 1.U) { vblank := true.B }
    when(scanline === 261.U && dot === 1.U) {
      vblank := false.B
      spriteZeroHit := false.B
      spriteOverflow := false.B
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
    spriteCandidates(i) := spriteValid(i) && spriteX(i) === 0.U && spritePixels(i) =/= 0.U
  }
  when(io.enable && visible) {
    for (i <- 0 until 8) {
      when(spriteValid(i)) {
        when(spriteX(i) =/= 0.U) { spriteX(i) := spriteX(i) - 1.U }
          .otherwise {
            spritePatternLow(i) := Cat(spritePatternLow(i)(6, 0), 0.U(1.W))
            spritePatternHigh(i) := Cat(spritePatternHigh(i)(6, 0), 0.U(1.W))
          }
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

  when(io.enable && visible && backgroundOpaque && spriteOpaque &&
      selectedOriginalIndex === 0.U && dot =/= 256.U) {
    spriteZeroHit := true.B
  }

  io.pixel.valid := io.enable && visible
  io.pixel.x := pixelX
  io.pixel.y := scanline(7, 0)
  io.pixel.color := readPalette(paletteIndex(paletteAddress)) & Mux(mask(0), "h30".U, "h3f".U)
  io.pixel.emphasis := mask(7, 5)
  io.pixel.frameStart := io.pixel.valid && dot === 1.U && scanline === 0.U
  io.pixel.frameEnd := io.pixel.valid && dot === 256.U && scanline === 239.U
  io.nmi := vblank && control(7)

  io.debug.dot := dot
  io.debug.scanline := scanline
  io.debug.frame := frame
  io.debug.vramAddress := v
  io.debug.control := control
  io.debug.mask := mask
  io.debug.status := status
}
