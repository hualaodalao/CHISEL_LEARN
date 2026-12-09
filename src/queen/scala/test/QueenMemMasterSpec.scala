import chisel3._
import chisel3.util._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.mutable
import scala.util.Random

class QueenMemMasterSpec extends AnyFlatSpec with Matchers with ChiselSim {
    implicit val plainVerilator: HasSimulator = HasSimulator.simulators.verilator(
        verilatorSettings = svsim.verilator.Backend.CompilationSettings.default
    )

    private case class Req(op: Int, addr: BigInt, operand: BigInt)

    private val Mask32 = (BigInt(1) << 32) - 1
    private val Ok = 0
    private val SlvErr = 2

    /** 从口模型：读在 AR 握手时取样，写在 AW 与 W 都握手后落地；同 ID 响应保序，异 ID 可乱序。 */
    private class Driver(dut: QueenMemMaster, cfg: QueenConfig, rng: Random) {
        private val lanesPerWord = cfg.memDataBits / 32

        private case class Out(kind: Int, id: BigInt, data: BigInt, resp: Int, delay: Int)

        var pending = Vector.empty[(Req, BigInt, Boolean)]
        var issued = Vector.empty[Req]
        var reads = Vector.empty[BigInt]
        var errs = Vector.empty[Boolean]
        var ars = Vector.empty[(BigInt, BigInt)]
        var aws = Vector.empty[(BigInt, BigInt, BigInt)]
        var ws = Vector.empty[(BigInt, BigInt)]
        var drop = false
        var arReady = true
        var awReady = true
        var wReady = true
        var latency = 1
        var jitter = 0
        var errAddrs = Set.empty[BigInt]
        val mem = mutable.Map.empty[BigInt, BigInt]
        private val refMem = mutable.Map.empty[BigInt, BigInt]
        private var outstanding = Vector.empty[Out]
        private var awQueue = Vector.empty[(BigInt, BigInt, BigInt)]
        private var wQueue = Vector.empty[(BigInt, BigInt)]

        dut.io.req.valid.poke(false.B)
        dut.io.req.bits.op.poke(QueenMemOp.READ)
        dut.io.req.bits.address.poke(0.U)
        dut.io.req.bits.operand.poke(0.U)
        dut.io.drop.poke(false.B)
        dut.io.axi.ar.ready.poke(false.B)
        dut.io.axi.aw.ready.poke(false.B)
        dut.io.axi.w.ready.poke(false.B)
        dut.io.axi.r.valid.poke(false.B)
        dut.io.axi.r.payload.data.poke(0.U)
        dut.io.axi.r.payload.id.foreach(_.poke(0.U))
        dut.io.axi.r.payload.resp.foreach(_.poke(0.U))
        dut.io.axi.r.payload.last.foreach(_.poke(true.B))
        dut.io.axi.b.valid.poke(false.B)
        dut.io.axi.b.payload.id.foreach(_.poke(0.U))
        dut.io.axi.b.payload.resp.foreach(_.poke(0.U))
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        def preload(addr: BigInt, value: BigInt): Unit = {
            mem(addr) = value
            refMem(addr) = value
        }

        private def opOf(i: Int): QueenMemOp.Type = i match {
            case 0 => QueenMemOp.READ
            case 1 => QueenMemOp.ATOMIC_ADD
            case 2 => QueenMemOp.ATOMIC_CLR
            case 3 => QueenMemOp.ATOMIC_SET
            case _ => QueenMemOp.ATOMIC_SWAP
        }

        private def applyOp(op: Int, old: BigInt, operand: BigInt): BigInt = op match {
            case 1 => (old + operand) & Mask32
            case 2 => old & ~operand & Mask32
            case 3 => (old | operand) & Mask32
            case _ => operand & Mask32
        }

        private def opOfAtop(atop: BigInt): Int = atop.toInt match {
            case 0x10 => 1
            case 0x11 => 2
            case 0x13 => 3
            case 0x30 => 4
            case _ => 0
        }

        private def laneOf(addr: BigInt): Int = ((addr >> 2) % lanesPerWord).toInt
        private def wordOf(value: BigInt, lane: Int): BigInt = value << (lane * 32)
        private def respOf(addr: BigInt): Int = if (errAddrs.contains(addr)) SlvErr else Ok

        private def presentable(kind: Int): Option[Out] = {
            val same = outstanding.filter(_.kind == kind)
            same.zipWithIndex.find { case (o, i) =>
                o.delay <= 0 && !same.take(i).exists(_.id == o.id)
            }.map(_._1)
        }

