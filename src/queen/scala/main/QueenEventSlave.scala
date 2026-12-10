import chisel3._
import chisel3.util._

/** SCHED 事件区的 APB4 从口：只开放「写 1 置位」。
  *
  * 只解码 0x40..0x5F（事件组 0..31），PWDATA 按位作为置位掩码，PSTRB 未覆盖的字节按 0 处理。
  * PREADY 恒 1，访问在 access 相位当拍完成；读访问与事件区以外的写访问不产生任何副作用并回 PSLVERR。
  */
class QueenEventSlave(val cfg: QueenConfig) extends Module {
    val io = IO(new Bundle {
        val apb = slave(Apb4(Apb4Config(addressWidth = cfg.xlen, dataWidth = 32,
            useSlaveError = true)))
        val set = Output(Valid(new QueenSyncRemote(cfg)))
    })

    private val access = io.apb.PSEL(0) && io.apb.PENABLE
    private val inEvent = io.apb.PADDR >= 0x40.U && io.apb.PADDR <= 0x5f.U
    private val wrEvent = access && io.apb.PWRITE && inEvent
    private val strbMask = Cat((0 until 4).reverse.map(b => Fill(8, io.apb.PSTRB(b))))

    io.apb.PREADY := true.B
    io.apb.PRDATA := 0.U(32.W)
    for (s <- io.apb.PSLVERR) s := access && !wrEvent

    io.set.valid := wrEvent
    io.set.bits.group := io.apb.PADDR(4, 0)
    io.set.bits.mask := io.apb.PWDATA & strbMask
}
