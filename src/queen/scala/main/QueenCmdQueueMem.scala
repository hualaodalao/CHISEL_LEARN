import chisel3._
import chisel3.util._

/** 指令队列的内存实现：GEMM/DMA 各例化一个实例。
  *
  * 队列包定长 32 字节：开头 16 bit 包头（bit 2k = 槽 k 有效、bit 2k+1 = 槽 k 是 80 bit 宽槽），
  * 其后 240 bit 载荷紧密排布最多 5 个槽。槽宽只有 80 bit（两操作数）与 48 bit（一操作数或只有 rd）
  * 两种，槽起始位恒为 16 bit 整数倍，因此打包与解析的移位量只有 16 个取值。
  * 写侧把槽攒进 256 bit 累加器，凑满、遇到 `RUN`/`QRD` 边界槽或超时才封口写内存；读侧按包头
  * 并行算出各槽起始位，解析后重新组装成 lane 组吐给下游，下游因此不需要知道包格式。
  * 已提交写指针只在含边界槽的包的写响应返回后推进，读侧只取已提交段。
  * flush 清指针与未封口的槽；flush 期间上游仍 `ready=1` 接受并丢弃。已经发过 AW 或 W 的那一包
  * 必须把突发发完，否则从口会一直等 WLAST。迟到的总线响应按在途计数吞掉。
  */
