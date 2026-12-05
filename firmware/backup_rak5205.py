"""Read the RAK5205 STM32 ROM loader. This utility has no erase/write commands."""

import argparse
import hashlib
from pathlib import Path
import struct

import serial


class BootloaderError(RuntimeError):
    pass


class Bootloader:
    def __init__(self, port):
        self.port = port

    def read(self, count):
        data = self.port.read(count)
        if len(data) != count:
            raise BootloaderError("No complete response from the STM32 ROM loader")
        return data

    def ack(self):
        reply = self.read(1)
        if reply != b"\x79":
            raise BootloaderError(f"Expected STM32 ROM ACK; received 0x{reply.hex()}")

    def send(self, payload):
        self.port.write(payload)
        self.ack()

    def command(self, code):
        self.send(bytes([code, code ^ 0xFF]))

    def identify(self):
        self.port.reset_input_buffer()
        self.send(b"\x7f")
        self.command(0x00)
        commands = self.read(self.read(1)[0] + 1)
        self.ack()
        if 0x02 not in commands[1:] or 0x11 not in commands[1:]:
            raise BootloaderError("ROM loader does not advertise Get ID and Read Memory")
        self.command(0x02)
        chip_id = self.read(self.read(1)[0] + 1)
        self.ack()
        return commands[0], chip_id

    def read_region(self, start, size):
        result = bytearray()
        for offset in range(0, size, 256):
            address = struct.pack(">I", start + offset)
            checksum = address[0] ^ address[1] ^ address[2] ^ address[3]
            length = min(256, size - offset) - 1
            self.command(0x11)
            self.send(address + bytes([checksum]))
            self.send(bytes([length, length ^ 0xFF]))
            result.extend(self.read(length + 1))
        return bytes(result)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("port")
    parser.add_argument("--output", type=Path, help="New private backup directory; omit for identification only")
    args = parser.parse_args()
    try:
        with serial.Serial(args.port, 115200, parity=serial.PARITY_EVEN, timeout=2,
                           write_timeout=2) as port:
            loader = Bootloader(port)
            version, chip_id = loader.identify()
            print(f"STM32 ROM version 0x{version:02x}, product ID 0x{chip_id.hex()}", flush=True)
            if args.output is None:
                return
            args.output.mkdir(parents=True, exist_ok=False)
            for name, address, size in [
                ("flash", 0x08000000, 128 * 1024),
                ("data-eeprom", 0x08080000, 4 * 1024),
            ]:
                image = loader.read_region(address, size)
                if image != loader.read_region(address, size):
                    raise BootloaderError(f"{name} differs between the two reads")
                path = args.output / (name + ".bin")
                with path.open("xb") as destination:
                    destination.write(image)
                print(f"{name}: {len(image)} bytes verified, SHA-256 {hashlib.sha256(image).hexdigest()}",
                      flush=True)
    except (BootloaderError, serial.SerialException) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
