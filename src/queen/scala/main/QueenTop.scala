import chisel3._
import chisel3.util._

/** Queen 顶层：前端分流 + 每端点控制器与派发 adapter + SCHED 同步执行与寄存器 + 同步状态与故障记录。
  *
  * completion 绕过 adapter 直接进入本级：Queen 无条件接收，只消费 hwSignal 与 error/code，
  * swTag/hwTag 原样带回但暂不消费（trace 协议未定）。VPU 只回 completion，不由 Queen 派发。
  * TRACE_TAG 在端点派发口就地消费并吐出一条 trace 记录，不下发给设备。
  * QRD 在前端 accept 时入在途表，三个来源的响应按程序序退休。
  * 完成通知不走 Queen：设备用自己的中断块通知 CPU。
  */
class QueenTop(val cfg: QueenConfig = QueenConfig()) extends Module {
    val io = IO(new Bundle {
        val inst = Vec(cfg.instructionLanes, Flipped(Decoupled(new QueenIssue(cfg))))
        val regRead = Vec(2 * cfg.instructionLanes, Flipped(Valid(UInt(cfg.xlen.W))))
        val trap = Valid(new QueenTrap(cfg))
        val asyncRd = Decoupled(new QueenAsyncRd(cfg))
        val gemm = Decoupled(Vec(cfg.nativeWidth, Valid(new QueenNativeCmd(cfg))))
        val dma = Decoupled(Vec(cfg.nativeWidth, Valid(new QueenNativeCmd(cfg))))
        val gemmResp = Flipped(Decoupled(new QueenDsaRegResp))
        val dmaResp = Flipped(Decoupled(new QueenDsaRegResp))
        val gemmCompletion = Flipped(Valid(new QueenDsaCompletion(cfg)))
        val dmaCompletion = Flipped(Valid(new QueenDsaCompletion(cfg)))
        val vpuCompletion = Flipped(Valid(new QueenDsaCompletion(cfg)))
        val gemmWrErr = Input(Vec(cfg.nativeWidth, Bool()))
        val dmaWrErr = Input(Vec(cfg.nativeWidth, Bool()))
        val gemmDeviceIdle = Input(Bool())
        val dmaDeviceIdle = Input(Bool())
        val gemmTrace = Valid(new QueenTraceRecord(cfg))
        val dmaTrace = Valid(new QueenTraceRecord(cfg))
        val schedTrace = Valid(new QueenTraceRecord(cfg))
        val memAxi = master(Axi4(cfg.memAxiConfig))
        val eventApb = slave(Apb4(Apb4Config(addressWidth = cfg.xlen, dataWidth = 32,
            useSlaveError = true)))
        val flushReq = Input(Bool())
        val flushAck = Output(Bool())
        val gemmFlushReq = Output(Bool())
        val gemmFlushAck = Input(Bool())
        val dmaFlushReq = Output(Bool())
        val dmaFlushAck = Input(Bool())
        val idle = Output(Bool())
        val events = Output(Vec(cfg.eventGroupCount, UInt(32.W)))
        val timelines = Output(Vec(cfg.timelineCount, UInt(32.W)))
        val faultValid = Output(Bool())
        val faultKind = Output(UInt(cfg.faultKindWidth.W))
        val faultEndpoint = Output(UInt(2.W))
        val faultCode = Output(UInt(cfg.faultCodeWidth.W))
        val faultIrq = Output(Bool())
        val irq = Output(Bool())
    })

    private val decoder = Module(new QueenDsaDecoder(cfg))
    private val gemmLoop = Module(new QueenLoopReplay(cfg, 0))
    private val dmaLoop = Module(new QueenLoopReplay(cfg, 1))
    private val gemmSync = Module(new QueenEndpointSync(cfg, 0))
    private val dmaSync = Module(new QueenEndpointSync(cfg, 1))
    private val gemmCtrl = Module(new QueenEndpointCtrl(cfg))
    private val dmaCtrl = Module(new QueenEndpointCtrl(cfg))
    private val gemmAdapter = Module(new QueenDsaAdapter(cfg))
    private val dmaAdapter = Module(new QueenDsaAdapter(cfg))
    private val schedCtrl = Module(new QueenSchedCtrl(cfg))
    private val sync = Module(new QueenSyncState(cfg))
    private val eventSlave = Module(new QueenEventSlave(cfg))
    private val qrd = Module(new QueenQrdTracker(cfg))
    private val mem = Module(new QueenMemMaster(cfg))
    private val arb = Module(new QueenMemArbiter(cfg))
    private val flush = Module(new QueenFlushCtrl(cfg.flushQuietCycles))

