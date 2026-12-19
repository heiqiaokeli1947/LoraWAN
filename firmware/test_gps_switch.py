"""Exercise the linked RAK5205-L image on an emulated Cortex-M3 (unicorn, pyelftools)."""
import os
from pathlib import Path
import struct
import unittest

from elftools.elf.elffile import ELFFile
from unicorn import Uc, UC_ARCH_ARM, UC_HOOK_CODE, UC_MODE_MCLASS, UC_MODE_THUMB
from unicorn.arm_const import (UC_ARM_REG_LR, UC_ARM_REG_PC, UC_ARM_REG_R0,
                               UC_ARM_REG_R1, UC_ARM_REG_R2, UC_ARM_REG_SP)


IMAGE = Path(os.getenv("GPS_TEST_ELF", Path(__file__).parent / "build/orchard-idle/rak5205-lf.elf"))
FLASH, RAM, RETURN = 0x08000000, 0x20000000, 0x0801fff0
QUERY = bytes.fromhex("0100 12345678")
OFF = bytes.fromhex("0102 12345678 00")
ON = bytes.fromhex("0102 12345678 01")


class Node:
    def __init__(self):
        cpu = self.cpu = Uc(UC_ARCH_ARM, UC_MODE_MCLASS | UC_MODE_THUMB)
        for addr, size in [(FLASH, 0x20000), (RAM, 0x4000), (0x40000000, 0x30000), (0xe000e000, 0x2000)]:
            cpu.mem_map(addr, size)
        cpu.mem_map(0x08080000, 4096)
        with IMAGE.open("rb") as f:
            elf = ELFFile(f)
            self.sym = {s.name: s["st_value"] for s in elf.get_section_by_name(".symtab").iter_symbols()}
            for segment in elf.iter_segments():
                if segment["p_type"] == "PT_LOAD" and segment["p_filesz"]:
                    cpu.mem_write(segment["p_vaddr"], segment.data())
        self.motion = self.flash_fault = False
        self.writes = 0
        self.power = []
        self.radio = []
        self.now = 1000
        self.timers = set()
        # Replace peripheral boundaries only. Execute the actual scheduler, Flash
        # partition selection, CRC, config parser, sampling and packet assembly.
        for name in ("TimerLowPowerHandler", "TimerGetCurrentTime", "TimerStart", "TimerStop",
                     "GpioMcuWrite", "UartMcuConfig", "Lis3dhGetIntState", "Lis3dh_IntEventClear",
                     "LIS3DH_SetInt1Duration", "write_data", "LoRaMacQueryTxPossible",
                     "LoRaMacMcpsRequest", "BME680_read", "BoardBatteryMeasureVolage",
                     "Hdc1080Read", "Bh1750Read", "DelayMs", "e_printf"):
            addr = self.sym[name] & ~1
            cpu.hook_add(UC_HOOK_CODE, self.peripheral, name, addr, addr)
        addr = self.sym["HAL_FLASHEx_DATAEEPROM_Program"] & ~1
        cpu.hook_add(UC_HOOK_CODE, self.peripheral, "HAL_FLASHEx_DATAEEPROM_Program", addr, addr)
        # Existing orchard Flash layout (0x560 bytes), 60 s reporting and 50 s timeout.
        config = self.sym["g_lora_config"]
        cpu.mem_write(config + 1, b"CN470\0")
        cpu.mem_write(config + 0x554, struct.pack("<II", 60, 50))
        assert self.call("write_partition", 0, config, 0x560) == 0
        self.call("GpsInit")

    def peripheral(self, cpu, address, size, name):
        a, b, c = [cpu.reg_read(r) for r in (UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2)]
        result = 0
        if name == "HAL_FLASHEx_DATAEEPROM_Program":
            cpu.mem_write(b, struct.pack("<I", c))
        elif name == "write_data":
            self.writes += 1
            if not self.flash_fault:
                cpu.mem_write(a, bytes(cpu.mem_read(b, c)))
        elif name == "GpioMcuWrite" and a == self.sym["GpsPowerEn"]:
            self.power.append(b)
        elif name == "LoRaMacMcpsRequest":
            port, buf, length = struct.unpack("<B3xIH", cpu.mem_read(a + 4, 10))
            self.radio.append((port, bytes(cpu.mem_read(buf, length))))
        elif name == "TimerStart":
            self.timers.add(a)
        elif name == "TimerStop":
            self.timers.discard(a)
        elif name == "TimerGetCurrentTime":
            result = self.now
        elif name == "Lis3dhGetIntState":
            result = int(self.motion)
        elif name == "BoardBatteryMeasureVolage":
            result = 3800
        cpu.reg_write(UC_ARM_REG_R0, result)
        cpu.reg_write(UC_ARM_REG_PC, cpu.reg_read(UC_ARM_REG_LR))

    def call(self, name, *args):
        cpu = self.cpu
        cpu.reg_write(UC_ARM_REG_SP, RAM + 0x4000)
        cpu.reg_write(UC_ARM_REG_LR, RETURN | 1)
        for reg, value in zip((UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2), args):
            cpu.reg_write(reg, value)
        cpu.emu_start(self.sym[name] | 1, RETURN, count=500000)
        assert cpu.reg_read(UC_ARM_REG_PC) == RETURN, name
        return cpu.reg_read(UC_ARM_REG_R0)

    def put(self, name, data):
        self.cpu.mem_write(self.sym[name], data)

    def cycle(self, state=4):
        self.put("DeviceState", struct.pack("<I", state))
        self.put("NextTx", b"\x01")
        self.put("auxiliary_in_flight", b"\x00")
        self.put("LoraSendWait", b"\x00")
        self.call("LoRaWAN_loop")

    def command(self, payload):
        self.put("remote_request", payload)
        self.put("remote_request_size", bytes([len(payload)]))
        self.radio.clear()
        self.cycle()
        assert len(self.radio) == 1 and self.radio[0][0] == 20, self.radio
        return self.radio[0][1]


