package famisoc.bus

import chisel3._
import chisel3.util.RegEnable
import famisoc.apu.ApuBus

/** Request fields are captured on prepare; the snapshot completes on accept.
  * Both outputs are edge enables. write=false means read, when valid is true.
  */
class CpuPort extends Bundle {
  val valid = Input(Bool())
  val write = Input(Bool())
  val address = Input(UInt(16.W))
  val writeData = Input(UInt(8.W))
  val readData = Output(UInt(8.W))
  val prepare = Output(Bool())
  val accept = Output(Bool())
}

/** Router-facing peripheral port. readStart/writeStart mark M2 rising;
  * read/write mark M2 falling and the CPU's data/side-effect completion edge.
  * An absent peripheral must drive readData=0 and readMask=0.
  */
class DevicePort extends Bundle {
  val address = Output(UInt(16.W))
  val writeData = Output(UInt(8.W))
  val read = Output(Bool())
  // Start of M2, before the read-data/side-effect edge at the end of M2.
  val readStart = Output(Bool())
  val writeStart = Output(Bool())
  val write = Output(Bool())
  val readData = Input(UInt(8.W))
  val readMask = Input(UInt(8.W))
}

/** NTSC CPU address router. CPU execution and DMA arbitration live above it. */
class CpuBus(dmaDecoder: Boolean = false) extends Module {
  val power = if (dmaDecoder) Some(IO(Input(new famisoc.PowerOn))) else None
  val io = IO(new Bundle {
    val rawCpuAddress = if (dmaDecoder) Some(Input(UInt(16.W))) else None
    val dmaReadData = Output(UInt(8.W))
    val cpuEnable = Input(Bool())
    val cpuPrepare = Input(Bool())
    val cpu = new CpuPort
    val apu = Flipped(new ApuBus)
    val ppu = new DevicePort
    val controllers = new DevicePort
    val cartridge = new DevicePort
    val oamDmaWrite = Output(Bool())
    val oamDmaPage = Output(UInt(8.W))
    val openBus = Output(UInt(8.W))
  })
  val preparing = io.cpuPrepare && !reset.asBool
  val pending = RegInit(false.B)
  val address = RegInit(0.U(16.W))
  val writeData = RegInit(0.U(8.W))
  val isWrite = RegInit(false.B)
  when(preparing) {
    pending := io.cpu.valid
    address := io.cpu.address
    writeData := io.cpu.writeData
    isWrite := io.cpu.write
  }
  when(io.cpuEnable) { pending := false.B }
  val accepted = pending && io.cpuEnable && !reset.asBool
  val read = accepted && !isWrite
  val write = accepted && isWrite
  val ramSelected = address < "h2000".U
  val ppuSelected = address >= "h2000".U && address < "h4000".U
  // Internal APU register enable decodes the parked 6502 address, while
  // its register index follows the DMA-selected external address low bits.
  val apuActive = if (dmaDecoder) RegEnable(io.rawCpuAddress.get(15, 5) === "h200".U, false.B, preparing)
    else address(15, 5) === "h200".U
  val statusSelected = apuActive && address(4, 0) === 21.U
  val controllerSelected = apuActive && (address(4, 0) === 22.U || address(4, 0) === 23.U)
  val cartridgeSelected = address >= "h4020".U
  val apuWriteSelected = (address >= "h4000".U && address <= "h4013".U) ||
    statusSelected || address === "h4017".U

  io.cpu.accept := accepted
  io.cpu.prepare := preparing
  io.apu.address := (if (dmaDecoder) "h4000".U | address(4, 0) else address)
  io.apu.writeData := writeData
  io.apu.read := read && statusSelected
  io.apu.write := write && apuWriteSelected
  for (port <- Seq(io.ppu, io.controllers, io.cartridge)) {
    port.address := address
    port.writeData := writeData
    port.readStart := false.B
    port.writeStart := false.B
  }
  io.controllers.address := (if (dmaDecoder) "h4000".U | address(4, 0) else address)
  io.ppu.address := "h2000".U | address(2, 0)
  io.ppu.readStart := preparing && io.cpu.valid && !io.cpu.write &&
    io.cpu.address >= "h2000".U && io.cpu.address < "h4000".U
  io.ppu.writeStart := preparing && io.cpu.valid && io.cpu.write &&
    io.cpu.address >= "h2000".U && io.cpu.address < "h4000".U
  when(preparing) {
    io.ppu.address := "h2000".U | io.cpu.address(2, 0)
    io.ppu.writeData := io.cpu.writeData
  }
  io.ppu.read := read && ppuSelected
  io.ppu.write := write && ppuSelected
  io.controllers.read := read && controllerSelected
  io.controllers.write := write && address === "h4016".U
  io.cartridge.read := read && cartridgeSelected
  io.cartridge.write := write && cartridgeSelected
  io.oamDmaWrite := write && address === "h4014".U
  io.oamDmaPage := writeData

  val loading = power.map(p => reset.asBool && !p.softReset && p.loadRam).getOrElse(false.B)
  val ram = withReset(reset.asBool && !loading) { Module(new CpuRam) }
  ram.io.readEnable := preparing && io.cpu.valid && !io.cpu.write && io.cpu.address < "h2000".U
  ram.io.readAddress := io.cpu.address(10, 0)
  ram.io.writeEnable := loading || (write && ramSelected)
  ram.io.writeAddress := address(10, 0)
  ram.io.writeData := writeData
  power.foreach { p =>
    when(loading) { ram.io.writeAddress := p.address; ram.io.writeData := p.data }
  }
  val data = WireDefault(0.U(8.W))
  val mask = WireDefault(0.U(8.W))
  when(read) {
    when(ramSelected) { data := ram.io.readData; mask := "hff".U }
      .elsewhen(ppuSelected) { data := io.ppu.readData; mask := io.ppu.readMask }
      .elsewhen(cartridgeSelected) { data := io.cartridge.readData; mask := io.cartridge.readMask }
  }
  val held = RegInit(0.U(8.W))
  val internalHeld = RegInit(0.U(8.W))
  val external = (data & mask) | (held & ~mask)
  val controllerMask = Mux(controllerSelected, io.controllers.readMask, 0.U)
  val controllerValue = (io.controllers.readData & controllerMask) | ~controllerMask
  val driven = Mux(controllerSelected,
    (external & ~controllerMask) | (controllerValue & controllerMask), external)
  val internal = (io.apu.readData & io.apu.readMask) | (internalHeld & ~io.apu.readMask)
  io.cpu.readData := Mux(statusSelected, internal, driven)
  // OAM sees the external controller conflict; $4015 has a separate internal
  // path to the DMA data latch despite not driving the external data pins.
  io.dmaReadData := Mux(statusSelected, internal, Mux(mask.orR, external, driven))
  io.openBus := held
  when(write) { held := writeData }
    .elsewhen(read && (!statusSelected || mask.orR)) { held := driven }
  when(write) { internalHeld := writeData }
    .elsewhen(read) { internalHeld := Mux(statusSelected, internal, driven) }

}
