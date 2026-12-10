import chisel3._
import chisel3.util._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class QueenEventSlaveSpec extends AnyFlatSpec with Matchers with ChiselSim {
    implicit val plainVerilator: HasSimulator = HasSimulator.simulators.verilator(
        verilatorSettings = svsim.verilator.Backend.CompilationSettings.default
    )

    private val cfg = QueenConfig()

    private class Driver(dut: QueenEventSlave) {
        private var errs = Vector.empty[(BigInt, Boolean)]
        private var sets = Vector.empty[(Int, BigInt)]

        dut.io.apb.PADDR.poke(0.U)
        dut.io.apb.PSEL.poke(0.U)
        dut.io.apb.PENABLE.poke(false.B)
        dut.io.apb.PWRITE.poke(false.B)
        dut.io.apb.PSTRB.poke(0xf.U)
        dut.io.apb.PPROT.poke(0.U)
        dut.io.apb.PWDATA.poke(0.U)
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        def slverr: Vector[(BigInt, Boolean)] = errs
        def setEvents: Vector[(Int, BigInt)] = sets

        /** APB setup + access 两拍；返回 access 相位的 PSLVERR。 */
        def transfer(addr: BigInt, write: Boolean, data: BigInt = 0, strb: Int = 0xf): Boolean = {
            dut.io.apb.PADDR.poke(addr.U)
            dut.io.apb.PWRITE.poke(write.B)
            dut.io.apb.PWDATA.poke(data.U)
            dut.io.apb.PSTRB.poke(strb.U)
            dut.io.apb.PSEL.poke(1.U)
            dut.io.apb.PENABLE.poke(false.B)
            dut.io.set.valid.expect(false.B)
            dut.clock.step()

            dut.io.apb.PENABLE.poke(true.B)
            dut.io.apb.PREADY.expect(true.B)
            dut.io.apb.PRDATA.expect(0.U)
            val err = dut.io.apb.PSLVERR.get.peek().litToBoolean
            val fire = dut.io.set.valid.peek().litToBoolean
            val group = dut.io.set.bits.group.peek().litValue.toInt
            val mask = dut.io.set.bits.mask.peek().litValue
            if (fire) sets = sets :+ ((group, mask))
            errs = errs :+ ((addr, err))
            dut.clock.step()

            dut.io.apb.PSEL.poke(0.U)
            dut.io.apb.PENABLE.poke(false.B)
            err
        }
    }

    behavior of "QueenEventSlave"

    it should "set bits in the decoded event group on an access-phase write" in {
        simulate(new QueenEventSlave(cfg)) { dut =>
            val d = new Driver(dut)
            d.transfer(0x40, write = true, data = 0x1) shouldBe false
            d.transfer(0x4f, write = true, data = 0x80) shouldBe false
            d.transfer(0x5f, write = true, data = BigInt("ffffffff", 16)) shouldBe false
            d.setEvents shouldBe Vector((0, BigInt(0x1)), (15, BigInt(0x80)),
                (31, BigInt("ffffffff", 16)))
        }
    }

    it should "leave bits outside PSTRB untouched and accept an all-zero write" in {
        simulate(new QueenEventSlave(cfg)) { dut =>
            val d = new Driver(dut)
            d.transfer(0x52, write = true, data = BigInt("aabbccdd", 16), strb = 0x1) shouldBe false
            d.transfer(0x52, write = true, data = BigInt("aabbccdd", 16), strb = 0x4) shouldBe false
            d.transfer(0x52, write = true, data = BigInt("aabbccdd", 16), strb = 0x0) shouldBe false
            d.setEvents shouldBe Vector((18, BigInt(0xdd)), (18, BigInt("00bb0000", 16)),
                (18, BigInt(0)))
        }
    }

    it should "reject reads and writes outside the event window without side effects" in {
        simulate(new QueenEventSlave(cfg)) { dut =>
            val d = new Driver(dut)
            d.transfer(0x40, write = false) shouldBe true
            d.transfer(0x5f, write = false, data = 0xff) shouldBe true
            d.transfer(0x00, write = true, data = 0xff) shouldBe true
            d.transfer(0x3f, write = true, data = 0xff) shouldBe true
            d.transfer(0x60, write = true, data = 0xff) shouldBe true
            d.transfer(0x6c, write = true, data = 0xff) shouldBe true
            d.setEvents shouldBe empty
        }
    }

    it should "not fire a set in the setup phase alone" in {
        simulate(new QueenEventSlave(cfg)) { dut =>
            val d = new Driver(dut)
            dut.io.apb.PADDR.poke(0x41.U)
            dut.io.apb.PWRITE.poke(true.B)
            dut.io.apb.PWDATA.poke(0x7.U)
            dut.io.apb.PSEL.poke(1.U)
            dut.io.apb.PENABLE.poke(false.B)
            dut.clock.step()
            dut.io.set.valid.expect(false.B)
            dut.io.apb.PENABLE.poke(true.B)
            dut.io.set.valid.expect(true.B)
            dut.io.set.bits.group.expect(1.U)
            dut.io.set.bits.mask.expect(0x7.U)
            d.setEvents shouldBe empty
        }
    }
}
