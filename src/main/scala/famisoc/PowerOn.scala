package famisoc

import chisel3._

/** Hold configuration stable until the next cold reset. Memory writes are
  * byte strobes during cold reset only. A warm reset keeps all three memories. */
class PowerOn extends Bundle {
  val nesMode = Bool()
  val softReset = Bool()
  val putFirst = Bool()
  val dmcReload = Bool()
  val aneMask = UInt(8.W)
  val lxaMask = UInt(8.W)
  val ppuFlags = UInt(8.W)
  val dotOffset = UInt(2.W) // idle PPU dots before the first CPU cycle
  val lateStrobe = Bool()   // M2 sampled on the second rather than first dot
  val loadRam = Bool()
  val loadOam = Bool()
  val loadPalette = Bool()
  val address = UInt(11.W)
  val data = UInt(8.W)

  def resetPpu: Bool = !softReset || nesMode

  def connectPpu(p: ppu.PpuPowerOn): Unit = {
    p.softReset := softReset
    p.flags := ppuFlags
    p.loadOam := loadOam
    p.loadPalette := loadPalette
    p.address := address(7, 0)
    p.data := data
  }
}

object PowerOn {
  def defaults: PowerOn = {
    val p = WireDefault(0.U.asTypeOf(new PowerOn))
    p.aneMask := "hee".U
    p.lxaMask := "hee".U
    p
  }
}