    decoder.io.inst <> io.inst
    decoder.io.regRead <> io.regRead
    io.trap <> decoder.io.trap
    decoder.io.qrdUsed := qrd.io.used
    qrd.io.alloc := decoder.io.qrdAlloc
    decoder.io.flushing := flush.io.flushing
    decoder.io.qBase := schedCtrl.io.qBase
    decoder.io.qCap := schedCtrl.io.qCap
    schedCtrl.io.qWptr := decoder.io.qWptr
    schedCtrl.io.qRptr := decoder.io.qRptr
    schedCtrl.io.qState := decoder.io.qState
    decoder.io.qPackTimeout := schedCtrl.io.qPackTimeout
    qrd.io.markDummy := flush.io.start
    qrd.io.flushing := flush.io.flushing
    io.asyncRd <> qrd.io.asyncRd
    // 循环控制器独占 0x300..0x3FF：执行态期间设备读应答归循环，其余时间归在途表。
    private val loops = Seq(gemmLoop, dmaLoop)
    private val syncPts = Seq(gemmSync, dmaSync)
    for (q <- 0 until 2) {
        val loop = loops(q)
        val syncPt = syncPts(q)
        loop.io.syncResp.valid := syncPt.io.resp.valid && loop.io.active
        loop.io.syncResp.bits := syncPt.io.resp.bits
        syncPt.io.resp.ready := Mux(loop.io.active, loop.io.syncResp.ready, qrd.io.resp(q).ready)
        qrd.io.resp(q).valid := loop.io.resp.valid || (syncPt.io.resp.valid && !loop.io.active)
        qrd.io.resp(q).bits := Mux(loop.io.resp.valid, loop.io.resp.bits, syncPt.io.resp.bits)
        loop.io.resp.ready := qrd.io.resp(q).ready
        loop.io.devPending := syncPt.io.devPending
        loop.io.abort := schedCtrl.io.loopAbort(q)
        loop.io.flushing := flush.io.flushing
    }
    qrd.io.resp(2) <> schedCtrl.io.resp
    gemmSync.io.devResp <> io.gemmResp
    dmaSync.io.devResp <> io.dmaResp

    gemmLoop.io.in <> decoder.io.gemm
    dmaLoop.io.in <> decoder.io.dma
    gemmSync.io.in <> gemmLoop.io.out
    dmaSync.io.in <> dmaLoop.io.out
    gemmSync.io.pollInterval := schedCtrl.io.pollInterval(0)
    gemmSync.io.pollTimeout := schedCtrl.io.pollTimeout(0)
    dmaSync.io.pollInterval := schedCtrl.io.pollInterval(1)
    dmaSync.io.pollTimeout := schedCtrl.io.pollTimeout(1)
    schedCtrl.io.loopState := gemmLoop.io.state | dmaLoop.io.state
    schedCtrl.io.loopLeft(0) := gemmLoop.io.iterLeft
    schedCtrl.io.loopLeft(1) := dmaLoop.io.iterLeft

    gemmCtrl.io.in <> gemmSync.io.out
    dmaCtrl.io.in <> dmaSync.io.out
    gemmAdapter.io.in <> gemmCtrl.io.out
    dmaAdapter.io.in <> dmaCtrl.io.out
    io.gemm <> gemmAdapter.io.out
    io.dma <> dmaAdapter.io.out
    schedCtrl.io.in <> decoder.io.scheduler
    io.gemmTrace <> gemmCtrl.io.trace
    io.dmaTrace <> dmaCtrl.io.trace
    io.schedTrace <> schedCtrl.io.trace

    // 两个端点的 poll/atomic 轮询进同一个内存主接口；rdData/err 按请求序退休，
    // 用一条归属 FIFO 把结果交回发出请求的端点。
    private val pollArb = Module(new RRArbiter(new QueenMemReq(cfg), 2))
    pollArb.io.in(0) <> gemmSync.io.memReq
    pollArb.io.in(1) <> dmaSync.io.memReq
    mem.io.req <> pollArb.io.out
    private val pollOwner = Module(new Queue(UInt(1.W), cfg.memInflightDepth))
    pollOwner.io.enq.valid := mem.io.req.fire
    pollOwner.io.enq.bits := pollArb.io.chosen
    pollOwner.io.deq.ready := mem.io.retire
    gemmSync.io.rdData.valid := mem.io.rdData.valid && pollOwner.io.deq.bits === 0.U
    gemmSync.io.rdData.bits := mem.io.rdData.bits
    dmaSync.io.rdData.valid := mem.io.rdData.valid && pollOwner.io.deq.bits === 1.U
    dmaSync.io.rdData.bits := mem.io.rdData.bits
    gemmSync.io.memUsed := mem.io.used
    dmaSync.io.memUsed := mem.io.used
    private val gemmMemErr = mem.io.err && pollOwner.io.deq.bits === 0.U
    private val dmaMemErr = mem.io.err && pollOwner.io.deq.bits === 1.U
    arb.io.masters(0) <> mem.io.axi
    arb.io.masters(1) <> decoder.io.gemmAxi
    arb.io.masters(2) <> decoder.io.dmaAxi
    io.memAxi <> arb.io.out
    mem.io.drop := flush.io.flushing

