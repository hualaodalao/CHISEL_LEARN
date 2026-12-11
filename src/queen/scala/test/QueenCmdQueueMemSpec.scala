import chisel3._
import chisel3.util._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.mutable
import scala.util.Random

class QueenCmdQueueMemSpec extends AnyFlatSpec with Matchers with ChiselSim {
    implicit val plainVerilator: HasSimulator = HasSimulator.simulators.verilator(
        verilatorSettings = svsim.verilator.Backend.CompilationSettings.default
    )

    private val Mask32 = (BigInt(1) << 32) - 1
    private val Ok = 0
    private val SlvErr = 2
    private val PktBytes = 32
    private val PktBits = PktBytes * 8
    private val MaxSlots = 5

    private case class Cmd(inst: BigInt, rs1: BigInt, rs2: BigInt)

    /** 一批命令：lane 缺省即 valid=0。 */
    private type Batch = Vector[Option[Cmd]]

    private def w2(endpoint: Int, regBase: Int, d0: BigInt, d1: BigInt): Cmd =
        Cmd(BigInt(0x0b) | (BigInt(endpoint) << 30) | (BigInt(regBase & 0x1f) << 25) |
            (BigInt((regBase >> 5) & 1) << 11), d0, d1)

    private def w1(endpoint: Int, addr: Int, d0: BigInt): Cmd =
        Cmd(BigInt(0x0b) | (BigInt(endpoint) << 30) | (BigInt(addr & 0x3ff) << 20) |
            (BigInt(1) << 12), d0, 0)

    private def qrd(endpoint: Int, addr: Int, rd: Int): Cmd =
        Cmd(BigInt(0x0b) | (BigInt(endpoint) << 30) | (BigInt(addr & 0x3ff) << 20) |
            (BigInt(2) << 12) | (BigInt(rd & 0x1f) << 7), 0, 0)

    private def ctrl(endpoint: Int, cmd: Int, aux: Int = 0, b25: Int = 0,
                     rs1Idx: Int = 0): Cmd =
        Cmd(BigInt(0x0b) | (BigInt(endpoint) << 30) | (BigInt(cmd) << 26) |
            (BigInt(b25 & 1) << 25) | (BigInt(rs1Idx & 0x1f) << 15) |
            (BigInt(3) << 12) | (BigInt(aux & 0x1f) << 7), 0, 0)

    /** 只比较下游真正读取的字段：槽编码丢掉了 opcode 之外的保留位与寄存器索引。 */
    private def canon(c: Cmd): String = {
        val f3 = ((c.inst >> 12) & 7).toInt
        val ep = ((c.inst >> 30) & 3).toInt
        f3 match {
            case 0 =>
                val base = (((c.inst >> 11) & 1) << 5) | ((c.inst >> 25) & 0x1f)
                s"w2/$ep/$base/${c.rs1}/${c.rs2}"
            case 1 => s"w1/$ep/${(c.inst >> 20) & 0x3ff}/${c.rs1}"
            case 2 => s"rd/$ep/${(c.inst >> 20) & 0x3ff}/${(c.inst >> 7) & 0x1f}"
            case _ =>
                val cmd = ((c.inst >> 26) & 0xf).toInt
                val aux = (c.inst >> 7) & 0x1f
                val b25 = (c.inst >> 25) & 1
                val nz = if (((c.inst >> 15) & 0x1f) != 0) 1 else 0
                val ops = cmd match {
                    case 0 => "-"
                    case 1 | 2 | 3 | 4 | 5 => s"${c.rs1}"
                    case 6 | 8 => s"${c.rs1}/${c.rs2}"
                    case 9 => s"${c.rs2}"
                    case _ => "?"
                }
                s"ctrl/$ep/$cmd/$aux/$b25/$nz/$ops"
        }
    }

