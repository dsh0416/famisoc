package famisoc.sim

/** Hand-authored boundary cases supplement the independently generated corpus.
  * Expected states and bus transactions below are constants, not a second
  * implementation of the decoder or the ALU.
  */
object CpuEdgeVectors {
  private case class Registers(pc: Int = 0x8000, s: Int = 0xfd, a: Int = 0,
    x: Int = 0, y: Int = 0, p: Int = 0x24) {
    def json(ram: Map[Int, Int]): ujson.Value = ujson.Obj(
      "pc" -> pc, "s" -> s, "a" -> a, "x" -> x, "y" -> y, "p" -> p,
      "ram" -> ujson.Arr.from(ram.toSeq.sortBy(_._1).map { case (address, data) => ujson.Arr(address, data) }))
  }
  private def r(address: Int, data: Int) = (address, data, "read")
  private def w(address: Int, data: Int) = (address, data, "write")
  private def vector(name: String, before: Registers, after: Registers,
    cycles: (Int, Int, String)*): ujson.Value = {
    val ram = cycles.collect { case (address, data, "read") => address -> data }.toMap
    val result = ram ++ cycles.collect { case (address, data, "write") => address -> data }
    ujson.Obj("name" -> name, "initial" -> before.json(ram), "final" -> after.json(result),
      "cycles" -> ujson.Arr.from(cycles.map { case (address, data, direction) => ujson.Arr(address, data, direction) }))
  }
  private val base = Registers()
  val all: Seq[ujson.Value] = Seq(
    vector("CMP equal with incoming carry clear", base.copy(a = 0x40), base.copy(pc = 0x8002, a = 0x40, p = 0x27),
      r(0x8000, 0xc9), r(0x8001, 0x40)),
    vector("CMP sets negative", base.copy(a = 0x40), base.copy(pc = 0x8002, a = 0x40, p = 0xa4),
      r(0x8000, 0xc9), r(0x8001, 0x41)),
    vector("CMP unsigned borrow with positive low byte", base.copy(p = 0x25), base.copy(pc = 0x8002),
      r(0x8000, 0xc9), r(0x8001, 0xff)),
    vector("INC wraps and preserves C/V", base.copy(p = 0x65), base.copy(pc = 0x8002, p = 0x67),
      r(0x8000, 0xe6), r(0x8001, 0x20), r(0x20, 0xff), w(0x20, 0xff), w(0x20, 0)),
    vector("DEC wraps and preserves clear C", base, base.copy(pc = 0x8002, p = 0xa4),
      r(0x8000, 0xc6), r(0x8001, 0x20), r(0x20, 0), w(0x20, 0), w(0x20, 0xff)),
    vector("ASL old-byte then new-byte writes", base, base.copy(pc = 0x8002, p = 0x25),
      r(0x8000, 0x06), r(0x8001, 0x20), r(0x20, 0x81), w(0x20, 0x81), w(0x20, 2)),
    vector("ROL feeds old carry", base.copy(p = 0x25), base.copy(pc = 0x8002, p = 0x25),
      r(0x8000, 0x26), r(0x8001, 0x20), r(0x20, 0x80), w(0x20, 0x80), w(0x20, 1)),
    vector("ROR feeds old carry", base.copy(p = 0x25), base.copy(pc = 0x8002, p = 0xa5),
      r(0x8000, 0x66), r(0x8001, 0x20), r(0x20, 1), w(0x20, 1), w(0x20, 0x80)),
    vector("indexed indirect pointer high wraps in zero page", base.copy(x = 1), base.copy(pc = 0x8002, x = 1, a = 0x80, p = 0xa4),
      r(0x8000, 0xa1), r(0x8001, 0xfe), r(0xfe, 0x55), r(0xff, 0x34), r(0, 0x92), r(0x9234, 0x80)),
    vector("indirect indexed pointer wrap and page cross", base.copy(y = 1), base.copy(pc = 0x8002, y = 1, a = 0x80, p = 0xa4),
      r(0x8000, 0xb1), r(0x8001, 0xff), r(0xff, 0xff), r(0, 0x12), r(0x1200, 0x55), r(0x1300, 0x80)),
    vector("zero page indexed address wraps", base.copy(x = 2), base.copy(pc = 0x8002, x = 2, p = 0x26),
      r(0x8000, 0xb5), r(0x8001, 0xff), r(0xff, 0x55), r(1, 0)),
    vector("JMP indirect page-end silicon behavior", base, base.copy(pc = 0xabcd),
      r(0x8000, 0x6c), r(0x8001, 0xff), r(0x8002, 0x12), r(0x12ff, 0xcd), r(0x1200, 0xab)),
    vector("PHA stack wraps down", base.copy(s = 0, a = 0x80), base.copy(pc = 0x8001, s = 0xff, a = 0x80),
      r(0x8000, 0x48), r(0x8001, 0xea), w(0x100, 0x80)),
    vector("PLA stack wraps up", base.copy(s = 0xff), base.copy(pc = 0x8001, s = 0, a = 0x80, p = 0xa4),
      r(0x8000, 0x68), r(0x8001, 0xea), r(0x1ff, 0x55), r(0x100, 0x80)),
    vector("ADC ignores decimal flag", base.copy(a = 0x99, p = 0x2c), base.copy(pc = 0x8002, a = 0x9a, p = 0xac),
      r(0x8000, 0x69), r(0x8001, 1)),
    vector("SBC ignores decimal flag", base.copy(p = 0x2d), base.copy(pc = 0x8002, a = 0xff, p = 0xac),
      r(0x8000, 0xe9), r(0x8001, 1)),
    vector("backward branch crosses page", base, base.copy(pc = 0x7ffe),
      r(0x8000, 0xd0), r(0x8001, 0xfc), r(0x8002, 0x55), r(0x80fe, 0xaa))
  )
  def forOpcode(opcode: String): Seq[ujson.Value] = all.filter { test =>
    test("cycles")(0)(1).num.toInt == Integer.parseInt(opcode, 16)
  }
}
