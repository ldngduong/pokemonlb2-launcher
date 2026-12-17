"""Drive launcher download worker using simulated GitHub assets, independent game folder."""
import io
import json
import os
import sys
import tempfile
from pathlib import Path
from unittest.mock import MagicMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import rom_delta as ota
import windows_launcher as current


def run(module, base, target, folder, legacy):
    meta = folder / ota.MANIFEST
    j = json.loads(meta.read_bytes())
    files = [meta, folder / ota.PATCH, target]
    assets = [{"name": f.name, "size": f.stat().st_size, "digest": "sha256:"+ota.sha(f),
               "browser_download_url": "https://github.com/"+f.name} for f in files]
    release = {"assets": assets, "tag_name": "v"+j["to"].split()[1]}
    hits = []

    def https(req, timeout):
        if req.full_url == module.GITHUB_API_LATEST:
            return io.BytesIO(json.dumps(release).encode())
        f = next(f for f in files if req.full_url.endswith(f.name))
        hits.append(f.name)
        stream = f.open("rb")
        stream.status = 200
        stream.headers = {"Content-Length": str(f.stat().st_size)}
        return stream

    with tempfile.TemporaryDirectory(dir=folder) as work:
        app = module.LauncherGUI.__new__(module.LauncherGUI)
        module.ROM_DIR = work
        module.VERSION_FILE = str(Path(work)/"version.json")
        module.BACKUP_DIR = str(Path(work)/"backups")
        module.OLD_SAVE_DIR = str(Path(work)/"unused")
        old = Path(work)/("Pokemon Legend Black 2 ("+j["from"]+").nds")
        os.link(base,old)
        old.with_suffix(".sav").write_bytes(b"legacy-save")
        app.ver_data = module.get_current_version()
        app.is_game_running = lambda: False
        app.close_overlay = app.refresh_all_status = lambda: None
        app.make_pill_texture = MagicMock()
        app.canvas = MagicMock()
        app.status_item = app.dim_photo = None
        app.root = MagicMock()
        app.root.after = lambda _,fn: fn()
        with patch.object(module,"open_https",https), patch.object(module.ImageTk,"PhotoImage"), \
                patch.object(module,"messagebox") as msg, patch.object(module.threading,"Thread") as thread:
            thread.side_effect = lambda target,daemon: MagicMock(start=target)
            app.trigger_full_download()
            assert not msg.showerror.called, msg.showerror.call_args
        assert hits == ([target.name] if legacy else [ota.MANIFEST,ota.PATCH]), hits
        result = Path(work)/("Pokemon Legend Black 2 ("+j["to"]+").nds")
        assert ota.sha(result) == j["targetSha256"]
        assert module.get_current_version()["rom_file"] == result.name
        assert result.with_suffix(".sav").read_bytes() == old.with_suffix(".sav").read_bytes()
        assert next(Path(module.BACKUP_DIR).glob("*.bak")).read_bytes() == b"legacy-save"
        print("PASS", module.__name__, hits, result.name, "sav, backup, version.json")


if __name__ == "__main__":
    args = list(map(Path,sys.argv[1:]))
    import types, subprocess
    legacy = types.ModuleType("legacy")
    legacy.__file__ = current.__file__
    original = subprocess.check_output(["git", "show", "4cb10bd258720ccb33b9a884bf67790c64a47f17:windows_launcher.py"])
    exec(compile(original, "legacy.py", "exec"), legacy.__dict__)
    run(legacy, *args, True)
    run(current, *args, False)