    /** 按包头与槽内前缀解一个槽，镜像 RTL 的 `decodeSlot`。 */
    private def decodeSlot(raw: BigInt, t1: Boolean): (Cmd, Boolean) = {
        val f3 = (raw & 7).toInt
        val ep = ((raw >> 3) & 3).toInt
        val isCtrl = f3 == 3
        val isQrd = f3 == 2
        val aux6 = (raw >> 5) & 0x3f
        val cmd = if (t1) ((raw >> 11) & 0xf).toInt else ((raw >> 10) & 0xf).toInt
        val aux = if (t1) (aux6 & 0x1f).toInt else ((raw >> 5) & 0x1f).toInt
        val regAddr = (raw >> 5) & 0x3ff
        val f = ((raw >> 15) & 1) == 1
        val rd = ((raw >> 16) & 0x1f).toInt
        val flag25 = isCtrl && cmd == 4 && f
        val hi5 = if (isCtrl) (cmd << 1) | (if (flag25) 1 else 0)
        else if (f3 == 0) (aux6 & 0x1f).toInt
        else ((regAddr >> 5) & 0x1f).toInt
        val mid5 = if (isCtrl || f3 == 0) 0 else (regAddr & 0x1f).toInt
        val rs1Idx = if (isCtrl && cmd == 3 && f) 1 else 0
        val low5 = if (isCtrl) aux
        else if (isQrd) rd
        else if (f3 == 0) ((aux6 >> 5) & 1).toInt << 4
        else 0
        val inst = (BigInt(ep) << 30) | (BigInt(hi5) << 25) | (BigInt(mid5) << 20) |
            (BigInt(rs1Idx) << 15) | (BigInt(f3) << 12) | (BigInt(low5) << 7) | 0x0b
        val rs1 = if (t1) (raw >> 15) & Mask32
        else if (isQrd || (isCtrl && cmd == 9)) BigInt(0)
        else (raw >> 16) & Mask32
        val rs2 = if (t1) (raw >> 47) & Mask32
        else if (isCtrl && cmd == 9) (raw >> 16) & Mask32
        else BigInt(0)
        (Cmd(inst, rs1, rs2), f3 == 2 || (isCtrl && cmd == 9))
    }

    /** 解一个 256 bit 包，同时核对包头不变量。 */
    private def decodePacket(pkt: BigInt): (Vector[Cmd], Boolean) = {
        val hdr = pkt & 0xffff
        (hdr >> 10) shouldBe 0
        var off = 16
        var slots = Vector.empty[Cmd]
        var bnd = false
        var k = 0
        var stop = false
        while (k < MaxSlots && !stop) {
            if (((hdr >> (2 * k)) & 1) == 0) {
                stop = true
            } else {
                val t1 = ((hdr >> (2 * k + 1)) & 1) == 1
                val w = if (t1) 80 else 48
                (off + w) should be <= PktBits
                val raw = (pkt >> off) & ((BigInt(1) << 80) - 1)
                val (cmd, isBnd) = decodeSlot(raw, t1)
                slots = slots :+ cmd
                if (isBnd) bnd = true
                off += w
                k += 1
            }
        }
        (slots, bnd)
    }

    private def rand32(rng: Random): BigInt =
        (BigInt(rng.nextInt(1 << 16)) << 16) | BigInt(rng.nextInt(1 << 16))

    private def randCmd(rng: Random, endpoint: Int): Cmd = rng.nextInt(12) match {
        case 0 => w2(endpoint, rng.nextInt(63), rand32(rng), rand32(rng))
        case 1 => w1(endpoint, rng.nextInt(0x300), rand32(rng))
        case 2 => qrd(endpoint, rng.nextInt(0x300), rng.nextInt(32))
        case 3 => ctrl(endpoint, 0)
        case 4 => ctrl(endpoint, 1, rng.nextInt(32)).copy(rs1 = rand32(rng))
        case 5 => ctrl(endpoint, 2, rng.nextInt(8)).copy(rs1 = rand32(rng))
        case 6 => ctrl(endpoint, 3, rng.nextInt(8), rs1Idx = rng.nextInt(2))
            .copy(rs1 = rand32(rng))
        case 7 => ctrl(endpoint, 4, rng.nextInt(32), b25 = rng.nextInt(2))
            .copy(rs1 = rand32(rng))
        case 8 => ctrl(endpoint, 5).copy(rs1 = rand32(rng))
        case 9 => ctrl(endpoint, 6).copy(rs1 = rand32(rng), rs2 = rand32(rng))
        case 10 => ctrl(endpoint, 8, rng.nextInt(4)).copy(rs1 = rand32(rng), rs2 = rand32(rng))
        case _ => ctrl(endpoint, 9).copy(rs2 = rand32(rng))
    }

    /** 从口模型：写按 AW/W 顺序落地，读在 AR 握手时取样；队列只用固定 ID，响应按发出序返回。
      * 参考模型不预测封口时机，而是把落到内存里的包解回来核对，因此对超时与在途深度都不敏感。 */
    private class Driver(dut: QueenCmdQueueMem, cfg: QueenConfig, rng: Random) {
        private val lanes = cfg.instructionLanes
        private val beatBytes = cfg.memDataBits / 8
        private val beats = (PktBytes + beatBytes - 1) / beatBytes
        private val sizeBits = log2Ceil(math.min(beatBytes, PktBytes))

