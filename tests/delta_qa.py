"""Run with python tests/delta_qa.py previous.nds latest.nds patch_folder."""
import json
import shutil
import sys
from pathlib import Path
from tempfile import TemporaryDirectory

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import rom_delta as ota


def main(base, target, folder):
    meta, patch = folder/ota.MANIFEST, folder/ota.PATCH
    j = json.loads(meta.read_bytes())
    assets = [{"name": f.name, "size": f.stat().st_size, "digest": "sha256:"+ota.sha(f)}
              for f in (meta, patch, target)]
    nds = assets[-1]
    assert [a for a in assets if a["name"].lower().endswith(".nds")] == [nds]
    with TemporaryDirectory(dir=folder) as tmp:
        dest = Path(tmp)/"rom.part"
        for case in ("patch", "skip", "wrong-base", "bad-patch", "missing", "cancel", "short-full", "bad-full"):
            requests = []

            def fetch(asset, path):
                name = asset["name"]
                requests.append(name)
                if (name == ota.PATCH and case == "bad-patch") or case == "short-full":
                    path.write_bytes(b"corrupt")
                else:
                    shutil.copyfile(target if name == target.name else folder/name, path)
                if case == "bad-full":
                    with path.open("r+b") as f:
                        f.write(b"BAD!")

            fail = case in ("cancel", "short-full", "bad-full")
            try:
                mode = ota.prepare([nds] if case in ("missing","short-full","bad-full") else assets,
                                   nds, target if case == "wrong-base" else base,
                                   "Beta 0" if case == "skip" else j["from"], j["to"], dest, fetch,
                                   lambda: case == "cancel" and ota.PATCH in requests, lambda _: None)
            except (ValueError, InterruptedError):
                assert fail and not dest.exists()
            else:
                assert not fail and ota.sha(dest) == j["targetSha256"]
                assert mode == ("delta" if case == "patch" else "full")
                dest.unlink()
            assert (target.name in requests) == (case not in ("patch", "cancel"))
            print("PASS", case, requests)
        old, new = Path(tmp)/"old.sav", Path(tmp)/"next.sav"
        old.write_bytes(b"progress")
        new.write_bytes(b"previous")
        ota.migrate(old, new, Path(tmp))
        assert old.read_bytes() == new.read_bytes() == b"progress"
        assert {f.read_bytes() for f in Path(tmp).glob("*.bak")} == {b"progress", b"previous"}
        print("PASS save rename + both backups")


if __name__ == "__main__":
    main(*map(Path, sys.argv[1:]))
