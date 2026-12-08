import chisel3._
import chisel3.simulator.scalatest._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** WorkerBee APB3 32-bit 早期调试访问口（裁定 R-A 本地 Apb3 / R-B Queen 优先 /
  *   R-C WRITE1+READ+RUN / R-D 统一 PSLVERR / R-E 执行期可读写 shadow）。
  *
  * APB 字节地址 = 寄存器索引<<2；写 0xFFC = RUN（swTag=PWDATA）。覆盖读写回环、
  *   非法/非对齐错误、Queen 优先仲裁、APB RUN 启动、执行期 shadow 访问与跨口共享 bank。
  */
class WorkerBeeApbDebugSpec extends AnyFlatSpec with Matchers with ChiselSim with WbStatusPollApi {
  import WbSimCommon._

  private val cfg = WorkerBeeConfig(cW = 40, aBufferDepth = 256,
    bBufferDepth = 256, cBufferDepth = 256, scaleBufferDepth = 64)

  private def initDut(dut: WorkerBee): Unit = {
    Seq(dut.io.dmaA, dut.io.dmaB, dut.io.dmaScaleA.get, dut.io.dmaScaleB.get).foreach { p =>
      p.req.ready.poke(true.B); p.rsp.valid.poke(false.B)
      p.rsp.payload.data.poke(0.U); p.rsp.payload.err.poke(false.B)
    }
    Seq(dut.io.dmaC, dut.io.dmaCScale.get).foreach { p =>
      p.req.ready.poke(true.B); p.rsp.valid.poke(false.B); p.rsp.payload.err.poke(false.B)
    }
    dut.io.resp.ready.poke(true.B)
    dut.io.flushReq.poke(false.B)
    dut.io.cmd.valid.poke(false.B); dut.io.cmd.bits.foreach(_.valid.poke(false.B))
    dut.io.apb.PSEL.poke(false.B); dut.io.apb.PENABLE.poke(false.B)
    dut.io.apb.PWRITE.poke(false.B); dut.io.apb.PADDR.poke(0.U); dut.io.apb.PWDATA.poke(0.U)
    dut.reset.poke(true.B); dut.clock.step(3); dut.reset.poke(false.B); dut.clock.step(2)
  }

  /** APB 事务：SETUP→ACCESS→等 PREADY，返回 (PRDATA, PSLVERR)。 */
  private def apbXfer(dut: WorkerBee, addr: Int, write: Boolean,
                      data: BigInt = 0, maxWait: Int = 200): (BigInt, Boolean) = {
    dut.io.apb.PSEL.poke(true.B); dut.io.apb.PENABLE.poke(false.B)
    dut.io.apb.PWRITE.poke(write.B); dut.io.apb.PADDR.poke(addr.U); dut.io.apb.PWDATA.poke(data.U)
    dut.clock.step()
    dut.io.apb.PENABLE.poke(true.B)
    var i = 0
    while (i < maxWait && !dut.io.apb.PREADY.peek().litToBoolean) { dut.clock.step(); i += 1 }
    assert(dut.io.apb.PREADY.peek().litToBoolean, "APB transfer timeout")
    val err = dut.io.apb.PSLVERR.peek().litToBoolean
    val rd = dut.io.apb.PRDATA.peek().litValue
    dut.clock.step()
    dut.io.apb.PSEL.poke(false.B); dut.io.apb.PENABLE.poke(false.B)
    (rd, err)
  }

  private def apbWr(dut: WorkerBee, idx: Int, data: BigInt): Boolean =
    apbXfer(dut, idx << 2, write = true, data = data)._2
  private def apbRd(dut: WorkerBee, idx: Int): (BigInt, Boolean) =
    apbXfer(dut, idx << 2, write = false)
  private def qWr(dut: WorkerBee, a: Int, d: BigInt): Unit =
    transactReg(dut.clock, dut.io.cmd, dut.io.resp, QueenNativeOp.WRITE1, a, d0 = d)
  private def qRd(dut: WorkerBee, a: Int): BigInt =
    readRegister(dut.clock, dut.io.cmd, dut.io.resp, a)

  private def writeStallConfig(dut: WorkerBee): Unit = {
    qWr(dut, M_REG_ADDR, 1); qWr(dut, NK_REG_ADDR, (BigInt(32) << 16) | 16)
    qWr(dut, A_REG_ADDR, 0x10000); qWr(dut, B_REG_ADDR, 0x20000)
    qWr(dut, C_REG_ADDR, 0x30000)
    qWr(dut, CONTROL_REG_ADDR,
      BigInt(DataFormat.INT8.litValue.toInt) | (BigInt(DataFormat.INT8.litValue.toInt) << 4) |
        (BigInt(DataFormat.INT8.litValue.toInt) << 8))
  }