        private case class Aw(addr: BigInt, len: Int, ep: Int)
        private case class WBeat(data: BigInt, strb: BigInt, last: Boolean)
        private case class Out(id: BigInt, data: BigInt, resp: Int, last: Boolean, delay: Int)
        private case class Pkt(idx: Int, slots: Vector[Cmd], bnd: Boolean, ep: Int, seq: Int)

        var base: BigInt = 0x10000
        var cap: Int = 8
        var packTimeout: Int = 8
        var flushing = false
        var arReady = true
        var awReady = true
        var wReady = true
        var outReady = true
        var latency = 1
        var jitter = 0
        var errAddrs = Set.empty[BigInt]

        val mem = mutable.Map.empty[BigInt, BigInt]
        val aws = mutable.ArrayBuffer.empty[BigInt]
        val ars = mutable.ArrayBuffer.empty[BigInt]
        var busErrs = 0
        var maxOutstanding = 0
        var maxRdOutstanding = 0
        var cfgErrSeen = false
        var expected = Vector.empty[String]
        var written = Vector.empty[String]
        var commitSeq = Vector.empty[String]
        var deqSeq = Vector.empty[String]
        var writtenPkts = Vector.empty[(Int, Vector[Cmd], Boolean)]

        private var awQ = Vector.empty[Aw]
        private var wQ = Vector.empty[WBeat]
        private var bOut = Vector.empty[Out]
        private var rOut = Vector.empty[Out]
        private var pendingB = Vector.empty[Pkt]
        private var fetched = Vector.empty[Pkt]
        private var deqCur = Vector.empty[Cmd]
        // 一次边界响应会把写指针一次性推过它之前的所有包，这些包随之后才可读。
        private var pktOrder = Vector.empty[(Int, Vector[Cmd])]
        private var committedUpTo = 0
        private var seqCounter = 0
        private var modelCwptr = 0
        private var modelRptr = 0
        private var modelReqPtr = 0
        private var allocPkts = 0
        private var consPkts = 0
        private var epoch = 0

        dut.io.in.valid.poke(false.B)
        dut.io.base.poke(base.U)
        dut.io.cap.poke(cap.U)
        dut.io.packTimeout.poke(packTimeout.U)
        dut.io.flushing.poke(false.B)
        dut.io.out.ready.poke(false.B)
        dut.io.axi.ar.ready.poke(false.B)
        dut.io.axi.aw.ready.poke(false.B)
        dut.io.axi.w.ready.poke(false.B)
        dut.io.axi.r.valid.poke(false.B)
        dut.io.axi.r.payload.data.poke(0.U)
        dut.io.axi.r.payload.id.foreach(_.poke(0.U))
        dut.io.axi.r.payload.resp.foreach(_.poke(Ok.U))
        dut.io.axi.r.payload.last.foreach(_.poke(true.B))
        dut.io.axi.b.valid.poke(false.B)
        dut.io.axi.b.payload.id.foreach(_.poke(0.U))
        dut.io.axi.b.payload.resp.foreach(_.poke(Ok.U))
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        private def pokeBatch(batch: Batch): Unit = {
            for (i <- 0 until lanes) {
                val lane = batch(i)
                dut.io.in.bits(i).valid.poke(lane.nonEmpty.B)
                val c = lane.getOrElse(Cmd(0, 0, 0))
                dut.io.in.bits(i).bits.inst.poke(c.inst.U(32.W))
                dut.io.in.bits(i).bits.rs1.poke(c.rs1.U(cfg.xlen.W))
                dut.io.in.bits(i).bits.rs2.poke(c.rs2.U(cfg.xlen.W))
            }
        }

        private def peekBatch(): Batch = (0 until lanes).map { i =>
            if (dut.io.out.bits(i).valid.peek().litToBoolean)
                Some(Cmd(dut.io.out.bits(i).bits.inst.peek().litValue,
                    dut.io.out.bits(i).bits.rs1.peek().litValue,
                    dut.io.out.bits(i).bits.rs2.peek().litValue))
            else None
        }.toVector

        private def idxOf(addr: BigInt): Int = ((addr - base) / PktBytes).toInt

        private def nextDelay(): Int =
            latency + (if (jitter > 0) rng.nextInt(jitter + 1) else 0)