class QueenCmdQueueMem(val cfg: QueenConfig, val queue: Int)
    extends Module {
    private val lanes = cfg.instructionLanes
    private val pktBytes = 32
    private val pktBits = pktBytes * 8
    private val hdrBits = 16
    private val payBits = pktBits - hdrBits
    private val slot1Bits = 80
    private val slot2Bits = 48
    private val maxSlots = 5
    private val beatBytes = cfg.memDataBits / 8
    private val beatBits = cfg.memDataBits
    private val beats = (pktBytes + beatBytes - 1) / beatBytes
    private val xferBytes = math.min(beatBytes, pktBytes)
    private val ptrW = log2Ceil(cfg.cmdRingDepth)
    private val countW = log2Ceil(cfg.cmdRingDepth + 1)
    // 在途写上限由响应 FIFO 的深度决定：它满了就不能再发 AW，否则响应无处配对。
    private val wrInflight = cfg.queueWriteInflight
    private val wrCntW = log2Ceil(wrInflight + 1)
    private val rdInflightMax = cfg.queueReadOutstanding
    private val rdCntW = log2Ceil(rdInflightMax + 1)
    private val deadRdW = log2Ceil(rdInflightMax * beats + 1)
    // 槽缓冲覆盖「连续两拍满批」，让打包器每拍只追加一条也不反压 CPU。
    private val entDepth = 8
    private val entPtrW = log2Ceil(entDepth)
    private val entCntW = log2Ceil(entDepth + 1)
    // 封口包缓冲只解耦打包器与 AW/W 状态机，深度与在途写上限无关。
    private val pktQDepth = 2
    private val fillW = log2Ceil(payBits + 1)
    private val slotCntW = log2Ceil(maxSlots + 1)
    private val beatCntW = log2Ceil(beats + 1)

    require(queue == 0 || queue == 1, "QueenCmdQueueMem: queue 只能是 0(GEMM) 或 1(DMA)")
    require(cfg.xlen >= 6, "QueenCmdQueueMem: 基址需要按 32 字节对齐检查")
    require(ptrW >= 1, "QueenCmdQueueMem: cmdRingDepth 至少为 2")
    require(lanes >= 1, "QueenCmdQueueMem: 至少要有一条 lane")

    val io = IO(new Bundle {
        val in = Flipped(Decoupled(Vec(lanes, Valid(new QueenDsaCommand(cfg)))))
        val admit = Output(Bool())
        val out = Decoupled(Vec(lanes, Valid(new QueenDsaCommand(cfg))))
        val axi = master(Axi4(cfg.memAxiConfig))
        val base = Input(UInt(cfg.xlen.W))
        val cap = Input(UInt(countW.W))
        // 打包超时（cycle），两条队列共用 SCHED 的 0x79；0 = 不等待。
        val packTimeout = Input(UInt(8.W))
        val flushing = Input(Bool())
        val wptr = Output(UInt(ptrW.W))
        val rptr = Output(UInt(ptrW.W))
        val wrOutstanding = Output(UInt(wrCntW.W))
        val rdOutstanding = Output(UInt(rdCntW.W))
        val empty = Output(Bool())
        val busErr = Output(Bool())
        val cfgErr = Output(Bool())
        val idle = Output(Bool())
    })

    // ---- 配置：基址必须 32 字节对齐，容量不得越过地址空间 ----
    private val spanWide = io.cap.pad(cfg.xlen + 1) << 5
    private val endWide = io.base.pad(spanWide.getWidth) + spanWide
    private val rangeOk = !endWide(cfg.xlen)
    private val capOk = io.cap <= cfg.cmdRingDepth.U
    private val cfgErr = io.base(4, 0) =/= 0.U || !rangeOk || !capOk
    private val enabled = !cfgErr && io.cap =/= 0.U

    private val awptr = RegInit(0.U(ptrW.W))
    private val cwptr = RegInit(0.U(ptrW.W))
    private val rptr = RegInit(0.U(ptrW.W))
    private val reqPtr = RegInit(0.U(ptrW.W))
    private val count = RegInit(0.U(countW.W))

    private def nextPtr(p: UInt): UInt =
        Mux(p === io.cap - 1.U, 0.U(ptrW.W), (p + 1.U)(ptrW - 1, 0))

    // ---- 槽编解码：槽内开头 5 bit 是 {endpoint, funct3}，其后是载荷，槽内不带 valid ----
    private def encodeSlot(c: QueenDsaCommand): (UInt, Bool, Bool) = {
        val inst = c.inst
        val funct3 = inst(14, 12)
        val isCtrl = funct3 === 3.U
        val cmd = inst(29, 26)
        val isType1 = funct3 === 0.U || (isCtrl && (cmd === 6.U || cmd === 8.U))
        val bnd = funct3 === 2.U || (isCtrl && cmd === 9.U)
        val endpoint = inst(31, 30)
        // type1：aux6 在 QWR2 上是 6 位 regBase，在两操作数 QCTRL 上是 5 位 aux；cmd 只对 QCTRL 有意义。
        val aux6 = Mux(funct3 === 0.U, Cat(inst(11), inst(29, 25)), Cat(0.U(1.W), inst(11, 7)))
        val slot1 = Cat(0.U(1.W), c.rs2, c.rs1, Mux(isCtrl, cmd, 0.U(4.W)), aux6, endpoint, funct3)
        // type2：a10 在 QWR1/QRD 上是 10 位寄存器地址，在 QCTRL 上是 {cmd, aux}；
        // f 是唯一需要留住的标志位（SIGNAL_EVENT 的 bit25、SIGNAL_TIMELINE 的 rs1 非 x0）。
        val a10 = Mux(isCtrl, Cat(0.U(1.W), cmd, inst(11, 7)), inst(29, 20))
        val f = (isCtrl && cmd === 4.U && inst(25)) ||
            (isCtrl && cmd === 3.U && inst(19, 15) =/= 0.U)
        // QRD 没有操作数，rd 借用载荷低 5 位。
        val d32 = Mux(funct3 === 2.U, Cat(0.U(27.W), inst(11, 7)),
            Mux(isCtrl && cmd === 9.U, c.rs2, c.rs1))
        val slot2 = Cat(d32, f, a10, endpoint, funct3)
        (Mux(isType1, slot1, slot2), isType1, bnd)
    }

    private def decodeSlot(slot: UInt, isType1: Bool): QueenDsaCommand = {
        val funct3 = slot(2, 0)
        val endpoint = slot(4, 3)
        val isCtrl = funct3 === 3.U
        val isQrd = funct3 === 2.U
        val aux6 = slot(10, 5)
        val cmd = Mux(isType1, slot(14, 11), slot(13, 10))
        val aux = Mux(isType1, aux6(4, 0), slot(9, 5))
        val regAddr = slot(14, 5)
        val f = slot(15)
        val rd = slot(20, 16)
        val flag25 = isCtrl && cmd === 4.U && f
        val hi5 = Mux(isCtrl, Cat(cmd, flag25),
            Mux(funct3 === 0.U, aux6(4, 0), regAddr(9, 5)))
        val mid5 = Mux(isCtrl || funct3 === 0.U, 0.U(5.W), regAddr(4, 0))
        val rs1Idx = Mux(isCtrl && cmd === 3.U && f, 1.U(5.W), 0.U(5.W))
        val low5 = Mux(isCtrl, aux,
            Mux(isQrd, rd, Mux(funct3 === 0.U, Cat(aux6(5), 0.U(4.W)), 0.U(5.W))))
        val out = Wire(new QueenDsaCommand(cfg))
        out.inst := Cat(endpoint, hi5, mid5, rs1Idx, funct3, low5, 0x0b.U(7.W))
        out.rs1 := Mux(isType1, slot(46, 15),
            Mux(isQrd || (isCtrl && cmd === 9.U), 0.U(cfg.xlen.W), slot(47, 16)))
        out.rs2 := Mux(isType1, slot(78, 47),
            Mux(isCtrl && cmd === 9.U, slot(47, 16), 0.U(cfg.xlen.W)))
        out
    }

    private val totalBits = beats * beatBits
    private def beatIdx(b: UInt): UInt = if (beats > 1) b(log2Ceil(beats) - 1, 0) else 0.U
    private def beatData(pkt: UInt, b: UInt): UInt = {
        val padded = pkt.pad(totalBits)
        VecInit((0 until beats).map(i =>
            padded(i * beatBits + beatBits - 1, i * beatBits)))(beatIdx(b))
    }
    private val strbMask =
        if (beatBytes <= pktBytes) (BigInt(1) << beatBytes) - 1
        else (BigInt(1) << pktBytes) - 1
    private val sizeBits = log2Ceil(xferBytes)

    private class SlotEntry extends Bundle {
        val slot = UInt(slot1Bits.W)
        val isType1 = Bool()
        val bnd = Bool()
    }
    private class PktEntry extends Bundle {
        val pkt = UInt(pktBits.W)
        val idx = UInt(ptrW.W)
        val bnd = Bool()
    }
    private class RespEntry extends Bundle {
        val idx = UInt(ptrW.W)
        val bnd = Bool()
    }

    // ---- 槽缓冲：一次 accept 最多落 4 条，所以不能用只能单入队的 Queue ----
    private val entBuf = Reg(Vec(entDepth, new SlotEntry))
    private val entHead = RegInit(0.U(entPtrW.W))
    private val entCnt = RegInit(0.U(entCntW.W))

    private val inValid = VecInit(io.in.bits.map(_.valid))
    private val inCnt = PopCount(inValid)
    private val enc = VecInit(io.in.bits.map { b =>
        val (s, t1, bnd) = encodeSlot(b.bits)
        val e = Wire(new SlotEntry)
        e.slot := s
        e.isType1 := t1
        e.bnd := bnd
        e
    })
    private val accept = io.in.fire && !io.flushing
    for (j <- 0 until lanes) {
        val pre = if (j == 0) 0.U(entPtrW.W) else PopCount(inValid.take(j))
        val tgt = (entHead +& entCnt +& pre)(entPtrW - 1, 0)
        when(accept && inValid(j)) { entBuf(tgt) := enc(j) }
    }

    // ---- 打包器：256 bit 累加器 + 封口条件 ----
    private val pktQ = Module(new Queue(new PktEntry, pktQDepth, hasFlush = true))
    private val acc = RegInit(0.U(pktBits.W))
    private val fill = RegInit(0.U(fillW.W))
    private val cnt = RegInit(0.U(slotCntW.W))
    private val idleCnt = RegInit(0.U(8.W))
    private val pendSeal = RegInit(false.B)
    private val noWait = io.packTimeout === 0.U

    private val head = entBuf(entHead)
    private val slotW = Mux(head.isType1, slot1Bits.U, slot2Bits.U)
    private val fits = (fill +& slotW) <= payBits.U
    // 放不下就先封口，本槽另起一个累加器；边界槽的封口因此可能推迟到下一拍。
    private val sealOld = cnt =/= 0.U && !fits
    private val baseFill = Mux(sealOld, 0.U, fill)
    private val newFill = baseFill +& slotW
    private val newCnt = Mux(sealOld, 1.U, cnt +& 1.U)
    private val sealNow = head.bnd || newFill > (payBits - slot2Bits).U || noWait
    private val canSeal = pktQ.io.enq.ready && !io.flushing
    private val pop = entCnt =/= 0.U && canSeal && !pendSeal
    // 超时只在没有新槽到达时触发，新槽到达就继续攒，不丢命令。
    private val timeoutSeal = !pop && !pendSeal && cnt =/= 0.U && !noWait &&
        idleCnt >= io.packTimeout
    private val seal = canSeal && (pendSeal || (pop && (sealOld || sealNow)) || timeoutSeal)

    private val slotIdx = Mux(sealOld, 0.U(slotCntW.W), cnt)
    private val hdr = Wire(UInt(hdrBits.W))
    hdr := 0.U
    for (i <- 0 until maxSlots) {
        when(slotIdx === i.U) {
            hdr := (BigInt(1) << (2 * i)).U(hdrBits.W) |
                Mux(head.isType1, (BigInt(1) << (2 * i + 1)).U(hdrBits.W), 0.U(hdrBits.W))
        }
    }
    // 槽宽都是 16 的倍数，移位量只有 16 个取值，不需要全粒度桶形移位器。
    // 载荷从包头之后开始，所以槽 k 的起始位是 16 + 前面各槽宽度之和。
    private val shiftUnits = baseFill(fillW - 1, 4) +& 1.U
    private val shifted =
        (head.slot.pad(pktBits) << Cat(shiftUnits, 0.U(4.W)))(pktBits - 1, 0)
    private val appended = Mux(sealOld, 0.U(pktBits.W), acc) | hdr | shifted

    private val sealPkt = Mux(pop && !sealOld, appended, acc)
    private val sealBnd = Mux(pop && !sealOld, head.bnd, pendSeal)

    when(pop) {
        acc := appended
        fill := newFill
        cnt := newCnt
        idleCnt := 0.U
        pendSeal := sealOld && sealNow
        when(!sealOld && sealNow) {
            acc := 0.U
            fill := 0.U
            cnt := 0.U
        }
    }.elsewhen(seal) {
        acc := 0.U
        fill := 0.U
        cnt := 0.U
        pendSeal := false.B
    }
    when(!pop && cnt =/= 0.U && idleCnt =/= 0xff.U) { idleCnt := idleCnt + 1.U }

    pktQ.io.enq.valid := seal
    pktQ.io.enq.bits.pkt := sealPkt
    pktQ.io.enq.bits.idx := awptr
    pktQ.io.enq.bits.bnd := sealBnd
    pktQ.io.flush.get := io.flushing
    when(seal) { awptr := nextPtr(awptr) }

    // ---- 写侧：当前包快照 + AW/W 状态机 ----
    private val wrQ = Module(new Queue(new RespEntry, wrInflight, flow = true))

    private val curValid = RegInit(false.B)
    private val curPkt = Reg(UInt(pktBits.W))
    private val curIdx = Reg(UInt(ptrW.W))
    private val curBnd = Reg(Bool())
    private val awDone = RegInit(false.B)
    private val wBeat = RegInit(0.U(beatCntW.W))

    private val awFire = io.axi.aw.fire
    private val wFire = io.axi.w.fire
    private val awComplete = awDone || awFire
    private val wComplete = (wBeat === (beats - 1).U) && wFire
    private val curDone = curValid && awComplete && wComplete
    // 已开头的突发必须发完，flush 也不能掐断；本拍刚握手出去的通道同样算数。
    private val partial = awDone || wBeat =/= 0.U || awFire || wFire
    private val issuing = curValid && !cfgErr

    io.axi.aw.valid := issuing && !awDone && wrQ.io.enq.ready
    io.axi.aw.payload.addr := io.base + (curIdx << 5)
    io.axi.aw.payload.id.foreach(_ := cfg.queueAxiId.U)
    io.axi.aw.payload.len.foreach(_ := (beats - 1).U)
    io.axi.aw.payload.size.foreach(_ := sizeBits.U)
    io.axi.aw.payload.burst.foreach(_ := Axi4.burst.INCR)
    if (cfg.extAtomic) io.axi.aw.payload.atop.foreach(_ := 0.U)

    // WVALID 不能依赖 AWREADY（AXI 禁止），因此等 AW 握手后的下一拍再发 W，
    // 写命令的 AW/W 配对因此始终一一对应。
    io.axi.w.valid := issuing && awDone && wBeat < beats.U
    io.axi.w.payload.data := beatData(curPkt, wBeat)
    io.axi.w.payload.strb.foreach(_ := strbMask.U(beatBytes.W))
    io.axi.w.payload.last.foreach(_ := wBeat === (beats - 1).U)

    wrQ.io.enq.valid := awFire
    wrQ.io.enq.bits.idx := curIdx
    wrQ.io.enq.bits.bnd := curBnd

    when(awFire) { awDone := true.B }
    when(wFire) { wBeat := wBeat + 1.U }
    // 快照复位必须排在握手之后：上一笔的最后一拍 W 与下一笔的快照可以同拍发生。
    pktQ.io.deq.ready := !io.flushing && (!curValid || curDone)
    when(pktQ.io.deq.fire) {
        curPkt := pktQ.io.deq.bits.pkt
        curIdx := pktQ.io.deq.bits.idx
        curBnd := pktQ.io.deq.bits.bnd
        curValid := true.B
        awDone := false.B
        wBeat := 0.U
    }.elsewhen(curDone) {
        curValid := false.B
    }

    // ---- 响应与在途计数：flush 之后迟到的响应按 dead 计数吞掉 ----
    io.axi.r.ready := true.B
    io.axi.b.ready := true.B
    private val rFire = io.axi.r.fire
    private val bFire = io.axi.b.fire
    private val rLast = rFire && io.axi.r.payload.last.get
    private val rErr = io.axi.r.payload.resp.get =/= Axi4.resp.OKAY
    private val bErr = io.axi.b.payload.resp.get =/= Axi4.resp.OKAY

    private val deadWr = RegInit(0.U(wrCntW.W))
    private val deadRd = RegInit(0.U(deadRdW.W))
    private val bPending = RegInit(0.U(wrCntW.W))
    private val rdInflight = RegInit(0.U(rdCntW.W))
    private val swallowB = io.flushing || deadWr =/= 0.U
    private val swallowR = io.flushing || deadRd =/= 0.U

    bPending := bPending + awFire.asUInt - bFire.asUInt
    rdInflight := rdInflight + io.axi.ar.fire.asUInt - rLast.asUInt

    assert(!io.axi.b.valid || wrQ.io.deq.valid,
        "QueenCmdQueueMem: write response without an outstanding transaction")
    assert(!io.axi.r.valid || rdInflight =/= 0.U,
        "QueenCmdQueueMem: read response without an outstanding transaction")

    wrQ.io.deq.ready := bFire
    when(bFire && !swallowB && wrQ.io.deq.bits.bnd) {
        cwptr := nextPtr(wrQ.io.deq.bits.idx)
    }

    // ---- 读侧：N 笔在途读 + 包缓冲，只取已提交段 ----
    private val rdPktQ = Module(new Queue(UInt(pktBits.W), rdInflightMax, hasFlush = true))
    private val rdBeat = RegInit(0.U(beatCntW.W))
    private val rdBeats = Reg(Vec(beats, UInt(beatBits.W)))
    private val parserValid = RegInit(false.B)
    private val pktReg = Reg(UInt(pktBits.W))
    private val grpBase = RegInit(0.U(log2Ceil(maxSlots + lanes + 1).W))

    // 在途与已收未解析的包合计不得超过包缓冲深度，否则响应回来无处放。
    private val rdUsed = rdInflight +& rdPktQ.io.count
    private val canFetch = !io.flushing && enabled && reqPtr =/= cwptr &&
        rdUsed < rdInflightMax.U
    io.axi.ar.valid := canFetch
    io.axi.ar.payload.addr := io.base + (reqPtr << 5)
    io.axi.ar.payload.id.foreach(_ := cfg.queueAxiId.U)
    io.axi.ar.payload.len.foreach(_ := (beats - 1).U)
    io.axi.ar.payload.size.foreach(_ := sizeBits.U)
    io.axi.ar.payload.burst.foreach(_ := Axi4.burst.INCR)
    when(io.axi.ar.fire) { reqPtr := nextPtr(reqPtr) }

    // 同 ID 保序，响应按请求序到达，攒够 beats 拍就是一个完整包。
    private val rdBeatsNow = WireInit(rdBeats)
    when(rFire) { rdBeatsNow(beatIdx(rdBeat)) := io.axi.r.payload.data }
    rdPktQ.io.enq.valid := rLast && !swallowR
    rdPktQ.io.enq.bits := rdBeatsNow.asUInt(pktBits - 1, 0)
    rdPktQ.io.flush.get := io.flushing
    when(rFire && !swallowR) {
        rdBeats(beatIdx(rdBeat)) := io.axi.r.payload.data
        when(rdBeat === (beats - 1).U) { rdBeat := 0.U }.otherwise { rdBeat := rdBeat + 1.U }
    }

    // 包头给出各槽类型，起始位因此可以并行前缀和出来，不必串行逐槽走。
    private val rdHdr = pktReg(hdrBits - 1, 0)
    private val sVld = VecInit((0 until maxSlots).map(k => rdHdr(2 * k)))
    private val sT1 = VecInit((0 until maxSlots).map(k => rdHdr(2 * k + 1)))
    private val sOff = Wire(Vec(maxSlots, UInt(5.W)))
    private val sW = VecInit((0 until maxSlots).map(k => Mux(sT1(k), 5.U(5.W), 3.U(5.W))))
    sOff(0) := 1.U
    for (k <- 1 until maxSlots) { sOff(k) := sOff(k - 1) + sW(k - 1) }
    private val sOk = VecInit((0 until maxSlots).map(k =>
        sVld(k) && (sOff(k) +& sW(k)) <= (pktBits / 16).U))
    private val nSlots = PopCount(sOk)
    private val sRaw = VecInit((0 until maxSlots).map(k =>
        (pktReg >> Cat(sOff(k), 0.U(4.W)))(slot1Bits - 1, 0)))
    private val sCmd = VecInit((0 until maxSlots).map(k => decodeSlot(sRaw(k), sT1(k))))

    private val presenting = parserValid
    private val grp = Wire(Vec(lanes, Valid(new QueenDsaCommand(cfg))))
    for (j <- 0 until lanes) {
        val k = grpBase +& j.U
        val hit = k < maxSlots.U && sOk(k(2, 0))
        grp(j).valid := hit
        grp(j).bits := Mux(hit, sCmd(k(2, 0)), 0.U.asTypeOf(new QueenDsaCommand(cfg)))
    }
    io.out.valid := presenting && !io.flushing && grpBase < nSlots
    io.out.bits := grp

    private val grpNext = grpBase +& lanes.U
    // 解析出零个槽的包（总线出错或内存被清零）直接退休，避免读侧卡死。
    private val skipEmpty = presenting && nSlots === 0.U
    private val pktDone = (io.out.fire && grpNext >= nSlots) || skipEmpty
    when(io.out.fire) { grpBase := grpNext }
    rdPktQ.io.deq.ready := !io.flushing && (!parserValid || pktDone)
    when(rdPktQ.io.deq.fire) {
        pktReg := rdPktQ.io.deq.bits
        parserValid := true.B
        grpBase := 0.U
    }.elsewhen(pktDone) {
        parserValid := false.B
        grpBase := 0.U
    }
    when(pktDone) { rptr := nextPtr(rptr) }

    // ---- 包头与槽不变量：读侧解析时逐条核对 ----
    private val check = presenting && !io.flushing
    assert(!check || rdHdr(15, 10) === 0.U,
        "QueenCmdQueueMem: packet header reserved bits must stay zero")
    for (k <- 1 until maxSlots) {
        assert(!check || !sVld(k) || sVld(k - 1),
            "QueenCmdQueueMem: packet header valid bits must form a prefix")
    }
    for (k <- 0 until maxSlots) {
        val raw = sRaw(k)
        val f3 = raw(2, 0)
        val cmd = Mux(sT1(k), raw(14, 11), raw(13, 10))
        val implied = f3 === 0.U || (f3 === 3.U && (cmd === 6.U || cmd === 8.U))
        assert(!check || !sOk(k) || (f3 <= 3.U && implied === sT1(k)),
            "QueenCmdQueueMem: slot type disagrees with the packet header")
        assert(!check || !sOk(k) || raw(4, 3) === queue.U,
            "QueenCmdQueueMem: slot endpoint does not match the owning queue")
    }

    // ---- 上游准入：容量按包计，槽缓冲与环上包数都要留出下一拍满批的余量 ----
    private val entUsed = entCnt +& inCnt
    private val entRoom = entUsed <= entDepth.U
    private val entRoomNext = entUsed +& lanes.U <= entDepth.U
    // 槽缓冲里每条槽最坏各自封出一个包，累加器再留一个包，另有一次「放不下 + 边界槽」的双封口。
    private val needPkts = count +& entUsed +& 2.U
    io.in.ready := io.flushing || (enabled && entRoom && needPkts <= io.cap)
    io.admit := io.flushing || (enabled && entRoomNext && needPkts +& lanes.U <= io.cap)

    entHead := Mux(io.flushing, 0.U, Mux(pop, entHead + 1.U, entHead))
    entCnt := Mux(io.flushing, 0.U, (entCnt + Mux(accept, inCnt, 0.U) - pop.asUInt)(entCntW - 1, 0))
    count := Mux(io.flushing, 0.U, (count + seal.asUInt - pktDone.asUInt)(countW - 1, 0))

    // ---- flush：清指针与未封口的槽，迟到响应按在途计数吞掉 ----
    private val wasFlushing = RegNext(io.flushing, false.B)
    when(io.flushing && !wasFlushing) {
        deadWr := bPending + awFire.asUInt - bFire.asUInt
        // 当前这一包已经收了 rdBeat 拍，其余在途读各自还差整包。
        deadRd := (rdInflight * beats.U - rdBeat - rFire.asUInt)(deadRdW - 1, 0)
    }.otherwise {
        when(swallowB && bFire && deadWr =/= 0.U) { deadWr := deadWr - 1.U }
        when(swallowR && rFire && deadRd =/= 0.U) { deadRd := deadRd - 1.U }
    }
    when(io.flushing) {
        awptr := 0.U
        cwptr := 0.U
        rptr := 0.U
        reqPtr := 0.U
        parserValid := false.B
        grpBase := 0.U
        rdBeat := 0.U
        acc := 0.U
        fill := 0.U
        cnt := 0.U
        idleCnt := 0.U
        pendSeal := false.B
        when(curValid && (!partial || curDone)) { curValid := false.B }
    }

    io.busErr := (bFire && bErr && !swallowB) || (rFire && rErr && !swallowR)
    io.cfgErr := cfgErr
    io.wptr := cwptr
    io.rptr := rptr
    io.wrOutstanding := bPending
    io.rdOutstanding := rdInflight
    io.empty := count === 0.U
    io.idle := count === 0.U && entCnt === 0.U && cnt === 0.U && !pktQ.io.deq.valid &&
        !curValid && wrQ.io.count === 0.U && !parserValid && !rdPktQ.io.deq.valid &&
        rdInflight === 0.U && deadWr === 0.U && deadRd === 0.U
}
