import chisel3._
import chisel3.util._

/** `io.memAxi` 的两级仲裁：poll/atomic（`QueenMemMaster`）严格优先，两条指令队列之间轮询。
  *
  * 写命令的 AW 与 W 必须同序，因此用一条发出序 FIFO 决定当前 W 归属；两条队列共用
  * `cfg.queueAxiId` 一个固定 ID，B/R 响应只能靠各自的发出序 FIFO 路由回原主口。
  * 队列以外的 ID 段（读与原子事务）整段属于 `QueenMemMaster`，直接按 ID 交给它自己路由。
  */
class QueenMemArbiter(val cfg: QueenConfig) extends Module {
    private val MEM = 0
    private val GEMM = 1
    private val DMA = 2

    val io = IO(new Bundle {
        val masters = Vec(3, Flipped(Axi4(cfg.memAxiConfig)))
        val out = master(Axi4(cfg.memAxiConfig))
    })

    private def pick(req: Vec[Bool], pref: UInt): UInt = {
        val first = Mux(pref === GEMM.U, GEMM.U, DMA.U)
        val second = Mux(pref === GEMM.U, DMA.U, GEMM.U)
        Mux(req(MEM), MEM.U, Mux(req(first), first, second))
    }

    private def muxPayload[T <: Data](sel: UInt, xs: Seq[T]): T = {
        val out = Wire(chiselTypeOf(xs.head))
        out := xs.head
        for ((x, i) <- xs.zipWithIndex) when(sel === i.U) { out := x }
        out
    }

    private val rrAw = RegInit(GEMM.U(2.W))
    private val rrAr = RegInit(GEMM.U(2.W))
    // 两条队列共用一个 ID，响应只能靠发出序 FIFO 配对；深度要覆盖两条队列各自的在途上限。
    private val bOrder = Module(new Queue(UInt(2.W), 2 * cfg.queueWriteInflight))
    private val rOrder = Module(new Queue(UInt(2.W), 2 * cfg.queueReadOutstanding))

    // ---- 写地址与写数据：W 跟随 AW 的发出序 ----
    private val awOrder = Module(new Queue(UInt(2.W),
        cfg.memInflightDepth + 2 * cfg.queueWriteInflight))
    private val awReq = VecInit(io.masters.map(_.aw.valid))
    private val awGrant = pick(awReq, rrAw)
    // 队列命令的响应要靠 bOrder 路由，登记不下就不能发。
    private val awSpace = awOrder.io.enq.ready &&
        (awGrant === MEM.U || bOrder.io.enq.ready)
    io.out.aw.valid := awReq(awGrant) && awSpace
    io.out.aw.payload := muxPayload(awGrant, io.masters.map(_.aw.payload))
    for (i <- 0 until 3) {
        io.masters(i).aw.ready := io.out.aw.ready && awGrant === i.U && awSpace
    }
    awOrder.io.enq.valid := io.out.aw.fire
    awOrder.io.enq.bits := awGrant
    bOrder.io.enq.valid := io.out.aw.fire && awGrant =/= MEM.U
    bOrder.io.enq.bits := awGrant
    when(io.out.aw.fire && awGrant =/= MEM.U) {
        rrAw := Mux(awGrant === GEMM.U, DMA.U, GEMM.U)
    }

    private val wOwner = awOrder.io.deq.bits
    io.out.w.valid := awOrder.io.deq.valid && io.masters(wOwner).w.valid
    io.out.w.payload := muxPayload(wOwner, io.masters.map(_.w.payload))
    for (i <- 0 until 3) {
        io.masters(i).w.ready := io.out.w.ready && awOrder.io.deq.valid && wOwner === i.U
    }
    awOrder.io.deq.ready := io.out.w.fire && io.out.w.payload.last.get

    // ---- 读地址 ----
    private val arReq = VecInit(io.masters.map(_.ar.valid))
    private val arGrant = pick(arReq, rrAr)
    private val arSpace = arGrant === MEM.U || rOrder.io.enq.ready
    io.out.ar.valid := arReq(arGrant) && arSpace
    io.out.ar.payload := muxPayload(arGrant, io.masters.map(_.ar.payload))
    for (i <- 0 until 3) {
        io.masters(i).ar.ready := io.out.ar.ready && arGrant === i.U && arSpace
    }
    rOrder.io.enq.valid := io.out.ar.fire && arGrant =/= MEM.U
    rOrder.io.enq.bits := arGrant
    when(io.out.ar.fire && arGrant =/= MEM.U) {
        rrAr := Mux(arGrant === GEMM.U, DMA.U, GEMM.U)
    }

    // ---- 响应路由：队列 ID 走发出序 FIFO，其余整段交给 QueenMemMaster ----
    private val bIsQueue = io.out.b.payload.id.get === cfg.queueAxiId.U
    private val bGrant = Mux(bIsQueue, bOrder.io.deq.bits, MEM.U)
    for (i <- 0 until 3) {
        io.masters(i).b.valid := io.out.b.valid && bGrant === i.U
        io.masters(i).b.payload := io.out.b.payload
    }
    io.out.b.ready := io.masters(bGrant).b.ready
    bOrder.io.deq.ready := io.out.b.fire && bIsQueue

    private val rIsQueue = io.out.r.payload.id.get === cfg.queueAxiId.U
    private val rGrant = Mux(rIsQueue, rOrder.io.deq.bits, MEM.U)
    for (i <- 0 until 3) {
        io.masters(i).r.valid := io.out.r.valid && rGrant === i.U
        io.masters(i).r.payload := io.out.r.payload
    }
    io.out.r.ready := io.masters(rGrant).r.ready
    // 一笔读有多拍 R，只有最后一拍才算把这条路由记录用完。
    rOrder.io.deq.ready := io.out.r.fire && rIsQueue && io.out.r.payload.last.get
}