        private def commitWrite(aw: Aw, wBeats: Vector[WBeat]): Unit = {
            var pkt = mem.getOrElse(aw.addr, BigInt(0))
            for (b <- 0 until wBeats.size) {
                val data = wBeats(b).data
                val strb = wBeats(b).strb
                for (j <- 0 until beatBytes) {
                    if (strb.testBit(j) && (b * beatBytes + j) < PktBytes) {
                        val byte = (data >> (8 * j)) & 0xff
                        val pos = 8 * (b * beatBytes + j)
                        pkt = (pkt & ~(BigInt(0xff) << pos)) | (byte << pos)
                    }
                }
            }
            mem(aw.addr) = pkt
        }

        private def busy: Boolean = pendingB.nonEmpty || awQ.nonEmpty || wQ.nonEmpty ||
            bOut.nonEmpty || rOut.nonEmpty || fetched.nonEmpty || deqCur.nonEmpty ||
            written.size != expected.size || deqSeq.size != commitSeq.size ||
            allocPkts != consPkts

        private def expectIdle: Boolean = !busy

        /** 读侧只允许取 [读指针, 已提交写指针) 这一段。 */
        private def isCommitted(idx: Int): Boolean = {
            val span = (modelCwptr - modelRptr + cap) % cap
            val off = (idx - modelRptr + cap) % cap
            off < span
        }