        private def push(kind: Int, id: BigInt, data: BigInt, resp: Int): Unit = {
            val delay = latency + (if (jitter > 0) rng.nextInt(jitter + 1) else 0)
            outstanding = outstanding :+ Out(kind, id, data, resp, delay)
        }

        private def completeWrite(addr: BigInt, id: BigInt, atop: BigInt,
                                  data: BigInt, strb: BigInt): Unit = {
            val lane = laneOf(addr)
            strb shouldBe (BigInt(0xf) << (lane * 4))
            val written = (data >> (lane * 32)) & Mask32
            val old = mem.getOrElse(addr, BigInt(0))
            if (cfg.extAtomic) {
                val op = opOfAtop(atop)
                op should not be 0
                mem(addr) = applyOp(op, old, written)
                if (atop == 0x30) push(0, id, wordOf(old, lane), respOf(addr))
            } else {
                mem(addr) = written
            }
            push(1, id, 0, respOf(addr))
        }

        def cycle(req: Option[Req] = None): Boolean = {
            outstanding = outstanding.map(o => o.copy(delay = o.delay - 1))

            dut.io.req.valid.poke(req.nonEmpty.B)
            req.foreach { r =>
                dut.io.req.bits.op.poke(opOf(r.op))
                dut.io.req.bits.address.poke(r.addr.U)
                dut.io.req.bits.operand.poke(r.operand.U)
            }
            dut.io.drop.poke(drop.B)
            dut.io.axi.ar.ready.poke(arReady.B)
            dut.io.axi.aw.ready.poke(awReady.B)
            dut.io.axi.w.ready.poke(wReady.B)
            val rOut = presentable(0)
            val bOut = presentable(1)
            dut.io.axi.r.valid.poke(rOut.nonEmpty.B)
            rOut.foreach { o =>
                dut.io.axi.r.payload.data.poke(o.data.U)
                dut.io.axi.r.payload.id.foreach(_.poke(o.id.U))
                dut.io.axi.r.payload.resp.foreach(_.poke(o.resp.U))
            }
            dut.io.axi.b.valid.poke(bOut.nonEmpty.B)
            bOut.foreach { o =>
                dut.io.axi.b.payload.id.foreach(_.poke(o.id.U))
                dut.io.axi.b.payload.resp.foreach(_.poke(o.resp.U))
            }

            val accept = req.nonEmpty && dut.io.req.ready.peek().litToBoolean
            val usedBefore = dut.io.used.peek().litValue.toInt
            val rdValid = dut.io.rdData.valid.peek().litToBoolean
            val rdBits = dut.io.rdData.bits.peek().litValue
            val errNow = dut.io.err.peek().litToBoolean

            val arValid = dut.io.axi.ar.valid.peek().litToBoolean
            if (arValid) {
                dut.io.axi.ar.payload.id.foreach(_.peek().litValue shouldBe BigInt(0))
                dut.io.axi.ar.payload.len.foreach(_.peek().litValue shouldBe BigInt(0))
                dut.io.axi.ar.payload.size.foreach(_.peek().litValue shouldBe BigInt(2))
            }
            if (arValid && arReady) {
                val addr = dut.io.axi.ar.payload.addr.peek().litValue
                ars = ars :+ ((addr, BigInt(0)))
                push(0, 0, wordOf(mem.getOrElse(addr, BigInt(0)), laneOf(addr)), respOf(addr))
            }

            val awValid = dut.io.axi.aw.valid.peek().litToBoolean
            if (awValid) {
                dut.io.axi.aw.payload.len.foreach(_.peek().litValue shouldBe BigInt(0))
                dut.io.axi.aw.payload.size.foreach(_.peek().litValue shouldBe BigInt(2))
            }
            if (awValid && awReady) {
                val addr = dut.io.axi.aw.payload.addr.peek().litValue
                val id = dut.io.axi.aw.payload.id.get.peek().litValue
                val atop = if (cfg.extAtomic) dut.io.axi.aw.payload.atop.get.peek().litValue
                else BigInt(0)
                // AXI5：原子事务的 ID 不得与任何在途事务相同；非原子事务同 ID 合法。
                if (cfg.extAtomic) outstanding.exists(_.id == id) shouldBe false
                aws = aws :+ ((addr, id, atop))
                awQueue = awQueue :+ ((addr, id, atop))
            }

            val wValid = dut.io.axi.w.valid.peek().litToBoolean
            if (wValid && wReady) {
                val data = dut.io.axi.w.payload.data.peek().litValue
                val strb = dut.io.axi.w.payload.strb.get.peek().litValue
                ws = ws :+ ((data, strb))
                wQueue = wQueue :+ ((data, strb))
            }
            if (awQueue.nonEmpty && wQueue.nonEmpty) {
                completeWrite(awQueue.head._1, awQueue.head._2, awQueue.head._3,
                    wQueue.head._1, wQueue.head._2)
                awQueue = awQueue.drop(1)
                wQueue = wQueue.drop(1)
            }

            if (rOut.nonEmpty && dut.io.axi.r.ready.peek().litToBoolean) {
                outstanding = outstanding.filterNot(_ eq rOut.get)
            }
            if (bOut.nonEmpty && dut.io.axi.b.ready.peek().litToBoolean) {
                outstanding = outstanding.filterNot(_ eq bOut.get)
            }

            if (accept) {
                val r = req.get
                val old = refMem.getOrElse(r.addr, BigInt(0))
                pending = pending :+ ((r, old, errAddrs.contains(r.addr)))
                issued = issued :+ r
                if (r.op != 0) refMem(r.addr) = applyOp(r.op, old, r.operand)
            }

            dut.clock.step()

            val usedAfter = dut.io.used.peek().litValue.toInt
            val retired = usedBefore + (if (accept) 1 else 0) - usedAfter
            retired should be >= 0
            retired should be <= 1
            if (retired == 1) {
                val (r, expData, expErr) = pending.head
                pending = pending.drop(1)
                if (drop) {
                    rdValid shouldBe false
                    errNow shouldBe false
                } else {
                    rdValid shouldBe (r.op == 0)
                    errNow shouldBe expErr
                    if (r.op == 0) {
                        rdBits shouldBe expData
                        reads = reads :+ rdBits
                    }
                    if (expErr) errs = errs :+ true
                }
            } else {
                rdValid shouldBe false
                errNow shouldBe false
            }
            dut.io.used.peek().litValue.toInt shouldBe pending.size
            dut.io.idle.peek().litToBoolean shouldBe pending.isEmpty
            accept
        }

