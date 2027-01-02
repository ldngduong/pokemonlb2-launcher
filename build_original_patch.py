"""One patch from the clean Black 2 (USA, Europe) to a release ROM, checked with the launcher's own decoder."""
import argparse, json, re, subprocess, tempfile
from pathlib import Path
import rom_delta as D

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("original", "target", "out"):
        parser.add_argument("--"+key, type=Path, required=True)
    parser.add_argument("--version", required=True, help="4.0.4")
    parser.add_argument("--xdelta", default="xdelta3")
    a = parser.parse_args()
    D.check(re.fullmatch(r"\d+\.\d+\.\d+", a.version))
    a.out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=a.out) as tmp:
        base, patch, restored = (Path(tmp)/n for n in ("base", D.GOC_PATCH, "restored"))
        D.keep_original(a.original, base)
        # -B as large as the original: 64 MB makes the patch twice as big
        subprocess.run([a.xdelta, "-e", "-9", "-S", "none", "-A", "-W", "1048576", "-B", "536870912", "-s", base, a.target, patch], check=True)
        D.check(patch.stat().st_size <= D.GOC_LIMIT)
        D.decode(base, patch, restored, a.target.stat().st_size, limit=D.GOC_LIMIT)
        target = D.sha(a.target)
        D.check(D.sha(restored) == target)
        meta = {"format": "lb2-original-1", "to": "Beta "+a.version, "sourceSize": D.GOC_SIZE, "sourceSha256": D.GOC_SHA,
                "targetSize": a.target.stat().st_size, "targetSha256": target, "patchSize": patch.stat().st_size, "patchSha256": D.sha(patch)}
        (a.out/D.GOC_MANIFEST).write_text(json.dumps(meta, indent=2), encoding="utf-8")
        patch.replace(a.out/D.GOC_PATCH)
        print(json.dumps(meta, indent=2))
