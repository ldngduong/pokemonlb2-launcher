"""Package the ROM socket adapter without distributing an extra copy of the ROM."""

from argparse import ArgumentParser
from hashlib import sha256
from itertools import groupby
from pathlib import Path
from shutil import copyfile
from struct import pack


def package(source: Path, adapted: Path, script: Path, output: Path):
    if source.stat().st_size != adapted.stat().st_size:
        raise ValueError("Adapter must preserve ROM size")

    original_hash, adapted_hash = sha256(), sha256()
    changes = []
    offset = 0
    with source.open("rb") as original, adapted.open("rb") as patched:
        while block := original.read(1024 * 1024):
            other = patched.read(len(block))
            original_hash.update(block)
            adapted_hash.update(other)
            if block != other:
                different = (i for i, (a, b) in enumerate(zip(block, other, strict=True)) if a != b)
                for _, group in groupby(enumerate(different), lambda pair: pair[1] - pair[0]):
                    matches = list(group)
                    first, last = matches[0][1], matches[-1][1] + 1
                    for start in range(first, last, 65535):
                        changes.append((offset + start, other[start:min(start + 65535, last)]))
            offset += len(block)
    if not changes:
        raise ValueError("ROMs are identical")

    folder = output / original_hash.hexdigest()
    folder.mkdir(parents=True, exist_ok=True)
    with (folder / "socket-adapter.lbd").open("wb") as archive:
        archive.write(pack(">4sQ32s32sH", b"LBD1", offset, original_hash.digest(), adapted_hash.digest(), len(changes)))
        for position, data in changes:
            archive.write(pack(">QH", position, len(data)))
            archive.write(data)
    copyfile(script, folder / "socket-adapter.lua")
    print(folder)


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    for name in ("source", "adapted", "script", "output"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    package(args.source, args.adapted, args.script, args.output)
