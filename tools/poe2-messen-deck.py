#!/usr/bin/env python3
"""Misst, wie viel von Path of Exile 2 beim Spielen wirklich gelesen wird (Steam Deck / Linux).

Liest nur: keine Spieldatei wird geaendert, nichts wird gesendet, kein sudo noetig.
Vor dem Spiel starten, PoE 2 spielen, Spiel beenden. Das Ergebnis liegt danach in ~/poe2-messung.
"""
import ctypes
import json
import os
import re
import resource
import struct
import sys
import time
from pathlib import Path

GAME = "steamapps/common/Path of Exile 2"
INTERVAL = float(os.environ.get("POE2_INTERVAL", "5"))
EXIT_WAIT = float(os.environ.get("POE2_EXIT_WAIT", "60"))
OUT = Path(os.environ.get("POE2_OUT", str(Path.home() / "poe2-messung")))
PAGE = os.sysconf("SC_PAGE_SIZE")
MIB = 1024 * 1024
IN_OPEN = 0x20

libc = ctypes.CDLL(None, use_errno=True)
libc.mmap.restype = ctypes.c_void_p
libc.mmap.argtypes = [ctypes.c_void_p, ctypes.c_size_t, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_long]
libc.munmap.argtypes = [ctypes.c_void_p, ctypes.c_size_t]
libc.mincore.argtypes = [ctypes.c_void_p, ctypes.c_size_t, ctypes.c_char_p]


def find_game():
    if len(sys.argv) > 1:
        return Path(sys.argv[1])
    home = Path.home()
    roots = [home / ".local/share/Steam", home / ".steam/steam"]
    roots += [home / ".var/app/com.valvesoftware.Steam/.local/share/Steam"]
    for root in list(roots):
        vdf = root / "steamapps/libraryfolders.vdf"
        if vdf.is_file():
            roots += [Path(p) for p in re.findall(r'"path"\s+"([^"]+)"', vdf.read_text(errors="replace"))]
    return next((r / GAME for r in roots if (r / GAME).is_dir()), None)


class Tracked:
    """The pages of one file that were in the page cache at any sample."""

    def __init__(self, path):
        self.fd = os.open(path, os.O_RDONLY)
        self.size = os.fstat(self.fd).st_size
        self.pages = (self.size + PAGE - 1) // PAGE
        self.seen = 0

    def sample(self):
        if not self.pages:
            return
        address = libc.mmap(None, self.size, 1, 1, self.fd, 0)
        if address in (None, ctypes.c_void_p(-1).value):
            raise OSError(ctypes.get_errno(), "mmap")
        try:
            vector = ctypes.create_string_buffer(self.pages)
            if libc.mincore(address, self.size, vector) != 0:
                raise OSError(ctypes.get_errno(), "mincore")
            self.seen |= int.from_bytes(vector.raw, "little")
        finally:
            libc.munmap(address, self.size)

    def result(self):
        vector = self.seen.to_bytes(self.pages, "little")
        step = MIB // PAGE
        read = min((self.pages - vector.count(0)) * PAGE, self.size)
        chunks = sum(1 for i in range(0, self.pages, step) if any(vector[i:i + step]))
        return read, min(chunks * MIB, self.size)


def game_running():
    for pid in filter(str.isdigit, os.listdir("/proc")):
        if int(pid) == os.getpid():
            continue
        try:
            command = Path("/proc", pid, "cmdline").read_bytes()
        except OSError:
            continue
        # Under Proton the first argument is the Windows path of the running program.
        if re.search(rb"PathOfExile[^/\\]*\.exe$", command.split(b"\0")[0], re.IGNORECASE):
            return True
    return False


