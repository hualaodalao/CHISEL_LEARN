import chisel3._
import chisel3.util._

object QueenMemOp extends ChiselEnum {
    val READ, ATOMIC_ADD, ATOMIC_CLR, ATOMIC_SET, ATOMIC_SWAP = Value
}

class QueenMemReq(val cfg: QueenConfig) extends Bundle {
    val op = QueenMemOp()
    val address = UInt(cfg.xlen.W)
    val operand = UInt(32.W)
}

/** polling/atomic 系统内存主接口：`memInflightDepth` 笔在途的 AXI4 主口前端。
  *
  * 请求按序入在途表、按序退休；命令按请求序发出，同地址的前序事务未落地前不得发后序命令，
  * 因此排在 POLL_EQ 之前的 ATOMIC_RMW 必然先于它生效。
  * 非原子事务固定用 ID 0（同 ID 响应保序），`extAtomic` 下的 ATOP 事务逐笔取「槽号+1」的唯一 ID，
  * 响应按 ID 归槽后再按请求序退休。READ 的结果送 POLL_EQ 比较器，原子只看 error。
  * `drop`（flush）期间不再发命令，未发出的条目直接退休，rdData/err 全部抑制。
  */
class QueenMemMaster(val cfg: QueenConfig) extends Module {
    val io = IO(new Bundle {
        val req = Flipped(Decoupled(new QueenMemReq(cfg)))
        val axi = master(Axi4(cfg.memAxiConfig))
        val rdData = Valid(UInt(32.W))
        val err = Output(Bool())
        val drop = Input(Bool())
        val used = Output(UInt(log2Ceil(cfg.memInflightDepth + 1).W))
        // 队头按请求序退休的那一拍；rdData/err 只在退休时给出，调用方靠它给在途请求归属端点。
        val retire = Output(Bool())
        val idle = Output(Bool())
    })

    private val depth = cfg.memInflightDepth
    private val idxW = log2Ceil(depth)
    private val lanesPerWord = cfg.memDataBits / 32
    private val laneW = log2Ceil(lanesPerWord)

    private class Entry extends Bundle {
        val op = QueenMemOp()
        val addr = UInt(cfg.xlen.W)
        val operand = UInt(32.W)
        val id = UInt(cfg.memIdWidth.W)
        val arSent = Bool()
        val awSent = Bool()
        val wSent = Bool()
        val rdPend = Bool()
        val wrPend = Bool()
        val data = UInt(32.W)
        val err = Bool()
    }

    private val entries = Reg(Vec(depth, new Entry))
    private val head = RegInit(0.U(idxW.W))
    private val tail = RegInit(0.U(idxW.W))
    private val count = RegInit(0.U(log2Ceil(depth + 1).W))

    private def nextPtr(p: UInt): UInt =
        if (depth == 1) 0.U(idxW.W) else Mux(p === (depth - 1).U, 0.U(idxW.W), p + 1.U)

    private def slotOf(k: UInt): UInt = ((head +& k) % depth.U)(idxW - 1, 0)

    /** 从队头起按请求序排列的视图，槽号随 head 滚动。 */
    private val ordered = VecInit((0 until depth).map(k => entries(slotOf(k.U))))
    private val ordValid = VecInit((0 until depth).map(k => k.U < count))

    private def needsRead(e: Entry): Bool =
        e.op === QueenMemOp.READ ||
            (!cfg.extAtomic.B && (e.op === QueenMemOp.ATOMIC_ADD ||
                e.op === QueenMemOp.ATOMIC_CLR || e.op === QueenMemOp.ATOMIC_SET))
    private def needsWrite(e: Entry): Bool = e.op =/= QueenMemOp.READ
    private def rdSettled(e: Entry): Bool = !e.rdPend && (e.arSent || io.drop || !needsRead(e))
    private def wrSettled(e: Entry): Bool =
        !e.wrPend && ((e.awSent && e.wSent) || io.drop || !needsWrite(e))
    private def complete(e: Entry): Bool = rdSettled(e) && wrSettled(e)
    private def readCmd(e: Entry): Bool = needsRead(e) && !e.arSent
    private def writeCmd(e: Entry): Bool = needsWrite(e) && (!e.awSent || !e.wSent)
    // 内部读-改-写要等读回值才能算写数据。
    private def writeReady(e: Entry): Bool =
        cfg.extAtomic.B || !needsRead(e) || (e.arSent && !e.rdPend)

    private val blocked = Wire(Vec(depth, Bool()))
    for (k <- 0 until depth) {
        blocked(k) := (0 until k).map(j =>
            ordValid(j) && ordered(j).addr === ordered(k).addr && !complete(ordered(j)))
            .foldLeft(false.B)(_ || _)
    }

