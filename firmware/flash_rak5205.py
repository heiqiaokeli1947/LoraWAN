"""Write and verify a RAK5205 image using the STM32 ROM loader."""

import argparse
import functools
from operator import xor
from pathlib import Path
import struct

import serial

from backup_rak5205 import Bootloader, BootloaderError


FLASH = 0x08000000
EEPROM = 0x08080000
PAGE_SIZE = 256
CONFIG_OFFSET = 120 * 1024


def checksum(payload):
    return bytes([functools.reduce(xor, payload, 0)])


class Programmer(Bootloader):
    def sync(self):
        self.port.reset_input_buffer()
        self.port.write(b"\x7f")
        response = self.port.read(1)
        if not response:
            # A loader already unlocked by the backup is waiting for the
            # complement byte, so an invalid pair returns NACK and resyncs it.
            self.port.write(b"\x7f")
            response = self.port.read(1)
        if response not in (b"\x79", b"\x1f"):
            raise BootloaderError("No STM32 ROM handshake")
        self.command(0x00)
        commands = self.read(self.read(1)[0] + 1)[1:]
        self.ack()
        self.command(0x02)
        target = self.read(self.read(1)[0] + 1)
        self.ack()
        if target != bytes.fromhex("0429") or not {0x11, 0x31, 0x44}.issubset(commands):
            raise BootloaderError(f"Unexpected product ID or ROM commands: {target.hex()} {commands.hex()}")

    def erase_pages(self, start, count):
        self.command(0x44)
        payload = struct.pack(">H", count - 1) + b"".join(
            struct.pack(">H", page) for page in range(start, start + count))
        self.send(payload + checksum(payload))

    def write_block(self, address, data):
        self.command(0x31)
        address = struct.pack(">I", address)
        self.send(address + checksum(address))
        payload = bytes([len(data) - 1]) + data
        self.send(payload + checksum(payload))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("image", type=Path)
    parser.add_argument("backup", type=Path)
    parser.add_argument("--port", default="COM47", help="Serial port for the target board (default: COM47)")
    parser.add_argument("--write", action="store_true", help="Erase image pages and program after preflight")
    parser.add_argument("--require-empty-orchard-eeprom", action="store_true",
                        help="Verify the first orchard installation has blank EEPROM state and queue regions")
    args = parser.parse_args()
    image = args.image.read_bytes()
    original = (args.backup / "flash.bin").read_bytes()
    eeprom = (args.backup / "data-eeprom.bin").read_bytes()
    stack, reset = struct.unpack_from("<II", image)
    if not (len(original) == 131072 and len(eeprom) == 4096
            and 8 < len(image) <= CONFIG_OFFSET and stack == 0x20004000
            and reset & 1 and FLASH <= reset < FLASH + len(image)):
        parser.exit(1, "Invalid backup or image layout\n")
    if args.require_empty_orchard_eeprom and (any(eeprom[0x400:0x800]) or any(eeprom[0xa00:0xf00])):
        parser.exit(1, "Orchard EEPROM area is occupied; do not overwrite it before identifying the existing data\n")
    padded = image + bytes(-len(image) % 4)
    pages = (len(padded) + PAGE_SIZE - 1) // PAGE_SIZE
    try:
        with serial.Serial(args.port, 115200, parity=serial.PARITY_EVEN, timeout=3,
                           write_timeout=3) as port:
            loader = Programmer(port)
            loader.sync()
            if loader.read_region(FLASH, len(original)) != original:
                raise BootloaderError("Current Flash does not match the verified original backup")
            if loader.read_region(EEPROM, len(eeprom)) != eeprom:
                raise BootloaderError("Current EEPROM does not match the verified original backup")
            print(f"Original Flash and EEPROM verified. Image uses {pages} pages.", flush=True)
            if not args.write:
                return
            for first in range(0, pages, 32):
                loader.erase_pages(first, min(32, pages - first))
            print("Image pages erased", flush=True)
            for offset in range(0, len(padded), PAGE_SIZE):
                loader.write_block(FLASH + offset, padded[offset:offset + PAGE_SIZE])
            print("Image programmed, verifying readback", flush=True)
            if loader.read_region(FLASH, len(padded)) != padded:
                raise BootloaderError("Readback differs from the written image")
            tail = pages * PAGE_SIZE
            if loader.read_region(FLASH + tail, len(original) - tail) != original[tail:]:
                raise BootloaderError("Flash outside the programmed pages differs from the backup")
            if loader.read_region(EEPROM, len(eeprom)) != eeprom:
                raise BootloaderError("EEPROM differs from the backup")
            print("Image and preserved Flash/EEPROM verified; target remains in ROM boot mode")
    except (BootloaderError, serial.SerialException) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