def write_result(game, sizes, tracked, minutes, errors):
    OUT.mkdir(parents=True, exist_ok=True)
    rows = []
    for name, size in sizes.items():
        read, chunks = tracked[name].result() if name in tracked else (0, 0)
        rows.append({"datei": name, "bytes": size, "geoeffnet": name in tracked, "gelesen": read, "gelesen_1mib": chunks})
    folders = {}
    for row in rows:
        entry = folders.setdefault("/".join(row["datei"].split("/")[:-1][:3]) or ".", [0, 0])
        entry[0] += row["bytes"]
        entry[1] += row["gelesen_1mib"]
    gb = lambda value: f"{value / 1e9:8.2f} GB"
    lines = [
        f"Spieldauer der Messung: {minutes:.0f} Minuten",
        f"Spiel gesamt:           {gb(sum(sizes.values()))} in {len(rows)} Dateien",
        f"Geoeffnete Dateien:     {gb(sum(r['bytes'] for r in rows if r['geoeffnet']))} in {len(tracked)} Dateien",
        f"Gelesen (Seiten):       {gb(sum(r['gelesen'] for r in rows))}",
        f"Gelesen (1-MiB-Bloecke):{gb(sum(r['gelesen_1mib'] for r in rows))}",
        f"Lesefehler der Messung: {errors}",
        "",
        "Gelesen in Bloecken / gesamt, pro Ordner (die 40 groessten):",
    ]
    for name, (size, read) in sorted(folders.items(), key=lambda item: -item[1][0])[:40]:
        lines.append(f"{gb(read)} / {gb(size)}  {name}")
    (OUT / "ergebnis.txt").write_text("\n".join(lines) + "\n")
    (OUT / "dateien.json").write_text(json.dumps(rows))
    return lines


def main():
    game = find_game()
    if not game or not game.is_dir():
        sys.exit("PoE 2 nicht gefunden. Aufruf: python3 poe2-messen-deck.py '/Pfad/zu/Path of Exile 2'")
    if game_running():
        sys.exit("PoE 2 laeuft schon. Bitte erst beenden und dann neu starten.")
    soft, hard = resource.getrlimit(resource.RLIMIT_NOFILE)
    resource.setrlimit(resource.RLIMIT_NOFILE, (hard, hard))

    sizes = {}
    folders = [game]
    for base, dirs, files in os.walk(game):
        folders += [Path(base, d) for d in dirs]
        for file in files:
            path = Path(base, file)
            if path.is_symlink():
                continue
            # Drop cached pages, so only what the game reads from now on is counted.
            fd = os.open(path, os.O_RDONLY)
            sizes[str(path.relative_to(game))] = os.fstat(fd).st_size
            os.posix_fadvise(fd, 0, 0, os.POSIX_FADV_DONTNEED)
            os.close(fd)

    notify = libc.inotify_init1(os.O_NONBLOCK)
    watches = {}
    for folder in folders:
        watch = libc.inotify_add_watch(notify, os.fsencode(folder), IN_OPEN)
        if watch < 0:
            sys.exit(f"Kann {folder} nicht beobachten (Fehler {ctypes.get_errno()}).")
        watches[watch] = folder

    print(f"Bereit: {len(sizes)} Dateien, {sum(sizes.values()) / 1e9:.1f} GB in {game}")
    print("Starte jetzt PoE 2 im DESKTOP-MODUS, spiel 30 Minuten und beende das Spiel.", flush=True)
    tracked, errors, started, last_seen = {}, 0, None, None
    try:
        while True:
            while True:
                try:
                    data = os.read(notify, 65536)
                except BlockingIOError:
                    break
                offset = 0
                while offset < len(data):
                    watch, mask, _, length = struct.unpack_from("iIII", data, offset)
                    name = os.fsdecode(data[offset + 16:offset + 16 + length].split(b"\0")[0])
                    offset += 16 + length
                    if mask & 0x4000:
                        errors += 1  # The kernel dropped events.
                        continue
                    if watch not in watches or not name:
                        continue
                    key = str((watches[watch] / name).relative_to(game))
                    if key in sizes and key not in tracked:
                        tracked[key] = Tracked(game / key)
            for item in tracked.values():
                try:
                    item.sample()
                except OSError:
                    errors += 1
            now = time.time()
            if game_running():
                if started is None:
                    started = now
                    print("PoE 2 laeuft, Messung aktiv.", flush=True)
                last_seen = now
            elif last_seen and now - last_seen >= EXIT_WAIT:
                break
            time.sleep(INTERVAL)
    except KeyboardInterrupt:
        pass
    minutes = ((last_seen or time.time()) - started) / 60 if started else 0
    print("\n".join(write_result(game, sizes, tracked, minutes, errors)[:7]))
    print(f"Fertig: {OUT}/ergebnis.txt und {OUT}/dateien.json")


if __name__ == "__main__":
    main()