        def drain(): Unit = {
            var guard = 0
            while (pending.nonEmpty && guard < 400) {
                cycle()
                guard += 1
            }
            pending shouldBe empty
        }

        def checkMem(): Unit = mem.toMap shouldBe refMem.toMap
    }

    behavior of "QueenMemMaster"

    it should "route only READ results to the comparator and keep request order" in {
        val cfg = QueenConfig()
        simulate(new QueenMemMaster(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(1))
            d.preload(0x1000, BigInt(0xabc))
            d.preload(0x1004, BigInt(0xdef))
            d.cycle(Some(Req(0, 0x1000, 0))) shouldBe true
            d.cycle(Some(Req(1, 0x2000, 7))) shouldBe true
            d.cycle(Some(Req(0, 0x1004, 0))) shouldBe true
            d.drain()
            d.reads shouldBe Vector(BigInt(0xabc), BigInt(0xdef))
            d.issued.size shouldBe 3
            d.mem(0x2000) shouldBe BigInt(7)
            d.checkMem()
        }
    }

    it should "keep a later read behind an earlier atomic to the same address" in {
        for (ext <- Seq(false, true)) {
            val cfg = QueenConfig(extAtomic = ext)
            simulate(new QueenMemMaster(cfg)) { dut =>
                val d = new Driver(dut, cfg, new Random(2))
                d.preload(0x3000, BigInt(0x10))
                d.cycle(Some(Req(1, 0x3000, 0x21))) shouldBe true
                d.cycle(Some(Req(0, 0x3000, 0))) shouldBe true
                d.cycle(Some(Req(4, 0x3000, 0x5))) shouldBe true
                d.cycle(Some(Req(0, 0x3000, 0))) shouldBe true
                d.drain()
                d.reads shouldBe Vector(BigInt(0x31), BigInt(0x5))
                d.checkMem()
            }
        }
    }

    it should "apply ADD/CLR/SET/SWAP through the internal read-then-write path" in {
        val cfg = QueenConfig()
        simulate(new QueenMemMaster(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(3))
            d.preload(0x4000, BigInt(0xf0f0))
            d.cycle(Some(Req(1, 0x4000, 0x0f0f)))
            d.cycle(Some(Req(2, 0x4000, 0x00ff)))
            d.cycle(Some(Req(3, 0x4000, 0x1000)))
            d.cycle(Some(Req(4, 0x4000, 0xbeef)))
            d.drain()
            d.mem(0x4000) shouldBe BigInt(0xbeef)
            d.ars.size shouldBe 3
            d.aws.map(_._2).distinct shouldBe Vector(BigInt(0))
            d.checkMem()
        }
    }