    // AXI4 要求 W 数据与 AW 地址同序：一笔写只要有一个通道已握手，就必须先把另一个通道发完，
    // 期间不得再发别的写命令。
    private val partialWrite = VecInit((0 until depth).map(k =>
        ordValid(k) && needsWrite(ordered(k)) && (ordered(k).awSent =/= ordered(k).wSent)))
    private val anyPartial = partialWrite.asUInt.orR

    private val pend = VecInit((0 until depth).map(k =>
        ordValid(k) && !io.drop &&
            (partialWrite(k) || (!anyPartial && !blocked(k) &&
                (readCmd(ordered(k)) || (writeCmd(ordered(k)) && writeReady(ordered(k))))))))
    private val sel = PriorityEncoder(pend)
    private val selEntry = ordered(sel)
    private val selSlot = slotOf(sel)
    private val doRd = pend(sel) && readCmd(selEntry)
    private val doWr = pend(sel) && !readCmd(selEntry) && writeReady(selEntry)

    private def laneOf(addr: UInt): UInt = if (laneW == 0) 0.U else addr(laneW + 1, 2)
    private def wordOf(value: UInt, lane: UInt): UInt = {
        val words = Wire(Vec(lanesPerWord, UInt(32.W)))
        words.foreach(_ := 0.U)
        words(lane) := value
        words.asUInt
    }
    private def strbOf(lane: UInt): UInt = {
        val bytes = Wire(Vec(cfg.memDataBits / 8, Bool()))
        bytes.foreach(_ := false.B)
        for (i <- 0 until 4) bytes(Cat(lane, i.U(2.W))) := true.B
        bytes.asUInt
    }
    private def laneOfWord(word: UInt, lane: UInt): UInt =
        word.asTypeOf(Vec(lanesPerWord, UInt(32.W)))(lane)

    private def wrValue(e: Entry): UInt =
        if (cfg.extAtomic) e.operand
        else MuxLookup(e.op.asUInt, e.operand)(Seq(
            QueenMemOp.ATOMIC_ADD.asUInt -> (e.data + e.operand),
            QueenMemOp.ATOMIC_CLR.asUInt -> (e.data & ~e.operand),
            QueenMemOp.ATOMIC_SET.asUInt -> (e.data | e.operand),
            QueenMemOp.ATOMIC_SWAP.asUInt -> e.operand))

    // AWATOP[5:4] 选事务类型（01=AtomicStore，11=AtomicSwap），[3]=0 小端，[2:0]=操作码。
    private def atopOf(op: QueenMemOp.Type): UInt = MuxLookup(op.asUInt, 0.U(6.W))(Seq(
        QueenMemOp.ATOMIC_ADD.asUInt -> "b010000".U(6.W),
        QueenMemOp.ATOMIC_CLR.asUInt -> "b010001".U(6.W),
        QueenMemOp.ATOMIC_SET.asUInt -> "b010011".U(6.W),
        QueenMemOp.ATOMIC_SWAP.asUInt -> "b110000".U(6.W)))

    private val lane = laneOf(selEntry.addr)
    io.axi.ar.valid := doRd
    io.axi.ar.payload.addr := selEntry.addr
    io.axi.ar.payload.id.foreach(_ := 0.U)
    io.axi.ar.payload.len.foreach(_ := 0.U)
    io.axi.ar.payload.size.foreach(_ := Axi4.size.BYTE_4)
    io.axi.ar.payload.burst.foreach(_ := Axi4.burst.INCR)

    io.axi.aw.valid := doWr && !selEntry.awSent
    io.axi.aw.payload.addr := selEntry.addr
    io.axi.aw.payload.id.foreach(_ := selEntry.id)
    io.axi.aw.payload.len.foreach(_ := 0.U)
    io.axi.aw.payload.size.foreach(_ := Axi4.size.BYTE_4)
    io.axi.aw.payload.burst.foreach(_ := Axi4.burst.INCR)
    if (cfg.extAtomic) io.axi.aw.payload.atop.foreach(_ := atopOf(selEntry.op))

    io.axi.w.valid := doWr && !selEntry.wSent
    io.axi.w.payload.data := wordOf(wrValue(selEntry), lane)
    io.axi.w.payload.strb.foreach(_ := strbOf(lane))
    io.axi.w.payload.last.foreach(_ := true.B)

    private val arFire = io.axi.ar.fire
    private val awFire = io.axi.aw.fire
    private val wFire = io.axi.w.fire
    private val bothSent = (selEntry.awSent || awFire) && (selEntry.wSent || wFire)

