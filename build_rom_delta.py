"""Generate and independently verify the two additional GitHub release assets."""
import argparse
import hashlib
import json
import re
import subprocess
import tempfile
from pathlib import Path

from rom_delta import PATCH, MANIFEST, LIMIT, sha, check, decode


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("base", "target", "out"):
        parser.add_argument("--"+key, type=Path, required=True)
    parser.add_argument("--xdelta", default="xdelta3")
    parser.add_argument("--base-sha256", help="Offline QA only. Defaults to GitHub Latest.")
    args = parser.parse_args()
    base, target, folder = args.base, args.target, args.out
    folder.mkdir(parents=True, exist_ok=True)

    def version(path):
        return re.search(r"Beta[. ](\d+\.\d+\.\d+)\)?\.nds$", path.name).group(1)

    old, new = version(base), version(target)
    check(tuple(map(int, old.split("."))) < tuple(map(int, new.split("."))))
    if args.base_sha256:
        base_hash = args.base_sha256.lower().removeprefix("sha256:")
    else:
        release = json.loads(subprocess.check_output([
            "gh", "api", "repos/ldngduong/pokemon-legend-black2/releases/latest"
        ]))
        check(release["tag_name"] == "v"+old)
        nds, = [f for f in release["assets"] if f["name"].lower().endswith(".nds")]
        check(nds["size"] == base.stat().st_size)
        base_hash = nds["digest"].removeprefix("sha256:")
    check(sha(base) == base_hash)
    size = target.stat().st_size
    check(0 < size <= 1 << 30)
    expected = sha(target)
    with tempfile.TemporaryDirectory(dir=folder) as tmp:
        patch, meta, restored = [Path(tmp)/f for f in (PATCH, MANIFEST, "verify.tmp")]
        subprocess.run([args.xdelta, "-e", "-S", "none", "-A", "-W", "1048576",
                        "-B", "67108864", "-s", base, target, patch], check=True)
        check(0 < patch.stat().st_size <= min(LIMIT, size-1))
        h = hashlib.sha256()
        with subprocess.Popen([args.xdelta, "-d", "-c", "-s", base, patch], stdout=subprocess.PIPE) as proc:
            for b in iter(lambda: proc.stdout.read(262144), b""):
                h.update(b)
            check(proc.wait() == 0 and h.hexdigest() == expected)
        decode(base, patch, restored, size)
        check(sha(restored) == expected)
        info = {"format": "lb2-vcdiff-1", "from": "Beta "+old, "to": "Beta "+new}
        for key, path in (("source", base), ("target", target), ("patch", patch)):
            info[key+"Size"] = path.stat().st_size
            info[key+"Sha256"] = sha(path)
        check(info["targetSha256"] == expected and info["sourceSha256"] == base_hash)
        meta.write_text(json.dumps(info, indent=2), encoding="utf-8")
        patch.replace(folder/PATCH)
        meta.replace(folder/MANIFEST)
        print(json.dumps(info))


if __name__ == "__main__":
    main()
