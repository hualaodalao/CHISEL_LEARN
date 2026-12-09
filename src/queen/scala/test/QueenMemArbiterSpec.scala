import chisel3._
import chisel3.util._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.util.Random

class QueenMemArbiterSpec extends AnyFlatSpec with Matchers with ChiselSim {
    implicit val plainVerilator: HasSimulator = HasSimulator.simulators.verilator(
        verilatorSettings = svsim.verilator.Backend.CompilationSettings.default
    )

    private val MEM = 0
    private val GEMM = 1
    private val DMA = 2

    /** 三个主口各自挂一组待发请求；从口按 AXI 规则把 AW/W 配对成 B、把 AR 展开成 R。 */
    private class Driver(dut: QueenMemArbiter, cfg: QueenConfig) {
        private case class Aw(m: Int, id: BigInt, addr: BigInt, len: Int)
        private case class W(m: Int, data: BigInt, last: Boolean)
        private case class Ar(m: Int, id: BigInt, addr: BigInt, len: Int)
        private case class B(m: Int, id: BigInt)
        private case class R(m: Int, id: BigInt, data: BigInt, last: Boolean)

        private val aws = Array.fill(3)(Vector.empty[Aw])
        private val ws = Array.fill(3)(Vector.empty[W])
        private val ars = Array.fill(3)(Vector.empty[Ar])

        var awGrants = Vector.empty[Int]
        var wGrants = Vector.empty[Int]
        var arGrants = Vector.empty[Int]
        var bRoutes = Vector.empty[Int]
        var rRoutes = Vector.empty[Int]
        var rBeats = 0
        var slaveReady = true

        private var awQ = Vector.empty[Aw]
        private var wQ = Vector.empty[W]
        private var bQ = Vector.empty[B]
        private var rQ = Vector.empty[R]

        dut.io.masters.foreach { m =>
            m.aw.valid.poke(false.B)
            m.aw.payload.addr.poke(0.U)
            m.aw.payload.id.foreach(_.poke(0.U))
            m.aw.payload.len.foreach(_.poke(0.U))
            m.aw.payload.size.foreach(_.poke(0.U))
            m.aw.payload.burst.foreach(_.poke(Axi4.burst.INCR))
            m.w.valid.poke(false.B)
            m.w.payload.data.poke(0.U)
            m.w.payload.strb.foreach(_.poke(0.U))
            m.w.payload.last.foreach(_.poke(false.B))
            m.ar.valid.poke(false.B)
            m.ar.payload.addr.poke(0.U)
            m.ar.payload.id.foreach(_.poke(0.U))
            m.ar.payload.len.foreach(_.poke(0.U))
            m.ar.payload.size.foreach(_.poke(0.U))
            m.ar.payload.burst.foreach(_.poke(Axi4.burst.INCR))
            m.b.ready.poke(true.B)
            m.r.ready.poke(true.B)
        }
        dut.io.out.b.valid.poke(false.B)
        dut.io.out.b.payload.id.foreach(_.poke(0.U))
        dut.io.out.b.payload.resp.foreach(_.poke(0.U))
        dut.io.out.r.valid.poke(false.B)
        dut.io.out.r.payload.data.poke(0.U)
        dut.io.out.r.payload.id.foreach(_.poke(0.U))
        dut.io.out.r.payload.resp.foreach(_.poke(0.U))
        dut.io.out.r.payload.last.foreach(_.poke(false.B))
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        private def pokeAw(m: Int, a: Aw): Unit = {
            dut.io.masters(m).aw.payload.addr.poke(a.addr.U)
            dut.io.masters(m).aw.payload.id.foreach(_.poke(a.id.U))
            dut.io.masters(m).aw.payload.len.foreach(_.poke(a.len.U))
        }
        private def pokeW(m: Int, w: W): Unit = {
            dut.io.masters(m).w.payload.data.poke(w.data.U)
            dut.io.masters(m).w.payload.last.foreach(_.poke(w.last.B))
        }
        private def pokeAr(m: Int, a: Ar): Unit = {
            dut.io.masters(m).ar.payload.addr.poke(a.addr.U)
            dut.io.masters(m).ar.payload.id.foreach(_.poke(a.id.U))
            dut.io.masters(m).ar.payload.len.foreach(_.poke(a.len.U))
        }