class GpsSwitchTest(unittest.TestCase):
    def setUp(self):
        self.node = Node()

    def test_boot_waits_for_first_sample_and_old_config_defaults_to_enabled(self):
        n = self.node
        self.assertNotIn(1, n.power)
        self.assertEqual(n.command(QUERY), bytes.fromhex("0100 12345678 003c 0032 01"))
        n.cycle(2)
        self.assertEqual(n.power[-1], 1)

    def test_off_cancels_acquisition_motion_timer_and_pending_position_but_not_samples(self):
        n = self.node
        n.cycle(2)
        n.put("gps_frame_size", b"\x0b")
        n.motion = True
        self.assertEqual(n.command(OFF), bytes.fromhex("0100 12345678 003c 0032 00"))
        self.assertEqual(n.power[-1], 0)
        self.assertNotIn(n.sym["gps_schedule"], n.timers)
        n.power.clear()
        n.radio.clear()
        n.call("GpsScheduleEvent")
        n.cycle()
        n.cycle(2)
        self.assertEqual([port for port, frame in n.radio], [5])
        self.assertIn(bytes.fromhex("0702017c"), n.radio[0][1])
        self.assertNotIn(1, n.power)
        self.assertEqual(n.command(ON), bytes.fromhex("0100 12345678 003c 0032 01"))
        self.assertEqual(n.power[-1], 1)
        self.assertIn(n.sym["gps_schedule"], n.timers)

    def test_persistence_legacy_timing_and_no_flash_write_on_duplicate(self):
        n = self.node
        n.command(OFF)
        writes = n.writes
        n.command(OFF)
        self.assertEqual(n.writes, writes)
        n.put("g_lora_config", bytes(0x560))
        n.call("rw_ReadUsrConfig")
        self.assertEqual(n.command(QUERY), bytes.fromhex("0100 12345678 003c 0032 00"))
        n.motion = True
        n.cycle(2)
        self.assertNotIn(1, n.power)
        self.assertNotIn(n.sym["gps_schedule"], n.timers)
        self.assertEqual(n.command(bytes.fromhex("0101 12345678 0078 001e")),
                         bytes.fromhex("0100 12345678 0078 001e 00"))

    def test_first_fix_timeout_and_reenable_during_idle(self):
        n = self.node
        n.cycle(2)
        self.assertEqual(n.power[-1], 1)
        n.now += 50000
        n.call("GpsScheduleEvent")
        n.cycle()
        self.assertEqual(n.power[-1], 0)
        self.assertIn(n.sym["gps_schedule"], n.timers)
        n.command(OFF)
        self.assertNotIn(n.sym["gps_schedule"], n.timers)
        n.command(ON)
        self.assertEqual(n.power[-1], 1)
        self.assertIn(n.sym["gps_schedule"], n.timers)

    def test_invalid_and_write_error_leave_current_mode_unchanged(self):
        n = self.node
        for payload in (OFF[:-1], OFF + b"\x01", OFF[:-1] + b"\x02"):
            self.assertEqual(n.command(payload), bytes.fromhex("0101 12345678 003c 0032 01"))
        n.flash_fault = True
        self.assertEqual(n.command(OFF), bytes.fromhex("0102 12345678 003c 0032 01"))
        self.assertEqual(n.command(QUERY), bytes.fromhex("0100 12345678 003c 0032 01"))

    def queue_cycle(self):
        n = self.node
        n.radio.clear()
        n.cycle(2)
        n.cycle()
        return [int.from_bytes(data[2:6], "big") for port, data in n.radio if port == 22 and not data[1] & 2]

    def test_retry_age_backoff_and_full_queue(self):
        n = self.node
        n.call("SampleQueueInit")
        n.command(OFF)
        sent = [(i, ids) for i in range(1, 81) if (ids := self.queue_cycle())]
        self.assertEqual(sent, [(i, [1]) for i in (4, 9, 19, 39, 79)])

    def test_recovery_then_normal_rate(self):
        n = self.node
        n.call("SampleQueueInit")
        n.command(OFF)
        for _ in range(9):
            self.queue_cycle()
        n.call("SampleQueueAck", 1)
        sent = []
        for i in range(10, 22):
            for seq in self.queue_cycle():
                sent.append((i, seq))
                n.call("SampleQueueAck", seq)
            n.call("SampleQueueAck", i)
        self.assertEqual(sent, [(11, 2), (13, 3), (15, 4), (20, 5)])

    def test_recovery_pressure_and_ack(self):
        n = self.node
        n.call("SampleQueueInit")
        n.command(OFF)
        for _ in range(24):
            self.queue_cycle()
        n.call("SampleQueueAck", 1)
        self.assertEqual(self.queue_cycle(), [2])
        n.call("SampleQueueAck", 2)
        self.assertEqual(self.queue_cycle(), [3])
        for i in range(3, 27):
            n.call("SampleQueueAck", i)
        for i in range(27, 36):
            self.assertEqual(self.queue_cycle(), [])
            n.call("SampleQueueAck", i)

    def restart(self, power):
        old = self.node
        n = self.node = Node()
        n.cpu.mem_write(0x08080000, bytes(old.cpu.mem_read(0x08080000, 4096)))
        n.call("SampleQueueInit")
        n.call("NodeRuntimeInit", power)
        return n

    def test_runtime_restore_after_ack_and_power_cycle(self):
        n = self.restart(1)
        n.command(OFF)
        n.now += 123000
        self.queue_cycle()
        n.call("SampleQueueAck", 1)
        n = self.restart(1)
        self.assertEqual(n.call("NodeRuntimeSeconds"), 123)
        self.assertEqual(n.call("NodePowerCount"), 2)
        self.assertEqual(n.call("NodeSessionSeconds"), 0)
        self.assertEqual(self.restart(0).call("NodeRuntimeSeconds"), 123)

    def test_runtime_reset_and_corruption(self):
        n = self.restart(1)
        n.command(OFF)
        n.now += 300000
        self.queue_cycle()
        self.assertEqual(n.call("NodeSetStats", 0, 0, 1), 1)
        n = self.restart(0)
        self.assertEqual(n.call("NodeRuntimeSeconds"), 0)
        n.command(OFF)
        for _ in range(2):
            n.now += 60000
            self.queue_cycle()
        n.cpu.mem_write(0x08080600 + 3 * 64 + 56, bytes(4))
        self.assertEqual(self.restart(0).call("NodeRuntimeSeconds"), 60)

    def test_checkpoint_survives_stale_full_cache(self):
        n = self.restart(1)
        n.command(OFF)
        for _ in range(28):
            n.now += 10000
            self.queue_cycle()
        n.now += 625000
        self.queue_cycle()
        self.assertEqual(self.restart(0).call("NodeRuntimeSeconds"), 905)

    def test_idle_during_radio_guard_but_not_send_or_serial_backlog(self):
        n = self.node
        slept = []
        def sleep(cpu, address, size, unused):
            slept.append(1)
            cpu.reg_write(UC_ARM_REG_PC, cpu.reg_read(UC_ARM_REG_LR))
        addr = n.sym["HAL_PWR_EnterSLEEPMode"] & ~1
        n.cpu.hook_add(UC_HOOK_CODE, sleep, None, addr, addr)
        n.put("DeviceState", struct.pack("<I", 2))
        n.call("IdleUntilInterrupt")
        self.assertEqual(slept, [])
        n.put("DeviceState", struct.pack("<I", 4))
        n.put("LoraSendWait", b"\x01")
        n.call("IdleUntilInterrupt")
        self.assertEqual(slept, [1])
        def buffered(cpu, address, size, unused):
            cpu.reg_write(UC_ARM_REG_R0, 0)
            cpu.reg_write(UC_ARM_REG_PC, cpu.reg_read(UC_ARM_REG_LR))
        addr = n.sym["IsFifoEmpty"] & ~1
        n.cpu.hook_add(UC_HOOK_CODE, buffered, None, addr, addr)
        n.call("IdleUntilInterrupt")
        self.assertEqual(slept, [1])

    def test_at_switch_matches_radio_config(self):
        n = self.node
        buf = RAM + 0x3200
        n.cpu.mem_write(buf, b"gps_enabled:0\0")
        self.assertEqual(n.call("write_config", buf), 0)
        self.assertEqual(n.command(QUERY)[-1], 0)
        n.cpu.mem_write(buf, b"gps_enabled:2\0")
        self.assertNotEqual(n.call("write_config", buf), 0)
        n.command(ON)
        n.cpu.mem_write(buf, b"gps_enabled\0")
        self.assertEqual(n.call("read_config", buf, buf + 64), 1)
        result, = struct.unpack("<I", n.cpu.mem_read(buf + 64, 4))
        self.assertEqual(n.cpu.mem_read(result, 1), b"1")


if __name__ == "__main__":
    unittest.main()