        def cycle(in: Option[Batch] = None): Boolean = {
            bOut = bOut.map(o => o.copy(delay = o.delay - 1))
            rOut = rOut.map(o => o.copy(delay = o.delay - 1))

            in.foreach(pokeBatch)
            dut.io.in.valid.poke(in.nonEmpty.B)
            dut.io.base.poke(base.U)
            dut.io.cap.poke(cap.U)
            dut.io.packTimeout.poke(packTimeout.U)
            dut.io.flushing.poke(flushing.B)
            dut.io.out.ready.poke(outReady.B)
            dut.io.axi.ar.ready.poke(arReady.B)
            dut.io.axi.aw.ready.poke(awReady.B)
            dut.io.axi.w.ready.poke(wReady.B)

            val bHead = bOut.headOption.filter(_.delay <= 0)
            val rHead = rOut.headOption.filter(_.delay <= 0)
            dut.io.axi.b.valid.poke(bHead.nonEmpty.B)
            bHead.foreach { o =>
                dut.io.axi.b.payload.id.foreach(_.poke(o.id.U))
                dut.io.axi.b.payload.resp.foreach(_.poke(o.resp.U))
            }
            dut.io.axi.r.valid.poke(rHead.nonEmpty.B)
            rHead.foreach { o =>
                dut.io.axi.r.payload.data.poke(o.data.U)
                dut.io.axi.r.payload.id.foreach(_.poke(o.id.U))
                dut.io.axi.r.payload.resp.foreach(_.poke(o.resp.U))
                dut.io.axi.r.payload.last.foreach(_.poke(o.last.B))
            }

            val ready = dut.io.in.ready.peek().litToBoolean
            val accept = in.nonEmpty && ready
            val outFire = outReady && dut.io.out.valid.peek().litToBoolean
            val outBatch = if (outFire) Some(peekBatch()) else None
            maxOutstanding = math.max(maxOutstanding,
                dut.io.wrOutstanding.peek().litValue.toInt)
            maxRdOutstanding = math.max(maxRdOutstanding,
                dut.io.rdOutstanding.peek().litValue.toInt)
            if (dut.io.cfgErr.peek().litToBoolean) {
                cfgErrSeen = true
                ready shouldBe flushing
            }
            if (flushing) ready shouldBe true

            val awValid = dut.io.axi.aw.valid.peek().litToBoolean
            if (awValid) {
                dut.io.axi.aw.payload.id.foreach(_.peek().litValue shouldBe
                    BigInt(cfg.queueAxiId))
                dut.io.axi.aw.payload.len.foreach(_.peek().litValue shouldBe
                    BigInt(beats - 1))
                dut.io.axi.aw.payload.size.foreach(_.peek().litValue shouldBe
                    BigInt(sizeBits))
            }
            if (awValid && awReady) {
                val addr = dut.io.axi.aw.payload.addr.peek().litValue
                aws += addr
                awQ = awQ :+ Aw(addr, beats - 1, epoch)
            }

            val wValid = dut.io.axi.w.valid.peek().litToBoolean
            if (wValid && wReady) {
                wQ = wQ :+ WBeat(dut.io.axi.w.payload.data.peek().litValue,
                    dut.io.axi.w.payload.strb.get.peek().litValue,
                    dut.io.axi.w.payload.last.get.peek().litToBoolean)
            }
            while (awQ.nonEmpty && wQ.size >= awQ.head.len + 1) {
                val aw = awQ.head
                val used = wQ.take(aw.len + 1)
                used.last.last shouldBe true
                commitWrite(aw, used)
                val (slots, bnd) = decodePacket(mem(aw.addr))
                slots should not be empty
                val idx = idxOf(aw.addr)
                seqCounter += 1
                if (aw.ep == epoch) {
                    written = written ++ slots.map(canon)
                    written shouldBe expected.take(written.size)
                    writtenPkts = writtenPkts :+ ((idx, slots, bnd))
                    pktOrder = pktOrder :+ ((seqCounter, slots))
                    allocPkts += 1
                }
                pendingB = pendingB :+ Pkt(idx, slots, bnd, aw.ep, seqCounter)
                bOut = bOut :+ Out(BigInt(cfg.queueAxiId), 0,
                    if (errAddrs.contains(aw.addr)) SlvErr else Ok, true, nextDelay())
                awQ = awQ.drop(1)
                wQ = wQ.drop(aw.len + 1)
            }

            val arValid = dut.io.axi.ar.valid.peek().litToBoolean
            if (arValid) {
                dut.io.axi.ar.payload.id.foreach(_.peek().litValue shouldBe
                    BigInt(cfg.queueAxiId))
                dut.io.axi.ar.payload.len.foreach(_.peek().litValue shouldBe
                    BigInt(beats - 1))
                dut.io.axi.ar.payload.size.foreach(_.peek().litValue shouldBe
                    BigInt(sizeBits))
            }
            if (arValid && arReady) {
                val addr = dut.io.axi.ar.payload.addr.peek().litValue
                val idx = idxOf(addr)
                idx shouldBe modelReqPtr
                isCommitted(idx) shouldBe true
                modelReqPtr = (modelReqPtr + 1) % cap
                ars += addr
                val (slots, bnd) = decodePacket(mem.getOrElse(addr, BigInt(0)))
                fetched = fetched :+ Pkt(idx, slots, bnd, epoch, 0)
                for (b <- 0 until beats) {
                    val data = (mem.getOrElse(addr, BigInt(0)) >> (8 * b * beatBytes)) &
                        ((BigInt(1) << (8 * beatBytes)) - 1)
                    rOut = rOut :+ Out(BigInt(cfg.queueAxiId), data,
                        if (errAddrs.contains(addr)) SlvErr else Ok,
                        b == beats - 1, nextDelay() + b)
                }
            }

            if (bHead.nonEmpty && dut.io.axi.b.ready.peek().litToBoolean) {
                bOut = bOut.drop(1)
                val p = pendingB.head
                pendingB = pendingB.drop(1)
                if (p.ep == epoch && p.bnd && !flushing) {
                    modelCwptr = (p.idx + 1) % cap
                    for ((sq, slots) <- pktOrder if sq > committedUpTo && sq <= p.seq) {
                        commitSeq = commitSeq ++ slots.map(canon)
                    }
                    committedUpTo = p.seq
                }
                if (bHead.get.resp != Ok) busErrs += 1
            }
            if (rHead.nonEmpty && dut.io.axi.r.ready.peek().litToBoolean) {
                rOut = rOut.drop(1)
                if (rHead.get.resp != Ok) busErrs += 1
            }

            if (outFire) {
                if (deqCur.isEmpty) {
                    fetched should not be empty
                    deqCur = fetched.head.slots
                    fetched = fetched.drop(1)
                }
                val grp = outBatch.get
                val live = grp.flatten
                live should not be empty
                // 有效 lane 必须构成前缀，且一组不能跨包。
                grp.take(live.size).flatten shouldBe live
                live.map(canon) shouldBe deqCur.take(live.size).map(canon)
                deqCur = deqCur.drop(live.size)
                deqSeq = deqSeq ++ live.map(canon)
                if (deqCur.isEmpty) {
                    modelRptr = (modelRptr + 1) % cap
                    consPkts += 1
                }
            }
            if (accept && !flushing) {
                expected = expected ++ in.get.flatten.map(canon)
            }
            if (flushing) {
                expected = Vector.empty
                written = Vector.empty
                commitSeq = Vector.empty
                deqSeq = Vector.empty
                writtenPkts = Vector.empty
                fetched = Vector.empty
                deqCur = Vector.empty
                pktOrder = Vector.empty
                committedUpTo = seqCounter
                modelCwptr = 0
                modelRptr = 0
                modelReqPtr = 0
                allocPkts = 0
                consPkts = 0
                epoch += 1
            }

            dut.clock.step()

            if (cap > 0 && !flushing) {
                dut.io.wptr.peek().litValue.toInt shouldBe modelCwptr
                dut.io.idle.peek().litToBoolean shouldBe expectIdle
            }
            accept
        }