    it should "issue ATOP transactions with per-transaction ids when extAtomic is true" in {
        val cfg = QueenConfig(extAtomic = true)
        simulate(new QueenMemMaster(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(4))
            d.preload(0x5000, BigInt(0xf0f0))
            d.preload(0x5004, BigInt(0x0f0f))
            d.cycle(Some(Req(1, 0x5000, 0x0f0f)))
            d.cycle(Some(Req(2, 0x5004, 0x00ff)))
            d.cycle(Some(Req(3, 0x5000, 0x1000)))
            d.cycle(Some(Req(4, 0x5004, 0xbeef)))
            d.cycle(Some(Req(0, 0x5000, 0)))
            d.drain()
            d.aws.map(_._3) shouldBe Vector(BigInt(0x10), BigInt(0x11), BigInt(0x13),
                BigInt(0x30))
            d.aws.map(_._2).min should be > BigInt(0)
            d.ars.size shouldBe 1
            d.reads shouldBe Vector(BigInt(0xffff))
            d.mem(0x5004) shouldBe BigInt(0xbeef)
            d.checkMem()
        }
    }

    it should "allow memInflightDepth requests in flight and then backpressure" in {
        val cfg = QueenConfig()
        simulate(new QueenMemMaster(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(5))
            // 响应压到很晚，保证八笔全部留在在途表里。
            d.latency = 60
            for (i <- 0 until cfg.memInflightDepth) {
                d.cycle(Some(Req(1, 0x6000 + 4 * i, i))) shouldBe true
            }
            d.cycle(Some(Req(0, 0x7000, 0))) shouldBe false
            d.issued.size shouldBe cfg.memInflightDepth
            d.drain()
            d.cycle(Some(Req(0, 0x7000, 0))) shouldBe true
            d.drain()
            d.issued.size shouldBe cfg.memInflightDepth + 1
            d.checkMem()
        }
    }

    it should "report bus errors in request order" in {
        val cfg = QueenConfig()
        simulate(new QueenMemMaster(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(6))
            d.preload(0x8000, BigInt(0x11))
            d.preload(0x8008, BigInt(0x22))
            d.errAddrs = Set(BigInt(0x8004))
            d.cycle(Some(Req(0, 0x8000, 0)))
            d.cycle(Some(Req(1, 0x8004, 1)))
            d.cycle(Some(Req(0, 0x8008, 0)))
            d.drain()
            d.reads shouldBe Vector(BigInt(0x11), BigInt(0x22))
            d.errs shouldBe Vector(true)
            d.checkMem()
        }
    }

    it should "drop unissued requests and suppress the outputs while flushing" in {
        val cfg = QueenConfig()
        simulate(new QueenMemMaster(cfg)) { dut =>
            val d = new Driver(dut, cfg, new Random(7))
            d.arReady = false
            d.awReady = false
            d.wReady = false
            d.preload(0x9000, BigInt(0x77))
            d.cycle(Some(Req(0, 0x9000, 0))) shouldBe true
            d.cycle(Some(Req(1, 0x9004, 3))) shouldBe true
            d.ars shouldBe empty
            d.drop = true
            d.drain()
            d.reads shouldBe empty
            d.errs shouldBe empty
            d.ars shouldBe empty
            d.aws shouldBe empty
            d.mem.contains(0x9004) shouldBe false
        }
    }

    it should "match a sequential reference under random traffic" in {
        for (ext <- Seq(false, true)) {
            val cfg = QueenConfig(memInflightDepth = 5, extAtomic = ext)
            simulate(new QueenMemMaster(cfg)) { dut =>
                val rng = new Random(9182 + (if (ext) 1 else 0))
                val d = new Driver(dut, cfg, rng)
                d.latency = 2
                d.jitter = 4
                val addrs = Vector(BigInt(0xa000), BigInt(0xa004), BigInt(0xa008), BigInt(0xa00c))
                addrs.foreach(a => d.preload(a, a & Mask32))
                var offer = Option.empty[Req]
                for (n <- 0 until 800) {
                    if (offer.isEmpty && rng.nextInt(3) != 0) {
                        offer = Some(Req(rng.nextInt(5), addrs(rng.nextInt(addrs.size)),
                            BigInt(rng.nextInt(1 << 20))))
                    }
                    d.arReady = rng.nextInt(5) != 0
                    d.awReady = rng.nextInt(7) != 0
                    d.wReady = rng.nextInt(3) != 0
                    if (d.cycle(offer)) offer = None
                }
                d.arReady = true
                d.awReady = true
                d.wReady = true
                while (offer.nonEmpty) { if (d.cycle(offer)) offer = None }
                d.drain()
                d.issued.count(_.op == 0) shouldBe d.reads.size
                d.checkMem()
            }
        }
    }
}