    private val rdQ = Module(new Queue(UInt(idxW.W), depth, flow = true))
    private val wrQ = Module(new Queue(UInt(idxW.W), depth, flow = true))
    rdQ.io.enq.valid := arFire
    rdQ.io.enq.bits := selSlot
    wrQ.io.enq.valid := awFire && selEntry.id === 0.U
    wrQ.io.enq.bits := selSlot

    io.axi.r.ready := true.B
    io.axi.b.ready := true.B
    private val rId = io.axi.r.payload.id.get
    private val bId = io.axi.b.payload.id.get
    private val rFire = io.axi.r.fire
    private val bFire = io.axi.b.fire
    private val rSlot = Mux(rId === 0.U, rdQ.io.deq.bits, (rId - 1.U)(idxW - 1, 0))
    private val bSlot = Mux(bId === 0.U, wrQ.io.deq.bits, (bId - 1.U)(idxW - 1, 0))
    rdQ.io.deq.ready := rFire && rId === 0.U
    wrQ.io.deq.ready := bFire && bId === 0.U

    private val rErr = io.axi.r.payload.resp.get =/= Axi4.resp.OKAY
    private val bErr = io.axi.b.payload.resp.get =/= Axi4.resp.OKAY

    private val wrIssuedNow = doWr && bothSent
    private val rPending = entries(rSlot).rdPend || (selSlot === rSlot && arFire) ||
        (selSlot === rSlot && wrIssuedNow && cfg.extAtomic.B &&
            selEntry.op === QueenMemOp.ATOMIC_SWAP)
    private val bPending = entries(bSlot).wrPend || (selSlot === bSlot && wrIssuedNow)
    assert(!io.axi.r.valid || Mux(rId === 0.U, rdQ.io.deq.valid, rPending),
        "QueenMemMaster: read response without an outstanding transaction")
    assert(!io.axi.b.valid || Mux(bId === 0.U, wrQ.io.deq.valid, bPending),
        "QueenMemMaster: write response without an outstanding transaction")

    private val accept = io.req.fire
    io.req.ready := count < depth.U && !io.drop
    when(accept) {
        val e = entries(tail)
        e.op := io.req.bits.op
        e.addr := io.req.bits.address
        e.operand := io.req.bits.operand
        e.id := (if (cfg.extAtomic)
            Mux(io.req.bits.op === QueenMemOp.READ, 0.U(cfg.memIdWidth.W),
                (tail +& 1.U)(cfg.memIdWidth - 1, 0))
        else 0.U(cfg.memIdWidth.W))
        e.arSent := false.B
        e.awSent := false.B
        e.wSent := false.B
        e.rdPend := false.B
        e.wrPend := false.B
        e.data := 0.U
        e.err := false.B
        tail := nextPtr(tail)
    }

    when(arFire) {
        val e = entries(selSlot)
        e.arSent := true.B
        e.rdPend := true.B
    }
    when(awFire) { entries(selSlot).awSent := true.B }
    when(wFire) { entries(selSlot).wSent := true.B }
    when(wrIssuedNow) {
        val e = entries(selSlot)
        e.wrPend := true.B
        // AtomicSwap 还会从 R 通道带回原值，必须收下才能退休。
        if (cfg.extAtomic) {
            when(selEntry.op === QueenMemOp.ATOMIC_SWAP) { e.rdPend := true.B }
        }
    }
    // 响应后写，覆盖同拍的发出动作：响应当拍即到时不再挂 pending。
    when(rFire && bFire && rSlot === bSlot) {
        val e = entries(rSlot)
        e.rdPend := false.B
        e.wrPend := false.B
        e.data := laneOfWord(io.axi.r.payload.data, laneOf(e.addr))
        e.err := e.err || rErr || bErr
    }.otherwise {
        when(rFire) {
            val e = entries(rSlot)
            e.rdPend := false.B
            e.data := laneOfWord(io.axi.r.payload.data, laneOf(e.addr))
            e.err := e.err || rErr
        }
        when(bFire) {
            val e = entries(bSlot)
            e.wrPend := false.B
            e.err := e.err || bErr
        }
    }

    private val headEntry = entries(head)
    private val headDone = count =/= 0.U && complete(headEntry)
    io.rdData.valid := headDone && headEntry.op === QueenMemOp.READ && !io.drop
    io.rdData.bits := headEntry.data
    io.err := headDone && headEntry.err && !io.drop
    io.retire := headDone
    when(headDone) { head := nextPtr(head) }

    count := count + accept.asUInt - headDone.asUInt
    io.used := count
    io.idle := count === 0.U
}