    gemmCtrl.io.events := sync.io.events
    gemmCtrl.io.timelines := sync.io.timelines
    dmaCtrl.io.events := sync.io.events
    dmaCtrl.io.timelines := sync.io.timelines
    gemmCtrl.io.backendIdle := gemmAdapter.io.idle
    dmaCtrl.io.backendIdle := dmaAdapter.io.idle
    gemmCtrl.io.flushing := flush.io.flushing
    dmaCtrl.io.flushing := flush.io.flushing
    gemmSync.io.flushing := flush.io.flushing
    dmaSync.io.flushing := flush.io.flushing
    gemmAdapter.io.flushing := flush.io.flushing
    dmaAdapter.io.flushing := flush.io.flushing
    schedCtrl.io.flushing := flush.io.flushing

    gemmAdapter.io.deviceIdle := io.gemmDeviceIdle
    dmaAdapter.io.deviceIdle := io.dmaDeviceIdle
    private val dispatchIdle = decoder.io.idle &&
        gemmLoop.io.idle && gemmSync.io.idle && gemmCtrl.io.idle && gemmAdapter.io.idle &&
        dmaLoop.io.idle && dmaSync.io.idle && dmaCtrl.io.idle && dmaAdapter.io.idle
    io.idle := dispatchIdle && schedCtrl.io.idle && qrd.io.idle && mem.io.idle && flush.io.idle

    flush.io.trig := schedCtrl.io.flushTrig
    flush.io.cpuReq := io.flushReq
    io.flushAck := flush.io.cpuAck
    io.gemmFlushReq := flush.io.devReq(0)
    io.dmaFlushReq := flush.io.devReq(1)
    flush.io.devAck(0) := io.gemmFlushAck
    flush.io.devAck(1) := io.dmaFlushAck
    flush.io.drained := dispatchIdle && schedCtrl.io.idle && qrd.io.idle && mem.io.idle
    // flush 对 CPU 是异步的：静默窗内任何新指令、迟到 completion 或总线响应都重新计数。
    flush.io.disturb := io.inst.map(_.fire).reduce(_ || _) ||
        io.gemmCompletion.valid || io.dmaCompletion.valid || io.vpuCompletion.valid ||
        io.memAxi.b.fire || io.memAxi.r.fire

    // flush 期间到达的 completion 属于旧 context，丢弃，不置同步状态也不记 fault。
    private val gemmCompValid = io.gemmCompletion.valid && !flush.io.flushing
    private val dmaCompValid = io.dmaCompletion.valid && !flush.io.flushing
    private val vpuCompValid = io.vpuCompletion.valid && !flush.io.flushing
    sync.io.completion(0).valid := gemmCompValid
    sync.io.completion(0).bits := io.gemmCompletion.bits
    sync.io.completion(1).valid := dmaCompValid
    sync.io.completion(1).bits := io.dmaCompletion.bits
    sync.io.completion(2).valid := vpuCompValid
    sync.io.completion(2).bits := io.vpuCompletion.bits
    sync.io.clear := flush.io.clearState
    sync.io.sw(0) := gemmSync.io.sw
    sync.io.sw(1) := dmaSync.io.sw
    sync.io.sw(2) := schedCtrl.io.sw
    io.eventApb <> eventSlave.io.apb
    sync.io.remote := eventSlave.io.set
    io.events := sync.io.events
    io.timelines := sync.io.timelines
    schedCtrl.io.events := sync.io.events
    schedCtrl.io.timelines := sync.io.timelines

    private val faultValid = RegInit(false.B)
    private val faultKind = RegInit(0.U(cfg.faultKindWidth.W))
    private val faultEndpoint = RegInit(0.U(2.W))
    private val faultCode = RegInit(0.U(cfg.faultCodeWidth.W))

