package famisoc.bus

import chisel3._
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

/** Router-facing peripheral port. Side effects occur only on read/write edges.
  * An absent peripheral must drive readData=0 and readMask=0.
  */
class DevicePort extends Bundle {
  val address = Output(UInt(16.W))
  val writeData = Output(UInt(8.W))
  val read = Output(Bool())
  val write = Output(Bool())
  val readData = Input(UInt(8.W))
  val readMask = Input(UInt(8.W))
}

/** Initial NTSC CPU address map; no CPU execution, mapper or DMA arbitration. */
class CpuBus extends Module {
  val io = IO(new Bundle {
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
  val statusSelected = address === "h4015".U
  val controllerSelected = address === "h4016".U || address === "h4017".U
  val cartridgeSelected = address >= "h4020".U
  val apuWriteSelected = (address >= "h4000".U && address <= "h4013".U) ||
    statusSelected || address === "h4017".U

  io.cpu.accept := accepted
  io.cpu.prepare := preparing
  io.apu.address := address
  io.apu.writeData := writeData
  io.apu.read := read && statusSelected
  io.apu.write := write && apuWriteSelected
  for (port <- Seq(io.ppu, io.controllers, io.cartridge)) {
    port.address := address
    port.writeData := writeData
  }
  io.ppu.address := "h2000".U | address(2, 0)
  io.ppu.read := read && ppuSelected
  io.ppu.write := write && ppuSelected
  io.controllers.read := read && controllerSelected
  io.controllers.write := write && address === "h4016".U
  io.cartridge.read := read && cartridgeSelected
  io.cartridge.write := write && cartridgeSelected
  io.oamDmaWrite := write && address === "h4014".U
  io.oamDmaPage := writeData

  val ram = Module(new CpuRam)
  ram.io.readEnable := preparing && io.cpu.valid && !io.cpu.write && io.cpu.address < "h2000".U
  ram.io.readAddress := io.cpu.address(10, 0)
  ram.io.writeEnable := write && ramSelected
  ram.io.writeAddress := address(10, 0)
  ram.io.writeData := writeData
  val data = WireDefault(0.U(8.W))
  val mask = WireDefault(0.U(8.W))
  when(read) {
    when(ramSelected) { data := ram.io.readData; mask := "hff".U }
      .elsewhen(ppuSelected) { data := io.ppu.readData; mask := io.ppu.readMask }
      .elsewhen(statusSelected) { data := io.apu.readData; mask := io.apu.readMask }
      .elsewhen(controllerSelected) { data := io.controllers.readData; mask := io.controllers.readMask }
      .elsewhen(cartridgeSelected) { data := io.cartridge.readData; mask := io.cartridge.readMask }
  }
  val held = RegInit(0.U(8.W))
  val merged = (data & mask) | (held & ~mask)
  io.cpu.readData := merged
  io.openBus := held
  when(write) { held := writeData }
    .elsewhen(read && !statusSelected) { held := merged }
  // $4015 is internal to the 2A03 and does not refresh the external bus latch.
}