        def cycle(): Unit = {
            for (m <- 0 until 3) {
                dut.io.masters(m).aw.valid.poke(aws(m).nonEmpty.B)
                aws(m).headOption.foreach(a => pokeAw(m, a))
                dut.io.masters(m).w.valid.poke(ws(m).nonEmpty.B)
                ws(m).headOption.foreach(w => pokeW(m, w))
                dut.io.masters(m).ar.valid.poke(ars(m).nonEmpty.B)
                ars(m).headOption.foreach(a => pokeAr(m, a))
            }
            dut.io.out.aw.ready.poke(slaveReady.B)
            dut.io.out.w.ready.poke(slaveReady.B)
            dut.io.out.ar.ready.poke(slaveReady.B)
            val b = bQ.headOption
            dut.io.out.b.valid.poke(b.nonEmpty.B)
            b.foreach(x => dut.io.out.b.payload.id.foreach(_.poke(x.id.U)))
            val r = rQ.headOption
            dut.io.out.r.valid.poke(r.nonEmpty.B)
            r.foreach { x =>
                dut.io.out.r.payload.data.poke(x.data.U)
                dut.io.out.r.payload.id.foreach(_.poke(x.id.U))
                dut.io.out.r.payload.last.foreach(_.poke(x.last.B))
            }

            if (dut.io.out.aw.valid.peek().litToBoolean &&
                dut.io.out.aw.ready.peek().litToBoolean) {
                val m = (0 until 3).find(i =>
                    dut.io.masters(i).aw.ready.peek().litToBoolean).get
                awGrants = awGrants :+ m
                awQ = awQ :+ aws(m).head.copy(m = m)
                aws(m) = aws(m).drop(1)
            }
            if (dut.io.out.w.valid.peek().litToBoolean &&
                dut.io.out.w.ready.peek().litToBoolean) {
                val m = (0 until 3).find(i =>
                    dut.io.masters(i).w.ready.peek().litToBoolean).get
                // W 必须跟随 AW 的发出序。
                awQ.head.m shouldBe m
                wGrants = wGrants :+ m
                wQ = wQ :+ ws(m).head.copy(m = m)
                ws(m) = ws(m).drop(1)
            }
            if (dut.io.out.ar.valid.peek().litToBoolean &&
                dut.io.out.ar.ready.peek().litToBoolean) {
                val m = (0 until 3).find(i =>
                    dut.io.masters(i).ar.ready.peek().litToBoolean).get
                arGrants = arGrants :+ m
                val a = ars(m).head
                ars(m) = ars(m).drop(1)
                for (i <- 0 to a.len) {
                    rQ = rQ :+ R(m, a.id, a.addr + i, i == a.len)
                    rBeats += 1
                }
            }
            while (awQ.nonEmpty && wQ.size >= awQ.head.len + 1) {
                val aw = awQ.head
                wQ.take(aw.len + 1).last.last shouldBe true
                bQ = bQ :+ B(aw.m, aw.id)
                awQ = awQ.drop(1)
                wQ = wQ.drop(aw.len + 1)
            }

            if (b.nonEmpty) {
                val routed = (0 until 3).filter(i =>
                    dut.io.masters(i).b.valid.peek().litToBoolean)
                routed.size shouldBe 1
                routed.head shouldBe b.get.m
                bRoutes = bRoutes :+ routed.head
                if (dut.io.out.b.ready.peek().litToBoolean) bQ = bQ.drop(1)
            }
            if (r.nonEmpty) {
                val routed = (0 until 3).filter(i =>
                    dut.io.masters(i).r.valid.peek().litToBoolean)
                routed.size shouldBe 1
                routed.head shouldBe r.get.m
                rRoutes = rRoutes :+ routed.head
                if (dut.io.out.r.ready.peek().litToBoolean) rQ = rQ.drop(1)
            }

            dut.clock.step()
        }

        def pending: Boolean = (0 until 3).exists(m =>
            aws(m).nonEmpty || ws(m).nonEmpty || ars(m).nonEmpty) ||
            awQ.nonEmpty || wQ.nonEmpty || bQ.nonEmpty || rQ.nonEmpty

        def drain(limit: Int = 200): Unit = {
            var guard = 0
            while (pending && guard < limit) {
                cycle()
                guard += 1
            }
            guard should be < limit
        }

        /** 一次写：AW 先摆上，再摆 len+1 拍 W。 */
        def write(m: Int, id: BigInt, addr: BigInt, len: Int = 0): Unit = {
            aws(m) = aws(m) :+ Aw(m, id, addr, len)
            for (i <- 0 to len) {
                ws(m) = ws(m) :+ W(m, addr + i, i == len)
            }
        }

        def read(m: Int, id: BigInt, addr: BigInt, len: Int = 0): Unit = {
            ars(m) = ars(m) :+ Ar(m, id, addr, len)
        }
    }

