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

    /** 一条队列项：lane 缺省即 valid=0。 */
    private case class Item(lanes: Vector[Option[(BigInt, BigInt, BigInt)]]) {
        def isBoundary: Boolean = lanes.exists {
            case Some((inst, _, _)) =>
                val f3 = (inst >> 12) & 7
                val cmd = (inst >> 26) & 0xf
                f3 == 2 || (f3 == 3 && cmd == 9)
            case None => false
        }
    }

    private def inst(funct3: Int, cmd: Int = 0, endpoint: Int = 0, rd: Int = 0,
                     rs1Idx: Int = 0): BigInt =
        BigInt(0x0b) | (BigInt(endpoint) << 30) | (BigInt(cmd) << 26) |
            (BigInt(funct3) << 12) | (BigInt(rs1Idx) << 15) | (BigInt(rd) << 7)

    private def runItem(lanes: Int, n: Int): Item = Item((0 until lanes).map(i =>
        Some((inst(funct3 = 0, rd = n, rs1Idx = i + 1),
            BigInt(0x1000 + n * 16 + i), BigInt(0x2000 + n * 16 + i)))).toVector)

    private def boundaryItem(lanes: Int): Item = Item(Vector.fill(lanes)(
        Some((inst(funct3 = 3, cmd = 9), BigInt(1), BigInt(2)))))

    /** lane 0 是 RUN（提交边界），其余 lane 照常带各自的字段。 */
    private def mixedItem(lanes: Int, n: Int): Item = Item((0 until lanes).map { i =>
        val f3 = if (i == 0) 3 else 0
        val cmd = if (i == 0) 9 else 0
        Some((inst(funct3 = f3, cmd = cmd, rd = n, rs1Idx = i + 1),
            BigInt(0x1000 + n * 16 + i), BigInt(0x2000 + n * 16 + i)))
    }.toVector)

    /** 从口模型：写按 AW/W 顺序落地，读在 AR 握手时取样；队列只用固定 ID，响应按发出序返回。 */
    private class Driver(dut: QueenCmdQueueMem, cfg: QueenConfig, rng: Random) {
        private val lanes = cfg.instructionLanes
        private val beatBytes = cfg.memDataBits / 8
        private val beats = (64 + beatBytes - 1) / beatBytes
        private val sizeBits = log2Ceil(math.min(beatBytes, 64))

        private case class Aw(addr: BigInt, len: Int)
        private case class WBeat(data: BigInt, strb: BigInt, last: Boolean)
        private case class Out(id: BigInt, data: BigInt, resp: Int, last: Boolean, delay: Int)

        var base: BigInt = 0x10000
        var cap: Int = 8
        var flushing = false
        var arReady = true
        var awReady = true
        var wReady = true
        var outReady = true
        var latency = 1
        var jitter = 0
        var errAddrs = Set.empty[BigInt]

        val mem = mutable.Map.empty[BigInt, BigInt]
        var accepted = Vector.empty[Item]
        var dequeued = Vector.empty[Item]
        var expectAll = Vector.empty[Item]
        var deqIdx = 0
        /** `expectAll` 里已提交、因此一定会被取指并出队的前缀长度。 */
        var commitLen = 0
        var ars = Vector.empty[BigInt]
        var aws = Vector.empty[BigInt]
        var busErrs = 0
        var maxOutstanding = 0
        var cfgErrSeen = false

        private case class Wr(idx: Int, boundary: Boolean, abs: Int, epoch: Int)

        private var awQ = Vector.empty[Aw]
        private var wQ = Vector.empty[WBeat]
        private var bOut = Vector.empty[Out]
        private var rOut = Vector.empty[Out]
        private var pendingWr = Vector.empty[Wr]
        private var fetchedIdx = Vector.empty[Int]
        private val slotItem = mutable.Map.empty[Int, (Item, Int)]
        private var modelAwptr = 0
        private var modelCwptr = 0
        private var modelRptr = 0
        private var unissued = 0
        private var epoch = 0

        dut.io.in.valid.poke(false.B)
        dut.io.base.poke(base.U)
        dut.io.cap.poke(cap.U)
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

        private def pokeItem(item: Item): Unit = {
            for (i <- 0 until lanes) {
                val lane = item.lanes(i)
                dut.io.in.bits(i).valid.poke(lane.nonEmpty.B)
                val (in, r1, r2) = lane.getOrElse((BigInt(0), BigInt(0), BigInt(0)))
                dut.io.in.bits(i).bits.inst.poke(in.U(32.W))
                dut.io.in.bits(i).bits.rs1.poke(r1.U(cfg.xlen.W))
                dut.io.in.bits(i).bits.rs2.poke(r2.U(cfg.xlen.W))
            }
        }

        private def peekItem(): Item = Item((0 until lanes).map { i =>
            if (dut.io.out.bits(i).valid.peek().litToBoolean)
                Some((dut.io.out.bits(i).bits.inst.peek().litValue,
                    dut.io.out.bits(i).bits.rs1.peek().litValue,
                    dut.io.out.bits(i).bits.rs2.peek().litValue))
            else None
        }.toVector)

        private def idxOf(addr: BigInt): Int = ((addr - base) / 64).toInt

        private def nextDelay(): Int = latency + (if (jitter > 0) rng.nextInt(jitter + 1) else 0)

        private def commitWrite(aw: Aw, wBeats: Vector[WBeat]): Unit = {
            var item = mem.getOrElse(aw.addr, BigInt(0))
            for (b <- 0 until wBeats.size) {
                val data = wBeats(b).data
                val strb = wBeats(b).strb
                for (j <- 0 until beatBytes) {
                    if (strb.testBit(j) && (b * beatBytes + j) < 64) {
                        val byte = (data >> (8 * j)) & 0xff
                        val pos = 8 * (b * beatBytes + j)
                        item = (item & ~(BigInt(0xff) << pos)) | (byte << pos)
                    }
                }
            }
            mem(aw.addr) = item
        }

        private def busy: Boolean = deqIdx != commitLen || pendingWr.nonEmpty ||
            awQ.nonEmpty || wQ.nonEmpty || bOut.nonEmpty || rOut.nonEmpty ||
            fetchedIdx.nonEmpty || unissued != 0

        private def expectIdle: Boolean = !busy && deqIdx == expectAll.size

        /** 读侧只允许取 [读指针, 已提交写指针) 这一段。 */
        private def isCommitted(idx: Int): Boolean = {
            val span = (modelCwptr - modelRptr + cap) % cap
            val off = (idx - modelRptr + cap) % cap
            off < span
        }

        def cycle(in: Option[Item] = None): Boolean = {
            bOut = bOut.map(o => o.copy(delay = o.delay - 1))
            rOut = rOut.map(o => o.copy(delay = o.delay - 1))

            in.foreach(pokeItem)
            dut.io.in.valid.poke(in.nonEmpty.B)
            dut.io.base.poke(base.U)
            dut.io.cap.poke(cap.U)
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
            val outValid = dut.io.out.valid.peek().litToBoolean
            val outFire = outReady && outValid
            val outItem = if (outFire) Some(peekItem()) else None
            val outstanding = dut.io.wrOutstanding.peek().litValue.toInt
            val cfgErrNow = dut.io.cfgErr.peek().litToBoolean

            if (cfgErrNow) {
                cfgErrSeen = true
                ready shouldBe flushing
            }
            if (flushing) ready shouldBe true
            maxOutstanding = math.max(maxOutstanding, outstanding)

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
                aws = aws :+ addr
                awQ = awQ :+ Aw(addr, beats - 1)
                val idx = idxOf(addr)
                val (it, abs) = slotItem.getOrElse(idx, (Item(Vector.empty), -1))
                pendingWr = pendingWr :+ Wr(idx, it.isBoundary, abs, epoch)
                unissued = math.max(0, unissued - 1)
            }

            val wValid = dut.io.axi.w.valid.peek().litToBoolean
            if (wValid && wReady) {
                val data = dut.io.axi.w.payload.data.peek().litValue
                val strb = dut.io.axi.w.payload.strb.get.peek().litValue
                val last = dut.io.axi.w.payload.last.get.peek().litToBoolean
                wQ = wQ :+ WBeat(data, strb, last)
            }
            while (awQ.nonEmpty && wQ.size >= awQ.head.len + 1) {
                val aw = awQ.head
                val used = wQ.take(aw.len + 1)
                used.last.last shouldBe true
                commitWrite(aw, used)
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
                // 读侧只取已提交段。
                isCommitted(idx) shouldBe true
                ars = ars :+ addr
                fetchedIdx = fetchedIdx :+ idx
                val item = mem.getOrElse(addr, BigInt(0))
                for (b <- 0 until beats) {
                    val data = (item >> (8 * b * beatBytes)) &
                        ((BigInt(1) << (8 * beatBytes)) - 1)
                    rOut = rOut :+ Out(BigInt(cfg.queueAxiId), data,
                        if (errAddrs.contains(addr)) SlvErr else Ok,
                        b == beats - 1, nextDelay() + b)
                }
            }

            if (bHead.nonEmpty && dut.io.axi.b.ready.peek().litToBoolean) {
                bOut = bOut.drop(1)
                val w = pendingWr.head
                pendingWr = pendingWr.drop(1)
                if (w.boundary && !flushing && w.epoch == epoch) {
                    modelCwptr = (w.idx + 1) % cap
                    commitLen = math.max(commitLen, w.abs + 1)
                }
                if (bHead.get.resp != Ok) busErrs += 1
            }
            if (rHead.nonEmpty && dut.io.axi.r.ready.peek().litToBoolean) {
                rOut = rOut.drop(1)
                if (rHead.get.resp != Ok) busErrs += 1
            }

            if (outFire) {
                fetchedIdx should not be empty
                val idx = fetchedIdx.head
                fetchedIdx = fetchedIdx.drop(1)
                slotItem.remove(idx)
                modelRptr = (modelRptr + 1) % cap
                dequeued = dequeued :+ outItem.get
                outItem.get shouldBe expectAll(deqIdx)
                deqIdx += 1
            }
            // 出队必须排在入队之前：队列满时同拍的一出一进会复用同一个槽号。
            if (accept && !flushing) {
                val item = in.get
                accepted = accepted :+ item
                slotItem(modelAwptr % cap) = (item, expectAll.size)
                expectAll = expectAll :+ item
                modelAwptr += 1
                unissued += 1
            }
            if (flushing) {
                expectAll = expectAll.take(deqIdx)
                commitLen = deqIdx
                epoch += 1
                modelAwptr = 0
                modelCwptr = 0
                modelRptr = 0
                unissued = 0
                slotItem.clear()
                fetchedIdx = Vector.empty
            }

            dut.clock.step()

            if (cap > 0 && !flushing) {
                dut.io.wptr.peek().litValue.toInt shouldBe modelCwptr
                dut.io.idle.peek().litToBoolean shouldBe expectIdle
            }
            accept
        }

        /** 入队会被在途写与容量限流，循环到真正握手为止。 */
        def push(item: Item, limit: Int = 60): Unit = {
            var guard = 0
            while (!cycle(Some(item)) && guard < limit) { guard += 1 }
            guard should be < limit
        }

        def drain(limit: Int = 600): Unit = {
            var guard = 0
            while (busy && guard < limit) {
                cycle()
                guard += 1
            }
            guard should be < limit
            deqIdx shouldBe commitLen
            dequeued shouldBe expectAll.take(commitLen)
        }
    }

    behavior of "QueenCmdQueueMem"

    it should "commit the write pointer only after a boundary response and never fetch early" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(1))
            d.latency = 20
            d.push(runItem(cfg.instructionLanes, 0))
            d.push(runItem(cfg.instructionLanes, 1))
            d.push(boundaryItem(cfg.instructionLanes))
            for (_ <- 0 until 10) {
                d.cycle()
                d.ars shouldBe empty
            }
            d.latency = 1
            d.drain()
            d.ars.map(a => ((a - 0x10000) / 64).toInt) shouldBe Vector(0, 1, 2)
            d.dequeued.size shouldBe 3
            d.maxOutstanding should be <= 2
        }
    }

    it should "round-trip every lane field through memory in order" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(2))
            for (n <- 0 until 8) {
                d.push(if (n % 4 == 3) mixedItem(cfg.instructionLanes, n)
                else runItem(cfg.instructionLanes, n))
            }
            d.drain()
            d.dequeued shouldBe d.expectAll
            d.mem.size shouldBe 8
            d.busErrs shouldBe 0
        }
    }

    it should "backpressure upstream when the configured capacity is full" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(3))
            d.cap = 4
            d.outReady = false
            var n = 0
            for (_ <- 0 until 60) {
                if (n < 4 && d.cycle(Some(mixedItem(cfg.instructionLanes, n)))) n += 1
            }
            n shouldBe 4
            d.accepted.size shouldBe 4
            d.cycle(Some(mixedItem(cfg.instructionLanes, 99))) shouldBe false
            d.accepted.size shouldBe 4
            d.outReady = true
            d.drain()
            d.dequeued.size shouldBe 4
        }
    }

    it should "clear the pointers on flush and never execute the old items" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(4))
            d.push(runItem(cfg.instructionLanes, 0))
            d.push(runItem(cfg.instructionLanes, 1))
            d.flushing = true
            d.cycle(Some(runItem(cfg.instructionLanes, 2))) shouldBe true
            d.accepted.size shouldBe 2
            for (_ <- 0 until 8) d.cycle()
            d.ars shouldBe empty
            d.flushing = false
            d.cycle()
            d.push(mixedItem(cfg.instructionLanes, 7))
            d.drain()
            d.dequeued shouldBe Vector(mixedItem(cfg.instructionLanes, 7))
            d.ars.map(a => ((a - 0x10000) / 64).toInt) shouldBe Vector(0)
        }
    }

    it should "reject an illegal base or capacity and stay silent" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(5))
            d.base = 0x10004
            d.cycle(Some(runItem(cfg.instructionLanes, 0))) shouldBe false
            d.cfgErrSeen shouldBe true
            d.aws shouldBe empty
            d.ars shouldBe empty

            d.base = BigInt("ffffffc0", 16)
            d.cap = 2
            d.cycle(Some(runItem(cfg.instructionLanes, 0))) shouldBe false
            d.cfgErrSeen shouldBe true

            d.base = 0x10000
            d.cap = cfg.cmdRingDepth + 1
            d.cycle(Some(runItem(cfg.instructionLanes, 0))) shouldBe false
            d.aws shouldBe empty

            // 容量 0 是「禁用」，不是非法配置。
            d.cap = 0
            d.cycle(Some(runItem(cfg.instructionLanes, 0))) shouldBe false
            dut.io.cfgErr.peek().litToBoolean shouldBe false
            d.aws shouldBe empty
            d.ars shouldBe empty
        }
    }

    it should "keep idle low until the in-flight writes and the fetch have drained" in {
        val cfg = QueenConfig()
        simulate(new QueenCmdQueueMem(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(6))
            d.latency = 30
            d.push(mixedItem(cfg.instructionLanes, 0))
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
        simulate(new QueenCmdQueueMem(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(7))
            d.errAddrs = Set(BigInt(0x10000), BigInt(0x10040))
            d.cycle(Some(runItem(cfg.instructionLanes, 0))) shouldBe true
            d.cycle(Some(boundaryItem(cfg.instructionLanes))) shouldBe true
            d.drain()
            d.busErrs should be > 0
        }
    }

    it should "match a reference model under random traffic and backpressure" in {
        for (bits <- Seq(64, 256, 512)) {
            val cfg = QueenConfig(memDataBits = bits)
            simulate(new QueenCmdQueueMem(cfg)) { dut =>
                val rng = new Random(4242 + bits)
                val d = new Driver(dut, cfg, rng)
                d.cap = 8
                d.latency = 2
                d.jitter = 4
                var n = 0
                var offer = Option.empty[Item]
                for (_ <- 0 until 600) {
                    if (offer.isEmpty && rng.nextInt(3) != 0) {
                        offer = Some(if (n % 4 == 3) mixedItem(cfg.instructionLanes, n)
                        else runItem(cfg.instructionLanes, n))
                        n += 1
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
                d.drain()
                d.dequeued shouldBe d.expectAll.take(d.commitLen)
                d.maxOutstanding should be <= 2
                d.busErrs shouldBe 0
            }
        }
    }
}
