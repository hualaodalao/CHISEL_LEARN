import chisel3._
import chisel3.util._

/** 单个端点的软件同步写请求：每拍至多一条，由该端点的同步执行点按 lane 序发出。 */
class QueenSyncWrite(val cfg: QueenConfig) extends Bundle {
    val valid = Bool()
    val isTimeline = Bool()
    val index = UInt(5.W)
    val clr = Bool()
    val assign = Bool()
    val data = UInt(32.W)
}

/** 事件区远端置位源：掩码按位生效，只置位不清零。 */
class QueenSyncRemote(val cfg: QueenConfig) extends Bundle {
    val group = UInt(log2Ceil(cfg.eventGroupCount).W)
    val mask = UInt(32.W)
}

/** Queen 内部同步状态：硬件完成源 + 三个端点的软件 SIGNAL 指令 + 事件区总线从口共五个更新源。
  *
  * GEMM/DMA/VPU 同拍各回一条 completion 时按位或（事件）与计数相加（时间线）合并，不丢任何一条；
  * 三个端点的 SIGNAL 同理：事件掩码按位或、时间线自增按次累加。
  * 同一 event bit 上软件清除与硬件/软件/远端置位同拍冲突时**置位优先**。
  * timeline 显式赋值被抑制的两种情形同拍上报 kind=2：赋值回退（signed 距离为负），
  * 以及同拍多路显式赋值命中同一条 timeline。
  */
class QueenSyncState(val cfg: QueenConfig) extends Module {
    val io = IO(new Bundle {
        val completion = Input(Vec(3, Valid(new QueenDsaCompletion(cfg))))
        // 0=GEMM、1=DMA、2=SCHED，各端点自己的同步执行点。
        val sw = Input(Vec(3, new QueenSyncWrite(cfg)))
        val remote = Input(Valid(new QueenSyncRemote(cfg)))
        val events = Output(Vec(cfg.eventGroupCount, UInt(32.W)))
        val timelines = Output(Vec(cfg.timelineCount, UInt(32.W)))
        val timelineErr = Output(Bool())
        val timelineErrId = Output(UInt(3.W))
        val clear = Input(Bool())
    })

    private val events = RegInit(VecInit(Seq.fill(cfg.eventGroupCount)(0.U(32.W))))
    private val timelines = RegInit(VecInit(Seq.fill(cfg.timelineCount)(0.U(32.W))))
    io.events := events
    io.timelines := timelines

    private def hit(c: Valid[QueenDsaCompletion], timeline: Bool): Bool =
        c.valid && c.bits.hwSignal.enable && c.bits.hwSignal.isTimeline === timeline

    private def swHit(s: QueenSyncWrite, timeline: Bool): Bool =
        s.valid && s.isTimeline === timeline

    for (g <- 0 until cfg.eventGroupCount) {
        val hwSet = io.completion.map(c =>
            Mux(hit(c, false.B) && c.bits.hwSignal.group === g.U, c.bits.hwSignal.mask, 0.U(32.W)))
            .reduce(_ | _)
        val swSet = io.sw.map(s =>
            Mux(swHit(s, false.B) && s.index === g.U && !s.clr, s.data, 0.U(32.W)))
            .reduce(_ | _)
        val swClr = io.sw.map(s =>
            Mux(swHit(s, false.B) && s.index === g.U && s.clr, s.data, 0.U(32.W)))
            .reduce(_ | _)
        val remoteSet = Mux(io.remote.valid && io.remote.bits.group === g.U,
            io.remote.bits.mask, 0.U(32.W))
        events(g) := Mux(io.clear, 0.U(32.W), (events(g) & ~swClr) | hwSet | swSet | remoteSet)
    }

    private val timelineErr = Wire(Vec(cfg.timelineCount, Bool()))
    for (t <- 0 until cfg.timelineCount) {
        val assignHit = VecInit(io.sw.map(s =>
            swHit(s, true.B) && s.assign && s.index(2, 0) === t.U))
        val nAssign = PopCount(assignHit)
        val assignData = Mux1H(assignHit, io.sw.map(_.data))
        val rollback = VecInit((0 until 3).map(i =>
            assignHit(i) && (io.sw(i).data - timelines(t)).asSInt < 0.S)).asUInt.orR
        val conflict = nAssign > 1.U
        val hwInc = PopCount(VecInit(io.completion.map(c =>
            hit(c, true.B) && c.bits.hwSignal.timeline === t.U)))
        val swInc = PopCount(VecInit(io.sw.map(s =>
            swHit(s, true.B) && !s.assign && s.index(2, 0) === t.U)))
        val assign = nAssign === 1.U && !rollback
        timelines(t) := Mux(io.clear, 0.U(32.W),
            Mux(assign, assignData, timelines(t) + hwInc + swInc))
        timelineErr(t) := rollback || conflict
    }
    io.timelineErr := timelineErr.asUInt.orR
    // PriorityEncoder 在无命中时返回末位；没有错误时给出确定值 0。
    io.timelineErrId := Mux(io.timelineErr, PriorityEncoder(timelineErr), 0.U(3.W))
}
