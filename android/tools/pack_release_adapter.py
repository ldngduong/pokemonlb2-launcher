"""Build the fixed-format DraStic companion asset for an official ROM release."""

from argparse import ArgumentParser
from hashlib import file_digest
from pathlib import Path
import re
from struct import pack, unpack_from


def package(rom: Path, bundle: Path, output: Path) -> None:
    with rom.open("rb") as stream:
        rom_hash = file_digest(stream, "sha256").digest()
    patch = (bundle / "socket-adapter.lbd").read_bytes()
    if len(patch) < 78 or unpack_from(">4sQ32s", patch) != (b"LBD1", rom.stat().st_size, rom_hash):
        raise ValueError("Adapter must match the release ROM")

    first, second, lua_body = (bundle / "socket-adapter.lua").read_text(encoding="utf-8").split("\n", 2)
    reference = (Path(__file__).resolve().parents[1]
                 / "launcher/src/main/assets/drastic/socket-mailbox.lua").read_text(encoding="utf-8")
    if [line for line in lua_body.splitlines() if line.strip()] != [
            line for line in reference.splitlines() if line.strip()]:
        raise ValueError("Adapter requires a different mailbox script protocol")
    addresses = re.fullmatch(r"local magic, heartbeat, pointer = (0x[0-9a-f]+), (0x[0-9a-f]+), (0x[0-9a-f]+)", first)
    arena = re.fullmatch(r"local arena_limit = (0x[0-9a-f]+)", second)
    if addresses is None or arena is None:
        raise ValueError("Invalid mailbox addresses")
    magic, heartbeat, pointer = (int(value, 16) for value in addresses.groups())
    arena_address = int(arena[1], 16)
    if not (0x023A0000 <= magic <= 0x023DFFF4 and magic % 4 == 0 and heartbeat == magic + 4
            and pointer == magic + 8 and 0x02300000 <= arena_address <= magic and arena_address % 4 == 0):
        raise ValueError("Mailbox addresses outside the supported ROM layout")
    asset = pack(">4s4I", b"LBA1", magic, heartbeat, pointer, arena_address) + patch
    if len(asset) > 65536:
        raise ValueError("Adapter exceeds the launcher download limit")
    output.write_bytes(asset)


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    for name in ("rom", "bundle", "output"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    package(args.rom, args.bundle, args.output)