        def cycles(n: Int): Unit = for (_ <- 0 until n) cycle()

        /** 入队会被槽缓冲与环容量限流，循环到真正握手为止。 */
        def push(batch: Batch, limit: Int = 80): Unit = {
            var guard = 0
            while (!cycle(Some(batch)) && guard < limit) { guard += 1 }
            guard should be < limit
        }

        def drain(limit: Int = 1200): Unit = {
            var guard = 0
            while (busy && guard < limit) {
                cycle()
                guard += 1
            }
            guard should be < limit
            deqSeq shouldBe commitSeq
        }
    }

    private def fullBatch(lanes: Int, cmds: Seq[Cmd]): Batch =
        (0 until lanes).map(i => cmds.lift(i)).toVector

    behavior of "QueenCmdQueueMem"

    it should "round-trip every command type through memory in program order" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(1))
            val cmds = Seq(
                w2(0, 5, BigInt(0x1111), BigInt(0x2222)),
                w1(0, 0x40, BigInt(0x3333)),
                qrd(0, 0x48, 7),
                ctrl(0, 0),
                ctrl(0, 1, 3).copy(rs1 = BigInt(0xf0f0)),
                ctrl(0, 2, 5).copy(rs1 = BigInt(0x1234)),
                ctrl(0, 3, 2, rs1Idx = 1).copy(rs1 = BigInt(0x99)),
                ctrl(0, 4, 9, b25 = 1).copy(rs1 = BigInt(0xabcd)),
                ctrl(0, 5).copy(rs1 = BigInt(0x55)),
                ctrl(0, 6).copy(rs1 = BigInt(0x1000), rs2 = BigInt(0x2000)),
                ctrl(0, 8, 2).copy(rs1 = BigInt(0x3000), rs2 = BigInt(0x4000)),
                ctrl(0, 9).copy(rs2 = BigInt(0x77))
            )
            for (g <- cmds.grouped(cfg.instructionLanes)) {
                d.push(fullBatch(cfg.instructionLanes, g))
            }
            d.drain()
            d.deqSeq shouldBe cmds.map(canon)
            d.written shouldBe cmds.map(canon)
            d.busErrs shouldBe 0
        }
    }

    it should "fill a packet with five 48-bit slots and split it into two output groups" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(2))
            d.packTimeout = 200
            val cmds = (0 until 5).map(i => w1(0, 0x40 + i, BigInt(0x100 + i)))
            val tail = ctrl(0, 9).copy(rs2 = BigInt(0x77))
            d.push(fullBatch(cfg.instructionLanes, cmds.take(4)))
            d.push(fullBatch(cfg.instructionLanes, cmds.drop(4)))
            d.cycles(20)
            // 5 x 48 = 240 bit 正好填满载荷，第 5 个槽当场封口。
            d.writtenPkts.map(_._2.size) shouldBe Vector(5)
            d.push(fullBatch(cfg.instructionLanes, Seq(tail)))
            d.drain()
            d.writtenPkts.map(_._2.size) shouldBe Vector(5, 1)
            d.ars.size shouldBe 2
            d.deqSeq shouldBe (cmds :+ tail).map(canon)
        }
    }

    it should "split a packet when the next slot no longer fits" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(3))
            d.packTimeout = 200
            val small = (0 until 4).map(i => w1(0, 0x40 + i, BigInt(0x100 + i)))
            val big = w2(0, 1, BigInt(5), BigInt(6))
            d.push(fullBatch(cfg.instructionLanes, small))
            d.push(fullBatch(cfg.instructionLanes, Seq(big)))
            d.cycles(20)
            // 4 x 48 = 192 bit 之后放不下 80 bit 槽，于是先把前 4 条封口。
            d.writtenPkts.map(_._2.size) shouldBe Vector(4)
            d.written shouldBe small.map(canon)
            d.expected.size shouldBe 5
            val tail = qrd(0, 0x50, 9)
            d.push(fullBatch(cfg.instructionLanes, Seq(tail)))
            d.drain()
            d.writtenPkts.map(_._2.size) shouldBe Vector(4, 2)
            d.deqSeq shouldBe (small :+ big :+ tail).map(canon)
        }
    }

    it should "seal a packet in the same cycle it appends a RUN or QRD slot" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(4))
            d.packTimeout = 200
            d.outReady = false
            val run = ctrl(0, 9).copy(rs2 = BigInt(3))
            d.push(fullBatch(cfg.instructionLanes, Seq(
                w1(0, 0x40, BigInt(1)), w1(0, 0x41, BigInt(2)), run)))
            d.cycles(20)
            d.aws.size shouldBe 1
            d.writtenPkts.head._3 shouldBe true
            d.writtenPkts.head._2.map(canon).last shouldBe canon(run)

            val d2 = new Driver(dut, cfg, new Random(5))
            d2.packTimeout = 200
            d2.outReady = false
            d2.push(fullBatch(cfg.instructionLanes, Seq(
                w1(0, 0x40, BigInt(1)), qrd(0, 0x48, 3))))
            d2.cycles(20)
            d2.aws.size shouldBe 1
            d2.writtenPkts.head._3 shouldBe true
        }
    }

    it should "hold an unsealed packet until the pack timeout fires" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(6))
            d.outReady = false
            d.push(fullBatch(cfg.instructionLanes, Seq(w1(0, 0x40, BigInt(1)))))
            d.cycles(6)
            d.aws shouldBe empty
            d.cycles(20)
            d.aws.size shouldBe 1
        }
    }

    it should "seal immediately when the pack timeout is zero" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(7))
            d.packTimeout = 0
            d.outReady = false
            d.push(fullBatch(cfg.instructionLanes, Seq(
                w1(0, 0x40, BigInt(1)), w1(0, 0x41, BigInt(2)))))
            d.cycles(20)
            d.writtenPkts.map(_._2.size) shouldBe Vector(1, 1)
        }
    }

    it should "commit the write pointer only after a boundary response and never fetch early" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(8))
            d.packTimeout = 0
            d.latency = 20
            d.push(fullBatch(cfg.instructionLanes, Seq(w1(0, 0x40, BigInt(1)))))
            d.push(fullBatch(cfg.instructionLanes, Seq(w1(0, 0x41, BigInt(2)))))
            d.push(fullBatch(cfg.instructionLanes, Seq(ctrl(0, 9).copy(rs2 = BigInt(3)))))
            for (_ <- 0 until 10) {
                d.cycle()
                d.ars shouldBe empty
            }
            d.latency = 1
            d.drain()
            d.ars.map(a => ((a - 0x10000) / PktBytes).toInt).toVector shouldBe Vector(0, 1, 2)
            d.maxOutstanding should be <= cfg.queueWriteInflight
        }
    }

    it should "backpressure upstream when the configured ring is full" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(9))
            d.packTimeout = 0
            d.cap = 8
            d.outReady = false
            var n = 0
            for (_ <- 0 until 200) {
                if (d.cycle(Some(fullBatch(cfg.instructionLanes,
                    Seq(qrd(0, 0x40, n % 32)))))) n += 1
            }
            d.aws.size should be <= d.cap
            d.cycle(Some(fullBatch(cfg.instructionLanes, Seq(qrd(0, 0x41, 1)))))
            d.aws.size should be <= d.cap
            d.outReady = true
            d.drain()
        }
    }

    it should "clear the pointers on flush and never execute the old packets" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(10))
            d.packTimeout = 0
            d.push(fullBatch(cfg.instructionLanes, Seq(w1(0, 0x40, BigInt(1)))))
            d.push(fullBatch(cfg.instructionLanes, Seq(w1(0, 0x41, BigInt(2)))))
            d.flushing = true
            d.cycle(Some(fullBatch(cfg.instructionLanes, Seq(w1(0, 0x42, BigInt(3))))))
            d.cycles(8)
            d.ars shouldBe empty
            d.flushing = false
            d.cycle()
            val fresh = ctrl(0, 9).copy(rs2 = BigInt(7))
            d.push(fullBatch(cfg.instructionLanes, Seq(fresh)))
            d.drain()
            d.deqSeq shouldBe Vector(canon(fresh))
            d.ars.map(a => ((a - 0x10000) / PktBytes).toInt).toVector shouldBe Vector(0)
        }
    }

    it should "reject an illegal base or capacity and stay silent" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(11))
            val one = fullBatch(cfg.instructionLanes, Seq(w1(0, 0x40, BigInt(1))))
            d.base = 0x10004
            d.cycle(Some(one)) shouldBe false
            d.cfgErrSeen shouldBe true
            d.aws shouldBe empty
            d.ars shouldBe empty

            d.base = BigInt("ffffffc0", 16)
            d.cap = 2
            d.cycle(Some(one)) shouldBe false
            d.cfgErrSeen shouldBe true

            d.base = 0x10000
            d.cap = cfg.cmdRingDepth + 1
            d.cycle(Some(one)) shouldBe false
            d.aws shouldBe empty

            // 容量 0 是「禁用」，不是非法配置。
            d.cap = 0
            d.cycle(Some(one)) shouldBe false
            dut.io.cfgErr.peek().litToBoolean shouldBe false
            d.aws shouldBe empty
            d.ars shouldBe empty
        }
    }

    it should "accept a 32-byte aligned base that is not 64-byte aligned" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(12))
            d.packTimeout = 0
            d.base = 0x10020
            val c = ctrl(0, 9).copy(rs2 = BigInt(1))
            d.push(fullBatch(cfg.instructionLanes, Seq(c)))
            d.drain()
            d.deqSeq shouldBe Vector(canon(c))
            d.ars.toVector shouldBe Vector(BigInt(0x10020))
        }
    }

    it should "keep idle low until the in-flight writes and the fetch have drained" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(13))
            d.packTimeout = 0
            d.latency = 30
            d.push(fullBatch(cfg.instructionLanes, Seq(ctrl(0, 9).copy(rs2 = BigInt(1)))))
            for (_ <- 0 until 20) {
                d.cycle()
                dut.io.idle.peek().litToBoolean shouldBe false
            }
            d.latency = 1
            d.drain()
            dut.io.idle.peek().litToBoolean shouldBe true
        }
    }

    it should "report bus errors from write and read responses" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(14))
            d.packTimeout = 0
            d.errAddrs = Set(BigInt(0x10000), BigInt(0x10020))
            d.push(fullBatch(cfg.instructionLanes, Seq(w1(0, 0x40, BigInt(1)))))
            d.push(fullBatch(cfg.instructionLanes, Seq(ctrl(0, 9).copy(rs2 = BigInt(2)))))
            d.drain()
            d.busErrs should be > 0
        }
    }

    it should "keep up to the configured number of reads outstanding and dispatch in packet order" in {
        // 写在途上限会把提交速度压到 queueWriteInflight / B 延迟，读侧要攒满 N 笔就得把写侧放开。
        val cfg = QueenConfig(queueReadOutstanding = 4, queueWriteInflight = 8)
        simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
            val d = new Driver(dut, cfg, new Random(15))
            d.packTimeout = 0
            d.cap = cfg.cmdRingDepth
            d.latency = 60
            val cmds = (0 until 12).map(i => qrd(0, 0x40 + i, i % 32))
            for (g <- cmds.grouped(cfg.instructionLanes)) {
                d.push(fullBatch(cfg.instructionLanes, g))
            }
            d.cycles(400)
            d.maxRdOutstanding shouldBe cfg.queueReadOutstanding
            d.latency = 1
            d.drain(4000)
            d.deqSeq shouldBe cmds.map(canon)
        }
    }

    it should "match a reference model under random traffic and backpressure" in {
        for (bits <- Seq(64, 256, 512)) {
            val cfg = QueenConfig(memDataBits = bits)
            simulate(new QueenCmdQueueMem(cfg, 0)) { dut =>
                val rng = new Random(4242 + bits)
                val d = new Driver(dut, cfg, rng)
                d.cap = 16
                d.latency = 2
                d.jitter = 4
                var offer = Option.empty[Batch]
                for (_ <- 0 until 900) {
                    if (offer.isEmpty && rng.nextInt(3) != 0) {
                        offer = Some((0 until cfg.instructionLanes).map { _ =>
                            if (rng.nextInt(4) == 0) None else Some(randCmd(rng, 0))
                        }.toVector)
                    }
                    d.arReady = rng.nextInt(5) != 0
                    d.awReady = rng.nextInt(6) != 0
                    d.wReady = rng.nextInt(4) != 0
                    d.outReady = rng.nextInt(4) != 0
                    if (d.cycle(offer)) offer = None
                }
                d.arReady = true
                d.awReady = true
                d.wReady = true
                d.outReady = true
                d.latency = 1
                d.jitter = 0
                while (offer.nonEmpty) { if (d.cycle(offer)) offer = None }
                // 末尾补一条边界命令，把环上剩下的包一并提交，队列才可能回到 idle。
                d.push(fullBatch(cfg.instructionLanes,
                    Seq(ctrl(0, 9).copy(rs2 = BigInt(0x5a)))))
                d.drain(4000)
                d.deqSeq shouldBe d.commitSeq
                d.maxOutstanding should be <= cfg.queueWriteInflight
                d.maxRdOutstanding should be <= cfg.queueReadOutstanding
                d.busErrs shouldBe 0
            }
        }
    }
}