    // kind: 0=设备执行错误（code 透传设备私有码）1=配置写非法地址 2=timeline 赋值被抑制
    //       3=polling/atomic 内存错误（code 0=总线错误 1=地址未对齐 2=POLL_EQ 超时）
    //       4=QRD 读错误（设备只回一个 err 位，无更多码，code 恒 0）
    //       5=指令队列（code 0=队列访存总线错误 1=基址/容量配置非法）
    //       6=循环控制器（code 0..7 见 QueenLoopReplay 的 loopErrCode）
    // endpoint: 0=GEMM 1=DMA 2=VPU 3=SCHED
    private case class FaultSrc(cond: Bool, kind: Int, ep: UInt, code: UInt)
    // cfgErr 是电平：软件把配置改坏的那一刻报一次，改好之前持续为 1 会让 fault 无法被清除。
    private val qCfgErrRise = decoder.io.qCfgErr.map(e => e && !RegNext(e, false.B))
    private def pollFault(syncPt: QueenEndpointSync, memErr: Bool, ep: Int) =
        FaultSrc(syncPt.io.addrErr || memErr || syncPt.io.timeout, 3, ep.U,
            Mux(syncPt.io.addrErr, 1.U,
                Mux(syncPt.io.timeout, 2.U, 0.U(cfg.faultCodeWidth.W))))
    private val srcs = Seq(
        FaultSrc(gemmCompValid && io.gemmCompletion.bits.error, 0, 0.U,
            io.gemmCompletion.bits.code),
        FaultSrc(dmaCompValid && io.dmaCompletion.bits.error, 0, 1.U,
            io.dmaCompletion.bits.code),
        FaultSrc(vpuCompValid && io.vpuCompletion.bits.error, 0, 2.U,
            io.vpuCompletion.bits.code),
        FaultSrc(io.gemmWrErr.asUInt.orR, 1, 0.U, 0.U(cfg.faultCodeWidth.W)),
        FaultSrc(io.dmaWrErr.asUInt.orR, 1, 1.U, 0.U(cfg.faultCodeWidth.W)),
        FaultSrc(gemmLoop.io.wrErr, 1, 0.U, 0.U(cfg.faultCodeWidth.W)),
        FaultSrc(dmaLoop.io.wrErr, 1, 1.U, 0.U(cfg.faultCodeWidth.W)),
        FaultSrc(schedCtrl.io.wrErr.asUInt.orR, 1, 3.U, 0.U(cfg.faultCodeWidth.W)),
        FaultSrc(gemmLoop.io.loopErr, 6, 0.U, gemmLoop.io.loopErrCode.pad(cfg.faultCodeWidth)),
        FaultSrc(dmaLoop.io.loopErr, 6, 1.U, dmaLoop.io.loopErrCode.pad(cfg.faultCodeWidth)),
        pollFault(gemmSync, gemmMemErr, 0),
        pollFault(dmaSync, dmaMemErr, 1),
        // QRD 在途表的来源编码 2 是 SCHED，fault endpoint 编码里 SCHED 是 3。
        FaultSrc(qrd.io.rdError.valid, 4,
            Mux(qrd.io.rdError.bits === 2.U, 3.U, qrd.io.rdError.bits),
            0.U(cfg.faultCodeWidth.W)),
        FaultSrc(sync.io.timelineErr, 2, 3.U, sync.io.timelineErrId.pad(cfg.faultCodeWidth)),
        FaultSrc(decoder.io.qBusErr(0), 5, 0.U, 0.U(cfg.faultCodeWidth.W)),
        FaultSrc(decoder.io.qBusErr(1), 5, 1.U, 0.U(cfg.faultCodeWidth.W)),
        FaultSrc(qCfgErrRise(0), 5, 3.U, 1.U(cfg.faultCodeWidth.W)),
        FaultSrc(qCfgErrRise(1), 5, 3.U, 1.U(cfg.faultCodeWidth.W)))
    private val sel = VecInit(srcs.map(_.cond))
    private val idx = PriorityEncoder(sel)
    private def field(get: FaultSrc => UInt): UInt =
        MuxLookup(idx, 0.U)(srcs.zipWithIndex.map { case (s, i) => i.U -> get(s) })

    // 只保留最新一条；同拍多源按固定优先级取一条。新错误优先于清除。
    when(sel.asUInt.orR) {
        faultValid := true.B
        faultKind := field(s => s.kind.U(cfg.faultKindWidth.W))
        faultEndpoint := field(s => s.ep)
        faultCode := field(_.code)
    }.elsewhen(flush.io.clearState) {
        faultValid := false.B
    }.elsewhen(schedCtrl.io.faultClear) {
        faultValid := false.B
    }
    io.faultValid := faultValid
    io.faultKind := faultKind
    io.faultEndpoint := faultEndpoint
    io.faultCode := faultCode
    io.faultIrq := faultValid
    io.irq := faultValid
    schedCtrl.io.faultValid := faultValid
    schedCtrl.io.faultKind := faultKind
    schedCtrl.io.faultEndpoint := faultEndpoint
    schedCtrl.io.faultCode := faultCode
}