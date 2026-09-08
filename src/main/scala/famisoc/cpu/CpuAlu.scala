package famisoc.cpu

import chisel3._
import chisel3.util._

object AluOp {
  val Pass = 0.U(4.W)
  val And  = 1.U(4.W)
  val Or   = 2.U(4.W)
  val Xor  = 3.U(4.W)
  val Adc  = 4.U(4.W)
  val Sbc  = 5.U(4.W)
  val Asl  = 6.U(4.W)
  val Lsr  = 7.U(4.W)
  val Rol  = 8.U(4.W)
  val Ror  = 9.U(4.W)
}

/** The 2A03 arithmetic unit. Decimal arithmetic is deliberately absent: the
  * D flag is stored by the CPU for software compatibility, but ADC/SBC always
  * use binary arithmetic on NES silicon.
  */
class CpuAlu extends Module {
  val io = IO(new Bundle {
    val operation = Input(UInt(4.W))
    val left = Input(UInt(8.W))
    val right = Input(UInt(8.W))
    val carryIn = Input(Bool())
    val result = Output(UInt(8.W))
    val carry = Output(Bool())
    val overflow = Output(Bool())
    val zero = Output(Bool())
    val negative = Output(Bool())
  })

  val add = io.left +& io.right + io.carryIn
  val subtractRight = ~io.right
  val subtract = io.left +& subtractRight + io.carryIn
  val result = WireDefault(io.right)
  val carry = WireDefault(false.B)
  val overflow = WireDefault(false.B)

  switch(io.operation) {
    is(AluOp.Pass) { result := io.right }
    is(AluOp.And) { result := io.left & io.right }
    is(AluOp.Or) { result := io.left | io.right }
    is(AluOp.Xor) { result := io.left ^ io.right }
    is(AluOp.Adc) {
      result := add(7, 0)
      carry := add(8)
      overflow := !(io.left(7) ^ io.right(7)) && (io.left(7) ^ add(7))
    }
    is(AluOp.Sbc) {
      result := subtract(7, 0)
      carry := subtract(8)
      overflow := (io.left(7) ^ io.right(7)) && (io.left(7) ^ subtract(7))
    }
    is(AluOp.Asl) { result := Cat(io.right(6, 0), 0.U(1.W)); carry := io.right(7) }
    is(AluOp.Lsr) { result := Cat(0.U(1.W), io.right(7, 1)); carry := io.right(0) }
    is(AluOp.Rol) { result := Cat(io.right(6, 0), io.carryIn); carry := io.right(7) }
    is(AluOp.Ror) { result := Cat(io.carryIn, io.right(7, 1)); carry := io.right(0) }
  }

  io.result := result
  io.carry := carry
  io.overflow := overflow
  io.zero := result === 0.U
  io.negative := result(7)
}