    behavior of "QueenMemArbiter"

    it should "give the poll/atomic master strict priority on both address channels" in {
        val cfg = QueenConfig()
        simulate(new QueenMemArbiter(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            for (n <- 0 until 4) {
                d.write(MEM, 0, 0x100 + 64 * n)
                d.write(GEMM, cfg.queueAxiId, 0x200 + 64 * n)
                d.write(DMA, cfg.queueAxiId, 0x300 + 64 * n)
                d.read(MEM, 0, 0x400 + 64 * n)
                d.read(GEMM, cfg.queueAxiId, 0x500 + 64 * n)
                d.read(DMA, cfg.queueAxiId, 0x600 + 64 * n)
            }
            d.drain()
            d.awGrants.take(4) shouldBe Vector.fill(4)(MEM)
            d.arGrants.take(4) shouldBe Vector.fill(4)(MEM)
            d.awGrants.size shouldBe 12
            d.arGrants.size shouldBe 12
            d.bRoutes.size shouldBe 12
            d.rRoutes.size shouldBe 12
        }
    }

    it should "round-robin between the two queues" in {
        val cfg = QueenConfig()
        simulate(new QueenMemArbiter(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            for (n <- 0 until 3) {
                d.write(GEMM, cfg.queueAxiId, 0x200 + 64 * n)
                d.write(DMA, cfg.queueAxiId, 0x300 + 64 * n)
                d.read(GEMM, cfg.queueAxiId, 0x500 + 64 * n)
                d.read(DMA, cfg.queueAxiId, 0x600 + 64 * n)
            }
            d.drain()
            d.awGrants shouldBe Vector(GEMM, DMA, GEMM, DMA, GEMM, DMA)
            d.arGrants shouldBe Vector(GEMM, DMA, GEMM, DMA, GEMM, DMA)
        }
    }

    it should "keep W in AW issue order across interleaved multi-beat writes" in {
        val cfg = QueenConfig()
        simulate(new QueenMemArbiter(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.write(MEM, 0, 0x100, len = 1)
            d.write(GEMM, cfg.queueAxiId, 0x200, len = 1)
            d.write(DMA, cfg.queueAxiId, 0x300, len = 1)
            d.write(MEM, 1, 0x400, len = 0)
            d.drain()
            d.awGrants shouldBe Vector(MEM, MEM, GEMM, DMA)
            d.wGrants shouldBe Vector(MEM, MEM, MEM, GEMM, GEMM, DMA, DMA)
            d.bRoutes shouldBe Vector(MEM, MEM, GEMM, DMA)
        }
    }

    it should "route a queue response back to its own master while the shared id is in use" in {
        val cfg = QueenConfig()
        simulate(new QueenMemArbiter(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.write(GEMM, cfg.queueAxiId, 0x200)
            d.write(DMA, cfg.queueAxiId, 0x300)
            d.read(GEMM, cfg.queueAxiId, 0x500)
            d.read(DMA, cfg.queueAxiId, 0x600)
            d.write(MEM, 0, 0x100)
            d.drain()
            d.bRoutes shouldBe Vector(MEM, GEMM, DMA)
            d.rRoutes shouldBe Vector(GEMM, DMA)
        }
    }

    it should "match a reference model under random traffic and backpressure" in {
        val cfg = QueenConfig()
        simulate(new QueenMemArbiter(cfg)) { dut =>
            val rng = new Random(777)
            val d = new Driver(dut, cfg)
            var n = 0
            for (_ <- 0 until 500) {
                if (rng.nextInt(3) != 0) {
                    val m = rng.nextInt(3)
                    val id = if (m == MEM) BigInt(rng.nextInt(cfg.memInflightDepth + 1))
                    else BigInt(cfg.queueAxiId)
                    if (rng.nextBoolean()) d.write(m, id, 0x1000 + 64 * n, rng.nextInt(2))
                    else d.read(m, id, 0x2000 + 64 * n, rng.nextInt(2))
                    n += 1
                }
                d.slaveReady = rng.nextInt(4) != 0
                d.cycle()
            }
            d.slaveReady = true
            d.drain()
            d.awGrants.size + d.arGrants.size shouldBe n
            d.bRoutes.size shouldBe d.awGrants.size
            d.rRoutes.size shouldBe d.rBeats
            // 轮询只保证两条队列交替，不保证严格相等。
            d.awGrants.count(_ == GEMM) should be > 0
            d.awGrants.count(_ == DMA) should be > 0
        }
    }
}
