import chisel3._

/** AMBA3 APB（APB3）32-bit slave 接口，master 视角声明方向，slave 端用 Flipped。
  *
  * 相对 utils 的 Apb4 去掉 PSTRB/PPROT（APB3 无字节选通/保护属性，全字写）。
  * 早期调试访问口专用，同时钟域，无 CDC。
  */
case class Apb3Config(addressWidth: Int = 12, dataWidth: Int = 32)

class Apb3(c: Apb3Config = Apb3Config()) extends Bundle {
  val PADDR   = Output(UInt(c.addressWidth.W))
  val PSEL    = Output(Bool())
  val PENABLE = Output(Bool())
  val PREADY  = Input(Bool())
  val PWRITE  = Output(Bool())
  val PWDATA  = Output(UInt(c.dataWidth.W))
  val PRDATA  = Input(UInt(c.dataWidth.W))
  val PSLVERR = Input(Bool())
}