import chisel3._
import chisel3.util._

/** APB3 调试口配置。固定 32-bit 数据；字节地址须 >=12 以覆盖 10-bit 寄存器字空间（字索引=PADDR>>2）。 */
case class FbApb3Config(addressWidth: Int = 12, dataWidth: Int = 32) {
  require(dataWidth == 32, s"FbApb3: 调试口固定 32-bit 数据，当前 $dataWidth")
  require(addressWidth >= 12, s"FbApb3: addressWidth($addressWidth) 须 >=12 覆盖 10-bit 寄存器字空间")
}

/** AMBA APB3 slave 接口（master 视角声明方向，顶层用 Flipped 取 slave）。
  * 相对 APB4 无 PSTRB/PPROT；含 APB3 的 PREADY/PSLVERR。用于早期外部调试访问寄存器。
  */
class FbApb3(c: FbApb3Config) extends Bundle {
  val PADDR   = Output(UInt(c.addressWidth.W))
  val PSEL    = Output(Bool())
  val PENABLE = Output(Bool())
  val PWRITE  = Output(Bool())
  val PWDATA  = Output(UInt(c.dataWidth.W))
  val PRDATA  = Input(UInt(c.dataWidth.W))
  val PREADY  = Input(Bool())
  val PSLVERR = Input(Bool())
}