  behavior of "WorkerBee APB3 debug port"

  it should "write and read back a config register over APB" in {
    simulate(new WorkerBee(cfg)) { dut =>
      initDut(dut)
      apbWr(dut, M_REG_ADDR, 0x5) should be(false)
      val (rd, err) = apbRd(dut, M_REG_ADDR)
      err should be(false); rd should be(BigInt(0x5))
    }
  }

  it should "read the status register over APB after reset" in {
    simulate(new WorkerBee(cfg)) { dut =>
      initDut(dut)
      val (rd, err) = apbRd(dut, STATUS_REG_ADDR)
      err should be(false)
      decodeStatus(rd).inFlight should be(false)
    }
  }

  it should "share the register bank between APB and Queen ports" in {
    simulate(new WorkerBee(cfg)) { dut =>
      initDut(dut)
      apbWr(dut, CONTROL_REG_ADDR, 0x1234) should be(false)
      qRd(dut, CONTROL_REG_ADDR) should be(BigInt(0x1234))
      qWr(dut, M_REG_ADDR, 0x7)
      apbRd(dut, M_REG_ADDR)._1 should be(BigInt(0x7))
    }
  }

  it should "raise PSLVERR on illegal write and illegal read" in {
    simulate(new WorkerBee(cfg)) { dut =>
      initDut(dut)
      apbWr(dut, STATUS_REG_ADDR, 0x1) should be(true)   // 只读寄存器写
      val (rd, err) = apbRd(dut, 0x300)                  // 保留索引读
      err should be(true); rd should be(BigInt(0))
    }
  }

  it should "raise PSLVERR on non-word-aligned address" in {
    simulate(new WorkerBee(cfg)) { dut =>
      initDut(dut)
      apbXfer(dut, (M_REG_ADDR << 2) | 1, write = true, data = 0x1)._2 should be(true)
      apbXfer(dut, (M_REG_ADDR << 2) | 2, write = false)._2 should be(true)
    }
  }

  it should "give Queen priority and hold APB PREADY low while Queen is valid" in {
    simulate(new WorkerBee(cfg)) { dut =>
      initDut(dut)
      pokeRegCommand(dut.io.cmd, QueenNativeOp.WRITE1, M_REG_ADDR, d0 = 1)
      dut.io.apb.PSEL.poke(true.B); dut.io.apb.PENABLE.poke(false.B)
      dut.io.apb.PWRITE.poke(true.B); dut.io.apb.PADDR.poke((M_REG_ADDR << 2).U)
      dut.io.apb.PWDATA.poke(2.U)
      dut.clock.step()
      dut.io.apb.PENABLE.poke(true.B)
      for (_ <- 0 until 4) {
        dut.io.apb.PREADY.expect(false.B)   // Queen 持续 valid ⟹ APB 让路等待
        dut.clock.step()
      }
      dut.io.cmd.valid.poke(false.B); dut.io.cmd.bits.foreach(_.valid.poke(false.B))
      var i = 0
      while (i < 50 && !dut.io.apb.PREADY.peek().litToBoolean) { dut.clock.step(); i += 1 }
      dut.io.apb.PREADY.expect(true.B)
      dut.io.apb.PSLVERR.expect(false.B)
      dut.clock.step()
      dut.io.apb.PSEL.poke(false.B); dut.io.apb.PENABLE.poke(false.B)
      apbRd(dut, M_REG_ADDR)._1 should be(BigInt(2))   // APB 最终写入生效
    }
  }

  it should "launch a task via APB RUN alias address 0xFFC" in {
    simulate(new WorkerBee(cfg)) { dut =>
      initDut(dut)
      writeStallConfig(dut)
      prepareStart(dut.clock, dut.io.cmd, dut.io.resp)
      apbXfer(dut, 0xFFC, write = true, data = 0x55)._2 should be(false)  // RUN swTag=0x55
      dut.clock.step(5)
      decodeStatus(qRd(dut, STATUS_REG_ADDR)).inFlight should be(true)
      dut.io.deviceIdle.expect(false.B)
    }
  }

  it should "allow APB shadow read/write while a task is executing" in {
    simulate(new WorkerBee(cfg)) { dut =>
      initDut(dut)
      writeStallConfig(dut)
      prepareStart(dut.clock, dut.io.cmd, dut.io.resp)
      launchStart(dut.clock, dut.io.cmd)
      dut.clock.step(5)
      dut.io.deviceIdle.expect(false.B)
      apbWr(dut, M_REG_ADDR, 0x9) should be(false)   // 执行期写 shadow 合法
      apbRd(dut, M_REG_ADDR)._1 should be(BigInt(0x9))
    }
  }
}