"""Bounded xdelta3 profile for ROM OTA. Only writes staging files."""
import hashlib
import json
import os
import tempfile
import zlib
from pathlib import Path

from launcher_language import tr

PATCH = "PokemonLegendBlack2.xdelta"
MANIFEST = "rom-update.json"
LIMIT = 32 << 20


def check(ok):
    if not ok:
        raise ValueError(tr("Dữ liệu cập nhật không hợp lệ."))


def sha(path, cancelled=lambda: False):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(262144), b""):
            if cancelled():
                raise InterruptedError()
            h.update(chunk)
    return h.hexdigest()


class Cursor:
    def __init__(self, data):
        self.data = data
        self.pos = 0

    def take(self, n):
        p = self.pos
        self.pos += n
        check(self.pos <= len(self.data))
        return self.data[p:self.pos]

    def byte(self):
        return self.take(1)[0]

    def number(self):
        n = 0
        for _ in range(5):
            b = self.byte()
            n = n * 128 + (b & 127)
            if b < 128:
                check(n <= 0x7fffffff)
                return n
        raise ValueError("VCDIFF integer overflow")

    def done(self):
        return self.pos == len(self.data)


def decode(source, patch, dest, size, cancelled=lambda: False):
    check(0 < patch.stat().st_size <= LIMIT)
    p = Cursor(patch.read_bytes())
    check(p.take(5) == bytes.fromhex("d6c3c40000"))
    total = 0
    with source.open("rb") as src, dest.open("wb") as out:
        while not p.done():
            if cancelled():
                raise InterruptedError()
            flag = p.byte()
            check(flag in (4, 5))
            length, offset = (p.number(), p.number()) if flag == 5 else (0, 0)
            check(offset + length <= source.stat().st_size)
            delta = p.number()
            end = p.pos + delta
            n = p.number()
            check(0 < n <= 1048576 and total + n <= size and p.byte() == 0)
            sizes = [p.number() for _ in range(3)]
            checksum = int.from_bytes(p.take(4), "big")
            data, inst, addr = [Cursor(p.take(s)) for s in sizes]
            check(p.pos == end)
            buf = bytearray()
            near, same, slot = [0]*4, [0]*768, 0

            def add(count):
                check(0 < count <= n - len(buf))
                buf.extend(data.take(count))

            def copy(mode, count):
                nonlocal slot
                check(0 < count <= n - len(buf))
                if mode == 0:
                    a = addr.number()
                elif mode == 1:
                    a = length + len(buf) - addr.number()
                elif mode < 6:
                    a = near[mode-2] + addr.number()
                else:
                    a = same[(mode-6)*256 + addr.byte()]
                check(0 <= a < length + len(buf))
                near[slot] = same[a % 768] = a
                slot = (slot + 1) % 4
                if a < length:
                    check(a + count <= length)
                    src.seek(offset + a)
                    block = src.read(count)
                    check(len(block) == count)
                    buf.extend(block)
                else:
                    # Overlapping COPY repeats the bytes just produced.
                    start = a - length
                    while count:
                        span = min(count, len(buf) - start)
                        buf.extend(buf[start:start+span])
                        count -= span

            while not inst.done():
                op = inst.byte()
                if op == 0:
                    count = inst.number()
                    check(0 < count <= n - len(buf))
                    buf.extend(data.take(1)*count)
                elif op <= 18:
                    add(op-1 or inst.number())
                elif op <= 162:
                    mode, code = divmod(op-19, 16)
                    copy(mode, code+3 if code else inst.number())
                elif op <= 234:
                    mode, code = divmod(op-163, 12)
                    add(1 + code//3)
                    copy(mode, 4 + code%3)
                elif op <= 246:
                    mode, code = divmod(op-235, 4)
                    add(1 + code)
                    copy(6 + mode, 4)
                else:
                    copy(op-247, 4)
                    add(1)
            check(data.done() and addr.done() and len(buf) == n)
            check(zlib.adler32(buf) == checksum)
            total += n
            out.write(buf)
        check(total == size)
        out.flush()
        os.fsync(out.fileno())


def prepare(assets, nds, source, version, target, dest, fetch, cancelled, status):
    """fetch(asset, path) streams exactly asset.size bytes from GitHub."""
    by_name = {a["name"]: a for a in assets}
    size = nds["size"]
    digest = nds.get("digest") or ""
    check(0 < size <= 1 << 30)

    def verified(asset, path):
        return asset.get("digest") == "sha256:" + sha(path, cancelled)

    try:
        if source and version != target and PATCH in by_name and MANIFEST in by_name and digest:
            try:
                m, d = by_name[MANIFEST], by_name[PATCH]
                check(0 < m["size"] <= 4096 and 0 < d["size"] <= min(size-1, LIMIT))
                with tempfile.TemporaryDirectory(dir=dest.parent) as folder:
                    meta, patch = Path(folder)/MANIFEST, Path(folder)/PATCH
                    status(tr("Đang kiểm tra ROM hiện tại…"))
                    fetch(m, meta)
                    check(verified(m, meta))
                    j = json.loads(meta.read_bytes())
                    check(j["format"] == "lb2-vcdiff-1" and j["from"] == version and j["to"] == target)
                    check(j["targetSize"] == size and "sha256:"+j["targetSha256"] == digest)
                    check(j["patchSize"] == d["size"] and "sha256:"+j["patchSha256"] == d["digest"])
                    check(source.stat().st_size == j["sourceSize"] and sha(source, cancelled) == j["sourceSha256"])
                    fetch(d, patch)
                    check(verified(d, patch))
                    status(tr("Đang áp dụng bản vá và kiểm tra ROM…"))
                    decode(source, patch, dest, size, cancelled)
                    check(verified(nds, dest))
                    return "delta"
            except Exception as exc:
                if cancelled() or getattr(exc, "errno", None) == 28:
                    raise
                dest.unlink(missing_ok=True)
                status(tr("Đang chuyển sang tải ROM đầy đủ…"))
        if cancelled():
            raise InterruptedError()
        fetch(nds, dest)
        check(dest.stat().st_size == size and (not digest or verified(nds, dest)))
        return "full"
    except Exception:
        dest.unlink(missing_ok=True)
        raise


def migrate(existing, new, backups):
    import shutil
    if existing == new:
        return
    for path in (existing, new):
        if path.is_file():
            with tempfile.NamedTemporaryFile(dir=backups, prefix="save_pre_"+path.stem+"_", suffix=".bak", delete=False) as bak:
                with path.open("rb") as src:
                    shutil.copyfileobj(src, bak)
                bak.flush()
                os.fsync(bak.fileno())
    tmp = new.with_suffix(".sav.part")
    try:
        shutil.copy2(existing, tmp)
        check(sha(existing) == sha(tmp))
        os.replace(tmp, new)
    finally:
        tmp.unlink(missing_ok=True)
